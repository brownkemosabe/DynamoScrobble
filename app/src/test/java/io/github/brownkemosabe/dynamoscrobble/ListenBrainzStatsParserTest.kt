package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Parser tests use the documented payload shapes only. No account owner data is ever required or embedded.
 */
class ListenBrainzStatsParserTest {

    @Test
    fun listenCountComesFromPayloadCount() {
        assertEquals(12_345L, ListenBrainzStats.parseListenCount("""{"payload":{"count":12345}}"""))
        assertNull(ListenBrainzStats.parseListenCount("""{"payload":{}}"""))
        assertNull(ListenBrainzStats.parseListenCount("not json"))
    }

    @Test
    fun topArtistsAreRankedAndNamed() {
        val json = """
            {"payload":{"artists":[
              {"artist_mbid":"aaaa","artist_name":"First Artist","listen_count":42},
              {"artist_mbid":"bbbb","artist_name":"Second Artist","listen_count":7},
              {"artist_mbid":"cccc","artist_name":"   ","listen_count":1}
            ]}}
        """.trimIndent()
        val artists = ListenBrainzStats.parseTopArtists(json)
        assertEquals(2, artists.size)
        assertEquals(LbTopArtist(1, "First Artist", 42), artists[0])
        assertEquals(LbTopArtist(2, "Second Artist", 7), artists[1])
    }

    @Test
    fun topRecordingsCarryTitleAndArtist() {
        val json = """{"payload":{"recordings":[{"track_name":"Song","artist_name":"Band","listen_count":9}]}}"""
        assertEquals(listOf(LbTopRecording(1, "Song", "Band", 9)), ListenBrainzStats.parseTopRecordings(json))
    }

    @Test
    fun topReleaseGroupsCarryTitleAndArtist() {
        val json = """{"payload":{"release_groups":[{"release_group_name":"Record","artist_name":"Band","listen_count":4}]}}"""
        assertEquals(
            listOf(LbTopReleaseGroup(1, "Record", "Band", 4)),
            ListenBrainzStats.parseTopReleaseGroups(json),
        )
    }

    @Test
    fun listeningActivityKeepsBuckets() {
        val json = """
            {"payload":{"listening_activity":[
              {"from_ts":1600000000,"to_ts":1600086400,"listen_count":5,"time_range":"2020-09-13"},
              {"from_ts":1600086400,"to_ts":1600172800,"listen_count":0,"time_range":"2020-09-14"}
            ]}}
        """.trimIndent()
        val buckets = ListenBrainzStats.parseListeningActivity(json)
        assertEquals(2, buckets.size)
        assertEquals(LbActivityBucket(1600000000, 1600086400, 5), buckets[0])
        assertEquals(0L, buckets[1].listens)
    }

    @Test
    fun malformedPayloadsGiveEmptyResultsPerEndpoint() {
        assertTrue(ListenBrainzStats.parseTopArtists("<html>").isEmpty())
        assertTrue(ListenBrainzStats.parseTopRecordings("{}").isEmpty())
        assertTrue(ListenBrainzStats.parseTopReleaseGroups("""{"payload":null}""").isEmpty())
        assertTrue(ListenBrainzStats.parseListeningActivity("[]").isEmpty())
    }

    @Test
    fun urlsArePublicAndCarryNoCredential() {
        val count = ListenBrainzStats.listenCountUrl("alice")
        val stats = ListenBrainzStats.statsUrl("artists", "alice")
        assertEquals("https://api.listenbrainz.org/1/user/alice/listen-count", count)
        assertEquals("https://api.listenbrainz.org/1/stats/user/alice/artists", stats)
        for (url in listOf(count, stats)) {
            val lower = url.lowercase()
            assertFalse(lower.contains("token"))
            assertFalse(lower.contains("authorization"))
            assertFalse(lower.contains("auth="))
        }
    }

    @Test
    fun usernamesAreEncodedIntoOnePathSegment() {
        assertEquals(
            "https://api.listenbrainz.org/1/user/a%20b%2Fc/listen-count",
            ListenBrainzStats.listenCountUrl("a b/c"),
        )
    }

    @Test
    fun cardTextIsGenericAndConsistent() {
        assertEquals("No plays yet", LbCardText.plays(0))
        assertEquals("1 play", LbCardText.plays(1))
        assertEquals("1,500 plays", LbCardText.plays(1_500))
        assertEquals("1,234 listens", LbCardText.online(LbStatsResult(listens = 1_234)))
        assertEquals("Offline", LbCardText.online(LbStatsResult(error = "Offline")))
        assertEquals("Updated 5 min ago", LbCardText.freshness(1_000L, 700L, null, fromCache = false))
        assertEquals("Cached 2 h ago", LbCardText.freshness(10_000L, 10_000L - 7_200L, null, fromCache = true))
        assertEquals("Offline", LbCardText.freshness(1_000L, 0L, "Offline", fromCache = false))
    }
}
