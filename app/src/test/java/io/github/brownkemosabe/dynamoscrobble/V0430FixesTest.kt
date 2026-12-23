package io.github.brownkemosabe.dynamoscrobble

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate

/** Review fixes for v0.430 (developer D1-D16 and music M1-M9). */
class V0430FixesTest {
    private fun source(name: String): String {
        val f = listOf(
            File("src/main/java/io/github/brownkemosabe/dynamoscrobble/$name"),
            File("app/src/main/java/io/github/brownkemosabe/dynamoscrobble/$name"),
        ).firstOrNull { it.exists() }
        assertNotNull("$name not found from ${File(".").absolutePath}", f)
        return f!!.readText()
    }

    private fun asset(name: String): String =
        listOf(File("src/main/assets/$name"), File("app/src/main/assets/$name")).first { it.exists() }.readText()

    private val artists = Canon.parseArtists(asset("canon_artists.json"))
    private val albums = Canon.parseAlbums(asset("canon_albums.json"))

    private fun pick(lane: String, n: Int = 0) = DiscoveryPick("A$n", "T$n", "", lane, "r")

    private fun ctx(
        date: String = "2026-12-17",
        scrobbles: Int = 0,
        topGenres: List<String> = emptyList(),
        plays: Map<String, Int> = emptyMap(),
        install: String = "install-A",
    ) = DailyContext(date, install, scrobbles, topGenres, plays, emptySet(), emptySet(), emptySet(), emptySet())

    // ---- D1: a failed or partial refresh never replaces good picks ----

    @Test fun refreshWithFailedLanesKeepsOldPicks() {
        val old = (1..20).map { pick("Recommended Artists", it) } + (1..4).map { pick("Today History", 100 + it) }
        // Only the history lane came back: every other lane failed.
        assertTrue(RefreshPolicy.isFailure((1..4).map { pick("Today History", it) }, old))
        // Fewer than half the previous picks.
        assertTrue(RefreshPolicy.isFailure((1..11).map { pick("Fresh", it) }, old))
        // Empty.
        assertTrue(RefreshPolicy.isFailure(emptyList(), old))
        // Half or more, with real lanes: accepted.
        assertFalse(RefreshPolicy.isFailure((1..12).map { pick("Fresh", it) }, old))
        assertFalse(RefreshPolicy.isFailure(old, old))
        // First run (nothing to keep): any non-history result is fine.
        assertFalse(RefreshPolicy.isFailure(listOf(pick("Builds On")), emptyList()))
    }

    // ---- D2: the daily card text fits or is absent ----

    @Test fun dailyBlurbFitsTheBudgetOrIsAbsent() {
        val two = "Miles Davis was an American trumpeter and bandleader. He was a leading figure in the history of jazz."
        val fit = DailyPicker.cardBlurb(two)
        assertTrue(fit.length <= DailyPicker.CARD_BLURB_CHARS)
        assertEquals(two, fit)
        assertFalse(fit.endsWith("...") || fit.endsWith("…"))
        // First sentence alone is longer than the budget: nothing, never half a sentence or filler.
        val long = "He was an American trumpeter, bandleader and composer who led several of the most influential groups in the history of jazz across five decades of recording and touring all over the world."
        assertEquals("", DailyPicker.cardBlurb(long))
        assertEquals("", DailyPicker.cardBlurb(""))
        // Never filler: the old fallback lines are gone.
        assertFalse(source("DailyPicks.kt").contains("album from"))
    }

    // ---- D4: exclusion data is not read through a capped row query ----

    @Test fun dailyExclusionsUseSqlTotals() {
        val src = source("DailyPicksStore.kt")
        assertFalse(src.contains("queryHistorySince(0"))
        assertTrue(src.contains("getArtistTasteStats(")) // one SQL GROUP BY over the whole library
        assertTrue(src.contains("getAlbumHistory()")) // one SQL GROUP BY, no row cap
        val eng = source("DiscoveryEngine.kt")
        val personal = eng.substring(eng.indexOf("private fun personalReleaseEvents"), eng.indexOf("private suspend fun <T> executeCancellable"))
        assertFalse(personal.contains("queryHistorySince"))
    }

