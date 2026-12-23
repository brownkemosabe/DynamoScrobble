package io.github.brownkemosabe.dynamoscrobble

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * The "About" text of a pick sheet must describe the entity on the card: an album sheet talks about the album, a track
 * sheet about the song (or its album), and only an artist sheet about the artist. Order:
 * 1. an encyclopedia page that really is this album or song (title and artist checked),
 * 2. the album's own liner-note style notes (with a Discogs token),
 * 3. a plain line of release facts we already hold.
 * The artist's biography is never used for an album or a track.
 */
object ReleaseAbout {
    private val cache = ConcurrentHashMap<String, Pair<Long, String>>()
    /** Keys whose text came from Discogs, so the sheet can credit it. */
    private val discogsKeys: MutableSet<String> = java.util.Collections.newSetFromMap(ConcurrentHashMap())

    private fun keyFor(pick: DiscoveryPick): String {
        val alb = pick.album.ifBlank { if (pick.entityType == "album") pick.title else "" }
        return "${TrackNormalizer.normalizeArtist(pick.artist)}|${TrackNormalizer.normalizeTitle(pick.title)}|${TrackNormalizer.normalizeTitle(alb)}"
    }

    /** True when the text last resolved for this pick came from Discogs. */
    fun fromDiscogs(pick: DiscoveryPick): Boolean = keyFor(pick) in discogsKeys
    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).callTimeout(12, TimeUnit.SECONDS).build()

    /** Whether the sheet should look up artist text at all: only for artist picks. */
    fun wantsArtistBio(entityType: String): Boolean = entityType == "artist"

    fun songTitleCandidates(artist: String, title: String): List<String> {
        val a = TrackNormalizer.primaryArtist(artist).ifBlank { artist }
        return listOf("$title ($a song)", "$title (song)")
    }

    fun acceptsSong(artist: String, title: String, s: PageSummary): Boolean {
        if (s.type != "standard" || s.extract.isBlank()) return false
        val base = TrackNormalizer.normalizeTitle(s.title.replace(Regex("\\s*\\([^)]*\\)\\s*$"), ""))
        if (base != TrackNormalizer.normalizeTitle(title)) return false
        val isSong = Regex("\\b(song|single)\\b", RegexOption.IGNORE_CASE).let {
            it.containsMatchIn(s.description) || it.containsMatchIn(s.extract.take(160))
        }
        if (!isSong) return false
        val primary = TrackNormalizer.primaryArtist(artist).ifBlank { artist }
        return s.extract.contains(primary, ignoreCase = true) || s.description.contains(primary, ignoreCase = true)
    }

    /**
     * A factual line built only from what the pick carries, for when no page describes the release.
     * "New release by Stan Getz, out 4 December 2026." / "A 1961 album by Abbey Lincoln." / "" when there is nothing to say.
     */
    fun factsLine(entityType: String, artist: String, year: String, reason: String, lane: String): String {
        val a = TextFix.line(artist)
        if (a.isBlank()) return ""
        val released = Regex("^Released (.+)$", RegexOption.IGNORE_CASE).find(TextFix.line(reason))?.groupValues?.get(1)?.trim()
        val kind = if (entityType == "album") "album" else "track"
        return when {
            lane == "Fresh" && !released.isNullOrBlank() -> "New release by $a, out $released."
            lane == "Fresh" -> "New release by $a."
            year.isNotBlank() -> "A ${year.trim()} $kind by $a."
            else -> ""
        }
    }

    suspend fun resolve(pick: DiscoveryPick, discogs: DiscogsClient, discogsToken: String): String = withContext(Dispatchers.IO) {
        if (wantsArtistBio(pick.entityType) || pick.entityType == "history") return@withContext ""
        val albumTitle = pick.album.ifBlank { if (pick.entityType == "album") pick.title else "" }
        val key = "${TrackNormalizer.normalizeArtist(pick.artist)}|${TrackNormalizer.normalizeTitle(pick.title)}|${TrackNormalizer.normalizeTitle(albumTitle)}"
        cache[key]?.takeIf { System.currentTimeMillis() - it.first <= DiscogsTerms.MAX_AGE_MS }?.let { return@withContext it.second }
        var text = ""
        if (pick.entityType != "album") {
            for (t in songTitleCandidates(pick.artist, pick.title)) {
                val s = summary(t) ?: continue
                if (acceptsSong(pick.artist, pick.title, s)) { text = DailyEnrichment.blurbFrom(s.extract, 480); break }
            }
        }
        if (text.isBlank() && albumTitle.isNotBlank()) {
            for (t in DailyEnrichment.albumTitleCandidates(pick.artist, albumTitle)) {
                val s = summary(t) ?: continue
                if (DailyEnrichment.acceptsAlbum(pick.artist, albumTitle, s)) { text = DailyEnrichment.blurbFrom(s.extract, 480); break }
            }
        }
        if (text.isBlank() && discogsToken.isNotBlank() && albumTitle.isNotBlank()) {
            val id = if (pick.discogsMasterId > 0L) pick.discogsMasterId
            else runCatching { discogs.findMasterId(discogsToken, pick.artist, albumTitle) }.getOrDefault(0L)
            val notes = if (id > 0L) runCatching { discogs.fetchAlbumNotes(discogsToken, id) }.getOrNull() else null
            text = notes?.recordingNote.orEmpty()
            if (text.isNotBlank()) discogsKeys.add(key)
        }
        if (text.isNotBlank()) cache[key] = System.currentTimeMillis() to text
        text
    }

    private fun summary(title: String): PageSummary? = runCatching {
        val enc = URLEncoder.encode(title.replace(' ', '_'), "UTF-8").replace("+", "%20")
        val req = Request.Builder().url("https://en.wikipedia.org/api/rest_v1/page/summary/$enc")
            .header("User-Agent", AppMeta.USER_AGENT).get().build()
        http.newCall(req).execute().use { r -> if (r.isSuccessful) DailyEnrichment.parseSummary(r.body?.string().orEmpty()) else null }
    }.getOrNull()
}
