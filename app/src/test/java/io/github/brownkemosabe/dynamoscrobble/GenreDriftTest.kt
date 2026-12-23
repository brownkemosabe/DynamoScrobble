package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GenreDriftTest {
    private val coords = mapOf(
        "progressive rock" to (0.20 to 0.20), "neoclassical" to (0.60 to 0.20), "post-rock" to (0.40 to 0.22),
        "jazz" to (0.90 to 0.90), "polka" to (0.05 to 0.95),
    )

    @Test fun postRockSitsBetweenProgAndNeoclassical() {
        val s = GenreDrift.suggest(mapOf("progressive rock" to 100.0, "neoclassical" to 80.0), coords, known = emptySet())
        assertEquals("post-rock", s.first().genre)
        assertEquals(listOf("progressive rock", "neoclassical"), s.first().anchors)
        assertEquals("Post Rock sits between Progressive Rock and Neoclassical", s.first().reason())
    }

    @Test fun neverSuggestsAGenreTheListenerAlreadyPlays() {
        val s = GenreDrift.suggest(mapOf("progressive rock" to 100.0, "neoclassical" to 80.0), coords, known = setOf("post-rock"))
        assertTrue(s.none { it.genre == "post-rock" })
    }

    @Test fun farAwayGenresAreNotSuggested() {
        val s = GenreDrift.suggest(mapOf("jazz" to 100.0, "polka" to 50.0), coords, known = emptySet())
        assertTrue(s.isEmpty())
    }

    @Test fun emptyOrUnmappedInputGivesNothingAndResultsAreDistinct() {
        assertTrue(GenreDrift.suggest(emptyMap(), coords, emptySet()).isEmpty())
        assertTrue(GenreDrift.suggest(mapOf("unmapped" to 9.0), coords, emptySet()).isEmpty())
        val s = GenreDrift.suggest(mapOf("progressive rock" to 100.0, "neoclassical" to 80.0), coords, emptySet(), max = 3)
        assertEquals(s.map { it.genre }.distinct(), s.map { it.genre })
        assertFalse(s.size > 3)
    }
}
