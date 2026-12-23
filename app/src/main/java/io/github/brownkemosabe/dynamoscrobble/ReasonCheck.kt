package io.github.brownkemosabe.dynamoscrobble

/**
 * Radio results come back only loosely related to what was asked for. A card may say "similar to X" only when something other
 * than the radio supports it: ListenBrainz's own similar-artist list, or matching genres. A clear genre clash is dropped.
 */
object ReasonCheck {
    enum class Fit { SAME_ARTIST, SIMILAR, SAME_GENRE, UNKNOWN, CLASH }

    /** Genres are the app's broad ones ("Jazz", "Rock"); blank means not known. */
    fun fit(seedKey: String, candidateKey: String, similarKeys: Set<String>, seedGenre: String, candidateGenre: String): Fit = when {
        seedKey.isNotBlank() && seedKey == candidateKey -> Fit.SAME_ARTIST
        clashes(seedGenre, candidateGenre) -> Fit.CLASH
        candidateKey in similarKeys -> Fit.SIMILAR
        seedGenre.isNotBlank() && seedGenre.equals(candidateGenre, ignoreCase = true) -> Fit.SAME_GENRE
        else -> Fit.UNKNOWN
    }

    fun clashes(a: String, b: String): Boolean = a.isNotBlank() && b.isNotBlank() && !a.equals(b, ignoreCase = true)

    /** What the card may truthfully say, or null when the pick should not be shown. */
    fun deepCutReason(fit: Fit, seed: String, genre: String): String? = when (fit) {
        Fit.SAME_ARTIST -> "More from $seed that you haven't played"
        Fit.SIMILAR -> PickText.similarTo(seed)
        Fit.SAME_GENRE -> "$genre you haven't played"
        Fit.UNKNOWN -> NEUTRAL
        Fit.CLASH -> null
    }

    /** Same rule for "Find Similar", where tracks may have been heard before. */
    fun radioReason(fit: Fit, seed: String, genre: String): String? = when (fit) {
        Fit.SAME_ARTIST -> "More from $seed"
        Fit.SAME_GENRE -> "$genre, from a radio built around $seed"
        Fit.SIMILAR -> PickText.similarTo(seed)
        Fit.UNKNOWN -> "From a radio built around $seed"
        Fit.CLASH -> null
    }

    const val NEUTRAL = "A track you haven't played"
}
