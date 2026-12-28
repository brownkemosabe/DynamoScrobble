package io.github.brownkemosabe.dynamoscrobble

/**
 * What a computed Trends report depends on. An unchanged key means the numbers cannot have changed,
 * so switching tabs re-draws from memory instead of recomputing up to 50,000 rows.
 * [hourBucket] lets rolling ranges ("last 7 days") refresh about once an hour. "All" has no rolling window, but its
 * evolution line is relative to today, so it carries the day number instead and refreshes once a day.
 */
data class TrendsCacheKey(
    val rangeDays: Int,
    val historyCount: Int,
    val newestListenedAt: Long,
    val tagCount: Int,
    val pillarsHash: Int,
    val hourBucket: Long,
    /** State of the history and the time zone: an edit, or a flight, changes figures without changing the count. */
    val state: String = "",
) {
    companion object {
        fun hourBucketFor(rangeDays: Int, nowSec: Long): Long = if (rangeDays > 0) nowSec / 3_600L else nowSec / 86_400L
    }
}

/** One cached value per range. Safe to read and write from any thread. */
class TrendsCache<V> {
    private val map = java.util.concurrent.ConcurrentHashMap<Int, Pair<TrendsCacheKey, V>>()
    fun get(key: TrendsCacheKey): V? = map[key.rangeDays]?.takeIf { it.first == key }?.second
    fun put(key: TrendsCacheKey, value: V) { map[key.rangeDays] = key to value }
    fun clear() = map.clear()
    val size: Int get() = map.size
}
