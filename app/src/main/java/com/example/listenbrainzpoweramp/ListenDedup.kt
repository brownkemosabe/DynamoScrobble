package com.example.listenbrainzpoweramp

/**
 * The one rule for "this feed row is a repeat of that one". Every list that shows listens (Now, View all)
 * must call this, so the same scrobble cannot appear twice in one place and once in another.
 */
object ListenDedup {
    private const val SAME_SOURCE_WINDOW_SEC = 90L
    private const val CROSS_SOURCE_WINDOW_SEC = 600L

    fun isDuplicate(a: HistoryListenRow, b: HistoryListenRow): Boolean {
        if (a.normArtist != b.normArtist || a.normTitle != b.normTitle) return false
        val dt = kotlin.math.abs(a.listenedAt - b.listenedAt)
        return dt <= SAME_SOURCE_WINDOW_SEC ||
            (dt <= CROSS_SOURCE_WINDOW_SEC && !a.source.equals(b.source, ignoreCase = true))
    }
}
