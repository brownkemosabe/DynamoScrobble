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

    /**
     * For artists that listeners really play together. That is already evidence, so only genres with nothing to do with each other
     * count against it: a folk singer and a rock band share an audience, a soul poet and a house producer usually do not.
     * Tags come most-voted first. Unknown genres prove nothing.
     */
    fun unrelated(a: List<String>, b: List<String>): Boolean {
        fun broad(l: List<String>) = l.take(5).map { GenreVocab.fromTag(it) }.filter { it.isNotBlank() }.distinct()
        val x = broad(a); val y = broad(b)
        if (x.isEmpty() || y.isEmpty() || x[0] == y[0]) return false
        if (x[0] in y && y[0] in x) return false
        // With enough said about both, one style has to connect them: a crooner and a funk band can both be "close to jazz".
        val s = a.take(6).map(GenreRoots::key); val t = b.take(6).map(GenreRoots::key)
        if (s.size >= 3 && t.size >= 3 && s.none { g -> t.any { it == g || it in GenreRoots.of(g) || g in GenreRoots.of(it) } }) return true
        return setOf(x[0], y[0]) !in KIN
    }

    private val KIN: Set<Set<String>> = listOf(
        "Rock" to "Folk", "Rock" to "Blues", "Rock" to "Pop", "Rock" to "Country", "Folk" to "Country", "Folk" to "Blues", "Folk" to "World",
        "Jazz" to "Blues", "Jazz" to "Soul & R&B", "Jazz" to "Funk", "Jazz" to "Latin", "Jazz" to "World", "Blues" to "Soul & R&B", "Blues" to "Country", "Blues" to "Gospel",
        "Soul & R&B" to "Funk", "Soul & R&B" to "Gospel", "Soul & R&B" to "Hip-hop", "Soul & R&B" to "Pop", "Funk" to "Hip-hop",
        "Electronic" to "Hip-hop", "Electronic" to "Pop", "Latin" to "World", "Latin" to "Pop", "Classical" to "Film & Stage",
    ).mapTo(HashSet()) { setOf(it.first, it.second) }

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
