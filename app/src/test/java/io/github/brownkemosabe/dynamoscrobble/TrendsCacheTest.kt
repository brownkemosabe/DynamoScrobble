package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrendsCacheTest {
    private fun key(range: Int = 7, count: Int = 100, newest: Long = 5L, tags: Int = 10, pillars: Int = 1, hour: Long = 0L) =
        TrendsCacheKey(range, count, newest, tags, pillars, hour)

    @Test fun unchangedKeyIsAHit() {
        val c = TrendsCache<String>()
        c.put(key(), "report")
        assertEquals("report", c.get(key()))
    }

    @Test fun newListensOrNewestTimestampMiss() {
        val c = TrendsCache<String>()
        c.put(key(), "report")
        assertNull(c.get(key(count = 101)))
        assertNull(c.get(key(newest = 6L)))
    }

    @Test fun editedPillarsOrTagsMiss() {
        val c = TrendsCache<String>()
        c.put(key(), "report")
        assertNull(c.get(key(pillars = 2)))
        assertNull(c.get(key(tags = 11)))
    }

    @Test fun eachRangeKeepsItsOwnEntry() {
        val c = TrendsCache<String>()
        c.put(key(range = 7), "week")
        c.put(key(range = 30), "month")
        assertEquals("week", c.get(key(range = 7)))
        assertEquals("month", c.get(key(range = 30)))
        assertEquals(2, c.size)
    }

    @Test fun rollingRangesRefreshHourlyAndAllRefreshesDaily() {
        assertEquals(11L, TrendsCacheKey.hourBucketFor(-1, 1_000_000L)) // All: day bucket, so its evolution line cannot go stale
        assertEquals(12L, TrendsCacheKey.hourBucketFor(-1, 1_000_000L + 86_400L))
        assertEquals(277L, TrendsCacheKey.hourBucketFor(7, 1_000_000L))
        val c = TrendsCache<String>()
        c.put(key(hour = 277L), "x")
        assertNull(c.get(key(hour = 278L)))
    }
}
