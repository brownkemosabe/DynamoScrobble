package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BandcampRecsTest {
    @Test fun validatesOnlyDirectBandcampSubdomainUrls() {
        assertTrue(BandcampRecs.isBandcampUrl("https://some-label.bandcamp.com/"))
        assertTrue(BandcampRecs.isBandcampUrl("https://some-label.bandcamp.com"))
        assertTrue(BandcampRecs.isBandcampUrl("https://some-label.bandcamp.com/album/quiet-one"))
        assertTrue(BandcampRecs.isBandcampUrl("https://some-label.bandcamp.com/track/opening-cut"))

        assertFalse(BandcampRecs.isBandcampUrl("http://some-label.bandcamp.com/album/quiet-one"))
        assertFalse(BandcampRecs.isBandcampUrl("https://bandcamp.com/search?q=jazz"))
        assertFalse(BandcampRecs.isBandcampUrl("https://bandcamp.com/discover/ambient"))
        assertFalse(BandcampRecs.isBandcampUrl("https://www.bandcamp.com/"))
        assertFalse(BandcampRecs.isBandcampUrl("https://daily.bandcamp.com/"))
        assertFalse(BandcampRecs.isBandcampUrl("https://some-label.bandcamp.com/api/tralbum"))
        assertFalse(BandcampRecs.isBandcampUrl("https://some-label.bandcamp.com/album/quiet-one?ref=x"))
        assertFalse(BandcampRecs.isBandcampUrl("https://evil.example/some-label.bandcamp.com/album/x"))
        assertFalse(BandcampRecs.isBandcampUrl("https://user:pass@some-label.bandcamp.com/"))
        assertFalse(BandcampRecs.isBandcampUrl("https://some-label.bandcamp.com:8443/album/x"))
        assertFalse(BandcampRecs.isBandcampUrl("https://some-label.bandcamp.com/album/../secret"))
        assertFalse(BandcampRecs.isBandcampUrl(""))
    }

    @Test fun extractsBestActiveBandcampUrlFromMusicBrainzRelations() {
        val json = """
            {
              "relations": [
                {"ended": true, "url": {"resource": "https://old-label.bandcamp.com/album/ended"}},
                {"ended": false, "url": {"resource": "https://bandcamp.com/search?q=ignored"}},
                {"ended": false, "url": {"resource": "https://artist.bandcamp.com/"}},
                {"ended": false, "url": {"resource": "https://artist.bandcamp.com/album/live-session/"}},
                {"ended": false, "url": {"resource": "https://artist.bandcamp.com/track/single"}}
              ]
            }
        """.trimIndent()
        assertEquals("https://artist.bandcamp.com/album/live-session", BandcampRecs.extractBandcampUrl(json))
        assertNull(BandcampRecs.extractBandcampUrl("""{"relations":[{"ended":true,"url":{"resource":"https://a.bandcamp.com/"}}]}"""))
        assertNull(BandcampRecs.extractBandcampUrl("not json"))
        assertNull(BandcampRecs.extractBandcampUrl(""))
    }

    @Test fun extractsGenresOrderedByVoteCount() {
        val json = """{"tags":[{"name":"rock","count":1},{"name":"modal jazz","count":9},{"name":"jazz","count":5}]}"""
        val genres = BandcampRecs.extractGenres(json)
        assertTrue(genres.isNotEmpty())
        assertEquals("Jazz", genres.first())
        assertEquals(listOf("Hip-hop"), BandcampRecs.extractGenres("""{"tags":[{"name":"hip-hop","count":9}]}"""))
        assertTrue(BandcampRecs.extractGenres("bad").isEmpty())
    }

    @Test fun buildsSafeGenreDiscoverAndSearchUrls() {
        assertEquals("post-rock", BandcampRecs.tagSlug("Post Rock"))
        assertEquals("r-b-soul", BandcampRecs.tagSlug("R&B"))
        assertEquals("r-b-soul", BandcampRecs.tagSlug("Soul & R&B"))
        assertEquals("soundtrack", BandcampRecs.tagSlug("Film & Stage"))
        assertEquals("https://bandcamp.com/discover/modal-jazz", BandcampRecs.discoverGenreUrl("Modal Jazz"))
        assertEquals("https://bandcamp.com/discover/r-b-soul", BandcampRecs.discoverGenreUrl("Soul & R&B"))
        assertEquals("https://bandcamp.com/discover/soundtrack", BandcampRecs.discoverGenreUrl("Film & Stage"))
        assertNull(BandcampRecs.discoverGenreUrl("   "))
        assertNull(BandcampRecs.discoverGenreUrl("!!!"))
        assertNull(BandcampRecs.discoverGenreUrl("a".repeat(61)))
        assertEquals("https://bandcamp.com/search?q=Kiasmos+Blurred", BandcampRecs.searchUrl("Kiasmos Blurred"))
    }

    @Test fun seedPlanPrioritizesBandcampScrobblesAndFallsBackCleanly() {
        val stats = listOf(
            ArtistStat("alpha", "Alpha Quartet", 20, 10, 5, 1_000_000L, 1_700_000_000L),
            ArtistStat("unknown artist", "Unknown Artist", 50, 50, 50, 1_000_000L, 1_700_000_000L),
            ArtistStat("beta", "Beta Trio", 12, 8, 8, 1_000_000L, 1_700_000_000L),
        )
        val plan = BandcampRecs.seedPlan(
            artistStats = stats,
            bandcampArtists = listOf("Beta Trio", "Various Artists"),
            genreTags = listOf("Unclassified", "Post-Rock", "post rock", "Ambient"),
            daySeed = 3L,
        )
        assertEquals(listOf("Beta Trio"), plan.bandcampArtists)
        assertEquals(listOf("Alpha Quartet"), plan.fallbackArtists)
        assertEquals(listOf("Post-Rock", "Ambient"), plan.genres)

        val emptyPlan = BandcampRecs.seedPlan(emptyList(), emptyList(), emptyList(), daySeed = 0L)
        assertTrue(emptyPlan.bandcampArtists.isEmpty())
        assertTrue(emptyPlan.fallbackArtists.isEmpty())
        assertEquals(1, emptyPlan.genres.size)
    }

    @Test fun parsesMusicBrainzTagCandidatesAndRejectsKnownOrWeakMatches() {
        val json = """
            {
              "artists": [
                {"id":"11111111-1111-1111-1111-111111111111","score":95,"name":"Known Band"},
                {"id":"22222222-2222-2222-2222-222222222222","score":60,"name":"Low Score Band"},
                {"id":"33333333-3333-3333-3333-333333333333","score":90,"name":"Unknown Artist"},
                {"id":"44444444-4444-4444-4444-444444444444","score":88,"name":"Fresh Band"},
                {"id":"55555555-5555-5555-5555-555555555555","score":85,"name":"Fresh Band"},
                {"id":"short","score":99,"name":"Bad Id Band"}
              ]
            }
        """.trimIndent()
        val parsed = BandcampRecs.parseMusicBrainzArtists(
            json = json,
            knownArtistKeys = setOf(ArtistNovelty.key("Known Band")),
            genre = "ambient",
            reason = "Independent ambient on Bandcamp",
        )
        assertEquals(listOf("Fresh Band"), parsed.map { it.name })
        assertTrue(BandcampRecs.parseMusicBrainzArtists("bad", emptySet(), "ambient", "r").isEmpty())
    }

    @Test fun buildPickRejectsInvalidUrlOrPlaceholderArtist() {
        val ok = BandcampRecs.buildPick(
            artist = "Quiet Trio",
            url = "https://quiettrio.bandcamp.com/",
            reason = "Independent jazz on Bandcamp",
            genres = listOf("Jazz"),
        )
        assertNotNull(ok)
        assertEquals(BandcampRecs.LANE, ok!!.lane)
        assertEquals("https://quiettrio.bandcamp.com/", ok.sourceUrl)

        assertNull(BandcampRecs.buildPick("Quiet Trio", "https://evil.example/", "r", listOf("Jazz")))
        assertNull(BandcampRecs.buildPick("Unknown Artist", "https://quiettrio.bandcamp.com/", "r", listOf("Jazz")))
        assertNull(BandcampRecs.buildPick("Quiet Trio", "https://bandcamp.com/search?q=x", "r", listOf("Jazz")))
    }

    @Test fun queryBuildersEscapeQuotesAndValidateMbids() {
        val q = BandcampRecs.artistTagSearchUrl("post\"rock (live)")
        assertNotNull(q)
        assertTrue(q!!.startsWith("https://musicbrainz.org/ws/2/artist?query="))
        assertFalse(q.contains("post\"rock"))
        assertEquals(
            "https://musicbrainz.org/ws/2/artist?query=tag%3A%22r%26b%22&limit=12&fmt=json",
            BandcampRecs.artistTagSearchUrl("Soul & R&B"),
        )
        assertEquals(
            "https://musicbrainz.org/ws/2/artist?query=tag%3A%22soundtrack%22&limit=12&fmt=json",
            BandcampRecs.artistTagSearchUrl("Film & Stage"),
        )
        assertEquals(
            "https://musicbrainz.org/ws/2/artist?query=tag%3A%22folk+rock%22+AND+begin%3A%5B2008+TO+*%5D&limit=25&fmt=json",
            BandcampRecs.artistTagSearchUrl("Folk Rock", limit = 25, recentOnly = true),
        )
        assertNull(BandcampRecs.artistTagSearchUrl("   "))
        assertNull(BandcampRecs.artistUrlRelsUrl("not-an-mbid"))
        assertEquals(
            "https://musicbrainz.org/ws/2/artist/11111111-1111-1111-1111-111111111111?inc=url-rels+tags&fmt=json",
            BandcampRecs.artistUrlRelsUrl("11111111-1111-1111-1111-111111111111"),
        )
    }

    @Test fun qaGatePreservesBandcampCardAlongsideOtherLaneButDedupesWithinLane() {
        val picks = listOf(
            DiscoveryPick("Quiet Trio", "Quiet Trio", "", "Recommended Artists", "Similar artist", entityType = "artist"),
            DiscoveryPick("Quiet Trio", "Quiet Trio", "", "Builds On", "Duplicate outside Bandcamp", entityType = "artist"),
            DiscoveryPick("Quiet Trio", "Quiet Trio", "", BandcampRecs.LANE, "On Bandcamp", entityType = "artist", sourceUrl = "https://quiettrio.bandcamp.com/"),
            DiscoveryPick("Quiet Trio", "Quiet Trio", "", BandcampRecs.LANE, "Duplicate inside Bandcamp", entityType = "artist", sourceUrl = "https://quiettrio.bandcamp.com/album/a"),
        )
        val (verified, rejected) = DynamoQaGate.verifyRecommendations(picks, emptySet())
        assertEquals(listOf("Recommended Artists", BandcampRecs.LANE), verified.map { it.lane })
        assertEquals(2, rejected)
    }
}
