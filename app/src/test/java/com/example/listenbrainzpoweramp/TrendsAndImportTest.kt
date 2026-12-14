package com.example.listenbrainzpoweramp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TrendsAndImportTest {

    @Test
    fun spotifyTimestampUsesOfflineTimestampInSecOrMsElseSubtractsDuration() {
        // Offline timestamp in milliseconds
        val msResult = SpotifyImportParser.computeStartTimestamp(
            tsStr = "2025-01-02T10:00:00Z",
            endTimeStr = "",
            offlineTs = 1735732800000L,
            msPlayed = 180_000L,
        )
        assertEquals(1735732800L, msResult)

        // Offline timestamp in seconds
        val secResult = SpotifyImportParser.computeStartTimestamp(
            tsStr = "2025-01-02T10:00:00Z",
            endTimeStr = "",
            offlineTs = 1735732800L,
            msPlayed = 180_000L,
        )
        assertEquals(1735732800L, secResult)

        // Normal online ts subtracts ms_played
        val online = SpotifyImportParser.computeStartTimestamp(
            tsStr = "2025-01-01T00:03:00Z",
            endTimeStr = "",
            offlineTs = 0L,
            msPlayed = 180_000L,
        )
        assertEquals(1735689600L, online)
    }

    @Test
    fun folksonomyBlocklistRemovesSpamAndYears() {
        val cleaned = TagEnrichmentEngine.cleanFolksonomyTags(
            listOf("seen live", "Favorites", "under 2000 listeners", "90s", "2010s", "Post-Rock", "Indie Rock")
        )
        assertEquals(listOf("post-rock", "indie rock"), cleaned)
    }

    @Test
    fun trendsCalculatorAggregatesPillarsPlayersAndTopTracks() {
        val rows = listOf(
            HistoryListenRow(1, "Poweramp", "Foo Fighters", "Everlong", "TCATS", "foo fighters", "everlong", 250_000L, 1_700_000_000L, "", "", "", listOf("alternative rock"), "", "", false),
            HistoryListenRow(2, "Poweramp", "Foo Fighters", "Everlong", "TCATS", "foo fighters", "everlong", 250_000L, 1_700_001_000L, "", "", "", listOf("alternative rock"), "", "", false),
            HistoryListenRow(3, "TuneIn Radio", "Miles Davis", "So What", "", "miles davis", "so what", 300_000L, 1_700_002_000L, "", "", "", listOf("jazz"), "", "", false),
        )
        val pillars = listOf(
            UserPillar(1, "Rock & Alt", listOf("rock", "alt"), 1),
            UserPillar(2, "Jazz, Soul & Blues", listOf("jazz"), 2),
        )
        val report = TrendsCalculator.compute(rows, emptyMap(), pillars)
        assertEquals(3, report.totalListens)
        assertEquals(2, report.uniqueArtists)
        assertEquals("Poweramp", report.players.first().name)
        assertEquals(2, report.players.first().count)
        assertEquals("Everlong", report.topTracks.first().title)
        assertEquals(2, report.topTracks.first().count)
        assertTrue(report.pillars.any { it.name == "Rock & Alt" && it.count == 2 })
    }
}
