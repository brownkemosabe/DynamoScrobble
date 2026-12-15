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
            UserPillar(2, "Jazz", listOf("jazz"), 2),
            UserPillar(3, "Soul", listOf("soul"), 3),
            UserPillar(4, "Blues", listOf("blues"), 4),
        )
        val report = TrendsCalculator.compute(rows, emptyMap(), pillars)
        assertEquals(3, report.totalListens)
        assertEquals(2, report.uniqueArtists)
        assertEquals("Poweramp", report.players.first().name)
        assertEquals(2, report.players.first().count)
        assertEquals("Everlong", report.topTracks.first().title)
        assertEquals(2, report.topTracks.first().count)
        assertTrue(report.pillars.any { it.name == "Rock & Alt" && it.count == 2 })
        assertTrue(report.pillars.any { it.name == "Jazz" && it.count == 1 })
    }

    @Test
    fun trendsExcludesListenBrainzFromPlayersAndSegmentsSpotifyUri() {
        val rows = listOf(
            HistoryListenRow(1, "Poweramp", "Miles Davis", "So What", "", "miles davis", "so what", 300_000L, 1_700_000_000L, "", "", "", listOf("jazz"), "", "", false),
            HistoryListenRow(2, "ListenBrainz", "Bill Evans", "Peace Piece", "", "bill evans", "peace piece", 300_000L, 1_700_001_000L, "", "", "https://open.spotify.com/track/123", listOf("jazz"), "", "", false),
            HistoryListenRow(3, "ListenBrainz", "Otis Redding", "Try a Little Tenderness", "", "otis redding", "try a little tenderness", 200_000L, 1_700_002_000L, "", "", "", listOf("soul"), "", "", false),
            HistoryListenRow(4, "Last.fm", "B.B. King", "The Thrill Is Gone", "", "bb king", "the thrill is gone", 250_000L, 1_700_003_000L, "", "", "", listOf("blues"), "", "", false),
        )
        val pillars = listOf(
            UserPillar(1, "Jazz", listOf("jazz"), 1),
            UserPillar(2, "Soul", listOf("soul"), 2),
            UserPillar(3, "Blues", listOf("blues"), 3),
        )
        val report = TrendsCalculator.compute(rows, emptyMap(), pillars)
        // Only Poweramp (1) and Spotify-URI-attributed ListenBrainz row (1) appear in Players -> 50/50 split.
        assertEquals(setOf("Poweramp", "Spotify"), report.players.map { it.name }.toSet())
        assertTrue(report.players.none { it.name == "ListenBrainz" || it.name == "Last.fm" })
        assertEquals(50, report.players.first { it.name == "Poweramp" }.percent)
        assertEquals(50, report.players.first { it.name == "Spotify" }.percent)
        // Jazz, Soul, Blues remain distinct in Music Mix
        assertTrue(report.pillars.any { it.name == "Jazz" && it.count == 2 })
        assertTrue(report.pillars.any { it.name == "Soul" && it.count == 1 })
        assertTrue(report.pillars.any { it.name == "Blues" && it.count == 1 })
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

    @Test
    fun lastFmRecentTracksParserHandlesRateLimitsAndSkipsNowPlaying() {
        val rl = LastFmClient.parseRecentTracksJson(200, """{"error":29,"message":"Rate limit exceeded"}""")
        assertTrue(rl.rateLimited)
        assertEquals("Rate limit exceeded", rl.errorMessage)

        val http429 = LastFmClient.parseRecentTracksJson(429, "")
        assertTrue(http429.rateLimited)

        val ok = LastFmClient.parseRecentTracksJson(
            200,
            """
            {
              "recenttracks": {
                "@attr": {"totalPages": "4"},
                "track": [
                  {"@attr": {"nowplaying": "true"}, "name": "Live Song", "artist": {"#text": "Bill Evans"}},
                  {"name": "Blue in Green", "artist": {"#text": "Miles Davis"}, "album": {"#text": "Kind of Blue"}, "date": {"uts": "1735700000"}, "mbid": "abc"}
                ]
              }
            }
            """.trimIndent()
        )
        assertTrue(!ok.rateLimited)
        assertEquals(4, ok.totalPages)
        assertEquals(1, ok.rows.size)
        assertEquals("Miles Davis", ok.rows.first().artist)
        assertEquals("Blue in Green", ok.rows.first().title)
        assertEquals(1735700000L, ok.rows.first().listenedAt)
    }

    @Test
    fun splitGenresAndStylesNeverMixesBroadGenresWithSubStyles() {
        val (genres, styles) = TagEnrichmentEngine.splitGenresAndStyles(
            listOf("Jazz", "Modal Jazz", "Post-Bop", "Progressive Rock", "Rock", "vinyl", "1970s")
        )
        assertEquals(listOf("Jazz", "Rock"), genres)
        assertEquals(listOf("Modal Jazz", "Post-Bop", "Progressive Rock"), styles)
        assertTrue(genres.none { it in styles })
    }

    @Test
    fun seedParsersExtractDriveCatalogAndSpotifyFollowedArtists() {
        val driveEntries = CatalogSeedRepository.parseKemosabeDriveSeedJson(
            """{"pillars":{"Progressive Rock":{"Pink Floyd":["1973 - The Dark Side of the Moon"]},"Soul":{"Bill Withers":["1971 - Just As I Am"]}}}""",
            1735700000L,
        )
        assertEquals(2, driveEntries.size)
        val pf = driveEntries.first { it.displayArtist == "Pink Floyd" }
        assertEquals(listOf("Rock"), pf.genres)
        assertEquals(listOf("Progressive Rock"), pf.styles)
        assertEquals("DRIVE", pf.sourceMask)

        val spotifyFollow = CatalogSeedRepository.parseSpotifyFollowOrLibraryJson(
            """{"following":["Bill Evans","Pharoah Sanders"],"artists":["Shirley Brown"]}""",
            1735700000L,
        )
        assertEquals(3, spotifyFollow.size)
        assertTrue(spotifyFollow.all { it.sourceMask == "SPOTIFY" })
    }

    @Test
    fun zeroKeyParsersExtractArtworkRelatedArtistsCollaboratorsRecentReleasesAndHistory() {
        val dzPic = ArtworkRepository.parseDeezerArtistPicJson(
            """{"data":[{"id":2060,"name":"Bill Evans","picture_medium":"https:\/\/cdn.example\/evans.jpg"}]}""",
            "Bill Evans",
        )
        assertEquals("https://cdn.example/evans.jpg", dzPic?.imageUrl)

        val itunesArt = ArtworkRepository.parseItunesAlbumJson(
            """{"results":[{"artistName":"Bill Evans","collectionName":"You Must Believe in Spring","releaseDate":"1981-01-01T08:00:00Z","primaryGenreName":"Jazz","artworkUrl100":"https://img.example/100x100bb.jpg"}]}""",
            "Bill Evans",
            "You Must Believe in Spring",
        )
        assertEquals("https://img.example/300x300bb.jpg", itunesArt?.imageUrl)
        assertEquals(1981, itunesArt?.year)

        val rel = DiscoveryEngine.parseDeezerRelatedJson(
            """{"data":[{"name":"Chet Baker","picture_medium":"https:\/\/cdn\/baker.jpg"}]}""",
            "Bill Evans",
        )
        assertEquals(1, rel.size)
        assertEquals("artist", rel.first().entityType)

        val mbRels = DiscoveryEngine.parseMusicBrainzArtistRelsJson(
            """{"relations":[{"type":"member of band","artist":{"name":"Scott LaFaro"}}]}""",
            "Bill Evans",
        )
        assertEquals("Scott LaFaro", mbRels.first().artist)

        val fresh = DiscoveryEngine.parseItunesRecentAlbumsJson(
            """{"results":[{"artistName":"Aaron Frazer","collectionName":"Into The Blue","releaseDate":"2024-06-28T07:00:00Z","primaryGenreName":"Soul","artworkUrl100":"https://img/100x100bb.jpg"}]}""",
            "Aaron Frazer",
            minYear = 2024,
        )
        assertEquals("Into The Blue", fresh.first().album)
        assertEquals("2024", fresh.first().year)

        val wiki = DiscoveryEngine.filterWikipediaOnThisDayMusicJson(
            """{
              "births":[
                {"year":1929,"text":"Bill Evans, American jazz pianist","pages":[{"normalizedtitle":"Bill Evans","description":"American jazz pianist","thumbnail":{"source":"https://wiki/evans.jpg"}}]},
                {"year":1837,"text":"Chicago becomes an incorporated city in Illinois","pages":[{"normalizedtitle":"Chicago","description":"city in Illinois"}]},
                {"year":1970,"text":"Random Politician, Member of Parliament","pages":[{"normalizedtitle":"Random Politician","description":"politician"}]}
              ]
            }""",
            mmDd = "08-16",
            artistNamesLower = setOf("bill evans", "chicago", "america"),
            genreHintsLower = setOf("jazz"),
            nowSec = 1735700000L,
        )
        assertEquals(1, wiki.size)
        assertEquals("Bill Evans", wiki.first().artist)
        assertEquals("https://wiki/evans.jpg", wiki.first().imageUrl)
    }
}
