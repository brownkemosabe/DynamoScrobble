package io.github.brownkemosabe.dynamoscrobble

/**
 * The quality check every Trends figure passes before it is drawn, for every user. Placeholder names, impossible dates,
 * one-off noise and samples too small to mean anything are left out rather than shown.
 */
object TrendsQa {
    private val PLACEHOLDERS = setOf("unknown", "unknown artist", "<unknown>", "[unknown]", "various artists", "various",
        "null", "n/a", "no artist", "advertisement", "spotify", "unknown title", "unknown track", "[no artist]")

    fun realName(name: String): Boolean {
        val n = name.trim().lowercase(java.util.Locale.US)
        return n.isNotEmpty() && n !in PLACEHOLDERS && n.any { it.isLetterOrDigit() }
    }

    private val NORMALIZED = PLACEHOLDERS.map { TrackNormalizer.normalizeArtist(it) }.toSet()

    /** The same rule for a stored, normalised name, where "N/A" has become "n a". */
    fun realNormalized(name: String): Boolean = realName(name) && name !in NORMALIZED && !TrackNormalizer.isPlaceholderArtist(name)

    fun realTrack(artist: String, title: String) = realName(artist) && realName(title)

    /** No future or pre-recording decades, and at least 10 dated plays, or no chart at all. */
    fun decades(list: List<Pair<Int, Long>>, currentYear: Int): List<Pair<Int, Long>> {
        val ok = list.filter { it.first in 1880..currentYear && it.second > 0L }
        return if (ok.sumOf { it.second } >= 10L) ok else emptyList()
    }

    /** A trend needs real artists, 3 plays each and at least two time steps with something in them. */
    fun evolution(units: List<String>, trends: List<LbArtistTrend>): Pair<List<String>, List<LbArtistTrend>> {
        val ok = trends.filter { realName(it.artist) && it.total >= 3L && it.perUnit.size == units.size }
        val activeSteps = units.indices.count { i -> ok.any { it.perUnit[i] > 0L } }
        return units to if (activeSteps >= 2) ok else emptyList()
    }
}
