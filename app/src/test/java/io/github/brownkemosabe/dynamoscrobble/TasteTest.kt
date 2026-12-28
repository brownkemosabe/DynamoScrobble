package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TasteTest {
    private val now = 1_800_000_000L
    private fun m(artist: String, daysAgo: Long = 0, kind: String = Marks.ALBUM, title: String = "North") = Marks.Mark(kind, artist, title, at = now - daysAgo * 86_400L)

    @Test fun aHeartCountsMoreThanTheShelfAndAnOldMarkLess() {
        val w = Taste.weigh(listOf(m("Halden", 0, Marks.TRACK, "Pier")), listOf(m("Tern"), m("Yes", 120)), now)
        assertEquals(listOf("Halden", "Tern", "Yes"), w.map { it.mark.artist })
        assertEquals("Because you love Pier", Taste.reason(w[0]))
        assertEquals("Because North is on your shelf", Taste.reason(w[1]))
        assertEquals(0.15, w[2].weight, 0.001)
    }

    @Test fun markedArtistsJoinTheSeedsWithoutTakingOver() {
        val seeds = Taste.seeds(Taste.weigh((1..50).map { m("Artist $it") }, emptyList(), now))
        assertEquals(Taste.MAX_SEEDS, seeds.size)
        val usual = listOf("A", "B", "C", "D", "E")
        assertEquals(listOf("A", "B", "C", "Halden", "Tern"), Taste.withSeeds(usual, listOf("Halden", "Tern")))
        assertEquals("one already there adds nothing", usual, Taste.withSeeds(usual, listOf("a")))
        assertEquals(usual, Taste.withSeeds(usual, emptyList()))
    }

    @Test fun oneMarkLiftsAFewPlacesAndUndoRestores() {
        val row = listOf("rock1", "rock2", "rock3", "rock4", "rock5", "jazz1")
        fun order(liked: Map<String, Double>) = Taste.lift(row) { liked[it.dropLast(1)] ?: 0.0 }
        assertEquals(listOf("rock1", "rock2", "jazz1", "rock3", "rock4", "rock5"), order(mapOf("jazz" to 1.0)))
        assertEquals("taken back", row, order(emptyMap()))
        assertEquals("liking everything changes nothing", row, order(mapOf("jazz" to 1.0, "rock" to 1.0)))
    }

    @Test fun fiftyMarksStayWithinBounds() {
        val g = Taste.genres(Taste.weigh((1..50).map { m("Artist $it") }, emptyList(), now)) { "Jazz" }
        assertTrue(g.getValue("Jazz") <= 1.0)
    }

    @Test fun anOlderMarkWithoutATimeStillReads() {
        val back = Marks.decode("track\tyes\troundabout\tYes\tRoundabout\t")!!
        assertEquals(0L, back.at); assertEquals("Roundabout", back.title)
    }
}
