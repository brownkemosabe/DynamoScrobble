package io.github.brownkemosabe.dynamoscrobble

import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * A Trends range is one Int everywhere (7, 30, 365, or -1 for all time). Dates chosen by the listener are packed into the same
 * Int, so caching, change checks and redraws treat them like any other range. Both days are included.
 */
object TrendsRange {
    private const val SPAN = 20_000
    private const val FIRST = -10_000

    fun custom(from: LocalDate, to: LocalDate): Int {
        val a = minOf(from, to).toEpochDay().coerceIn(1L, 100_000L)
        val len = (maxOf(from, to).toEpochDay() - a).coerceIn(0L, SPAN - 1L)
        return -(a * SPAN + len).toInt()
    }

    fun isCustom(range: Int): Boolean = range < FIRST

    fun days(range: Int): Pair<LocalDate, LocalDate> {
        val v = -range.toLong()
        val a = v / SPAN
        return LocalDate.ofEpochDay(a) to LocalDate.ofEpochDay(a + v % SPAN)
    }

    /** First second of the first day and first second after the last day, by the phone's calendar. */
    fun bounds(range: Int, zone: ZoneId): Pair<Long, Long> {
        val (a, b) = days(range)
        return a.atStartOfDay(zone).toEpochSecond() to b.plusDays(1).atStartOfDay(zone).toEpochSecond()
    }

    fun label(range: Int): String {
        val (a, b) = days(range)
        val full = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.US)
        val short = DateTimeFormatter.ofPattern("d MMM", Locale.US)
        return when {
            a == b -> a.format(full)
            a.year == b.year -> "${a.format(short)} to ${b.format(full)}"
            else -> "${a.format(full)} to ${b.format(full)}"
        }
    }
}
