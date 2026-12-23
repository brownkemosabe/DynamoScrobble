package io.github.brownkemosabe.dynamoscrobble

/**
 * Chooses which old favourites to show. Seed 0 is the stable default (most-played first).
 * Any other seed samples from a larger pool, so Shuffle shows different tracks without ever leaving "old favourites".
 */
object ThrowbackPicker {
    const val POOL = 30

    fun <T> pick(ranked: List<T>, seed: Long, n: Int = 5): List<T> =
        if (seed == 0L) ranked.take(n) else ranked.take(POOL).shuffled(kotlin.random.Random(seed)).take(n)
}

/** Keeps a ranked list from being dominated by one kind of item (e.g. five birthdays and nothing else). */
object Diversify {
    /** Takes best-first items, allowing at most [maxPerBucket] per bucket on the first pass, then fills any gap in rank order. */
    fun <T> byBucket(ranked: List<T>, bucketOf: (T) -> String, limit: Int, maxPerBucket: Int = 2): List<T> {
        val counts = HashMap<String, Int>()
        val first = ranked.filter { counts.merge(bucketOf(it), 1, Int::plus)!! <= maxPerBucket }.take(limit)
        if (first.size >= limit) return first
        return first + ranked.filter { it !in first }.take(limit - first.size)
    }
}
