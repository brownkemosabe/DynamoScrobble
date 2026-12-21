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

    @Test
    fun qaRegressionsV0427() {
        // 1 of 102 plays must not show as 0%.
        assertEquals(1, TrendsCalculator.pctOf(1, 102))
        assertEquals(0, TrendsCalculator.pctOf(0, 102))
        assertEquals(62, TrendsCalculator.pctOf(63, 102))
        // iTunes: an album by the right artist must not stand in for a different, unmatched album.
        val wrong = ArtworkRepository.parseItunesAlbumJson(
            """{"results":[{"artistName":"Pink Floyd","collectionName":"The Wall","artworkUrl100":"https://img.example/100x100bb.jpg"}]}""",
            "Pink Floyd", "Dogs (early version rough mix)",
        )
        assertEquals(null, wrong)
        // Discogs: skip a result by another artist.
        val dg = ArtworkRepository.parseDiscogsCoverJson(
            """{"results":[{"title":"Freddie Hubbard - Out To Lunch","cover_image":"https://img.example/hubbard.jpg"},{"title":"Eric Dolphy - Out To Lunch!","cover_image":"https://img.example/dolphy.jpg"}]}""",
            "Eric Dolphy", "Out To Lunch!",
        )
        assertEquals("https://img.example/dolphy.jpg", dg?.imageUrl)
        assertEquals("", cleanFormatInfo("Vinyl, LP, Album"))
        assertEquals("Reissue • Remastered", cleanFormatInfo("Vinyl, LP, Album, Reissue, Remastered"))
    }

    // ---- Invariants: rules that must hold for the whole app, not single bugs ----

    @Test
    fun artworkGateRejectsWrongArtistAndWrongAlbumForEveryProvider() {
        val m = ArtworkRepository.Companion::candidateMatches
        assertTrue(m("Eric Dolphy", "Out To Lunch!", "Eric Dolphy", "Out to Lunch", ""))
        assertTrue(!m("Eric Dolphy", "Out To Lunch!", "Freddie Hubbard", "Out To Lunch", ""))
        assertTrue(!m("Pink Floyd", "Dogs (early version rough mix)", "Pink Floyd", "The Wall", ""))
        assertTrue(!m("Pink Floyd", "Animals", "", "", ""))
        assertTrue(m("Bill Evans", "Waltz for Debby", "Bill Evans Trio", "Waltz For Debby", ""))
    }

    @Test
    fun headlineGenresIsOneDefinitionForCardAndPalette() {
        fun rep(pillars: List<CountShare>, genres: List<CountShare>) = TrendsReport(
            totalListens = 10, totalHours = 1.0, uniqueArtists = 3, uniqueTracks = 3, pillars = pillars, themes = emptyList(),
            genres = genres, players = emptyList(), topArtists = emptyList(), topTracks = emptyList(), peakHour = null,
        )
        val r = rep(listOf(CountShare("Jazz", 5, 50), CountShare("Unclassified", 3, 30)), listOf(CountShare("Funk", 6, 60)))
        assertEquals(listOf("Jazz"), TrendsCalculator.headlineGenres(r, setOf("Jazz", "Rock")).map { it.name })
        // No pillars: fall back to genres, never to nothing.
        val r2 = rep(emptyList(), listOf(CountShare("Funk", 6, 60), CountShare("Other", 1, 10)))
        assertEquals(listOf("Funk"), TrendsCalculator.headlineGenres(r2).map { it.name })
    }

    @Test
    fun noRawPluralHacksInUserFacingStrings() {
        val xml = java.io.File("src/main/res/values/strings.xml").readText()
        val bad = Regex(">[^<]*\\w\\(s\\)[^<]*<").findAll(xml).map { it.value }.toList()
        assertTrue("Use a real plural, not \"(s)\": $bad", bad.isEmpty())
    }

    @Test
    fun listenDedupIsOneRuleForEveryFeed() {
        fun row(id: Long, src: String, at: Long) =
            HistoryListenRow(id, src, "Marlena Shaw", "Feel Like Makin' Love", "", "marlena shaw", "feel like makin love", 200_000L, at, "", "", "", emptyList(), "", "", false)
        val base = row(1, "Poweramp", 1_000L)
        assertTrue(ListenDedup.isDuplicate(base, row(2, "Poweramp", 1_060L)))      // same source, 60 s
        assertTrue(ListenDedup.isDuplicate(base, row(3, "Spotify", 1_400L)))       // other source, 400 s
        assertTrue(!ListenDedup.isDuplicate(base, row(4, "Poweramp", 1_400L)))     // same source, 400 s: a real replay
    }

    @Test
    fun sourceLabelsNeverShowRawDomains() {
        assertEquals("Spotify", TrendsCalculator.formatPlayerDisplay("spotify.com"))
        assertEquals("ListenBrainz", TrendsCalculator.formatPlayerDisplay(""))
        assertEquals("Poweramp", TrendsCalculator.formatPlayerDisplay("Poweramp"))
    }

    // ---- Recommendation curation ----

    @Test
    fun consensusRanksAgreementAboveASingleSourceWinner() {
        fun c(n: String, src: String, r: Int, size: Int = 10) = SimilarCandidate(n, src, r, size)
        val merged = SimilarArtistConsensus.merge(
            listOf(
                c("Solo Pick", "ListenBrainz", 0), c("Agreed Pick", "ListenBrainz", 3),
                c("Agreed Pick", "Music Map", 2), c("Agreed Pick", "Last.fm", 5),
                c("Bill Evans", "Deezer", 0), // the seed itself must never be recommended back
                c("Already Known", "ListenBrainz", 1),
            ),
            seed = "Bill Evans", exclude = setOf(TrackNormalizer.normalizeArtist("Already Known")),
        )
        assertEquals(listOf("Agreed Pick", "Solo Pick"), merged.map { it.name })
        assertEquals(listOf("Last.fm", "ListenBrainz"), merged.first().sources) // Music Map is off until its operator confirms
    }

    @Test
    fun musicMapParserRejectsPagesAboutADifferentArtist() {
        val html = """<a href="x" class="S" id="s0">Bill Evans</a><a id="s2" href="y">Ahmad Jamal</a><a id="s1" href="z">Oscar Peterson</a><a id="s3">Tom &amp; Jerry</a>"""
        assertEquals(listOf("Oscar Peterson", "Ahmad Jamal", "Tom & Jerry"), MusicMapParser.parse(html, "Bill Evans"))
        assertEquals(emptyList<String>(), MusicMapParser.parse(html, "Someone Else"))
        assertEquals(emptyList<String>(), MusicMapParser.parse("<html>nothing</html>", "Bill Evans"))
    }

    @Test
    fun sonicVetDropsFarCandidatesButNotUnknownOnes() {
        val trio = EnaoCoord(0.15, 0.36, "Jazz & Soul")
        assertTrue(RecommendationVet.sonicOk(trio, EnaoCoord(0.19, 0.44, "Jazz & Soul")))   // hard bop: near
        assertTrue(!RecommendationVet.sonicOk(trio, EnaoCoord(0.82, 0.64, "Electronic")))    // electronic: far
        assertTrue(RecommendationVet.sonicOk(trio, null))                                    // unknown is not evidence against
    }

    @Test
    fun diversifyAndShuffleBehave() {
        val ranked = listOf("b1", "b2", "b3", "b4", "e1", "m1").map { it to it.take(1) }
        val picked = Diversify.byBucket(ranked, { it.second }, limit = 4)
        assertEquals(4, picked.size)
        assertTrue(picked.count { it.second == "b" } <= 2)
        assertEquals((1..5).toList(), ThrowbackPicker.pick((1..40).toList(), 0L))
        val shuffled = ThrowbackPicker.pick((1..40).toList(), 42L)
        assertEquals(5, shuffled.size)
        assertTrue(shuffled.all { it in 1..ThrowbackPicker.POOL })
        assertEquals(shuffled, ThrowbackPicker.pick((1..40).toList(), 42L)) // same seed, same result
    }

    @Test
    fun todayInHistoryKeepsMusicAndDropsCyclistsClimbersAndAtrocities() {
        fun entry(year: Int, text: String, title: String, desc: String) =
            """{"text":"$text","year":$year,"pages":[{"normalizedtitle":"$title","description":"$desc"}]}"""
        val json = """{"births":[
            ${entry(1977, "Arnaud Tournant, French track cyclist", "Arnaud Tournant", "French track cyclist")},
            ${entry(1930, "Sam Most, American flute player", "Sam Most", "American jazz flautist and saxophonist")},
            ${entry(1929, "Joe Brown, British climber", "Joe Brown (climber)", "English rock climber")}],
          "events":[
            ${entry(1955, "Kangchenjunga is first climbed by Joe Brown and George Band", "Kangchenjunga", "Mountain on the Nepal-India border")},
            ${entry(1991, "A tragedy in Richardson, Texas inspired the Pearl Jam song Jeremy suicide", "Richardson, Texas", "City in Texas")},
            ${entry(1933, "The cartoon Three Little Pigs premieres, featuring the hit song Who's Afraid of the Big Bad Wolf?", "The Walt Disney Company", "American media conglomerate")}],
          "deaths":[], "selected":[]}"""
        val out = DiscoveryEngine.filterWikipediaOnThisDayMusicJson(json, "12-16", emptySet(), emptySet(), 0L, 10)
        val titles = out.map { it.title }
        assertTrue(titles.toString(), "Sam Most" in titles)
        assertTrue(titles.toString(), titles.none { it.contains("Tournant") || it.contains("Joe Brown") || it.contains("Kangchenjunga") || it.contains("Richardson") })
        assertTrue(MusicRelevance.isSensitiveEvent("A bomb explodes at an outdoor concert"))
        assertTrue(!MusicRelevance.isMusicEvent("George Band climbs a mountain", ""))
    }
}
