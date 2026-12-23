package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Test

class TrackNormalizerTest {
    @Test
    fun featureStripDoesNotCorruptWordsEndingInFtOrWith() {
        assertEquals("daft punk", TrackNormalizer.normalizeArtist("Daft Punk"))
        assertEquals("lift me up", TrackNormalizer.normalizeTitle("Lift Me Up"))
        assertEquals("drift away", TrackNormalizer.normalizeTitle("Drift Away"))
        assertEquals("stay with me", TrackNormalizer.normalizeTitle("Stay With Me"))
    }

    @Test
    fun featuredArtistSuffixesAreStillStripped() {
        assertEquals("song", TrackNormalizer.normalizeTitle("Song (feat. Someone)"))
        assertEquals("song", TrackNormalizer.normalizeTitle("Song [ft. Someone Else]"))
        assertEquals("song", TrackNormalizer.normalizeTitle("Song feat. Someone"))
        assertEquals("song", TrackNormalizer.normalizeTitle("Song (with Someone)"))
    }
}
