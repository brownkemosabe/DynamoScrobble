package io.github.brownkemosabe.dynamoscrobble

import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.ln
import kotlin.random.Random

data class PlaylistTrack(
    val artist: String,
    val title: String,
    val album: String = "",
    val recordingMbid: String = "",
    val spotifyUri: String = "",
) {
    val key: String get() = TrackNormalizer.buildKey(artist, title)

    fun toListItem() = ListeningListItem(0L, artist, title, album, "", recordingMbid, spotifyUri, 0L, "")
}

/** One song of the history with the figures the recipes need. */
data class SongTotals(val track: PlaylistTrack, val artistKey: String, val plays: Int, val first: Long, val last: Long)

/** A playlist the listener keeps and edits. [lbId] is set once it also exists on their ListenBrainz account. */
data class SavedPlaylist(val id: String, val name: String, val tracks: List<PlaylistTrack>, val lbId: String = "",
    /** What it was kept from: a ready-made mix or a playlist opened from an account. Keeps the row from offering the same thing twice. */
    val from: String = "") {
    fun toJson(): String = JSONObject().put("id", id).put("n", name).put("lb", lbId).put("fr", from).put("t", JSONArray().also { a ->
        for (t in tracks) a.put(JSONObject().put("a", t.artist).put("t", t.title).put("al", t.album).put("m", t.recordingMbid).put("s", t.spotifyUri))
    }).toString()

    companion object {
        const val PREFIX = "playlist."
        fun newId(): String = java.util.UUID.randomUUID().toString()
        fun fromJson(s: String): SavedPlaylist? = runCatching {
            val o = JSONObject(s); val a = o.getJSONArray("t")
            SavedPlaylist(o.getString("id"), o.getString("n"), (0 until a.length()).map { i ->
                a.getJSONObject(i).let { PlaylistTrack(it.getString("a"), it.getString("t"), it.optString("al"), it.optString("m"), it.optString("s")) }
            }, o.optString("lb"), o.optString("fr"))
        }.getOrNull()
    }
}

internal fun DynamoDbHelper.savedPlaylists(): List<SavedPlaylist> =
    readableDatabase.rawQuery("SELECT value FROM app_state WHERE state_key LIKE '${SavedPlaylist.PREFIX}%' ORDER BY updated_at DESC", null)
        .use { c -> buildList { while (c.moveToNext()) SavedPlaylist.fromJson(c.getString(0))?.let { add(it) } } }

internal fun DynamoDbHelper.savePlaylist(p: SavedPlaylist) = putAppState(SavedPlaylist.PREFIX + p.id, p.toJson())

internal fun DynamoDbHelper.deletePlaylist(id: String) { writableDatabase.delete("app_state", "state_key = ?", arrayOf(SavedPlaylist.PREFIX + id)) }

/** Playlist edits, written one after another and outliving the screen, so no change is lost and none overtakes a later one. */
internal object PlaylistWriter {
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
    private val queue = kotlinx.coroutines.channels.Channel<() -> Unit>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        .also { ch -> scope.launch { for (write in ch) runCatching { write() } } }

    fun save(db: DynamoDbHelper, p: SavedPlaylist) { queue.trySend {
        // A sheet opened before the playlist reached ListenBrainz does not know its id there; the stored one does.
        val id = p.lbId.ifBlank { db.savedPlaylists().firstOrNull { it.id == p.id }?.lbId.orEmpty() }
        db.savePlaylist(p.copy(lbId = id))
    } }

    /** Notes where the playlist lives on ListenBrainz. Its songs stay as they are now, and a deleted one stays deleted. */
    fun sent(db: DynamoDbHelper, id: String, lbId: String) { queue.trySend { db.savedPlaylists().firstOrNull { it.id == id }?.let { db.savePlaylist(it.copy(lbId = lbId)) } } }
    fun delete(db: DynamoDbHelper, id: String) { queue.trySend { db.deletePlaylist(id) } }

    /** Returns once every edit made so far is stored. */
    suspend fun settled() { kotlinx.coroutines.CompletableDeferred<Unit>().also { d -> queue.trySend { d.complete(Unit) } }.await() }
}

