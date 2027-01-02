package io.github.brownkemosabe.dynamoscrobble

/** A genre the listener has not explored, and how it is related to genres they do play. */
data class DriftSuggestion(
    val genre: String,
    val anchors: List<String>,
    /** True when [genre] is where the anchor came from, not what came out of it. */
    val isRoot: Boolean = false,
) {
    /** "Americana draws on Country and Folk", or "Blues is one of the roots of Rock". Says only what [GenreRoots] has on record. */
    fun reason(): String {
        val g = display(genre)
        return when {
            isRoot -> "$g is one of the roots of ${display(anchors.first())}"
            anchors.size >= 2 -> "$g draws on ${display(anchors[0])} and ${display(anchors[1])}"
            else -> "$g draws on ${display(anchors.firstOrNull().orEmpty())}"
        }
    }

    companion object {
        fun display(s: String): String = if (s.equals("r&b", true)) "R&B" else s.split(' ', '-').filter { it.isNotBlank() }.joinToString(" ") { w -> w.replaceFirstChar { it.titlecase(java.util.Locale.US) } }

        /** The tag behind a displayed name: "Post Rock" is "post-rock" on ListenBrainz, and only that spelling has a radio. */
        fun tagOf(name: String): String = GenreRoots.names[GenreRoots.key(name)] ?: name.lowercase(java.util.Locale.US).trim()
    }
}

/**
 * Genre drift: how listeners really move between genres. Uses only the documented origins in [GenreRoots] and the listener's own
 * plays per genre; no network, no account, deterministic.
 *
 * A genre that grew out of two the listener plays ranks first, then one that grew out of a single one, then the roots behind
 * what they play. A genre with no recorded tie to their listening is never offered.
 */
object GenreDrift {
    /** [weights] are plays per genre name; [known] are genres already explored. Spellings do not matter. */
    fun suggest(weights: Map<String, Double>, known: Set<String>, max: Int = 3): List<DriftSuggestion> {
        val merged = HashMap<String, Double>()
        for ((g, w) in weights) if (w > 0.0) merged.merge(GenreRoots.key(g), w, Double::plus)
        val anchors = merged.entries.filter { GenreRoots.suggestable(it.key) }
            .sortedWith(compareByDescending<Map.Entry<String, Double>> { it.value }.thenBy { it.key }).take(ANCHORS)
        if (anchors.isEmpty()) return emptyList()
        val total = anchors.sumOf { it.value }
        val share = anchors.associate { it.key to it.value / total }
        val skip = known.mapTo(HashSet(), GenreRoots::key) + share.keys

        class Cand(val s: DriftSuggestion, val lead: String, val score: Double)
        val cands = ArrayList<Cand>()
        fun name(k: String) = GenreRoots.names.getValue(k)
        // An origin listed first counts most, and a genre with two roots here beats one with a single root.
        fun tie(rank: Int) = 1.0 / (1.0 + rank * 0.35)
        for ((g, roots) in GenreRoots.entries()) {
            if (g in skip || !GenreRoots.suggestable(g)) continue
            val hits = roots.mapIndexedNotNull { i, r -> share[r]?.let { r to it * tie(i) } }.sortedByDescending { it.second }.take(2)
            if (hits.isEmpty()) continue
            val both = if (hits.size == 2) 1.0 + Math.sqrt(hits[0].second * hits[1].second) else 0.0
            cands.add(Cand(DriftSuggestion(name(g), hits.map { name(it.first) }), hits[0].first, both + hits.sumOf { it.second }))
        }
        for ((a, w) in share) GenreRoots.of(a).forEachIndexed { i, r ->
            if (r !in skip && GenreRoots.suggestable(r)) cands.add(Cand(DriftSuggestion(name(r), listOf(name(a)), isRoot = true), a, w * tie(i) * 0.6))
        }
        val ranked = cands.sortedWith(compareByDescending<Cand> { it.score }.thenBy { it.s.genre })
        val out = ArrayList<DriftSuggestion>()
        // One favourite genre must not decide the whole row: each gives one suggestion before any gives a second.
        for (cap in 1..max) for (c in ranked) {
            if (out.size >= max) break
            if (out.any { it.genre == c.s.genre } || out.count { o -> ranked.first { it.s == o }.lead == c.lead } >= cap) continue
            out.add(c.s)
        }
        return out
    }

