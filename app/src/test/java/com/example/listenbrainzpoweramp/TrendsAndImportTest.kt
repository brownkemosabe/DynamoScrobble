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

    @Test
    fun qaGateRejectsNoiseBadMbidsAndDuplicateRecs() {
        val (badNoise, _) = DynamoQaGate.verifyScrobble(
            ListenPayload(1_700_000_000L, "Adwizz", "Advertisement", "", 0L)
        )
        assertTrue(!badNoise)

        val (badMbid, _) = DynamoQaGate.verifyScrobble(
            ListenPayload(1_700_000_000L, "Caspian", "Moksha", "", 300_000L, recordingMbid = "not-a-uuid")
        )
        assertTrue(!badMbid)

        val (validOk, _) = DynamoQaGate.verifyScrobble(
            ListenPayload(1_700_000_000L, "Caspian", "Moksha", "The Four Trees", 300_000L)
        )
        assertTrue(validOk)

        val picks = listOf(
            DiscoveryPick("Foo Fighters", "Everlong", "", "Lateral", "Trend: Rock & Alt"),
            DiscoveryPick("Foo Fighters", "Everlong", "", "Lateral", "Duplicate"),
            DiscoveryPick("Nickelback", "Never Again", "", "Lateral", "Played recently"),
            DiscoveryPick("Miles Davis", "So What", "", "Rediscover", "Played 5x before - untouched 90+ days"),
        )
        val (verified, rejected) = DynamoQaGate.verifyRecommendations(
            picks,
            recentPlayedKeys = setOf(TrackNormalizer.buildKey("Nickelback", "Never Again")),
        )
        assertEquals(2, verified.size)
        assertEquals(2, rejected)
    }
}
