package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TrendsActivityBucketTest {
    private val day = 86_400L
    private val d0 = 1_765_929_600L // a UTC midnight

    @Test fun emptyInputGivesNoBuckets() {
        assertTrue(TrendsCalculator.bucketDays(emptyList(), 30).isEmpty())
        assertTrue(TrendsCalculator.bucketDays(listOf(d0 to 3), 0).isEmpty())
    }

    @Test fun singleDayIsOneBucketWithItsCount() {
        val b = TrendsCalculator.bucketDays(listOf(d0 to 3), 30)
        assertEquals(listOf(d0 to 3), b)
    }

    @Test fun thirtyDaysStayDailyAndKeepEmptyDays() {
        val b = TrendsCalculator.bucketDays(listOf(d0 to 2, d0 + 29 * day to 5), 30)
        assertEquals(30, b.size)
        assertEquals(2, b.first().second)
        assertEquals(5, b.last().second)
        assertEquals(0, b[10].second)
    }

    @Test fun longRangesFoldToAtMostMaxBucketsAndKeepTheTotal() {
        val days = (0 until 365).map { d0 + it * day to (it % 7 + 1) }
        val b = TrendsCalculator.bucketDays(days, 30)
        assertTrue(b.size <= 30)
        assertEquals(days.sumOf { it.second }, b.sumOf { it.second })
        assertEquals(d0, b.first().first)
    }

    @Test fun reportBucketsPlaysPerLocalDay() {
        val saved = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"))
        try { reportBucketsBody() } finally { java.util.TimeZone.setDefault(saved) }
    }

    private fun reportBucketsBody() {
        fun row(ts: Long) = HistoryListenRow(0, "Poweramp", "A", "T", "", "a", "t", 0L, ts, "", "", "", emptyList(), "", "", false)
        val rep = TrendsCalculator.compute(listOf(row(d0 + 10), row(d0 + 500), row(d0 + 900), row(d0 + day + 5)), emptyMap(), emptyList())
        assertEquals(listOf(d0 to 3, d0 + day to 1), rep.dailyCounts)
        assertEquals(rep.totalListens, rep.dailyCounts.sumOf { it.second })
    }

    @Test fun absurdSpansNeverSizeAnArray() {
        val b = TrendsCalculator.bucketDays(listOf(d0 to 1, d0 + 400_000L * day to 1), 30)
        assertTrue(b.isEmpty())
    }
}
