package io.github.brownkemosabe.dynamoscrobble

import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * What hearts and the shelf say about taste. A lift, never a takeover: two extra seeds, a card moves up three places at most, and an
 * old mark counts for less. With the marks taken back, the picks are ordered as before.
 */
internal object Taste {
    private const val HALF_LIFE_DAYS = 60.0
    private const val HEART = 1.0
    private const val ON_SHELF = 0.6
    const val MAX_SEEDS = 2
    const val MAX_PLACES = 3

    data class Weighted(val mark: Marks.Mark, val loved: Boolean, val weight: Double)

    /** Strongest first. A mark from before times were kept counts as two months old. */
    fun weigh(hearts: List<Marks.Mark>, shelf: List<Marks.Mark>, now: Long): List<Weighted> {
        fun of(m: Marks.Mark, loved: Boolean): Weighted {
            val days = if (m.at <= 0L) HALF_LIFE_DAYS else ((now - m.at).coerceAtLeast(0L)) / 86_400.0
            return Weighted(m, loved, (if (loved) HEART else ON_SHELF) * 0.5.pow(days / HALF_LIFE_DAYS))
        }
        return (hearts.map { of(it, true) } + shelf.map { of(it, false) }).sortedByDescending { it.weight }
    }

    /** The plain reason a card carries, naming the mark it really came from. */
    fun reason(w: Weighted): String {
        val name = TextFix.line(if (w.mark.kind == Marks.ARTIST) w.mark.artist else w.mark.title)
        return if (w.loved) "Because you love $name" else "Because $name is on your shelf"
    }

    /** Up to [MAX_SEEDS] marked artists to look around, each with its reason, keyed by artist. */
    fun seeds(marks: List<Weighted>): LinkedHashMap<String, Weighted> {
        val out = LinkedHashMap<String, Weighted>()
        for (w in marks) { if (out.size >= MAX_SEEDS) break; val k = ArtistNovelty.key(w.mark.artist); if (k.isNotBlank() && k !in out) out[k] = w }
        return out
    }

    /** Joins the marked artists to the usual seeds without growing the list: they take the last places, not the first. */
    fun withSeeds(usual: List<String>, marked: Collection<String>): List<String> {
        val have = usual.map { ArtistNovelty.key(it) }.toSet()
        val extra = marked.filter { ArtistNovelty.key(it) !in have }
        return if (extra.isEmpty()) usual else usual.take((usual.size - extra.size).coerceAtLeast(minOf(usual.size, 1))) + extra
    }

    /** How much each genre is liked, 0 to 1, from the marked artists' own genres. */
    fun genres(marks: List<Weighted>, genreOf: (String) -> String): Map<String, Double> {
        val out = HashMap<String, Double>()
        for (w in marks) genreOf(w.mark.artist).takeIf { it.isNotBlank() }?.let { out.merge(it, w.weight, Double::plus) }
        return out.mapValues { it.value.coerceAtMost(1.0) }
    }

    /** Moves a liked item up by at most [MAX_PLACES]; equal items keep their order, so liking everything changes nothing. */
    fun <T> lift(items: List<T>, liked: (T) -> Double): List<T> = items.withIndex().map { (i, x) ->
        val up = (liked(x).coerceIn(0.0, 1.0) * MAX_PLACES).roundToInt()
        Triple(if (up > 0) i - up - 0.5 else i.toDouble(), i, x)
    }.sortedWith(compareBy<Triple<Double, Int, T>> { it.first }.thenBy { it.second }).map { it.third }
}
