package io.github.brownkemosabe.dynamoscrobble

import android.content.Context
import android.provider.MediaStore
import androidx.preference.PreferenceManager

/**
 * The listener's own marks on music: a heart, and "On my shelf" for what they already have. Kept in settings, so the backup carries
 * them. They never add plays or change figures.
 */
internal object Marks {
    const val HEARTS = "hearts"
    const val SHELF = "on_shelf"
    /** Marks the phone set by itself for a file it holds, then switched off by the listener. */
    const val SHELF_OFF = "on_shelf_off"

    const val ARTIST = "artist"
    const val ALBUM = "album"
    const val TRACK = "track"

    /** [at]: when it was marked, in seconds; 0 when not known. */
    data class Mark(val kind: String, val artist: String, val title: String, val mbid: String = "", val at: Long = 0L) {
        val key get() = keyOf(kind, artist, title)
    }

    fun keyOf(kind: String, artist: String, title: String): String =
        kind + "\t" + TrackNormalizer.normalizeArtist(artist).ifEmpty { artist.trim().lowercase() } + "\t" + if (kind == ARTIST) "" else TrackNormalizer.albumKey(title)

    private fun clean(s: String) = s.replace('\t', ' ').replace('\n', ' ').trim()

    fun encode(m: Mark) = listOf(m.key, clean(m.artist), clean(m.title), clean(m.mbid), m.at.toString()).joinToString("\t")

    fun decode(s: String): Mark? = s.split("\t").takeIf { it.size == 6 || it.size == 7 }?.let { Mark(it[0], it[3], it[4], it[5], it.getOrNull(6)?.toLongOrNull() ?: 0L) }

    private fun prefs(c: Context) = PreferenceManager.getDefaultSharedPreferences(c)

    private fun raw(c: Context, set: String): Set<String> = prefs(c).getStringSet(set, emptySet()).orEmpty()

    fun all(c: Context, set: String): List<Mark> = raw(c, set).mapNotNull { decode(it) }.sortedBy { it.artist.lowercase() + it.title.lowercase() }

    private fun keys(c: Context, set: String): Set<String> = raw(c, set).mapTo(HashSet()) { it.split("\t").take(3).joinToString("\t") }

    fun has(c: Context, set: String, m: Mark) = m.key in keys(c, set)

    @Synchronized fun put(c: Context, set: String, m: Mark, on: Boolean) {
        val kept = raw(c, set).filterNot { it.startsWith(m.key + "\t") }
        prefs(c).edit().putStringSet(set, (if (on) kept + encode(if (m.at > 0L) m else m.copy(at = System.currentTimeMillis() / 1000L)) else kept).toSet()).apply()
    }

    /** An artist is hearted when tapped, or while a hearted song or album of theirs holds the heart. */
    fun artistHearted(hearts: List<Mark>, artist: String): Boolean {
        val k = keyOf(ARTIST, artist, "").split("\t")[1]
        return hearts.any { it.key.split("\t")[1] == k }
    }

    /** Artists, albums and songs the listener says they have: never offered as new. An artist mark leaves their albums on offer. */
    fun onShelf(shelf: Set<String>, artist: String, title: String, album: String, entityType: String): Boolean = when (entityType) {
        ARTIST -> keyOf(ARTIST, artist, "") in shelf
        ALBUM -> keyOf(ALBUM, artist, album.ifBlank { title }) in shelf
        else -> keyOf(TRACK, artist, title) in shelf
    }

    fun shelfKeys(c: Context): Set<String> = keys(c, SHELF)

    /** Files of this artist on the phone whose album matches; 0 when audio access is not given. */
    fun songsOnPhone(c: Context, artist: String, album: String): Int = runCatching {
        val want = TrackNormalizer.normalizeArtist(artist)
        val wantAlbum = TrackNormalizer.albumKey(album)
        c.contentResolver.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.Audio.Media.ARTIST, MediaStore.Audio.Media.ALBUM),
            "${MediaStore.Audio.Media.ALBUM} LIKE ?", arrayOf("%" + album.split(' ').maxByOrNull { it.length }.orEmpty().replace("%", "").replace("_", "") + "%"), null)?.use { q ->
            var n = 0
            while (q.moveToNext()) if (TrackNormalizer.albumKey(q.getString(1).orEmpty()) == wantAlbum && SameSong.sharesArtists(q.getString(0).orEmpty(), want)) n++
            n
        } ?: 0
    }.getOrDefault(0)

    /** A song with its file here is on the shelf unless the listener switched that off. */
    fun shelved(c: Context, m: Mark): Boolean = has(c, SHELF, m) ||
        (m.kind == TRACK && !has(c, SHELF_OFF, m) && DiscoveryEngine.hasLocalAudioMatch(c, m.artist, m.title) != null)

    fun setShelved(c: Context, m: Mark, on: Boolean) {
        put(c, SHELF, m, on)
        put(c, SHELF_OFF, m, !on)
    }
}
