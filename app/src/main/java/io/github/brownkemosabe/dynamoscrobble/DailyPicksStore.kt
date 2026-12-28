package io.github.brownkemosabe.dynamoscrobble

import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Artist of the Day and Album of the Day: chosen once per local calendar day, stored, and read back from storage for the
 * rest of the day (across refreshes, restarts and offline). Choosing uses local data only; descriptions are added afterwards.
 */
object DailyPicksStore {
    private const val KEY_SELECTION = "daily_picks_v1"
    private const val KEY_LOG = "daily_picks_log_v1"
    private const val KEY_INSTALL = "install_id"
    private const val MAX_ENRICH_TRIES = 3

    @Volatile private var canonCache: Pair<List<CanonArtist>, List<CanonAlbum>>? = null

    private val http = AppHttp.builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .build()

    fun todayKey(): String = LocalDate.now().toString()

    private fun prefs(context: Context): SharedPreferences = PreferenceManager.getDefaultSharedPreferences(context)

    fun installId(context: Context): String {
        val p = prefs(context)
        p.getString(KEY_INSTALL, null)?.takeIf { it.isNotBlank() }?.let { return it }
        val id = UUID.randomUUID().toString()
        p.edit().putString(KEY_INSTALL, id).apply()
        return id
    }

    fun canon(context: Context): Pair<List<CanonArtist>, List<CanonAlbum>> {
        canonCache?.let { return it }
        fun read(name: String) = runCatching { context.assets.open(name).bufferedReader().use { it.readText() } }.getOrDefault("")
        val c = Canon.parseArtists(read("canon_artists.json")) to Canon.parseAlbums(read("canon_albums.json"))
        canonCache = c
        return c
    }

    /** The stored selection for today, or null. Cheap (one preference read): safe on the main thread. */
    fun peekToday(context: Context): DailySelection? =
        DailyPicker.decode(prefs(context).getString(KEY_SELECTION, null))
            ?.takeIf { it.dateKey == todayKey() && !hasPlaceholder(it) }

    /** A selection saved before placeholder names were excluded must be chosen again, not kept until midnight. */
    internal fun hasPlaceholder(sel: DailySelection): Boolean =
        TrackNormalizer.isPlaceholderArtist(sel.artist.name) || TrackNormalizer.isPlaceholderArtist(sel.album.artist)

    private fun isDismissed(sel: DailySelection, dismissed: Set<String>): Boolean =
        TrackNormalizer.buildKey(sel.artist.name, sel.artist.name) in dismissed ||
            TrackNormalizer.buildKey(sel.album.artist, sel.album.title) in dismissed

    private val mutex = Mutex()
    private const val KEY_META = "daily_picks_meta_v1"

