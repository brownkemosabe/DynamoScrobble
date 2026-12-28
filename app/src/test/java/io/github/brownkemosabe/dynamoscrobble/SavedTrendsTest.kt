package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate

class SavedTrendsTest {
    private val row = { i: Int -> HistoryListenRow(i.toLong(), "Poweramp", "Artist ${i % 3}", "Song ${i % 5}", "Album", "artist ${i % 3}", "song ${i % 5}", 200_000L, 1_790_000_000L + i * 4_000L, "", "", "", emptyList(), "", "", false) }

    @Test fun thePageComesBackAsItWasDrawn() {
        val r = TrendsCalculator.computeStream((0 until 40).map(row).asSequence(), emptyMap(), emptyList())
        r.lastPlayAt = 77L; r.evolution = ArtistEvolution(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 7), listOf(ArtistEvolution.Row("Artist \"0\"", listOf(1, 0, 3))))
        val b = SavedTrends.decode(SavedTrends.encode(SavedTrends(7, r, 1_234, 3, setOf("Rock"), "One.\nTwo.")))!!
        assertEquals(listOf(7, 1_234, 3), listOf(b.range, b.plays, b.newArtists)); assertEquals(setOf("Rock"), b.groups); assertEquals("One.\nTwo.", b.palette)
        assertEquals(r.copy(themes = emptyList(), artistsByPlays = emptyList(), avgEnaoX = null, avgEnaoY = null), b.report)
        assertEquals(r.evolution, b.report.evolution); assertEquals(77L, b.report.lastPlayAt); assertEquals(r.playerPlays, b.report.playerPlays)
    }

    @Test fun damagedOrEmptyPagesAreNotShown() {
        assertNull(SavedTrends.decode(null)); assertNull(SavedTrends.decode("")); assertNull(SavedTrends.decode("{\"range\":7}"))
        val none = TrendsCalculator.computeStream(emptySequence(), emptyMap(), emptyList())
        assertNull(SavedTrends.decode(SavedTrends.encode(SavedTrends(7, none, 0, 0, emptySet(), ""))))
    }
}
