package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LocalPlayersTest {
    @Test fun everyKnownPlayerIsRecordedUnderItsOwnName() {
        for ((pkg, name) in ScrobbleSource.LOCAL_AUDIO_PLAYERS) {
            val direct = pkg in ScrobbleSource.POWERAMP_DIRECT_PACKAGES
            assertEquals(pkg, if (direct) ScrobbleSource.POWERAMP else ScrobbleSource.LOCAL_PLAYER, ScrobbleSource.fromPackage(pkg))
            assertEquals(name, LocalPlayers.label(pkg))
            assertTrue(name, LocalPlayers.isLocalLabel(name) && LocalPlayers.isPhonePlayer("$name (Live)"))
            assertEquals(name, TrendsCalculator.formatPlayerDisplay(name))
        }
        assertNull(ScrobbleSource.fromPackage("com.example.unknown"))
    }

    @Test fun aLocalPlayerDoesNotShareStateWithPoweramp() {
        val p = MediaMetadataParser.parseRaw(ScrobbleSource.LOCAL_PLAYER, "Artist", "Song", "Album", 200_000L)!!
        assertEquals(ScrobbleSource.LOCAL_PLAYER, p.source)
        assertFalse(p.player.contains("Poweramp"))
    }

    @Test fun streamingAppsAreNeverOfferedAsLocal() {
        for (pkg in listOf("com.spotify.music", "com.google.android.apps.youtube.music", "com.aspiro.tidal", "com.soundcloud.android")) assertFalse(pkg, LocalPlayers.canAdd(pkg))
        assertTrue(LocalPlayers.canAdd("org.fossify.musicplayer"))
        for (s in listOf("Spotify", "Apple Music", "YouTube Music", "ListenBrainz", "Last.fm", "")) assertFalse(s, LocalPlayers.isLocalLabel(s))
    }

    @Test fun chosenPlayersSurviveStorage() {
        val m = mapOf("a.b" to "My | Player", "c.d" to "Other")
        assertEquals(m, LocalPlayers.decode(LocalPlayers.encode(m)))
        assertTrue(LocalPlayers.decode(setOf("", "|x", "y|")).isEmpty())
    }

    /** Nothing outside the Poweramp-only paths may name one player as if it were everyone's. */
    @Test fun screensDoNotAssumePoweramp() {
        val dir = File("src/main/java/io/github/brownkemosabe/dynamoscrobble").takeIf { it.isDirectory } ?: File("app/src/main/java/io/github/brownkemosabe/dynamoscrobble")
        for (f in listOf("SettingsNow.kt", "HistoryActivity.kt", "ServiceStatusStore.kt", "ScrobbleEngine.kt", "ListenBrainzClient.kt", "GuidedWalkthrough.kt", "DynamoDbHelper.kt")) {
            assertFalse(f, Regex("\"[^\"\n]*poweramp[^\"\n]*\"", RegexOption.IGNORE_CASE).containsMatchIn(File(dir, f).readText()))
        }
    }

    @Test fun starterTasteFavoursNoGenre() {
        assertEquals(StarterTaste.GENRES.size, (0L until StarterTaste.GENRES.size).map { StarterTaste.genre(it) }.toSet().size)
        assertTrue("Earache" in StarterTaste.labels(listOf("Metal")) && "Blue Note" !in StarterTaste.labels(listOf("Metal")))
        assertTrue(StarterTaste.labels(emptyList()).size > 30)
        assertEquals("1986-2004", StarterTaste.era("Hip-hop"))
        assertEquals("1958-1974", StarterTaste.era("Modal Jazz"))
    }
}
