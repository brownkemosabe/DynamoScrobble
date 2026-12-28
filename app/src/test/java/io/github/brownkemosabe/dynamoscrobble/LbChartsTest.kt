package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Test

class LbChartsTest {
    @Test fun yearsGroupIntoDecades() {
        val b = """{"payload":{"era_activity":[{"year":1999,"listen_count":2},{"year":1991,"listen_count":3},{"year":2001,"listen_count":1}]}}"""
        assertEquals(listOf(1990 to 5L, 2000 to 1L), LbCharts.parseDecades(b))
        assertEquals(emptyList<Pair<Int, Long>>(), LbCharts.parseDecades(""))
    }

    @Test fun artistStepsFollowTheCalendar() {
        val (units, trends) = LbCharts.artistTrends(listOf(
            LbArtistPoint("A", "Tuesday", 1), LbArtistPoint("B", "Monday", 5), LbArtistPoint("A", "Monday", 2)))
        assertEquals(listOf("Monday", "Tuesday"), units)
        assertEquals("B", trends[0].artist)
        assertEquals(listOf(2L, 1L), trends[1].perUnit)
    }
}
