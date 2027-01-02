package io.github.brownkemosabe.dynamoscrobble

/** The playlists ListenBrainz makes for a listener. Around New Year its yearly lists come first, so the weekly ones are looked for by name. */
object WeeklyLists {
    private val KINDS = listOf("Weekly Exploration", "Weekly Jams", "Daily Jams", "Top Discoveries", "Top Missed Recordings")

    /** What the card may say: the list's own name, without the listener's name or the dates. */
    fun label(title: String): String = KINDS.firstOrNull { title.contains(it, ignoreCase = true) } ?: "Made for you"

    fun <T> first(all: List<T>, max: Int = 2, title: (T) -> String): List<T> =
        all.sortedBy { t -> KINDS.indexOfFirst { title(t).contains(it, ignoreCase = true) }.let { if (it < 0) KINDS.size else it } }.distinctBy { label(title(it)) }.take(max)
}