    /**
     * Today's selection: the stored one when it is for today and not hidden, otherwise a new one built from the user's own
     * genre and style weights (see the comment block in DailyPicks.kt) and stored. Local data only: no network, runs on a
     * background thread, and the per-artist and per-album totals come from SQL GROUP BY queries (no row caps).
     */
    suspend fun ensureToday(context: Context, db: DynamoDbHelper, savedPicks: List<DiscoveryPick>): DailySelection = mutex.withLock {
        val today = todayKey()
        val dismissed = db.getDismissedPickKeys()
        peekToday(context)?.takeIf { !isDismissed(it, dismissed) }?.let { return@withLock it }

        val now = System.currentTimeMillis() / 1000L
        val stats = db.getArtistTasteStats(now)
        val artistPlays = stats.associate { it.normArtist to it.plays }
        val albumHistory = db.getAlbumHistory()
        val tags = db.getAllArtistTagsMap()
        val profile = DailyTaste.build(stats) { tags[it]?.tags.orEmpty() }
        val knownArtists = ArrayList<KnownArtist>()
        val genreOfArtist = HashMap<String, String>()
        val stylesOfArtist = HashMap<String, List<String>>()
        if (!profile.isEmpty) {
            for (s in stats) {
                val t = tags[s.normArtist]?.tags.orEmpty()
                val g = GenreVocab.fromTags(t)
                if (g.isBlank()) continue
                val styles = t.take(5).map { it.trim().lowercase(java.util.Locale.US) }
                genreOfArtist[s.normArtist] = g
                stylesOfArtist[s.normArtist] = styles
                knownArtists.add(KnownArtist(s.displayArtist, g, styles, s.plays, s.lastPlayed))
            }
        }
        val knownAlbums = albumHistory.mapNotNull { a ->
            val g = genreOfArtist[a.normArtist] ?: return@mapNotNull null
            KnownAlbum(a.artist, a.album, g, stylesOfArtist[a.normArtist].orEmpty(), a.plays, a.lastPlayed)
        }
        val log = DailyPicker.decodeLog(prefs(context).getString(KEY_LOG, null))
        val meta = DailyPicker.decodeMeta(prefs(context).getString(KEY_META, null))
        // Recommendations saved from Discover only feed the general fallback when there is no usable taste data.
        val general = profile.isEmpty
        val tasteArtists = if (!general) emptyList() else savedPicks
            .filter { it.entityType == "artist" && (it.lane == "Recommended Artists" || it.lane == "Builds On") && !TrackNormalizer.isPlaceholderArtist(it.artist) }
            .map { TasteArtist(it.artist, it.genres.firstOrNull() ?: GenreVocab.fromTags(it.styles)) }
            .distinctBy { DailyPicker.artistKey(it.name) }
        val tasteAlbums = if (!general) emptyList() else savedPicks
            .filter { it.entityType == "album" && it.lane in setOf("Albums Worth Hearing", "Pathbreaking", "Deep Cuts") }
            .map { TasteAlbum(it.artist, it.album.ifBlank { it.title }, it.year.toIntOrNull() ?: 0, GenreVocab.fromTags(it.genres + it.styles)) }
        val ctx = DailyContext(
            dateKey = today,
            installId = installId(context),
            scrobbleCount = artistPlays.values.sum(),
            topGenres = profile.topGenres,
            artistPlays = artistPlays,
            playedAlbumKeys = albumHistory.map { "${it.normArtist}|${TrackNormalizer.normalizeTitle(it.album)}" }.toHashSet(),
            dismissedKeys = dismissed + Marks.all(context, Marks.SHELF).map { TrackNormalizer.buildKey(it.artist, if (it.kind == Marks.ARTIST) it.artist else it.title) },
            recentArtistKeys = DailyPicker.recentKeys(log, today, "artist"),
            recentAlbumKeys = DailyPicker.recentKeys(log, today, "album"),
            tasteArtists = tasteArtists,
            tasteAlbums = tasteAlbums,
            taste = profile,
            knownArtists = knownArtists.filterNot { TrackNormalizer.isPlaceholderArtist(it.name) },
            knownAlbums = knownAlbums,
            artistStreakGenre = DailyPicker.streakGenre(meta, today) { it.artistGenre },
            albumStreakGenre = DailyPicker.streakGenre(meta, today) { it.albumGenre },
        )
        val (artists, albums) = canon(context)
        val sel = DailyPicker.select(ctx, artists, albums)
        prefs(context).edit()
            .putString(KEY_SELECTION, DailyPicker.encode(sel))
            .putString(KEY_LOG, DailyPicker.encodeLog(DailyPicker.appendLog(log, sel, today)))
            .putString(KEY_META, DailyPicker.encodeMeta(DailyPicker.appendMeta(meta, sel, today)))
            .apply()
        sel
    }

    /** One lookup: the page summary (null when there is none) and whether the server answered at all (any HTTP status). */
    private class Fetched(val summary: PageSummary?, val responded: Boolean)