    // ---- D7 and D16: cached history order, migration string ----

    @Test fun cachedHistoryIsReadBackInRankOrder() {
        assertTrue(DynamoDbHelper.HISTORY_EVENTS_SELECT_SQL.contains("ORDER BY rowid ASC"))
        assertTrue(DynamoDbHelper.HISTORY_EVENTS_SELECT_SQL.contains("FROM music_history_events"))
    }

    @Test fun migrationSixToSevenAddsTheGenreColumn() {
        assertTrue(DynamoDbHelper.MIGRATE_6_TO_7_SQL.startsWith("ALTER TABLE music_history_events ADD COLUMN genre"))
        assertTrue(source("DynamoDbHelper.kt").contains("if (oldVersion < 7)"))
    }

    // ---- D9: no "...." endings ----

    @Test fun asSentenceNeverAddsAFullStopAfterAnEllipsis() {
        assertEquals("He played on…", PickText.asSentence("He played on…"))
        assertEquals("He played on.", PickText.asSentence("He played on"))
        assertEquals("Done!", PickText.asSentence("Done!"))
        assertFalse(source("DiscoveryEngine.kt").contains("TextFix.shorten(\"\$prefix"))
    }

    // ---- D10: thread-safe cache ----

    @Test fun trendsCacheSurvivesConcurrentUse() = runBlocking {
        val c = TrendsCache<Int>()
        val jobs = (0 until 8).map { t ->
            async(kotlinx.coroutines.Dispatchers.Default) {
                repeat(2_000) { i ->
                    val key = TrendsCacheKey(i % 5, i, 1L, 1, 1, 0L)
                    c.put(key, t)
                    c.get(key)
                    if (i % 500 == 0) c.clear()
                }
            }
        }
        jobs.awaitAll()
        assertTrue(c.size <= 5)
    }

    // ---- D11: one monotonic clock, shared gates ----

    @Test fun rateGateUsesAMonotonicClockAndTheInjectedClockWins() = runBlocking {
        val src = source("RateGate.kt")
        assertTrue(src.contains("elapsedRealtime"))
        assertFalse(src.contains("currentTimeMillis"))
        // With a frozen clock the gate still spaces callers by its own interval (so it follows the clock it is given).
        val gate = RateGate(40L, clock = { 1_000L })
        val t0 = System.nanoTime()
        repeat(3) { gate.await() }
        val ms = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("took $ms ms", ms >= 70L)
    }

    @Test fun everyMusicBrainzAndDiscogsCallerUsesTheSharedGates() {
        assertTrue(source("ArtworkRepository.kt").contains("ServiceGates.MUSICBRAINZ.awaitBlocking()"))
        assertTrue(source("ArtworkRepository.kt").contains("ServiceGates.DISCOGS.awaitBlocking()"))
        assertTrue(source("TagEnrichmentEngine.kt").contains("ServiceGates.MUSICBRAINZ.await()"))
        assertTrue(source("DiveDeeperResolver.kt").contains("ServiceGates.MUSICBRAINZ.awaitBlocking()"))
        assertTrue(source("DiscogsClient.kt").contains("ServiceGates.DISCOGS"))
        assertTrue(source("DiscoveryEngine.kt").contains("ServiceGates.MUSICBRAINZ"))
        assertFalse(source("ArtworkRepository.kt").contains("mbLastCallMs"))
    }

    // ---- D12: dates come from the entry ----

    @Test fun sheetDateComesFromTheEntryNotToday() {
        assertEquals(12 to 17, PickText.monthDayOf("12-17"))
        assertEquals(0 to 0, PickText.monthDayOf(""))
        assertEquals(0 to 0, PickText.monthDayOf("13-40"))
        assertEquals("Born 1903", PickText.historySubtitle("1903 • Birthday: X, bandleader", "1903", 0, 0))
        assertEquals("Born 17 December 1903", PickText.historySubtitle("1903 • Birthday: X, bandleader", "1903", 12, 17))
        val ev = MusicHistoryEvent("12-17", "wiki9_births_1903|X", "X", "1903 • Birthday: X, bandleader", "history", "X", year = 1903)
        assertEquals("12-17", ev.toPick().eventDate)
    }

