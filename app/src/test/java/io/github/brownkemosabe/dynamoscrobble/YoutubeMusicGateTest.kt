package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class YoutubeMusicGateTest {
    private fun video(artist: String, title: String, ms: Long, album: String = "") =
        MediaMetadataParser.parseRaw(ScrobbleSource.YOUTUBE_MUSIC, artist, title, album, ms, videoApp = true)

    private fun music(artist: String, title: String, ms: Long) =
        MediaMetadataParser.parseRaw(ScrobbleSource.YOUTUBE_MUSIC, artist, title, "", ms, videoApp = false)

    @Test fun officialVideoIsMusicAndArtistComesFromTitle() {
        val p = video("ArtistVEVO", "Maceo Parker - Pass the Peas (Official Video)", 240_000)
        assertNotNull(p)
        assertEquals("Maceo Parker", p!!.artist)
        assertEquals("Pass the Peas", p.title)
    }

    @Test fun topicChannelIsMusic() = assertNotNull(video("Nina Simone - Topic", "Feeling Good", 177_000))

    @Test fun talkAndGamingVideosAreNotMusic() {
        assertNull(video("Some Channel", "I Reviewed Every Phone - Honest Review", 600_000))
        assertNull(video("Pod", "Episode 42 - Jazz history", 3_000_000))
        assertNull(video("Gamer", "Elden Ring Gameplay Walkthrough", 900_000))
    }

    @Test fun livestreamsAndShortsAreNotTracks() {
        assertNull(video("Radio", "lofi hip hop - beats to relax", 0))
        assertNull(video("Artist - Topic", "Clip", 20_000))
    }

    @Test fun videoWithoutAnyMusicSignalIsRefused() = assertNull(video("Vlogger", "My day in Mumbai", 300_000))

    @Test fun longMixIsRefusedButFullAlbumIsKept() {
        assertNull(video("DJ", "Deep House Mix - Artist - Set", 4_000_000))
        assertNotNull(video("Miles Davis - Topic", "Kind of Blue (Full Album)", 2_700_000))
    }

    @Test fun youtubeMusicAppAcceptsOrdinaryTracksButNotPodcasts() {
        assertNotNull(music("Nina Simone", "Feeling Good", 177_000))
        assertNull(music("Pod", "Episode 3 with a guest", 1_200_000))
    }

    @Test fun morpheVideoPackageMapsToYoutubeSource() {
        assertEquals(ScrobbleSource.YOUTUBE_MUSIC, ScrobbleSource.fromPackage("app.morphe.android.youtube"))
        assertEquals(ScrobbleSource.YOUTUBE_MUSIC, ScrobbleSource.fromPackage("app.morphe.android.apps.youtube.music"))
    }
}

class YoutubeGateHeadlineTest {
    private fun video(channel: String, title: String) = MediaMetadataParser.parseRaw(ScrobbleSource.YOUTUBE_MUSIC, channel, title, "", 400_000, videoApp = true)

    @Test fun headlinesAndShowsAreNotSongs() {
        assertNull(video("Saturday Night Live", "Weekend Update: A Minister Testifies, the Senate Votes - SNL"))
        assertNull(video("Saturday Night Live", "Dinner Party - SNL"))
        assertNull(video("The Daily Programme", "Jon Talks About Taxes - The Daily Programme"))
        assertNull(video("Channel 9", "Why did this bridge fall down? - Engineering"))
        assertNull(video("Channel 9", "One very long sentence about everything that happened in parliament this week - part two"))
    }

    @Test fun aBareDashNeedsProofAndClearMusicDoesNot() {
        assertEquals(true, video("Some Uploader", "Khruangbin - Maria Tambien")!!.needsProof)
        assertEquals(false, video("Some Uploader", "Khruangbin - Maria Tambien (Official Audio)")!!.needsProof)
        assertEquals(false, video("KhruangbinVEVO", "Khruangbin - Maria Tambien")!!.needsProof)
        assertEquals(false, video("Khruangbin - Topic", "Maria Tambien")!!.needsProof)
        val hit = """{"recordings":[{"title":"Maria También","artist-credit":[{"name":"Khruangbin"}]}]}"""
        assertEquals(true, MbidMatcher.holdsSong(hit, "Khruangbin", "Maria Tambien"))
        assertEquals(false, MbidMatcher.holdsSong(hit, "Dinner Party", "Maria Tambien"))
        assertEquals(false, MbidMatcher.holdsSong("", "a", "b"))
    }

    @Test fun weakWordsNeedProofAndTaggedSongsPass() {
        for ((c, t) in listOf("CNN" to "Live from the White House: president speaks", "The Guardian" to "Leaked audio of the phone call", "Big Channel" to "$1 vs $100,000 Hotel ft. Celebrity"))
            assertEquals(t, true, video(c, t)?.needsProof ?: true)
        assertNotNull(video("Modest Mouse - Topic", "Trailer Trash")); assertNotNull(video("Disclosure - Topic", "White Noise"))
        assertNull(video("Some Pod - Topic", "Episode 12: music talk"))
        assertEquals(true, MbidMatcher.holdsSong("""{"recordings":[{"title":"Halo","artist-credit":[{"name":"Beyoncé"}]}]}""", "Beyonce", "Halo"))
    }

    @Test fun aSongOnRepeatStartsAgainOnlyAtItsEnd() {
        fun again(pos: Int, played: Long, len: Long = 200_000L) = PlaybackNotificationListener.restarted(pos, played, len)
        assertEquals(true, again(1, 200_000)); assertEquals(false, again(1, 60_000)); assertEquals(false, again(90, 400_000)); assertEquals(false, again(0, 900_000, 0))
    }

    @Test fun oldVideoRowsDoNotCountButMusicDoes() {
        val headline = "Weekend Update: A Minister Testifies, the Senate Votes"
        assertEquals(false, YoutubeMusicGate.countsAsMusic("YouTube Music", headline, "SNL", ""))
        assertEquals(true, YoutubeMusicGate.countsAsMusic("YouTube Music", "Nina Simone", "Feeling Good", ""))
        assertEquals(true, YoutubeMusicGate.countsAsMusic("Musicolet", "Godspeed You! Black Emperor: Live", "Storm", ""))
        assertEquals(true, YoutubeMusicGate.countsAsMusic("YouTube Music", headline, "x", "some-id"))
    }
}

class YoutubeGateSongTitleTest {
    @Test fun songTitlesWithOrdinaryWordsSurvive() {
        val p = MediaMetadataParser.parseRaw(ScrobbleSource.YOUTUBE_MUSIC, "The Fray - Topic", "How to Save a Life", "How to Save a Life", 262_000, videoApp = true)
        assertNotNull(p)
        assertNotNull(MediaMetadataParser.parseRaw(ScrobbleSource.YOUTUBE_MUSIC, "Fela Kuti", "Good News", "", 300_000, videoApp = false))
        assertNull(MediaMetadataParser.parseRaw(ScrobbleSource.YOUTUBE_MUSIC, "Chan", "Honest review of a phone - how to choose", "", 400_000, videoApp = true))
    }
}
