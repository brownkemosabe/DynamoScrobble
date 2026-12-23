package io.github.brownkemosabe.dynamoscrobble

/**
 * The one rule for "this feed row is a repeat of that one". Every list that shows listens (Now, View all)
 * must call this, so the same scrobble cannot appear twice in one place and once in another.
 */
object ListenDedup {
    private const val SAME_SOURCE_WINDOW_SEC = 90L
    private const val CROSS_SOURCE_WINDOW_SEC = 600L

    fun isDuplicate(a: HistoryListenRow, b: HistoryListenRow): Boolean {
        if (a.normArtist != b.normArtist || a.normTitle != b.normTitle) return false
        return samePlay(a.listenedAt, a.source, b.listenedAt, b.source)
    }

    /** The time rule alone, for two plays already known to be the same song. */
    fun samePlay(tsA: Long, sourceA: String, tsB: Long, sourceB: String): Boolean {
        val dt = kotlin.math.abs(tsA - tsB)
        return dt <= SAME_SOURCE_WINDOW_SEC || (dt <= CROSS_SOURCE_WINDOW_SEC && !sourceA.equals(sourceB, ignoreCase = true))
    }
}