    // ---- D14: nothing that is not tied to today's date ----

    @Test fun curatedMilestonesAreGone() {
        val src = source("DiscoveryEngine.kt")
        assertFalse(src.contains("curatedMonthlyMilestones"))
        assertFalse(src.contains("ms_miles_1959"))
        assertFalse(src.contains("Album Milestone"))
        assertEquals("wiki9_", HistoryKinds.CURRENT_PREFIX)
        // Entries saved by older filters must be rebuilt, not shown.
        assertFalse(HistoryKinds.isCurrent("wiki8_events_1957|Boeing 707"))
        assertTrue(HistoryKinds.isCurrent("wiki9_events_1967|The Doors"))
    }

    // ---- D5: genre line fallback ----

    @Test fun artistGenreFallsBackFromTagsToTheBundledList() {
        val canon = mapOf("pharoah sanders" to "Jazz")
        assertEquals("Blues", ArtistGenre.resolve("B.B. King", { listOf("blues", "seen live") }, canon))
        assertEquals("Jazz", ArtistGenre.resolve("Pharoah Sanders", { null }, canon))
        assertEquals("", ArtistGenre.resolve("Unknown Band", { listOf("seen live") }, canon))
    }

    // ---- M1: tiers ----

    @Test fun smallLibrariesGetGatewayEntriesAndLargeOnesGetDeepCuts() {
        val tierOfArtist = artists.associate { it.name to it.tier }
        val tierOfAlbum = albums.associate { (it.artist + "|" + it.title) to it.tier }
        for (d in 0 until 60) {
            val date = LocalDate.parse("2026-01-01").plusDays(d.toLong()).toString()
            val small = DailyPicker.select(ctx(date = date, scrobbles = 50), artists, albums)
            assertEquals("gateway", tierOfArtist[small.artist.name])
            assertEquals("gateway", tierOfAlbum[small.album.artist + "|" + small.album.title])
            val large = DailyPicker.select(ctx(date = date, scrobbles = 5_000), artists, albums)
            assertEquals("deep", tierOfArtist[large.artist.name])
            assertEquals("deep", tierOfAlbum[large.album.artist + "|" + large.album.title])
        }
        assertTrue(artists.any { it.tier == "deep" } && artists.any { it.tier == "gateway" })
    }

    @Test fun gatewayIsTheLastResortForLargeLibraries() {
        val deepNames = artists.filter { it.tier == "deep" }.map { DailyPicker.artistKey(it.name) }
        val plays = deepNames.associateWith { 50 }
        val s = DailyPicker.select(ctx(scrobbles = 5_000, plays = plays), artists, albums)
        assertEquals("gateway", artists.first { it.name == s.artist.name }.tier)
    }

    @Test fun wildcardAndTasteReasonsReadLikeAnEditor() {
        assertEquals("A cornerstone of Jazz you may not have reached yet", DailyPicker.artistReason(DailyArtist("A", "Jazz")))
        assertEquals("A landmark Funk album you may not have heard", DailyPicker.albumReason(DailyAlbum("A", "B", 1970, "Funk")))
        assertEquals("Close to the Blues you play", DailyPicker.artistReason(DailyArtist("A", "Jazz", fromTaste = true, nearGenre = "Blues")))
        assertEquals("Close to the Blues you play", DailyPicker.albumReason(DailyAlbum("A", "B", 1970, "Funk", fromTaste = true, nearGenre = "Blues")))
        listOf(
            DailyPicker.artistReason(DailyArtist("A", "Jazz")), DailyPicker.albumReason(DailyAlbum("A", "B", 1970, "Funk")),
            DailyPicker.artistReason(DailyArtist("A", "")), DailyPicker.albumReason(DailyAlbum("A", "B", 1970, "")),
        ).forEach {
            assertFalse(it, it.contains("wildcard", ignoreCase = true))
            assertFalse(it, it.startsWith("Chosen for you"))
        }
    }

