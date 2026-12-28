package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Test

class PlayerChoiceTest {
    @Test fun aPickedAppIsSortedRightly() {
        assertEquals(PlayerChoice.Kind.KNOWN, PlayerChoice.kind("com.maxmpz.audioplayer", true))
        assertEquals("a renamed build", PlayerChoice.Kind.MUSIC_APP, PlayerChoice.kind("com.example.poweramp.mod", true))
        assertEquals(PlayerChoice.Kind.STREAMER, PlayerChoice.kind("deezer.android.app", true))
        assertEquals(PlayerChoice.Kind.STREAMER, PlayerChoice.kind("com.spotify.music", true))
        assertEquals(PlayerChoice.Kind.OTHER_APP, PlayerChoice.kind("com.example.files", false))
    }

    @Test fun openingAnAudioFileDoesNotMakeAMusicPlayer() {
        val says = setOf("player.a"); val opens = setOf("player.a", "renamed.player", "files", "office"); val plays = setOf("renamed.player", "news.app", "browser")
        assertEquals(setOf("player.a", "renamed.player"), PlayerChoice.players(says, opens, plays))
    }
}
