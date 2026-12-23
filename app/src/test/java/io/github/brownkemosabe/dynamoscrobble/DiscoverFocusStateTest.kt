package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-level guard for the Discover focus view (Find Similar / explore). It cannot run the UI on the JVM, so it pins the rules
 * that caused the v0.437 dead end: focus results must never overwrite the main picks, and every exit must exist.
 */
class DiscoverFocusStateTest {
    private fun src(name: String): String =
        listOf("src/main/java/io/github/brownkemosabe/dynamoscrobble/$name", "app/src/main/java/io/github/brownkemosabe/dynamoscrobble/$name")
            .map(::File).first { it.exists() }.readText()

    @Test fun focusNeverOverwritesMainPicks() {
        val d = src("SettingsDiscover.kt")
        val body = d.substringAfter("internal fun SettingsActivity.diveDeeperOnArtist").substringBefore("DISCOVER_CACHE_SCHEMA")
        assertTrue("focus entry must not assign cachedDiscoveryPicks", !body.contains("cachedDiscoveryPicks ="))
    }

    @Test fun everyExitFromFocusExists() {
        val a = src("SettingsActivity.kt")
        assertTrue("system Back", a.contains("discoverCustomPicks) {\n                    exitDiscoverFocus()"))
        assertTrue("filter chips", a.contains("Any chip leaves the focus view"))
        assertTrue("Refresh", a.contains("exitDiscoverFocus(render = !discoverRefreshing)"))
        assertTrue("on-screen button", src("SettingsDiscover.kt").contains("Back to your picks"))
    }
}

/** Guards the battery rule: the service must arm its own idle shutdown at start, not only after a pause event. */
class IdleShutdownArmedTest {
    private val svc = listOf("src/main/java/io/github/brownkemosabe/dynamoscrobble/ForegroundService.kt", "app/src/main/java/io/github/brownkemosabe/dynamoscrobble/ForegroundService.kt")
        .map(::File).first { it.exists() }.readText()

    @Test fun armedAtStart() {
        val onCreate = svc.substringAfter("override fun onCreate()").substringBefore("override fun onStartCommand")
        assertTrue(onCreate.contains("scheduleIdleShutdownIfAutoWakeEnabled()"))
    }

    @Test fun rearmedAfterAFlush() {
        assertTrue(svc.substringAfter("ACTION_FLUSH_AND_VALIDATE ->").substringBefore("ACTION_SCROBBLE_ALARM").contains("scheduleIdleShutdownIfAutoWakeEnabled()"))
    }
}

/** Local players must scrobble whenever they play. No stored setting may gate them (v0.439: one had silently been switched off). */
class LocalPlayersAlwaysOnTest {
    private fun src(n: String) = listOf("src/main/java/io/github/brownkemosabe/dynamoscrobble/$n", "app/src/main/java/io/github/brownkemosabe/dynamoscrobble/$n").map(::File).first { it.exists() }.readText()

    @Test fun noGateOnLocalPlayers() {
        for (f in listOf("ForegroundService.kt", "PlaybackNotificationListener.kt", "SettingsNow.kt")) {
            assertTrue("$f still reads scrobble_poweramp", !src(f).contains("getBoolean(\"scrobble_poweramp\""))
        }
        assertTrue(src("PlaybackNotificationListener.kt").contains("ScrobbleSource.POWERAMP, ScrobbleSource.LOCAL_PLAYER -> true"))
    }

    @Test fun noSwitchInSettings() {
        val xml = listOf("src/main/res/xml/prefs_players.xml", "app/src/main/res/xml/prefs_players.xml").map(::File).first { it.exists() }.readText()
        assertTrue(!xml.contains("app:key=\"scrobble_poweramp\""))
    }
}