/** Songs of the history that match every word of [query], most played first. */
internal fun DynamoDbHelper.findSongs(query: String, limit: Int = 40): List<PlaylistTrack> {
    val words = TrackNormalizer.normalizeArtist(query).split(' ').filter { it.isNotBlank() }.take(6)
    if (words.isEmpty()) return emptyList()
    val where = words.joinToString(" AND ") { "(norm_artist LIKE ? ESCAPE '!' OR norm_title LIKE ? ESCAPE '!')" }
    val args = words.flatMap { w -> ("%" + w.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%").let { listOf(it, it) } }
    return readableDatabase.rawQuery(
        "SELECT artist, title, album, MAX(listened_at), recording_mbid, spotify_uri FROM scrobble_history WHERE $where GROUP BY norm_artist, norm_title ORDER BY COUNT(*) DESC LIMIT $limit",
        args.toTypedArray(),
    ).use { c -> buildList { while (c.moveToNext()) add(PlaylistTrack(TextFix.line(c.getString(0)), TextFix.line(c.getString(1)), TextFix.line(c.getString(2)), c.getString(4), c.getString(5))) } }
        .let { found -> SameSong.groups(found) { it }.map { g -> g.firstOrNull { it.recordingMbid.isNotBlank() } ?: g[0] } }
}

private var totalsMemo: Pair<Pair<Long, Long>, java.lang.ref.SoftReference<List<SongTotals>>>? = null

/** The same songs, each on the record it is usually played from, so a list shows the sleeves the listener knows. */
internal fun DynamoDbHelper.onUsualRecords(tracks: List<PlaylistTrack>): List<PlaylistTrack> = tracks.map { t ->
    if (t.album.isBlank()) t else usualRecord(t.artist, t.title)?.let { t.copy(album = TextFix.line(it.album), recordingMbid = it.recordingMbid.ifBlank { t.recordingMbid }, spotifyUri = it.spotifyUri) } ?: t
}

/** Whole-history totals, kept while the history does not change and memory allows. */
internal fun DynamoDbHelper.allSongTotals(): List<SongTotals> {
    val stamp = historyVersion.value to idsVersion.get() // an id can show that two entries are one song
    totalsMemo?.takeIf { it.first == stamp }?.second?.get()?.let { return it }
    return songTotals().also { totalsMemo = stamp to java.lang.ref.SoftReference(it) }
}

/** What a playlist is made from. Each one has a reason to exist: come back to something, go deeper, or hear something new. */
enum class Recipe(val title: Int, val about: Int) {
    FRESH(R.string.pl_fresh, R.string.pl_fresh_about),
    DEEPER(R.string.pl_deeper, R.string.pl_deeper_about),
    REDISCOVER(R.string.pl_rediscover, R.string.pl_rediscover_about),
    RECENT_FINDS(R.string.pl_finds, R.string.pl_finds_about),
    SEASON(R.string.pl_season, R.string.pl_season_about),
}

/** Builds playlists from the listener's own history. Pure rules, no Android and no network. */
object PlaylistMaker {
    const val SIZE = 30
    const val PER_ARTIST = 2
    private const val DAY = 86_400L

    /** Songs that fit [recipe], each with how strongly it fits. */
    fun candidates(recipe: Recipe, songs: List<SongTotals>, now: Long): List<Pair<SongTotals, Double>> {
        val byArtist = songs.groupBy { it.artistKey }
        return when (recipe) {
            // Loved once, unheard for a year; half a year when the history is short.
            Recipe.REDISCOVER -> listOf(365L, 180L).map { d -> songs.filter { it.plays >= 4 && it.last < now - d * DAY } }
                .let { (year, half) -> year.ifEmpty { half } }.map { it to ln(1.0 + it.plays) }
            // Songs hardly played by the artists played most.
            Recipe.DEEPER -> {
                val top = byArtist.mapValues { (_, l) -> l.sumOf { it.plays } }.entries.filter { it.value >= 10 }.sortedByDescending { it.value }.take(60).map { it.key }.toSet()
                songs.filter { it.artistKey in top && it.plays <= 2 && it.last < now - 14 * DAY }.map { it to 1.0 }
            }
            // Songs by artists first heard in the last 90 days.
            Recipe.RECENT_FINDS -> {
                val start = songs.minOfOrNull { it.first } ?: return emptyList()
                if (start > now - 120 * DAY) return emptyList()
                byArtist.filterValues { l -> l.minOf { it.first } >= now - 90 * DAY }.values.flatten().map { it to ln(1.0 + it.plays) }
            }
            Recipe.SEASON, Recipe.FRESH -> songs.map { it to ln(1.0 + it.plays) }
        }
    }

    /**
     * A varied list: stronger fits come up more often, no artist fills it, and the same artist is never played twice in a row
     * when that can be avoided. The same [seed] always gives the same list.
     */
    fun compose(from: List<Pair<SongTotals, Double>>, seed: Long, size: Int = SIZE, perArtist: Int = PER_ARTIST): List<PlaylistTrack> {
        val rnd = Random(seed)
        val drawn = from.map { (s, w) -> s to Math.pow(rnd.nextDouble().coerceAtLeast(1e-12), 1.0 / w.coerceAtLeast(0.01)) }.sortedByDescending { it.second }
        val per = HashMap<String, Int>()
        val out = ArrayList<SongTotals>()
        for ((s, _) in drawn) {
            if (out.size >= size) break
            if (per.merge(s.artistKey, 1, Int::plus)!! <= perArtist) out.add(s)
        }
        return spread(out).map { it.track }
    }

    /** Most played first, in order: the honest summary of a period. */
    fun best(songs: List<SongTotals>, size: Int = SIZE): List<PlaylistTrack> =
        songs.sortedWith(compareByDescending<SongTotals> { it.plays }.thenByDescending { it.last }).take(size).map { it.track }

    private fun spread(l: List<SongTotals>): List<SongTotals> {
        val rest = l.toMutableList(); val out = ArrayList<SongTotals>()
        while (rest.isNotEmpty()) {
            val i = rest.indexOfFirst { it.artistKey != out.lastOrNull()?.artistKey }.coerceAtLeast(0)
            out.add(rest.removeAt(i))
        }
        return out
    }
}

/**
 * Songs heard in [since, until) with their totals; [month] (1-12) keeps only plays of that calendar month. A video that only looked
 * like music and placeholder names are left out.
 */
internal fun DynamoDbHelper.songTotals(since: Long = 0L, until: Long = Long.MAX_VALUE, month: Int = 0): List<SongTotals> {
    leftOutIds()
    val out = ArrayList<SongTotals>()
    val inMonth = if (month in 1..12) " AND strftime('%m', listened_at, 'unixepoch', 'localtime') = '%02d'".replace("%02d", String.format(Locale.US, "%02d", month)) else ""
    // Over a long stretch every page would read the whole stretch again. The plus keeps SQLite on the index that is already in the order of the songs.
    val long = minOf(until, System.currentTimeMillis() / 1000L) - since > 180L * 86_400L
    val at = if (long) "+listened_at" else "listened_at"
    // MAX(listened_at) makes the plain columns come from the latest play. One play seen by two services counts once.
    eachPage<Pair<String, String>>(3_000) { after -> readableDatabase.rawQuery(
        "SELECT artist, title, album, MAX(listened_at), norm_artist, norm_title, COUNT(DISTINCT listened_at / 600), source, recording_mbid, spotify_uri " +
            "FROM scrobble_history WHERE $at >= $since AND $at < $until$inMonth AND ${LeftOutPlays.COUNTS}${if (after == null) "" else " AND (norm_artist, norm_title) > (?, ?)"} " +
            "GROUP BY norm_artist, norm_title ORDER BY norm_artist, norm_title LIMIT 3000", after?.let { arrayOf(it.first, it.second) },
    ).use { c ->
        var last = after
        while (c.moveToNext()) {
            last = c.getString(4) to c.getString(5)
            if (!TrendsQa.realNormalized(c.getString(4)) || !TrendsQa.realNormalized(c.getString(5))) continue
            out.add(SongTotals(
                PlaylistTrack(TextFix.line(c.getString(0)), TextFix.line(c.getString(1)), TextFix.line(c.getString(2)), c.getString(8), c.getString(9)),
                c.getString(4), c.getInt(6), 0L, c.getLong(3),
            ))
        }
        c.count to last
    } }
    val first = HashMap<String, Long>(out.size * 2)
    readableDatabase.rawQuery("SELECT norm_artist, MIN(listened_at) FROM scrobble_history WHERE ${LeftOutPlays.COUNTS} GROUP BY norm_artist", null)
        .use { c -> while (c.moveToNext()) first[c.getString(0)] = c.getLong(1) }
    // One song under two credits, or with and without a note in its title, is one song with all its plays.
    return SameSong.merge(out.map { it.copy(first = first[it.artistKey] ?: it.last) })
}

/** The tracks for [recipe]. [suggested] are Discover's current song suggestions, used for the "new to you" list. */
internal fun DynamoDbHelper.makePlaylist(recipe: Recipe, seed: Long, suggested: List<DiscoveryPick>, now: Long = System.currentTimeMillis() / 1000L): List<PlaylistTrack> = when (recipe) {
    Recipe.FRESH -> {
        val heard = readableDatabase.rawQuery("SELECT DISTINCT norm_artist, norm_title FROM scrobble_history", null)
            .use { c -> HashSet<Pair<String, String>>().also { s -> while (c.moveToNext()) s.add(c.getString(0) to c.getString(1)) } }
        suggested.asSequence().filter { it.entityType == "track" && it.recordingMbid.isNotBlank() && it.artist.isNotBlank() && it.title.isNotBlank() }
            .map { PlaylistTrack(TextFix.line(it.artist), TextFix.line(it.title), TextFix.line(it.album), it.recordingMbid, it.spotifyUri) }
            .toList().let { l -> SameSong.groups(l, byId = false) { it }.map { g -> g[0] } }.asSequence()
            .filter { TrackNormalizer.normalizeArtist(it.artist) to TrackNormalizer.normalizeTitle(it.title) !in heard }
            .map { SongTotals(it, TrackNormalizer.normalizeArtist(it.artist), 1, now, now) to 1.0 }.toList()
            .let { PlaylistMaker.compose(it, seed) }
    }
    Recipe.SEASON -> {
        val today = LocalDate.now()
        val yearStart = today.withDayOfYear(1).atStartOfDay(ZoneId.systemDefault()).toEpochSecond()
        PlaylistMaker.compose(PlaylistMaker.candidates(recipe, songTotals(until = yearStart, month = today.monthValue), now), seed)
    }
    else -> {
        // A hearted song comes up more often; the limit per artist still holds.
        val hearts = heartKeys()
        PlaylistMaker.compose(PlaylistMaker.candidates(recipe, allSongTotals(), now).map { (s, w) ->
            s to if (Marks.keyOf(Marks.TRACK, s.track.artist, s.track.title) in hearts) w * 2.0 else w
        }, seed)
    }
}

/** Reads playlists made elsewhere: JSPF, JSON, CSV or TSV with a header (as playlist tools write them) and M3U with titles. */
object PlaylistReader {
    const val MAX_TRACKS = 2_000
    private const val MAX_NAME = 300

    data class Result(val name: String, val tracks: List<PlaylistTrack>)

    /** [whole] keeps every entry of a ListenBrainz playlist, repeats included, so sending it back loses nothing. */
    fun parse(text: String, whole: Boolean = false): Result? {
        val t = text.trimStart('\uFEFF', ' ', '\n', '\r', '\t')
        val r = runCatching {
            when {
                t.startsWith("{") || t.startsWith("[") -> json(t)
                t.startsWith("#EXTM3U") || t.contains("#EXTINF") -> Result("", m3u(t))
                else -> Result("", table(t))
            }
        }.getOrNull() ?: return null
        val clean = r.tracks.map { it.copy(artist = TextFix.line(it.artist), title = TextFix.line(it.title), album = TextFix.line(it.album)) }
            .map { it.copy(artist = it.artist.take(MAX_NAME), title = it.title.take(MAX_NAME), album = it.album.take(MAX_NAME)) }
            .let { all -> if (whole) all.filter { it.recordingMbid.isNotBlank() } else all.filter { it.artist.isNotBlank() && it.title.isNotBlank() }.distinctBy { it.key }.take(MAX_TRACKS) }
        return if (clean.isEmpty()) null else Result(TextFix.line(r.name), clean)
    }

    private val UUID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private fun mbid(s: String) = UUID.find(s.lowercase(Locale.US))?.value.orEmpty()

    private fun json(t: String): Result {
        val root: Any = if (t.startsWith("[")) JSONArray(t) else JSONObject(t)
        val pl = (root as? JSONObject)?.optJSONObject("playlist") ?: root as? JSONObject
        val arr = root as? JSONArray ?: pl?.let { it.optJSONArray("track") ?: it.optJSONArray("tracks") ?: it.optJSONArray("items") } ?: return Result("", emptyList())
        val tracks = (0 until arr.length()).mapNotNull { i ->
            val raw = arr.optJSONObject(i) ?: return@mapNotNull null
            val o = raw.optJSONObject("track") ?: raw
            val id = o.opt("identifier").let { if (it is JSONArray) (0 until it.length()).joinToString(" ") { k -> it.optString(k) } else it?.toString().orEmpty() }
            val artists = o.optJSONArray("artists")?.let { a -> (0 until a.length()).joinToString(", ") { k -> a.optJSONObject(k)?.optString("name") ?: a.optString(k) } }.orEmpty()
            fun s(vararg k: String) = k.firstNotNullOfOrNull { n -> (o.opt(n) as? String)?.takeIf { it.isNotBlank() } }.orEmpty()
            PlaylistTrack(
                s("creator", "artist", "artistName", "artist_name").ifBlank { artists },
                s("title", "name", "trackName", "track_name"),
                s("album", "albumName", "release_name").ifBlank { o.optJSONObject("album")?.optString("name").orEmpty() },
                mbid(s("mbid", "recording_mbid").ifBlank { if ("musicbrainz.org/recording/" in id) id else "" }),
                s("spotify_uri", "uri").takeIf { it.startsWith("spotify:track:") }.orEmpty(),
            )
        }
        return Result(pl?.optString("title").orEmpty().ifBlank { pl?.optString("name").orEmpty() }, tracks)
    }

    private fun m3u(t: String) = t.lineSequence().filter { it.startsWith("#EXTINF") }.mapNotNull { l ->
        val label = l.substringAfter(',', "")
        val parts = label.split(" - ", limit = 2)
        if (parts.size == 2) PlaylistTrack(parts[0].trim(), parts[1].trim()) else null
    }.toList()

    private fun table(t: String): List<PlaylistTrack> {
        val rows = SelfHostedHistoryParser.records(t)
        val head = rows.firstOrNull() ?: return emptyList()
        val delim = listOf('\t', ';', ',').maxByOrNull { d -> head.count { it == d } }!!
        val names = SelfHostedHistoryParser.splitFields(head, delim).map { it.trim().lowercase(Locale.US).replace("_", " ") }
        fun col(vararg n: String) = n.firstNotNullOfOrNull { w -> names.indexOf(w).takeIf { it >= 0 } } ?: -1
        val title = col("title", "track name", "track title", "track", "song", "song name", "name")
        val artist = col("artist", "artist name(s)", "artist name", "artists", "track artist", "creator")
        val album = col("album", "album name", "album title", "release name")
        val id = col("mbid", "recording mbid")
        val uri = col("spotify uri", "track uri", "uri")
        if (title < 0 || artist < 0) return emptyList()
        return rows.asSequence().drop(1).take(MAX_TRACKS * 2).map { row ->
            val f = SelfHostedHistoryParser.splitFields(row, delim)
            fun at(i: Int) = f.getOrNull(i)?.trim().orEmpty()
            PlaylistTrack(at(artist), at(title), at(album), mbid(at(id)), at(uri).takeIf { it.startsWith("spotify:track:") }.orEmpty())
        }.toList()
    }
}

/** A new playlist on the account, and how many songs arrived. */
data class Created(val id: String, val sent: Int)

data class RemotePlaylist(val mbid: String, val title: String, val creator: String)

/** The documented ListenBrainz playlist calls: list, read, create, and update a playlist the listener owns. Runs only when they ask. */
class ListenBrainzPlaylists(private val token: String, private val user: String, private val http: okhttp3.OkHttpClient = CLIENT) {
    private val baseUrl = "https://api.listenbrainz.org"

    private fun request(path: String) = okhttp3.Request.Builder().url(baseUrl + path).header("User-Agent", AppMeta.USER_AGENT)
        .apply { if (token.isNotBlank()) header("Authorization", "Token $token") }

    private fun get(path: String): String? = runCatching { http.newCall(request(path).get().build()).execute().use { HttpLimits.textOrEmpty(it, 8_000_000L).ifBlank { null } } }.getOrNull()

    /** The listener's own playlists, then the ones ListenBrainz made for them. Null when it could not be reached. */
    fun list(): List<RemotePlaylist>? {
        val u = java.net.URLEncoder.encode(user, "UTF-8").replace("+", "%20")
        val own = get("/1/user/$u/playlists?count=50")
        val made = get("/1/user/$u/playlists/createdfor?count=25")
        if (own == null && made == null) return null
        return (parseList(own.orEmpty()) + parseList(made.orEmpty())).distinctBy { it.mbid }
    }

    fun open(mbid: String): PlaylistReader.Result? = get("/1/playlist/$mbid")?.let { PlaylistReader.parse(it, whole = true) }

    private fun post(path: String, body: String): JSONObject? = runCatching {
        val rb = okhttp3.RequestBody.Companion.run { body.toRequestBody(okhttp3.MediaType.Companion.run { "application/json; charset=utf-8".toMediaType() }) }
        http.newCall(request(path).post(rb).build()).execute().use { r -> if (r.isSuccessful) JSONObject(r.body?.string().orEmpty().ifBlank { "{}" }) else null }
    }.getOrNull()

    /** An own playlist on the account with exactly this name and these songs in this order, or null. */
    fun sentBefore(name: String, tracks: List<PlaylistTrack>): String? {
        val u = java.net.URLEncoder.encode(user, "UTF-8").replace("+", "%20")
        val want = tracks.map { it.recordingMbid }
        return parseList(get("/1/user/$u/playlists?count=50").orEmpty()).filter { it.title == TextFix.line(name) && it.creator.equals(user, ignoreCase = true) }.take(3)
            .firstOrNull { r -> open(r.mbid)?.tracks?.map { it.recordingMbid } == want }?.mbid
    }

    /** Creates a private playlist and returns its id, or null. Long lists go in parts, as the service asks. */
    fun create(name: String, tracks: List<PlaylistTrack>): Created? {
        val parts = tracks.filter { it.recordingMbid.isNotBlank() }.chunked(PER_REQUEST)
        val id = post("/1/playlist/create", createBody(name, parts.firstOrNull().orEmpty(), user))?.optString("playlist_mbid")?.ifBlank { null } ?: return null
        var sent = parts.firstOrNull()?.size ?: 0
        for (p in parts.drop(1)) { if (post("/1/playlist/$id/item/add", createBody(name, p, user)) == null) break; sent += p.size }
        return Created(id, sent)
    }

    /**
     * Makes an own playlist on the account match [tracks]. The new songs go in first and the old ones come out only after all of
     * them arrived, so a lost connection can leave repeats but never an emptied playlist.
     */
    fun update(id: String, name: String, tracks: List<PlaylistTrack>): Boolean {
        val now = get("/1/playlist/$id?fetch_metadata=false")?.let { runCatching { JSONObject(it).getJSONObject("playlist") }.getOrNull() } ?: return false
        if (!now.optString("creator").equals(user, ignoreCase = true)) return false
        val old = now.optJSONArray("track")?.length() ?: 0
        val ready = tracks.filter { it.recordingMbid.isNotBlank() }
        if (ready.isEmpty()) return false
        var at = 0
        for (p in ready.chunked(PER_REQUEST)) {
            post("/1/playlist/$id/item/add/$at", createBody(name, p, user)) ?: return false
            at += p.size
        }
        if (old > 0) post("/1/playlist/$id/item/delete", JSONObject().put("index", ready.size).put("count", old).toString()) ?: return false
        if (name != now.optString("title")) {
            // Everything in this call is overwritten, so what is there is sent back with only the name changed.
            val ext = now.optJSONObject("extension") ?: JSONObject()
            return post("/1/playlist/edit/$id", JSONObject().put("playlist", JSONObject().put("title", name).put("annotation", now.optString("annotation")).put("extension", ext)).toString()) != null
        }
        return true
    }

    companion object {
        const val PER_REQUEST = 100
        private val CLIENT by lazy { AppHttp.builder().connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS).readTimeout(20, java.util.concurrent.TimeUnit.SECONDS).build() }

        fun parseList(json: String): List<RemotePlaylist> = runCatching {
            val a = JSONObject(json).getJSONArray("playlists")
            (0 until a.length()).mapNotNull { i ->
                val p = a.optJSONObject(i)?.optJSONObject("playlist") ?: return@mapNotNull null
                val id = p.optString("identifier").trimEnd('/').substringAfterLast('/')
                if (id.length != 36) null else RemotePlaylist(id, TextFix.line(p.optString("title")).ifBlank { "Playlist" }, TextFix.line(p.optString("creator")))
            }
        }.getOrDefault(emptyList())

        /** Only what the service reads: the name, private, and one MusicBrainz recording per track. */
        fun createBody(name: String, tracks: List<PlaylistTrack>, creator: String): String {
            val root = JSONObject(ListeningListExporter.toJspf(tracks.map { it.toListItem() }, creator, java.time.Instant.now()).json)
            root.getJSONObject("playlist").put("title", name)
            return root.toString()
        }
    }
}
