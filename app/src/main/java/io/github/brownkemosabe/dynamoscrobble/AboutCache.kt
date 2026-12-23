package io.github.brownkemosabe.dynamoscrobble

import android.util.LruCache

/** Short descriptions already fetched this session, so a detail sheet opens with its text instead of waiting for the network. */
object AboutCache {
    private val cache = LruCache<String, Pair<Long, String>>(120)

    fun key(entityType: String, artist: String, title: String, album: String): String =
        listOf(entityType, TrackNormalizer.normalizeArtist(artist), TrackNormalizer.normalizeTitle(album.ifBlank { title })).joinToString("|")

    /** Text may come from Discogs, whose terms allow showing it for six hours at most, so nothing lives longer. */
    fun get(key: String, now: Long = System.currentTimeMillis()): String? =
        cache.get(key)?.takeIf { now - it.first <= DiscogsTerms.MAX_AGE_MS }?.second
    fun put(key: String, text: String, now: Long = System.currentTimeMillis()) { if (text.isNotBlank()) cache.put(key, now to text) }
}
