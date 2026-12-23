package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v0.441: placeholder artists, a rotating Albums row, and an earlier refresh when new plays arrive. */
class V0441FreshnessTest {
    @Test fun placeholderArtistsAreRecognised() {
        for (n in listOf("Unknown artist", "Unknown Artist", "<unknown>", "[unknown]", "UNKNOWN", "Various Artists", "Various", "VA", "N/A", "", "  ", "-", "Artist unknown", "No artist")) {
            assertTrue("'$n'", TrackNormalizer.isPlaceholderArtist(n))
        }
        assertTrue(TrackNormalizer.isPlaceholderArtist(null))
    }

    @Test fun realArtistsAreNotPlaceholders() {
        for (n in listOf("Nina Simone", "Unknown Mortal Orchestra", "The Unknowns", "Various Cruelties", "Vampire Weekend", "Nada Surf", "None More Black")) {
            assertFalse("'$n'", TrackNormalizer.isPlaceholderArtist(n))
        }
    }

    @Test fun albumPageRotatesByDayAndStyle() {
        val days = (100..107).map { AlbumRotation.page(it, 0) }
        assertTrue("visits several pages: $days", days.toSet().size >= 4)
        assertTrue(days.all { it in 1..4 })
        assertEquals(3, (0..2).map { AlbumRotation.page(100, it) }.toSet().size) // three styles read three different pages
    }

    @Test fun unseenAlbumsComeFirstAndShownOnesStayAsFallback() {
        val shown = mapOf("a" to 990, "b" to 960) // today = 1000; "a" shown 10 days ago (still quiet), "b" 40 days ago (free again)
        val ordered = AlbumRotation.preferUnseen(listOf("a", "b", "c"), shown, 1000) { it }
        assertEquals(listOf("b", "c", "a"), ordered)
        assertEquals(3, ordered.size)
        // Shown today stays in place, so a second refresh the same day does not reshuffle the row.
        assertEquals(listOf("a", "b", "c"), AlbumRotation.preferUnseen(listOf("a", "b", "c"), mapOf("a" to 1000, "b" to 1000), 1000) { it })
    }

    @Test fun memoryIsBoundedAndRoundTrips() {
        val big = (1..500).associate { "k$it" to it }
        val kept = AlbumRotation.remember(big, listOf("new"), 600)
        assertTrue(kept.size <= 400)
        assertEquals(600, kept["new"])
        val back = AlbumRotation.decode(AlbumRotation.encode(mapOf("x" to 5, "y" to 6)))
        assertEquals(mapOf("x" to 5, "y" to 6), back)
        assertTrue(AlbumRotation.decode("not json").isEmpty())
        assertTrue(AlbumRotation.decode(null).isEmpty())
    }

    @Test fun newPlaysTriggerAnEarlierRefresh() {
        val utc = java.util.TimeZone.getTimeZone("UTC")
        val now = 10_000_000_000L + 6L * 3_600_000L // mid-day in UTC, so no midnight boundary falls inside the test
        val saved = now - 30L * 60_000L // 30 minutes old: normally fresh enough
        assertFalse(PickText.needsAutoRefresh(saved, now, utc, newPlays = 5))
        assertTrue(PickText.needsAutoRefresh(saved, now, utc, newPlays = 25))
        assertFalse(PickText.needsAutoRefresh(now - 5L * 60_000L, now, utc, newPlays = 99)) // too soon after the last refresh
    }
}