    /**
     * Genres the listener has really explored: at least a small, steady share of their plays. A single stray play of a genre does
     * not close it off, whatever the size of the history.
     */
    fun explored(plays: Map<String, Int>, tagsOf: (String) -> List<String>?): Set<String> {
        val per = HashMap<String, Int>()
        for ((artist, n) in plays) tagsOf(artist)?.take(4)?.mapTo(HashSet(), GenreRoots::key)?.forEach { per.merge(it, n, Int::plus) }
        val enough = maxOf(KNOWN_MIN_PLAYS, (plays.values.sum() * KNOWN_SHARE).toInt())
        return per.filterValues { it >= enough }.keys
    }

    /** Whether an artist with these [genres], most-voted first, is known for [genre] or for a style that grew straight out of it. */
    fun belongs(genre: String, genres: List<String>): Boolean {
        val g = GenreRoots.key(genre)
        return genres.take(5).any { GenreRoots.key(it) == g || GenreRoots.of(it).take(2).contains(g) }
    }

    private const val ANCHORS = 5
    const val KNOWN_MIN_PLAYS = 15
    const val KNOWN_SHARE = 0.004
}

/** One radio button. [near] is false for a genre the listener plays now and true for one next door they have not explored. */
data class RadioChoice(val tag: String, val near: Boolean) {
    val label: String get() = DriftSuggestion.display(tag)
}

/** Which radios to offer: worked out from the latest plays, so they move with the listening. No network. */
object RadioChoices {
    const val HALF_LIFE_DAYS = 5.0
    const val NOW_MAX = 8
    const val NEAR_MAX = 8

    private const val ENOUGH = 8
    private val STARTERS = listOf("soul", "jazz", "folk", "indie rock", "electronic", "afrobeat", "hip hop", "bossa nova", "reggae", "ambient")

    /** [plays] are (artist key, seconds ago). A play counts half after five days, so this week outweighs last month. */
    fun pick(plays: List<Pair<String, Long>>, tagsOf: (String) -> List<String>, known: Set<String>): List<RadioChoice> {
        val weights = HashMap<String, Double>()
        for ((artist, ago) in plays) {
            val genres = tagsOf(artist).mapNotNull { t -> GenreRoots.names[GenreRoots.key(t)]?.takeIf { GenreRoots.suggestable(GenreRoots.key(t)) } }.distinct().take(3)
            val w = Math.pow(0.5, ago.coerceAtLeast(0L) / 86_400.0 / HALF_LIFE_DAYS)
            genres.forEachIndexed { i, g -> weights.merge(g, w / (i + 1), Double::plus) }
        }
        val ranked = weights.entries.sortedWith(compareByDescending<Map.Entry<String, Double>> { it.value }.thenBy { it.key }).map { it.key }
        // Each kind of music played gives one before any gives a second, so a rock week still offers the jazz and the soul in it.
        val turn = HashMap<String, Int>()
        val now = ranked.map { it to turn.merge(GenreVocab.fromTag(it).ifBlank { it }, 1, Int::plus)!! }.sortedBy { it.second }.map { it.first }.take(NOW_MAX)
        val near = GenreDrift.suggest(weights, known + now, max = NEAR_MAX).map { it.genre }
        // A short history names few genres. Well-loved starting points fill up, offered as something to try.
        val few = if (weights.isEmpty()) emptyList() else STARTERS.filter { s -> (now + near).none { GenreRoots.key(it) == GenreRoots.key(s) } }.take((ENOUGH - now.size - near.size).coerceAtLeast(0))
        return now.map { RadioChoice(it, false) } + (near + few).map { RadioChoice(it, true) }
    }
}
