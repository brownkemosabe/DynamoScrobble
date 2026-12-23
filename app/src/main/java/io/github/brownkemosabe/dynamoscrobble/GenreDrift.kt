package io.github.brownkemosabe.dynamoscrobble

import kotlin.math.hypot

/** A genre the listener has not explored, and where it sits relative to genres they do play. */
data class DriftSuggestion(val genre: String, val anchors: List<String>) {
    /** "Post Rock sits between Progressive Rock and Neoclassical" or "Post Rock sits next to Jazz". */
    fun reason(): String {
        val g = display(genre)
        return if (anchors.size >= 2) "$g sits between ${display(anchors[0])} and ${display(anchors[1])}"
        else "$g sits next to ${display(anchors.firstOrNull().orEmpty())}"
    }

    companion object {
        fun display(s: String): String = if (s.equals("r&b", true)) "R&B" else s.split(' ', '-').filter { it.isNotBlank() }.joinToString(" ") { w -> w.replaceFirstChar { it.titlecase(java.util.Locale.US) } }

        /** The tag behind a displayed name: "Post Rock" is "post-rock" on ListenBrainz, and only that spelling has a radio. */
        fun tagOf(name: String, known: Collection<String>): String {
            fun plain(x: String) = x.lowercase(java.util.Locale.US).replace('-', ' ').trim()
            return known.firstOrNull { plain(it) == plain(name) } ?: name.lowercase(java.util.Locale.US).trim()
        }
    }
}

/**
 * Genre drift: how listeners really move between genres (prog rock + neoclassical lead to post-rock). Uses only the bundled genre
 * map (coordinates per genre) and the listener's own genre play counts; no network, no account, deterministic.
 *
 * For each pair of the listener's top genres the midpoint is found on the map and the nearest genre they do NOT already play is a
 * candidate ("sits between A and B"). Single genres give weaker "sits next to A" candidates. Pairs rank above singles.
 */
object GenreDrift {
    fun suggest(
        weights: Map<String, Double>,
        coords: Map<String, Pair<Double, Double>>,
        known: Set<String>,
        max: Int = 3,
        pairMaxDist: Double = 0.2,
        anchorMaxDist: Double = 0.45,
        singleMaxDist: Double = 0.14,
    ): List<DriftSuggestion> {
        val anchors = weights.entries.filter { it.key in coords && it.value > 0.0 }.sortedByDescending { it.value }.take(5).map { it.key }
        if (anchors.size < 1) return emptyList()
        val exclude = known + anchors
        fun nearest(x: Double, y: Double, limit: Double, taken: Set<String>): Pair<String, Double>? =
            coords.entries.filter { it.key !in exclude && it.key !in taken }
                .map { it.key to hypot(it.value.first - x, it.value.second - y) }
                .filter { it.second <= limit }.minByOrNull { it.second }

        data class Cand(val s: DriftSuggestion, val score: Double)
        val cands = ArrayList<Cand>()
        val top = anchors.take(4)
        val total = weights.values.sum().coerceAtLeast(1.0)
        fun share(g: String) = weights.getValue(g) / total
        for (i in top.indices) for (j in i + 1 until top.size) {
            val a = coords.getValue(top[i]); val b = coords.getValue(top[j])
            if (hypot(a.first - b.first, a.second - b.second) > anchorMaxDist) continue // unrelated genres have no real middle
            val n = nearest((a.first + b.first) / 2.0, (a.second + b.second) / 2.0, pairMaxDist, emptySet()) ?: continue
            cands.add(Cand(DriftSuggestion(n.first, listOf(top[i], top[j])), 2.0 + Math.sqrt(share(top[i]) * share(top[j])) - n.second))
        }
        for (a in top) {
            val c = coords.getValue(a)
            val n = nearest(c.first, c.second, singleMaxDist, emptySet()) ?: continue
            cands.add(Cand(DriftSuggestion(n.first, listOf(a)), 1.0 + share(a) * 0.5 - n.second))
        }
        val out = ArrayList<DriftSuggestion>()
        for (c in cands.sortedByDescending { it.score }) {
            if (out.size >= max) break
            if (out.any { it.genre == c.s.genre }) continue
            out.add(c.s)
        }
        return out
    }
}

/** One radio button. [near] is false for a genre the listener plays now and true for one next door they have not explored. */
data class RadioChoice(val tag: String, val near: Boolean) {
    val label: String get() = DriftSuggestion.display(tag)
}

/** Which radios to offer: worked out from the latest plays, so they move with the listening. No network. */
object RadioChoices {
    const val HALF_LIFE_DAYS = 5.0

    /** [plays] are (artist key, seconds ago). A play counts half after five days, so this week outweighs last month. */
    fun pick(plays: List<Pair<String, Long>>, tagsOf: (String) -> List<String>, coords: Map<String, Pair<Double, Double>>, known: Set<String>): List<RadioChoice> {
        val byPlain = coords.keys.associateBy { it.replace('-', ' ') }
        val weights = HashMap<String, Double>()
        for ((artist, ago) in plays) {
            val genres = tagsOf(artist).mapNotNull { byPlain[it.lowercase(java.util.Locale.US).replace('-', ' ')] }.distinct().take(3)
            val w = Math.pow(0.5, ago.coerceAtLeast(0L) / 86_400.0 / HALF_LIFE_DAYS)
            genres.forEachIndexed { i, g -> weights.merge(g, w / (i + 1), Double::plus) }
        }
        val now = weights.entries.sortedWith(compareByDescending<Map.Entry<String, Double>> { it.value }.thenBy { it.key }).map { it.key }.take(2)
        val near = GenreDrift.suggest(weights, coords, known + now, max = 3).map { it.genre }
        return now.map { RadioChoice(it, false) } + near.map { RadioChoice(it, true) }
    }
}
