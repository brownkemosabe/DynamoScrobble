package com.example.listenbrainzpoweramp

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

class YoutubeGateSongTitleTest {
    @Test fun songTitlesWithOrdinaryWordsSurvive() {
        val p = MediaMetadataParser.parseRaw(ScrobbleSource.YOUTUBE_MUSIC, "The Fray - Topic", "How to Save a Life", "How to Save a Life", 262_000, videoApp = true)
        assertNotNull(p)
        assertNotNull(MediaMetadataParser.parseRaw(ScrobbleSource.YOUTUBE_MUSIC, "Fela Kuti", "Good News", "", 300_000, videoApp = false))
        assertNull(MediaMetadataParser.parseRaw(ScrobbleSource.YOUTUBE_MUSIC, "Chan", "Honest review of a phone - how to choose", "", 400_000, videoApp = true))
    }
}
