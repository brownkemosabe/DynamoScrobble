package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MarksTest {
    @Test fun aMarkSurvivesBeingStored() {
        for (m in listOf(Marks.Mark(Marks.TRACK, "Yes", "Roundabout", "id"), Marks.Mark(Marks.ARTIST, "Yes", "Yes"), Marks.Mark(Marks.ALBUM, "A\tB", "C\nD"))) {
            val back = Marks.decode(Marks.encode(m))!!
            assertEquals(m.kind, back.kind); assertEquals(m.key, back.key)
        }
        assertNull(Marks.decode("nonsense"))
    }

    @Test fun aSongOrAlbumHoldsItsArtistsHeart() {
        val h = listOf(Marks.Mark(Marks.TRACK, "Yes", "Roundabout"))
        assertTrue(Marks.artistHearted(h, "yes")); assertFalse(Marks.artistHearted(h, "Halden")); assertFalse(Marks.artistHearted(emptyList(), "Yes"))
    }

    @Test fun anArtistOnTheShelfKeepsTheirAlbumsOnOffer() {
        val shelf = setOf(Marks.Mark(Marks.ARTIST, "Yes", "Yes").key, Marks.Mark(Marks.ALBUM, "Halden", "North").key)
        assertTrue(Marks.onShelf(shelf, "Yes", "Yes", "", "artist"))
        assertFalse(Marks.onShelf(shelf, "Yes", "Fragile", "Fragile", "album"))
        assertTrue(Marks.onShelf(shelf, "Halden", "North", "North", "album"))
        assertFalse(Marks.onShelf(shelf, "Halden", "Pier", "North", "track"))
    }

    @Test fun savedItemsFallIntoThreeGroups() {
        fun item(a: String, t: String, al: String = "", notes: String = "") = ListeningListItem(1L, a, t, al, "", "", "", 0L, notes)
        assertEquals(Marks.ARTIST, savedKind(item("Yes", "Yes")))
        assertEquals(Marks.ALBUM, savedKind(item("Yes", "Fragile", "Fragile")))
        assertEquals(Marks.TRACK, savedKind(item("Yes", "Roundabout", "Fragile")))
        assertEquals("a title track saved as a song", Marks.TRACK, savedKind(item("Yes", "Fragile", "Fragile", notes = Marks.TRACK)))
    }
}
