package com.example.listenbrainzpoweramp

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-level guard for the Discover focus view (Find Similar / explore). It cannot run the UI on the JVM, so it pins the rules
 * that caused the v0.437 dead end: focus results must never overwrite the main picks, and every exit must exist.
 */
class DiscoverFocusStateTest {
    private fun src(name: String): String =
        listOf("src/main/java/com/example/listenbrainzpoweramp/$name", "app/src/main/java/com/example/listenbrainzpoweramp/$name")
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
    private val svc = listOf("src/main/java/com/example/listenbrainzpoweramp/ForegroundService.kt", "app/src/main/java/com/example/listenbrainzpoweramp/ForegroundService.kt")
        .map(::File).first { it.exists() }.readText()

    @Test fun armedAtStart() {
        val onCreate = svc.substringAfter("override fun onCreate()").substringBefore("override fun onStartCommand")
        assertTrue(onCreate.contains("scheduleIdleShutdownIfAutoWakeEnabled()"))
    }

    @Test fun rearmedAfterAFlush() {
        assertTrue(svc.substringAfter("ACTION_FLUSH_AND_VALIDATE ->").substringBefore("ACTION_SCROBBLE_ALARM").contains("scheduleIdleShutdownIfAutoWakeEnabled()"))
    }
}
