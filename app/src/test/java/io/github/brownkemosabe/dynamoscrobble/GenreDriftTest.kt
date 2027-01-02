package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GenreDriftTest {
    private fun genres(vararg w: Pair<String, Double>, known: Set<String> = emptySet(), max: Int = 3) = GenreDrift.suggest(mapOf(*w), known, max)

    @Test fun everySuggestionHasADocumentedTie() {
        val all = GenreRoots.names.values.toList()
        for (a in all) for (b in listOf("folk", "jazz", "rock", "soul", "electronic", "sufi")) for (s in genres(a to 90.0, b to 60.0, max = 5)) {
            val g = GenreRoots.key(s.genre)
            for (x in s.anchors) {
                val k = GenreRoots.key(x)
                assertTrue("${s.reason()} is not on record", if (s.isRoot) g in GenreRoots.of(k) else k in GenreRoots.of(g))
            }
        }
    }

    @Test fun folkAndJazzNeverLeadToQawwali() {
        val s = genres("folk" to 100.0, "jazz" to 100.0, "rock" to 80.0, "soul" to 50.0, max = 12)
        assertTrue(s.none { GenreRoots.key(it.genre) in setOf("qawwali", "world", "acoustic", "ghazal", "indianindie") })
        assertTrue(genres("sufi" to 100.0, max = 5).any { it.genre == "qawwali" })
    }

    @Test fun twoRootsComeBeforeOneAndTheCardNamesThem() {
        val s = genres("jazz" to 100.0, "funk" to 90.0)
        assertEquals(2, s.first().anchors.size)
        assertTrue(s.first().reason(), s.first().reason().endsWith("draws on Jazz and Funk") || s.first().reason().endsWith("draws on Funk and Jazz"))
        assertEquals("Blues is one of the roots of Rock", DriftSuggestion("blues", listOf("rock"), isRoot = true).reason())
    }

    @Test fun neverSuggestsAGenreTheListenerAlreadyPlaysInAnySpelling() {
        val first = genres("hip hop" to 100.0, "jazz" to 80.0, max = 5)
        assertTrue(first.any { it.genre == "trip hop" || it.genre == "jazz rap" })
        val s = genres("Hip-Hop" to 100.0, "jazz" to 80.0, known = setOf("Trip-Hop", "Jazz Rap"), max = 5)
        assertTrue(s.none { GenreRoots.key(it.genre) in setOf("triphop", "jazzrap", "hiphop") })
    }

    @Test fun oneFavouriteDoesNotDecideTheWholeRow() {
        val leads = genres("rock" to 1000.0, "jazz" to 200.0, "electronic" to 150.0).map { it.anchors.toSet() }
        assertTrue(leads.toString(), leads.flatten().toSet().size >= 2)
    }

    @Test fun emptyOrUnmappedInputGivesNothingAndResultsAreDistinct() {
        assertTrue(genres().isEmpty())
        assertTrue(genres("unmapped" to 9.0, "world" to 50.0, "" to 3.0, "jazz" to 0.0).isEmpty())
        val s = genres("progressive rock" to 100.0, "ambient" to 80.0)
        assertEquals(s.map { it.genre }.distinct(), s.map { it.genre })
        assertFalse(s.size > 3)
    }

    @Test fun aStrayPlayDoesNotCloseAGenreWhateverTheSizeOfTheHistory() {
        val tags = mapOf("a" to listOf("rock"), "b" to listOf("ska"), "c" to listOf("jazz"))
        assertEquals(setOf("rock", "jazz"), GenreDrift.explored(mapOf("a" to 50_000, "b" to 40, "c" to 900)) { tags[it] })
        assertEquals(setOf("rock", "ska"), GenreDrift.explored(mapOf("a" to 60, "b" to 16, "c" to 2)) { tags[it] })
        assertTrue(GenreDrift.explored(emptyMap()) { null }.isEmpty())
    }

    @Test fun relativesAreKinOnly() {
        assertTrue("sufi" in GenreRoots.relatives("Qawwali"))
        assertTrue(GenreRoots.relatives("Post-Rock", 4).let { it.isNotEmpty() && "qawwali" !in it })
        assertTrue(GenreRoots.relatives("no such genre").isEmpty())
    }

    @Test fun onlyArtistsKnownForAGenreBelongToIt() {
        assertTrue(GenreDrift.belongs("trip-hop", listOf("downtempo", "trip hop")))
        assertTrue(GenreDrift.belongs("blues", listOf("electric blues")))
        assertFalse(GenreDrift.belongs("qawwali", listOf("ambient", "electronic", "score")))
        assertFalse(GenreDrift.belongs("highlife", emptyList()))
    }
}
