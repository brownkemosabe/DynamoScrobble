package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class ArtistEvolutionTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private val first = LocalDate.of(2026, 1, 1)
    private fun at(day: Int, hour: Int) = first.plusDays(day.toLong()).atTime(hour, 0).atZone(zone).toEpochSecond()

    @Test fun aWeekHasAColumnPerLocalDayAndLosesNoPlay() {
        val e = ArtistEvolution.build(listOf("A" to 4), mapOf("A" to listOf(at(0, 0), at(0, 23), at(6, 1), at(7, 1))), first, first.plusDays(6), zone)!!
        assertEquals(listOf(2, 0, 0, 0, 0, 0, 2), e.rows.single().counts) // one dated just past the end stays in the last column
        assertEquals(4, e.rows.single().total)
    }

    @Test fun aLongRangeHasThirtyColumnsThatAddUp() {
        val plays = (0 until 4000).map { at(it, 12) }
        val r = ArtistEvolution.build(listOf("A" to 4000), mapOf("A" to plays), first, first.plusDays(3999), zone)!!.rows.single()
        assertEquals(30, r.counts.size); assertEquals(4000, r.total); assertEquals(1, r.counts.drop(1).toSet().size) // only the first may be shorter
        val month = ArtistEvolution.build(listOf("A" to 31), mapOf("A" to (0 until 31).map { at(it, 12) }), first, first.plusDays(30), zone)!!.rows.single()
        assertEquals(listOf(1) + List(15) { 2 }, month.counts)
    }

    @Test fun anArtistWhoseCountDisagreesIsLeftOut() {
        val plays = mapOf("A" to List(5) { at(it, 9) }, "B" to List(3) { at(it, 9) })
        assertEquals(listOf("A"), ArtistEvolution.build(listOf("A" to 5, "B" to 4), plays, first, first.plusDays(6), zone)!!.rows.map { it.artist })
        assertNull(ArtistEvolution.build(listOf("B" to 4), plays, first, first.plusDays(6), zone))
        assertNull(ArtistEvolution.build(listOf("A" to 5), plays, first, first, zone))
    }

    @Test fun theWeeklyLineMovesWithTheShares() {
        fun g(n: String, c: Int) = CountShare(n, c, 0)
        val month = listOf(g("Rock", 41), g("Jazz", 15), g("Funk", 9))
        assertEquals("This week, against your last 30 days: more Rock (50%, was 41%) and Funk (17%, was 9%), less Jazz (4%, was 15%).",
            TrendsCalculator.genreShift(listOf(g("Rock", 50), g("Funk", 17), g("Jazz", 4)), 100, month, 100))
        assertEquals("This week: the same genres as your last 30 days, led by Rock (41%).", TrendsCalculator.genreShift(month, 100, month, 100))
        assertNull(TrendsCalculator.genreShift(month, 0, month, 100))
    }
}