    // ---- M2: albums rule out only albums already played ----

    @Test fun familiarArtistsStillGetAlbumsButNotArtistOfTheDay() {
        assertEquals(10, DailyPicker.FAMILIAR_PLAYS)
        val miles = CanonAlbum("Miles Davis", "Kind of Blue", 1959, "Jazz")
        val other = CanonAlbum("Nina Simone", "Wild Is the Wind", 1966, "Jazz")
        val plays = mapOf(DailyPicker.artistKey("Miles Davis") to 500)
        var milesDays = 0
        for (d in 0 until 60) {
            val date = LocalDate.parse("2026-01-01").plusDays(d.toLong()).toString()
            if (DailyPicker.pickAlbum(ctx(date = date, plays = plays), listOf(miles, other), "Someone Else").title == "Kind of Blue") milesDays++
        }
        assertTrue("album by a familiar artist was excluded ($milesDays/60)", milesDays > 10)
        // Artist of the Day: 5 plays is still new, 10 is not.
        val a = CanonArtist("Bill Evans", "Jazz", "1950s")
        val b = CanonArtist("Art Blakey", "Jazz", "1950s")
        val artistPlays = mapOf(DailyPicker.artistKey("Bill Evans") to 5, DailyPicker.artistKey("Art Blakey") to 10)
        for (d in 0 until 20) {
            val date = LocalDate.parse("2026-01-01").plusDays(d.toLong()).toString()
            assertEquals("Bill Evans", DailyPicker.pickArtist(ctx(date = date, plays = artistPlays), listOf(a, b)).name)
        }
    }

    // ---- M3: no filler ----

    @Test fun noDescriptionMeansNoFillerText() {
        val sel = DailySelection("2026-12-17", DailyArtist("Miles Davis", "Jazz", "1950s"), DailyAlbum("Miles Davis", "Kind of Blue", 1959, "Jazz"))
        assertEquals("", DailyPicksStore.artistPick(sel).editorialDetail)
        assertEquals("", DailyPicksStore.albumPick(sel).editorialDetail)
        val src = source("DailyPicks.kt")
        assertFalse(src.contains("artist from the"))
        assertFalse(src.contains("FallbackLine"))
        // Two whole sentences at most, never half a sentence.
        val extract = "Kind of Blue is a studio album by Miles Davis. It was recorded in 1959. It is widely praised. More text follows"
        assertEquals("Kind of Blue is a studio album by Miles Davis. It was recorded in 1959.", DailyEnrichment.blurbFrom(extract, 360))
    }

    // ---- M4: genres ----

    @Test fun neighbourMapIsSymmetricAndHasTheNewLinks() {
        for ((g, ns) in GenreVocab.ADJACENT) for (n in ns) assertTrue("$g -> $n not mirrored", g in GenreVocab.ADJACENT[n].orEmpty())
        val links = listOf(
            "Jazz" to "Hip-hop", "Jazz" to "Electronic", "Jazz" to "Rock", "Folk" to "Pop",
            "Country" to "Pop", "Blues" to "Funk", "Funk" to "Rock",
        )
        for ((a, b) in links) assertTrue("$a <-> $b", b in GenreVocab.ADJACENT[a].orEmpty() && a in GenreVocab.ADJACENT[b].orEmpty())
        assertFalse(GenreVocab.UNIVERSAL.contains("Musicals & Film"))
        assertTrue(GenreVocab.UNIVERSAL.contains("Film & Stage"))
    }

