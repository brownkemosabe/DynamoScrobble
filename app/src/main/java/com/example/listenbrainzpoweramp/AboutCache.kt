package com.example.listenbrainzpoweramp

import android.util.LruCache

/** Short descriptions already fetched this session, so a detail sheet opens with its text instead of waiting for the network. */
object AboutCache {
    private val cache = LruCache<String, String>(120)

    fun key(entityType: String, artist: String, title: String, album: String): String =
        listOf(entityType, TrackNormalizer.normalizeArtist(artist), TrackNormalizer.normalizeTitle(album.ifBlank { title })).joinToString("|")

    fun get(key: String): String? = cache.get(key)
    fun put(key: String, text: String) { if (text.isNotBlank()) cache.put(key, text) }
}
