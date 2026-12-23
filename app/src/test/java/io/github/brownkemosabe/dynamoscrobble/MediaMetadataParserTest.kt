package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class MediaMetadataParserTest {

    @Test
    fun regularYoutubeIsObservedButGatedAsMusicOnly() {
        // v0.438: the video apps are watched, and YoutubeMusicGate decides per video (see YoutubeMusicGateTest).
        assertEquals(ScrobbleSource.YOUTUBE_MUSIC, ScrobbleSource.fromPackage("com.google.android.youtube"))
        assertEquals(ScrobbleSource.YOUTUBE_MUSIC, ScrobbleSource.fromPackage("app.morphe.android.youtube"))
        assertNull(ScrobbleSource.fromPackage("com.mxtech.videoplayer.ad"))
        assertEquals(ScrobbleSource.YOUTUBE_MUSIC, ScrobbleSource.fromPackage("app.morphe.android.apps.youtube.music"))
        assertEquals(ScrobbleSource.TUNEIN_RADIO, ScrobbleSource.fromPackage("radiotime.player"))
    }

    @Test
    fun youtubeMusicStripsTopicSuffixAndCleansFields() {
        val parsed = MediaMetadataParser.parseRaw(
            source = ScrobbleSource.YOUTUBE_MUSIC,
            rawArtist = "Caspian - Topic",
            rawTitle = "Moksha",
            rawAlbum = "The Four Trees",
            durationMs = 547_000L,
        )
        assertNotNull(parsed)
        parsed!!
        assertEquals("Caspian", parsed.artist)
        assertEquals("Moksha", parsed.title)
        assertEquals("The Four Trees", parsed.album)
        assertEquals(false, parsed.isLiveStream)
    }

    @Test
    fun tuneInSplitsArtistAndTitleAndRejectsStationBumpers() {
        val parsed = MediaMetadataParser.parseRaw(
            source = ScrobbleSource.TUNEIN_RADIO,
            rawArtist = "SomaFM Groove Salad",
            rawTitle = "Bonobo - Cirrus",
            rawAlbum = "",
            durationMs = 0L,
            stationHint = "SomaFM Groove Salad",
        )
        assertNotNull(parsed)
        parsed!!
        assertEquals("Bonobo", parsed.artist)
        assertEquals("Cirrus", parsed.title)
        assertEquals("SomaFM Groove Salad", parsed.album)
        assertEquals(true, parsed.isLiveStream)
        assertEquals(30_000L, ScrobbleStateMachine.computeThresholdMs(0L, isLiveStream = true))

        // Station-only or buffering entries must not scrobble
        val bumper = MediaMetadataParser.parseRaw(
            source = ScrobbleSource.TUNEIN_RADIO,
            rawArtist = "BBC Radio 6 Music",
            rawTitle = "BBC Radio 6 Music",
            durationMs = 0L,
            stationHint = "BBC Radio 6 Music",
        )
        assertNull(bumper)

        val buffering = MediaMetadataParser.parseRaw(
            source = ScrobbleSource.TUNEIN_RADIO,
            rawArtist = "TuneIn",
            rawTitle = "Buffering...",
            durationMs = 0L,
        )
        assertNull(buffering)
    }
}