    @Test fun newGenreRulesAndOrder() {
        assertEquals("Funk", GenreVocab.infer("American disco singer"))
        assertEquals("Rock", GenreVocab.infer("English new wave band"))
        assertEquals("Electronic", GenreVocab.infer("British ambient musician"))
        assertEquals("Reggae", GenreVocab.infer("Jamaican dub producer"))
        assertEquals("Soul & R&B", GenreVocab.infer("American doo-wop group"))
        assertEquals("Film & Stage", GenreVocab.infer("Indian playback singer"))
        assertEquals("Film & Stage", GenreVocab.infer("Bollywood actor and singer"))
        assertEquals("World", GenreVocab.infer("Punjabi bhangra singer"))
        assertEquals("Rock", GenreVocab.infer("English shoegaze band"))
        assertEquals("Rock", GenreVocab.infer("American indie rock band"))
        assertEquals("Rock", GenreVocab.infer("American dream pop duo"))
        assertEquals("Rock", GenreVocab.infer("American hardcore punk band"))
        assertEquals("Jazz", GenreVocab.infer("American jazz and blues singer"))
        assertEquals("Jazz", GenreVocab.infer("American blues and jazz pianist"))
        assertEquals("Jazz", GenreVocab.infer("American jazz bandleader"))
        assertEquals("", GenreVocab.infer("English bandleader"))
        assertEquals("", GenreVocab.infer("American swing bandleader"))
        assertEquals("Rock", GenreVocab.fromTag("shoegaze"))
        assertEquals("Funk", GenreVocab.fromTag("Disco"))
    }

    // ---- M5: history ranking and labels ----

    private fun feed(vararg events: String) = """{"events":[${events.joinToString(",")}]}"""

    private fun ev(year: Int, text: String, title: String, desc: String) =
        """{"year":$year,"text":"$text","pages":[{"normalizedtitle":"$title","description":"$desc"}]}"""

    @Test fun onlyRoundAnniversariesRankHigher() {
        val json = feed(
            ev(1979, "The band releases the album Alpha", "Alpha", "1979 album by Band"),
            ev(1976, "The band releases the album Beta", "Beta", "1976 album by Band"),
            ev(1991, "The band releases the album Gamma", "Gamma", "1991 album by Band"),
        )
        val out = DiscoveryEngine.filterWikipediaOnThisDayMusicJson(json, "12-17", emptySet(), emptySet(), 0L, limit = 8, curYear = 2026)
        // 50 years ago (a multiple of 25) beats 35 (a multiple of 5), which beats 47 (no round number).
        assertEquals(listOf("Beta", "Gamma", "Alpha"), out.map { it.title })
        assertEquals("Released 50 years ago", Regex("^1976 \u2022 ([^:]+):").find(out.first().subtitle)!!.groupValues[1])
    }

    @Test fun labelsAreEnglishNotJargon() {
        val json = feed(
            ev(1822, "The first performance of Schubert's Unfinished symphony", "Symphony No. 8", "Symphony by Franz Schubert"),
            ev(1955, "A famous concert is held in Memphis", "Concert", "live music concert"),
            ev(1973, "Pink Floyd released the album The Dark Side of the Moon", "The Dark Side of the Moon", "1973 studio album by Pink Floyd"),
            ev(1940, "Billboard publishes its first chart of the year", "Billboard", "American music magazine"),
        )
        val out = DiscoveryEngine.filterWikipediaOnThisDayMusicJson(json, "12-17", emptySet(), emptySet(), 0L, limit = 8, curYear = 2026)
        fun label(title: String) = Regex("^\\d{4} • ([^:]+):").find(out.first { it.title == title }.subtitle)!!.groupValues[1]
        assertTrue(out.none { it.title == "Symphony No. 8" })
        assertTrue(out.none { it.title == "Billboard" })
        assertEquals("Live Concert", label("Concert"))
        assertEquals("Released 53 years ago", label("The Dark Side of the Moon"))
        out.forEach {
            assertFalse(it.subtitle, it.subtitle.contains("Historic Moment") || it.subtitle.contains("On This Day") || Regex("\\d+y Album").containsMatchIn(it.subtitle))
            assertFalse(it.subtitle, it.subtitle.contains("…") || it.subtitle.endsWith("...."))
        }
    }