    /**
     * Adds the short descriptions (and, with a Discogs token, personnel and rating). Returns the updated selection, stored.
     * An attempt counts against the retry limit only when at least one request got an HTTP answer: being offline costs nothing.
     */
    suspend fun enrich(context: Context, discogs: DiscogsClient, discogsToken: String): DailySelection? {
        val current = peekToday(context) ?: return null
        if (current.enrichTries >= MAX_ENRICH_TRIES) return current
        if (current.artist.blurb.isNotBlank() && current.album.blurb.isNotBlank() && "Personnel:" in current.album.facts) return current
        val updated = withContext(Dispatchers.IO) {
            var a = current.artist
            var b = current.album
            var responded = false
            if (a.blurb.isBlank()) {
                for (t in DailyEnrichment.artistTitleCandidates(a.name)) {
                    val f = fetchSummary(t)
                    if (f.responded) responded = true
                    val s = f.summary ?: continue
                    if (DailyEnrichment.acceptsArtist(a.name, s)) {
                        a = a.copy(blurb = DailyEnrichment.blurbFrom(s.extract))
                        break
                    }
                }
            }
            if (b.blurb.isBlank()) {
                for (t in DailyEnrichment.albumTitleCandidates(b.artist, b.title)) {
                    val f = fetchSummary(t)
                    if (f.responded) responded = true
                    val s = f.summary ?: continue
                    if (DailyEnrichment.acceptsAlbum(b.artist, b.title, s)) {
                        b = b.copy(blurb = DailyEnrichment.blurbFrom(s.extract))
                        break
                    }
                }
            }
            if ("Personnel:" !in b.facts && discogsToken.isNotBlank()) {
                val id = runCatching { discogs.findMasterId(discogsToken, b.artist, b.title) }.getOrDefault(0L)
                val notes = if (id > 0L) runCatching { discogs.fetchAlbumNotes(discogsToken, id) }.getOrNull() else null
                val detail = notes?.asDetail().orEmpty()
                if (detail.isNotBlank()) { b = b.copy(facts = detail); responded = true }
            }
            // No Discogs token, or no musicians listed there: MusicBrainz credits are open to everyone.
            if ("Personnel:" !in b.facts) {
                val q = "release:\"" + b.title.replace("\"", "") + "\" AND artist:\"" + b.artist.replace("\"", "") + "\" AND status:official"
                val found = musicBrainz("release?limit=10&fmt=json&query=" + URLEncoder.encode(q, "UTF-8"))
                if (found.isNotBlank()) responded = true
                val id = AlbumCredits.releaseId(found, b.artist, b.title)
                val line = if (id.isBlank()) "" else AlbumCredits.line(musicBrainz("release/$id?inc=artist-rels+recordings+recording-level-rels&fmt=json"))
                if (line.isNotBlank()) b = b.copy(facts = (b.facts + "\nPersonnel: $line.").trim())
            }
            current.copy(artist = a, album = b, enrichTries = current.enrichTries + if (responded) 1 else 0)
        }
        // Only store when it is still today's selection (the user may have hidden one meanwhile).
        val now = peekToday(context)
        if (now == null || now.artist.name != current.artist.name || now.album.title != current.album.title) return now
        prefs(context).edit().putString(KEY_SELECTION, DailyPicker.encode(updated)).apply()
        return updated
    }

    private suspend fun musicBrainz(path: String): String {
        ServiceGates.MUSICBRAINZ.await()
        return runCatching {
            http.newCall(Request.Builder().url("https://musicbrainz.org/ws/2/$path").header("User-Agent", AppMeta.USER_AGENT).get().build())
                .execute().use { r -> if (r.isSuccessful) r.body?.string().orEmpty() else "" }
        }.getOrDefault("")
    }

    private fun fetchSummary(title: String): Fetched = runCatching {
        val enc = URLEncoder.encode(title.replace(' ', '_'), "UTF-8").replace("+", "%20")
        val req = Request.Builder().url("https://en.wikipedia.org/api/rest_v1/page/summary/$enc")
            .header("User-Agent", AppMeta.USER_AGENT).get().build()
        http.newCall(req).execute().use { r ->
            Fetched(if (!r.isSuccessful) null else DailyEnrichment.parseSummary(r.body?.string().orEmpty()), responded = true)
        }
    }.getOrElse { Fetched(null, responded = false) }

    // ---- Picks for the existing card and sheet UI ----

    fun artistPick(sel: DailySelection): DiscoveryPick {
        val a = sel.artist
        val detail = buildString {
            append(a.blurb)
            if (a.startWith.isNotBlank()) { if (isNotEmpty()) append('\n'); append("Start with the album ").append(a.startWith).append('.') }
        }.trim()
        return DiscoveryPick(
            artist = a.name, title = a.name, album = "", lane = "Today's Picks",
            reason = DailyPicker.artistReason(a), entityType = "artist",
            genres = if (a.genre.isNotBlank()) listOf(a.genre) else emptyList(),
            editorialDetail = detail,
        )
    }

    fun albumPick(sel: DailySelection): DiscoveryPick {
        val b = sel.album
        return DiscoveryPick(
            artist = b.artist, title = b.title, album = b.title, lane = "Today's Picks",
            reason = DailyPicker.albumReason(b), entityType = "album",
            year = if (b.year > 0) b.year.toString() else "",
            genres = if (b.genre.isNotBlank()) listOf(b.genre) else emptyList(),
            editorialDetail = (b.blurb + "\n" + b.facts).trim(),
        )
    }
}
