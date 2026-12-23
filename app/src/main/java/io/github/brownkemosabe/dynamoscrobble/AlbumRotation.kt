package io.github.brownkemosabe.dynamoscrobble

import org.json.JSONObject

/**
 * Keeps "Albums Worth Hearing" fresh. Discogs returns the most-owned albums of a style in a fixed order, so asking for page 1 every
 * time returns the same albums whatever the listener plays. This rotates through deeper pages by day and remembers what was shown,
 * so unseen albums come first and shown ones return only after a quiet spell.
 */
object AlbumRotation {
    const val STATE_KEY = "albums_shown_v1"
    /** Days an album stays behind unseen ones. */
    const val QUIET_DAYS = 14
    private const val MAX_REMEMBERED = 400

    /** Which page of results to read: a different one each day, and a different one per style, over [pages] pages. */
    fun page(dayOfYear: Int, styleIndex: Int, pages: Int = 4): Int =
        1 + Math.floorMod(dayOfYear + styleIndex, pages.coerceAtLeast(1))

    /** Unseen (or not shown within [QUIET_DAYS]) albums first, in their original order; the rest follow so a lane is never left short. */
    fun <T> preferUnseen(items: List<T>, shown: Map<String, Int>, today: Int, keyOf: (T) -> String): List<T> {
        // Shown today counts as fresh, so the row stays the same through the day and changes the next day, not on every refresh.
        val (fresh, seen) = items.partition { val v = shown[keyOf(it)]; v == null || v < today - QUIET_DAYS || v == today }
        return fresh + seen
    }

    /** Adds [keys] as shown on [today] and drops the oldest entries beyond the memory limit. */
    fun remember(shown: Map<String, Int>, keys: Collection<String>, today: Int): Map<String, Int> {
        val merged = LinkedHashMap(shown)
        for (k in keys) merged[k] = today
        if (merged.size <= MAX_REMEMBERED) return merged
        return merged.entries.sortedByDescending { it.value }.take(MAX_REMEMBERED).associate { it.key to it.value }
    }

    fun encode(shown: Map<String, Int>): String = JSONObject().also { o -> shown.forEach { (k, v) -> o.put(k, v) } }.toString()

    fun decode(raw: String?): Map<String, Int> = runCatching {
        val o = JSONObject(raw ?: return emptyMap())
        o.keys().asSequence().associateWith { o.optInt(it, Int.MIN_VALUE) }
    }.getOrDefault(emptyMap())
}