    @Test fun yourOwnArtistsRankFirstThenEventsThenOthers() {
        val births = """{"year":1950,"text":"Own Artist, American jazz pianist","pages":[{"normalizedtitle":"Own Artist","description":"American jazz pianist"}]},
            {"year":1960,"text":"Other Person, American jazz singer","pages":[{"normalizedtitle":"Other Person","description":"American jazz singer"}]}"""
        val json = """{"births":[$births],"events":[${ev(1955, "A famous concert is held", "Concert", "live music concert")}]}"""
        val out = DiscoveryEngine.filterWikipediaOnThisDayMusicJson(json, "12-17", setOf("own artist"), emptySet(), 0L, limit = 8, curYear = 2026)
        assertEquals(listOf("Own Artist", "Concert", "Other Person"), out.map { it.title })
    }

    @Test fun peopleMayFillUpToSixWhenTheLaneWouldBeShort() {
        data class E(val bucket: String, val id: Int)
        val ranked = (1..3).map { E("births", it) } + (1..3).map { E("deaths", it) } + listOf(E("events", 1))
        val out = HistoryMix.select(ranked, { it.bucket == "births" || it.bucket == "deaths" }, { it.bucket }, limit = 8, maxPeople = 3)
        assertEquals(7, out.size)
        assertEquals(6, out.count { it.bucket != "events" })
        // Five or more entries under the normal cap: the cap stays at three people.
        val long = (1..4).map { E("births", it) } + (1..3).map { E("events", it) } + (1..2).map { E("selected", it) }
        val capped = HistoryMix.select(long, { it.bucket == "births" }, { it.bucket }, limit = 8, maxPeople = 3)
        assertEquals(3, capped.count { it.bucket == "births" })
    }

    // ---- M6: new releases ----

    @Test fun demosAndRemastersAreNotNewReleases() {
        listOf("Album (Rough Mix)", "Song Demo", "Alternate Take 3", "Classic Remastered", "Live Remaster 2011", "Tune (Instrumental Version)", "Hit (Radio Edit)")
            .forEach { assertTrue(it, PickText.isNoiseRelease(it)) }
        listOf("Democracy", "Kind of Blue", "Masters of Reality", "Demolition Man").forEach { assertFalse(it, PickText.isNoiseRelease(it)) }
    }

    @Test fun releaseDatesAreSpelledOutNeverIso() {
        assertEquals("3 December 2026", PickText.longDate("2026-12-03"))
        assertEquals("3 December 2026", PickText.longDate("2026-12-03T07:00:00Z"))
        assertEquals("December 2026", PickText.longDate("2026-12"))
        assertEquals("2026", PickText.longDate("2026"))
        assertEquals("", PickText.longDate("soon"))
        val json = """{"results":[{"artistName":"Aaron Frazer","collectionName":"Into The Blue","releaseDate":"2026-12-03T07:00:00Z","primaryGenreName":"Soul","artworkUrl100":"https://img/100x100bb.jpg"}]}"""
        val p = DiscoveryEngine.parseItunesRecentAlbumsJson(json, "Aaron Frazer", minYear = 2024).single()
        assertEquals("Released 3 December 2026", p.reason)
        assertFalse(Regex("\\d{4}-\\d{2}-\\d{2}").containsMatchIn(p.reason + p.editorialDetail))
    }

    // ---- M9: card variety ----

    @Test fun cardsNeverRepeatSourceNames() {
        assertTrue(source("SettingsDiscover.kt").contains("showReason"))
        assertFalse(PickText.mentionsService("Played by listeners with a taste like yours"))
    }

    // ---- D15: no service names in Discover's own strings ----

    @Test fun discoverEmptyStatesNameNoService() {
        val strings = listOf(
            File("src/main/res/values/strings.xml"), File("app/src/main/res/values/strings.xml"),
        ).first { it.exists() }.readText()
        for (name in listOf(
            "ui_connect_listenbrainz_or_discog", "ui_connect_listenbrainz_or_discog_2",
            "ui_we_couldn_t_reach_the_music_se", "ui_nothing_here_yet_tap_refresh_o", "ui_finding_music_based_on_what_yo",
        )) {
            val text = Regex("<string name=\"$name\"[^>]*>(.*?)</string>", RegexOption.DOT_MATCHES_ALL).find(strings)!!.groupValues[1]
            assertFalse("$name: $text", PickText.mentionsService(text))
        }
    }
}
