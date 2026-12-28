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

    /** The quick way for plain names must give exactly what the full rules give. */
    @Test
    fun quickCleanUpMatchesTheFullRules() {
        val words = listOf("Love", "feat.", "ft", "Feat", "featuring", "with", "Left", "Feather", "remastered", "2011", "(Live)", "[Mono]", "-", "Remaster", "\u00c9t\u00e9", "&", "R&B", "Don't",
            "Stop!", "AC/DC", "  ", "\t", "a.b.c", "(Deluxe Edition)", "\uff21", "\u2013", "ft.", "loft", "x", "\"Hi\"", "~", "#1", "!!!", "")
        val seps = listOf(" ", "", "  ")
        for (a in words) for (b in words) for (c in words) for (s in seps) {
            val raw = a + s + b + s + c
            org.junit.Assert.assertEquals("[$raw]", TrackNormalizer.normalizeTitleFully(raw), TrackNormalizer.normalizeTitle(raw))
        }
    }
}
