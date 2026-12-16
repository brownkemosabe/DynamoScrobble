package com.example.listenbrainzpoweramp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Release0420Test {

    @Test
    fun buildPlaySearchQuery_deduplicatesArtistTitle() {
        assertEquals(
            "Artie Shaw",
            DiscoveryEngine.buildPlaySearchQuery("Artie Shaw", "Artie Shaw", "", "artist"),
        )
        assertEquals(
            "Artie Shaw - Begin the Beguine",
            DiscoveryEngine.buildPlaySearchQuery("Artie Shaw", "Artie Shaw", "Begin the Beguine", "artist"),
        )
        assertEquals(
            "Pink Floyd Dogs",
            DiscoveryEngine.buildPlaySearchQuery("Pink Floyd", "Dogs", "Animals", "track"),
        )
    }

    @Test
    fun listeningListExporter_csvAndJsonCompatible() {
        val entries = listOf(
            ListeningListItem(
                id = 1L,
                artist = "Miles Davis, John Coltrane",
                title = "So What",
                album = "Kind of Blue",
                sourceHint = "Modal jazz",
                recordingMbid = "mbid-123",
                spotifyUri = "spotify:track:abc",
                addedAt = 1700000000L,
                notes = "",
            )
        )
        val csv = ListeningListExporter.toCsv(entries)
        assertTrue(csv.startsWith("title,artist,album,timestamp,mbid\n"))
        assertTrue(csv.contains("So What,\"Miles Davis, John Coltrane\",Kind of Blue,2023-11-14T22:13:20Z,mbid-123"))

        val json = ListeningListExporter.toJson(entries)
        assertTrue(json.contains("\"title\": \"So What\""))
        assertTrue(json.contains("\"mbid\": \"mbid-123\""))
        assertFalse(json.contains("null"))
    }

    @Test
    fun scrobbleSource_supportsTidalAndUmbrellaLocalPlayers() {
        assertEquals(ScrobbleSource.TIDAL, ScrobbleSource.fromPackage("com.aspiro.tidal"))
        assertEquals(ScrobbleSource.POWERAMP, ScrobbleSource.fromPackage("com.tbig.playerpro"))
        assertEquals(ScrobbleSource.POWERAMP, ScrobbleSource.fromPackage("in.krosbits.musicolet"))
        assertTrue(ScrobbleSource.isDirectPowerampPackage("com.maxmpz.audioplayer"))
        assertFalse(ScrobbleSource.isDirectPowerampPackage("com.tbig.playerpro"))
    }

    @Test
    fun otaUpdater_semverComparison() {
        assertTrue(GitHubOtaUpdater.isNewerVersion("v0.421", "0.420"))
        assertTrue(GitHubOtaUpdater.isNewerVersion("v1.0.0", "0.420"))
        assertFalse(GitHubOtaUpdater.isNewerVersion("v0.420", "0.420"))
        assertFalse(GitHubOtaUpdater.isNewerVersion("v0.411", "0.420"))
    }
}
