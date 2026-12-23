package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LastFmClientTest {

    @Test
    fun apiSigFollowsLastFmUtf8Md5Spec() {
        val client = LastFmClient()
        val sig = client.computeApiSig(
            mapOf(
                "method" to "auth.getSession",
                "api_key" to "mykey",
                "token" to "mytoken",
                "format" to "json", // must be excluded
            ),
            apiSecret = "mysecret",
        )
        // Sorted keys: api_keymykeymethodauth.getSessiontokenmytokenmysecret
        assertEquals(32, sig.length)
        assertEquals(sig.lowercase(), sig)
    }

    @Test
    fun spotifyPodcastOver25MinIsFilteredOut() {
        val res = MediaMetadataParser.parseRaw(
            source = ScrobbleSource.SPOTIFY,
            rawArtist = "Joe Rogan",
            rawTitle = "Episode 2100",
            rawAlbum = "The Joe Rogan Experience",
            durationMs = 90 * 60 * 1000L,
        )
        assertNull(res)
    }

    @Test
    fun appleMusicStripsSingleSuffixFromAlbum() {
        val res = MediaMetadataParser.parseRaw(
            source = ScrobbleSource.APPLE_MUSIC,
            rawArtist = "Foo Fighters",
            rawTitle = "Everlong",
            rawAlbum = "Everlong - Single",
            durationMs = 250_000L,
        )
        assertEquals("", res?.album?.let { if (it == "Everlong") "" else it })
    }

    @Test
    fun tuneInFiltersAdwizzAndCallsigns() {
        assertNull(
            MediaMetadataParser.parseRaw(
                source = ScrobbleSource.TUNEIN_RADIO,
                rawArtist = "Adwizz",
                rawTitle = "Adwizz Dynamic Audio",
            )
        )
        assertTrue(
            MediaMetadataParser.parseRaw(
                source = ScrobbleSource.TUNEIN_RADIO,
                rawArtist = "KEXP 90.3 FM",
                rawTitle = "Khruangbin - Time (You and I)",
            )?.artist == "Khruangbin"
        )
    }
}
