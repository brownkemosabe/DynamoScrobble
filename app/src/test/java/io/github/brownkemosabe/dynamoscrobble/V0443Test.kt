package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.*
import org.junit.Test

class V0443Test {
    private fun sel(artist: String, albumArtist: String = "B.B. King") =
        DailySelection("2026-12-21", DailyArtist(artist, "Folk"), DailyAlbum(albumArtist, "Classic Masters", 1999, "Blues"))

    @Test fun storedSelectionWithPlaceholderArtistIsRejected() {
        assertTrue(DailyPicksStore.hasPlaceholder(sel("Unknown artist")))
        assertTrue(DailyPicksStore.hasPlaceholder(sel("Tim Hecker", "<unknown>")))
        assertFalse(DailyPicksStore.hasPlaceholder(sel("Tim Hecker")))
        assertFalse(DailyPicksStore.hasPlaceholder(sel("Unknown Mortal Orchestra")))
    }
}
