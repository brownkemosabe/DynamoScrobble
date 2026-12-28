package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicRuleTest {
    private fun channel(name: String, plays: Int, spoken: Int, matched: Boolean = false, video: Int = plays) =
        MusicRule.Channel(TrackNormalizer.normalizeArtist(name), name, plays, video, matched, spoken)

    @Test fun podcastsOnVideoSitesAreLeftOutWhole() {
        assertTrue(MusicRule.isSpokenChannel(channel("Some Host Needs A Friend", 288, 60)))
        assertTrue(MusicRule.isSpokenChannel(channel("The Long Talk", 122, 27)))
        assertTrue("its name says so", MusicRule.isSpokenChannel(channel("The Athletic FC Podcast", 2, 0)))
    }

    @Test fun musicThatNobodyHasListedStays() {
        assertFalse("a band with live sets", MusicRule.isSpokenChannel(channel("The Barn Owls", 181, 0)))
        assertFalse(MusicRule.isSpokenChannel(channel("McCoy Tyner Quartet & Bill Withers", 6, 0)))
        assertFalse("one title proves nothing", MusicRule.isSpokenChannel(channel("Team Coco", 12, 1)))
        assertFalse("one match is enough", MusicRule.isSpokenChannel(channel("Podcast Band", 9, 5, matched = true)))
        assertFalse("not from a video site", MusicRule.isSpokenChannel(channel("Podcast Band", 9, 5, video = 0)))
    }

    @Test fun appsForTalkAndFilmsAreNotPlayers() {
        for (s in listOf("com.netflix.mediaclient", "com.google.android.apps.podcasts", "Pocketcasts", "com.audible.application")) assertTrue(s, MusicRule.spokenApp(s))
        for (s in listOf("Poweramp", "spotify.com", "youtube.com", "Musicolet", "TuneIn Radio", "VLC")) assertFalse(s, MusicRule.spokenApp(s))
        assertTrue(MusicRule.episodeLink("spotify:episode:abc")); assertTrue(MusicRule.episodeLink("https://open.spotify.com/show/abc")); assertFalse(MusicRule.episodeLink("spotify:track:abc")); assertFalse(MusicRule.episodeLink(""))
    }

    private fun spotify(artist: String, title: String, album: String, minutes: Int) = MediaMetadataParser.parseRaw(ScrobbleSource.SPOTIFY, artist, title, album, minutes * 60_000L)
    private fun apple(artist: String, title: String, album: String, minutes: Int) = MediaMetadataParser.parseRaw(ScrobbleSource.APPLE_MUSIC, artist, title, album, minutes * 60_000L)

    @Test fun episodesAreRefusedOnTheWayIn() {
        assertNull(spotify("The Long Talk", "The Fall of Rome", "The Long Talk", 48))
        assertNull(spotify("Some Podcast", "A guest", "Some Podcast", 12))
        assertNull("no length", spotify("Some Podcast", "A guest", "Some Podcast", 0))
        assertNull(apple("Some Podcast", "A guest", "Some Podcast", 40))
    }

    @Test fun longMusicAndHonestTitlesAreKept() {
        assertNotNull("a long jazz piece", spotify("Pharoah Sanders", "The Creator Has a Master Plan", "Karma", 33))
        assertNotNull(apple("Berliner Philharmoniker", "Symphony No. 9", "Mahler: Symphony No. 9", 29))
        assertNotNull("a song about an episode", spotify("Some Band", "Episode", "Season One", 4))
        assertNotNull("a self-titled album", spotify("Weezer", "Buddy Holly", "Weezer", 3))
    }

    @Test fun ownFilesComeFirstAndNoServiceIsFavoured() {
        val file = PlayPlace.OwnFile("On this phone", android.net.Uri.EMPTY ?: return)
        val apps = listOf(PlayPlace.App("Spotify", "s"), PlayPlace.App("Tidal", "t"), PlayPlace.App("YouTube (Morphe)", "y"))
        val web = PlayPlace.Web("Web search")
        assertEquals(listOf("OWN", "y", "t", "s", "WEB"), PlayPlace.order(listOf(file), apps, web, mapOf("YouTube" to 9, "Tidal" to 3)).map { it.key })
    }

    @Test fun appsAreOrderedByUseThenByName() {
        val apps = listOf(PlayPlace.App("Tidal", "t"), PlayPlace.App("Apple Music", "a"), PlayPlace.App("Spotify", "s"))
        assertEquals(listOf("a", "s", "t", "WEB"), PlayPlace.order(emptyList(), apps, PlayPlace.Web("Web search"), emptyMap()).map { it.key })
        assertEquals(listOf("t", "a", "s", "WEB"), PlayPlace.order(emptyList(), apps, PlayPlace.Web("Web search"), mapOf("Tidal" to 1)).map { it.key })
    }

    @Test fun thePaletteSaysOnlyWhatThePageDoesNot() {
        val text = "Across the last 7 days: mostly Rock.\n\nThis week sounds brighter.\n\nGaining ground: Funk.\n\nOn repeat this week: Wilco.\n\nMost of your listening happens in the mornings."
        assertEquals(listOf("Across the last 7 days: mostly Rock.", "This week sounds brighter.", "Gaining ground: Funk."), shortPalette(text).split("\n"))
        assertEquals("", shortPalette(""))
    }
}
