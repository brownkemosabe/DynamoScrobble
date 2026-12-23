package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate

/** Package C: Today's Picks are driven by the user's own scrobbles; the bundled list is the cold start and the wildcard. */
class ScrobbleDrivenPicksTest {
    private fun assetText(name: String): String {
        val f = listOf(File("src/main/assets/$name"), File("app/src/main/assets/$name")).first { it.exists() }
        return f.readText()
    }

    private val canonArtists = Canon.parseArtists(assetText("canon_artists.json"))
    private val canonAlbums = Canon.parseAlbums(assetText("canon_albums.json"))

    private fun stat(name: String, plays: Int, p90: Int = 0, p30: Int = 0, last: Long = 1_700_000_000L) =
        ArtistStat(DailyPicker.artistKey(name), name, plays, p90, p30, plays * 240_000L, last)

    private fun day(i: Int) = LocalDate.parse("2026-03-01").plusDays(i.toLong()).toString()

    /** A library of [n] artists per genre tag list, e.g. 20 jazz artists tagged "jazz","hard bop". */
    private class Lib(val stats: List<ArtistStat>, val tags: Map<String, List<String>>) {
        val profile = DailyTaste.build(stats) { tags[it].orEmpty() }
    }

    private fun lib(vararg groups: Triple<String, List<String>, Int>, playsEach: Int = 20, last: Long = 1_700_000_000L): Lib {
        val stats = ArrayList<ArtistStat>()
        val tags = HashMap<String, List<String>>()
        for ((prefix, t, n) in groups) for (i in 0 until n) {
            val st = stat("$prefix $i", playsEach, playsEach / 2, 1, last + i * 86_400L)
            stats.add(st); tags[st.normArtist] = t
        }
        return Lib(stats, tags)
    }

    private fun ctxFor(
        l: Lib, date: String = "2026-12-17", dismissed: Set<String> = emptySet(),
        recentArtists: Set<String> = emptySet(), recentAlbums: Set<String> = emptySet(),
        artistStreak: String = "", albumStreak: String = "", albums: List<KnownAlbum> = emptyList(), install: String = "install-A",
    ): DailyContext {
        val known = l.stats.map { s ->
            val t = l.tags[s.normArtist].orEmpty()
            KnownArtist(s.displayArtist, GenreVocab.fromTags(t), t.map { it.lowercase() }, s.plays, s.lastPlayed)
        }
        return DailyContext(
            date, install, l.stats.sumOf { it.plays }, l.profile.topGenres, l.stats.associate { it.normArtist to it.plays },
            albums.map { "${DailyPicker.artistKey(it.artist)}|${TrackNormalizer.normalizeTitle(it.album)}" }.toSet(),
            dismissed, recentArtists, recentAlbums,
            taste = l.profile, knownArtists = known, knownAlbums = albums, artistStreakGenre = artistStreak, albumStreakGenre = albumStreak,
        )
    }

    private val jazzBlues = lib(Triple("Jazzer", listOf("jazz", "hard bop"), 30), Triple("Bluesman", listOf("blues"), 10))

    // ---- C1: taste profile ----

    @Test fun genreAndStyleWeightsComeFromRecencyWeightedPlays() {
        val stats = listOf(stat("Old Jazz", 100, 0), stat("Recent Blues", 60, 50, 30))
        val tags = mapOf(DailyPicker.artistKey("Old Jazz") to listOf("jazz", "hard bop"), DailyPicker.artistKey("Recent Blues") to listOf("blues", "delta blues"))
        val p = DailyTaste.build(stats) { tags[it].orEmpty() }
        // Old Jazz: 100 + 0; Recent Blues: 60 + 2 x 50 = 160
        assertEquals(listOf("Blues", "Jazz"), p.topGenres)
        assertEquals(100L, p.genreWeights["Jazz"])
        assertEquals(160L, p.genreWeights["Blues"])
        assertEquals("Jazz", p.styleGenre["hard bop"])
        assertEquals(listOf("hard bop"), p.stylesOf("Jazz"))
        assertEquals(160, p.taggedPlays)
    }

    @Test fun tooLittleTaggedDataGivesAnEmptyProfile() {
        val p = DailyTaste.build(listOf(stat("A", 30), stat("B", 10), stat("Untagged", 500))) { if (it == "untagged") emptyList() else listOf("jazz") }
        assertTrue(p.isEmpty)
        assertEquals(DailyTasteProfile.EMPTY.genreWeights, p.genreWeights)
        assertTrue(DailyTaste.build(emptyList()) { emptyList() }.isEmpty)
    }

    @Test fun buildingTheProfileForA43kRowLibraryIsFast() {
        val rnd = java.util.Random(7)
        val genres = listOf("jazz", "blues", "rock", "soul", "folk", "electronic")
        val stats = (0 until 4_000).map { stat("Artist $it", 1 + rnd.nextInt(30), rnd.nextInt(10), rnd.nextInt(4)) }
        val tags = stats.associate { it.normArtist to listOf(genres[rnd.nextInt(genres.size)], "style ${rnd.nextInt(50)}") }
        DailyTaste.build(stats) { tags[it].orEmpty() } // warm-up
        val t0 = System.nanoTime()
        val p = DailyTaste.build(stats) { tags[it].orEmpty() }
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("took $ms ms", ms < 500)
        assertEquals(100, p.topArtists.size)
        assertTrue(p.taggedPlays > 40_000)
        assertEquals(6, p.genreWeights.size)
    }

    // ---- target genre ----

    @Test fun targetIsStableWithinADayAndFollowsTheUsersDistribution() {
        val c = ctxFor(jazzBlues)
        assertEquals(DailyPicker.targetFor(c, "artist", ""), DailyPicker.targetFor(c, "artist", ""))
        val targets = (0 until 400).map { DailyPicker.targetFor(ctxFor(jazzBlues, date = day(it)), "artist", "")!! }
        val jazz = targets.count { it.genre == "Jazz" }
        val own = targets.count { it.genre == "Jazz" || it.genre == "Blues" }
        val adjacent = targets.size - own
        assertTrue("jazz $jazz", jazz > own / 2)
        assertTrue("adjacent days $adjacent of 400", adjacent in 40..120) // about one in five
        assertTrue(targets.any { it.style == "hard bop" })
        assertTrue(targets.any { it.genre == "Jazz" && it.style.isBlank() })
    }

    @Test fun targetAvoidsTheStreakGenre() {
        for (i in 0 until 100) assertNotEquals("Jazz", DailyPicker.targetFor(ctxFor(jazzBlues, date = day(i)), "artist", "Jazz")!!.genre)
    }

    @Test fun emptyProfileHasNoTarget() {
        assertEquals(null, DailyPicker.targetFor(DailyContext("2026-12-17", "i", 0, emptyList(), emptyMap(), emptySet(), emptySet(), emptySet(), emptySet()), "artist", ""))
    }

    // ---- artist of the day ----

    private fun libWithCanonJazzNames(): Lib = jazzBlues

    @Test fun aboutHalfOfTheDaysAreKnownAndHalfAreNew() {
        val picks = (0 until 300).map { DailyPicker.pickArtist(ctxFor(jazzBlues, date = day(it)), canonArtists) }
        val known = picks.count { it.mode == "known" }
        assertTrue("known $known of 300", known in 110..190)
        assertEquals(300, picks.count { it.mode == "known" || it.mode == "new" })
    }

    @Test fun knownArtistIsOneOfTheUsersOwnInTheTargetGenreWithRealNumbers() {
        val ctxs = (0 until 200).map { ctxFor(jazzBlues, date = day(it)) }
        var seen = 0
        for (c in ctxs) {
            val a = DailyPicker.pickArtist(c, canonArtists)
            if (a.mode != "known") continue
            seen++
            val own = c.knownArtists.first { DailyPicker.artistKey(it.name) == DailyPicker.artistKey(a.name) }
            assertEquals(own.plays, a.plays)
            assertEquals(own.genre, a.genre)
            assertEquals("You've played them ${a.plays} times. A good day to revisit.", DailyPicker.artistReason(a))
        }
        assertTrue("seen $seen", seen > 60)
        assertEquals("You've played them 1 time. A good day to revisit.", DailyPicker.artistReason(DailyArtist("X", "Jazz", mode = "known", plays = 1)))
    }

    @Test fun knownArtistPrefersOnesNotPlayedLately() {
        // 30 jazz artists played on 30 consecutive days: only the five least recently played are ever offered.
        val oldest = jazzBlues.stats.filter { it.displayArtist.startsWith("Jazzer") }.sortedBy { it.lastPlayed }.take(5).map { it.displayArtist }.toSet()
        for (i in 0 until 200) {
            val c = ctxFor(jazzBlues, date = day(i))
            val t = DailyPicker.targetFor(c, "artist", "")!!
            val a = DailyPicker.pickArtist(c, canonArtists)
            if (a.mode == "known" && t.genre == "Jazz" && t.style.isNotBlank()) assertTrue(a.name, a.name in oldest)
        }
    }

    @Test fun newArtistIsInTheTargetGenreAndNotInTheUsersHistory() {
        val inHistory = canonArtists.filter { it.genre == "Jazz" }.take(10)
        val l = lib(Triple("Jazzer", listOf("jazz"), 5), Triple("Bluesman", listOf("blues"), 5))
        val extra = inHistory.map { stat(it.name, 25) }
        val l2 = Lib(l.stats + extra, l.tags + extra.associate { it.normArtist to listOf("jazz") })
        var seen = 0
        for (i in 0 until 200) {
            val c = ctxFor(l2, date = day(i))
            val a = DailyPicker.pickArtist(c, canonArtists)
            if (a.mode != "new") continue
            seen++
            assertTrue(a.name, (c.artistPlays[DailyPicker.artistKey(a.name)] ?: 0) == 0)
            assertEquals("New to you: ${a.genre}", DailyPicker.artistReason(a))
            assertTrue(a.genre.isNotBlank())
        }
        assertTrue(seen > 60)
    }

    @Test fun hiddenAndRecentArtistsAreNotOffered() {
        val l = jazzBlues
        val hidden = TrackNormalizer.buildKey("Jazzer 0", "Jazzer 0")
        val recent = DailyPicker.artistKey("Jazzer 1")
        for (i in 0 until 150) {
            val a = DailyPicker.pickArtist(ctxFor(l, date = day(i), dismissed = setOf(hidden), recentArtists = setOf(recent)), canonArtists)
            assertNotEquals("jazzer 0", DailyPicker.artistKey(a.name))
            assertNotEquals("jazzer 1", DailyPicker.artistKey(a.name))
        }
    }

    // ---- album of the day ----

    private val march15 = 1_773_576_000L // 2026-03-15 12:00 UTC

    private fun knownAlbums() = listOf(
        KnownAlbum("Jazzer 3", "Blue Hours", "Jazz", listOf("jazz", "hard bop"), 12, march15),
        KnownAlbum("Jazzer 4", "Night Train", "Jazz", listOf("jazz"), 5, march15 + 86_400L * 10),
        KnownAlbum("Bluesman 2", "Delta Dawn", "Blues", listOf("blues"), 4, march15),
    )

    @Test fun knownAlbumRevisitsTheUsersOwnWithARealMonth() {
        var seen = 0
        for (i in 0 until 200) {
            val c = ctxFor(jazzBlues, date = day(i), albums = knownAlbums())
            val a = DailyPicker.pickAlbum(c, canonAlbums, "Someone Else")
            if (a.mode != "known") continue
            seen++
            assertTrue(knownAlbums().any { it.album == a.title && it.artist == a.artist })
            assertEquals("Revisit: you last played this in March", DailyPicker.albumReason(a, "2026-12-17").take(38))
            assertEquals("Revisit: you last played this in March 2026".replace(" 2026", ""), DailyPicker.albumReason(a, "2026-12-17"))
        }
        assertTrue(seen > 20)
        assertEquals("Revisit: you last played this in March 2026", DailyPicker.albumReason(DailyAlbum("A", "B", 0, "Jazz", mode = "known", lastPlayed = march15), "2027-01-02"))
        // No real date, no "Revisit" line.
        assertFalse(DailyPicker.albumReason(DailyAlbum("A", "B", 0, "Jazz", mode = "known", lastPlayed = 0L)).startsWith("Revisit"))
    }

    @Test fun newAlbumIsUnplayedInTheTargetGenreAndByAnotherArtist() {
        val played = canonAlbums.filter { it.genre == "Jazz" }.take(8).map { KnownAlbum(it.artist, it.title, "Jazz", listOf("jazz"), 3, march15) }
        var seen = 0
        for (i in 0 until 200) {
            val c = ctxFor(jazzBlues, date = day(i), albums = played)
            val aotd = DailyPicker.pickArtist(c, canonArtists)
            val a = DailyPicker.pickAlbum(c, canonAlbums, aotd.name)
            assertFalse(DailyPicker.sameArtist(a.artist, aotd.name))
            assertFalse(DailyPicker.albumKey(a.artist, a.title) in c.playedAlbumKeys && a.mode == "new")
            if (a.mode == "new") { seen++; assertEquals("New to you: ${a.genre}", DailyPicker.albumReason(a)) }
        }
        assertTrue(seen > 60)
    }

    // ---- variety, determinism, cold start, scale ----

    @Test fun sameDayGivesSamePicksAndNextDayDiffers() {
        val c = ctxFor(jazzBlues)
        assertEquals(DailyPicker.select(c, canonArtists, canonAlbums), DailyPicker.select(c, canonArtists.reversed(), canonAlbums.reversed()))
        val picks = (0 until 30).map { DailyPicker.select(ctxFor(jazzBlues, date = day(it)), canonArtists, canonAlbums) }
        for (i in 1 until picks.size) assertNotEquals(picks[i - 1], picks[i])
        assertNotEquals(DailyPicker.select(ctxFor(jazzBlues, install = "one"), canonArtists, canonAlbums), DailyPicker.select(ctxFor(jazzBlues, install = "two"), canonArtists, canonAlbums))
    }

    @Test fun neverMoreThanThreeDaysOfOneGenreInARow() {
        var meta = emptyList<DayMeta>()
        var log = emptyList<DailyPicker.LogEntry>()
        val genres = ArrayList<String>()
        for (i in 0 until 80) {
            val d = day(i)
            val c = ctxFor(
                jazzBlues, date = d, recentArtists = DailyPicker.recentKeys(log, d, "artist"), recentAlbums = DailyPicker.recentKeys(log, d, "album"),
                artistStreak = DailyPicker.streakGenre(meta, d) { it.artistGenre }, albumStreak = DailyPicker.streakGenre(meta, d) { it.albumGenre },
            )
            val s = DailyPicker.select(c, canonArtists, canonAlbums)
            genres.add(s.artist.genre)
            log = DailyPicker.appendLog(log, s, d)
            meta = DailyPicker.appendMeta(meta, s, d)
        }
        for (i in 3 until genres.size) assertFalse("4 in a row ending day $i: ${genres.subList(i - 3, i + 1)}", genres.subList(i - 3, i + 1).distinct().size == 1)
        assertTrue(genres.toSet().size >= 3)
    }

    @Test fun streakGenreNeedsThreeConsecutiveDays() {
        val m = listOf(DayMeta("2026-12-14", "Jazz", "", ""), DayMeta("2026-12-15", "Jazz", "", ""), DayMeta("2026-12-16", "Jazz", "", ""))
        assertEquals("Jazz", DailyPicker.streakGenre(m, "2026-12-17") { it.artistGenre })
        assertEquals("", DailyPicker.streakGenre(m.drop(1), "2026-12-17") { it.artistGenre })
        assertEquals("", DailyPicker.streakGenre(m.dropLast(1), "2026-12-17") { it.artistGenre })
        assertEquals(m, DailyPicker.decodeMeta(DailyPicker.encodeMeta(m)))
    }

    @Test fun noArtistOrAlbumRepeatsWithinSixtyDays() {
        val l = lib(Triple("Jazzer", listOf("jazz"), 40), Triple("Bluesman", listOf("blues"), 40), Triple("Folkie", listOf("folk"), 40))
        val albums = (0 until 40).map { KnownAlbum("Jazzer $it", "Album $it", "Jazz", listOf("jazz"), 4, march15 + it) }
        var log = emptyList<DailyPicker.LogEntry>()
        val a = ArrayList<String>(); val b = ArrayList<String>()
        for (i in 0 until 130) {
            val d = day(i)
            val c = ctxFor(l, date = d, recentArtists = DailyPicker.recentKeys(log, d, "artist"), recentAlbums = DailyPicker.recentKeys(log, d, "album"), albums = albums)
            val s = DailyPicker.select(c, canonArtists, canonAlbums)
            a.add(DailyPicker.artistKey(s.artist.name)); b.add(DailyPicker.albumKey(s.album.artist, s.album.title))
            log = DailyPicker.appendLog(log, s, d)
        }
        for (i in a.indices) for (j in maxOf(0, i - 60) until i) {
            assertNotEquals("artist repeated on days $j and $i", a[j], a[i])
            assertNotEquals("album repeated on days $j and $i", b[j], b[i])
        }
    }

    @Test fun coldStartWithNoScrobblesStillGivesAGeneralPick() {
        val empty = DailyContext("2026-12-17", "i", 0, emptyList(), emptyMap(), emptySet(), emptySet(), emptySet(), emptySet())
        val s = DailyPicker.select(empty, canonArtists, canonAlbums)
        assertTrue(s.artist.name.isNotBlank() && s.album.title.isNotBlank())
        assertEquals("", s.artist.mode)
        val bare = DailyPicker.select(empty, emptyList(), emptyList())
        assertTrue(bare.artist.name.isNotBlank() && bare.album.title.isNotBlank())
        // Plenty of plays but no tags: still general.
        val untagged = DailyTaste.build(listOf(stat("A", 5000))) { emptyList() }
        assertTrue(untagged.isEmpty)
        assertFalse(DailyPicker.select(empty.copy(scrobbleCount = 5000, taste = untagged), canonArtists, canonAlbums).artist.mode == "known")
    }

    @Test fun exclusionsAndTimingHoldOnA43kScrobbleLibrary() {
        val rnd = java.util.Random(11)
        val tagSets = listOf(listOf("jazz", "hard bop"), listOf("blues"), listOf("rock", "post-punk"), listOf("soul"), listOf("folk"))
        val stats = (0 until 3_000).map { stat("Lib Artist $it", 1 + rnd.nextInt(40), rnd.nextInt(10), rnd.nextInt(3), 1_700_000_000L + it) }
        val tags = stats.associate { it.normArtist to tagSets[rnd.nextInt(tagSets.size)] }
        assertTrue(stats.sumOf { it.plays } > 40_000)
        val t0 = System.nanoTime()
        val l = Lib(stats, tags)
        val albums = (0 until 8_000).map { i -> val s = stats[i % stats.size]; KnownAlbum(s.displayArtist, "album $i", GenreVocab.fromTags(tags[s.normArtist]!!), tags[s.normArtist]!!, 2, 1_700_000_000L + i) }
        val dismissed = setOf(TrackNormalizer.buildKey("Lib Artist 3", "Lib Artist 3"))
        for (i in 0 until 40) {
            val c = ctxFor(l, date = day(i), dismissed = dismissed, albums = albums)
            val s = DailyPicker.select(c, canonArtists, canonAlbums)
            assertNotEquals("lib artist 3", DailyPicker.artistKey(s.artist.name))
            assertFalse(DailyPicker.sameArtist(s.album.artist, s.artist.name))
            if (s.album.mode == "new") assertFalse(DailyPicker.albumKey(s.album.artist, s.album.title) in c.playedAlbumKeys)
        }
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("took $ms ms", ms < 5_000)
    }

    @Test fun reasonsHaveNoServiceNamesOrInventedNumbers() {
        val services = Regex("listenbrainz|last\\.fm|lastfm|discogs|musicbrainz|deezer|music map|wikipedia|spotify|itunes", RegexOption.IGNORE_CASE)
        val reasons = ArrayList<String>()
        for (i in 0 until 120) {
            val s = DailyPicker.select(ctxFor(jazzBlues, date = day(i), albums = knownAlbums()), canonArtists, canonAlbums)
            reasons += DailyPicker.artistReason(s.artist); reasons += DailyPicker.albumReason(s.album)
            if (s.artist.mode == "new") assertFalse(Regex("\\d").containsMatchIn(DailyPicker.artistReason(s.artist)))
        }
        assertTrue(reasons.any { it.startsWith("New to you") } && reasons.any { it.startsWith("You've played") } && reasons.any { it.startsWith("Revisit") })
        reasons.forEach { assertFalse(it, services.containsMatchIn(it)) }
        assertFalse(services.containsMatchIn(source("DailyPicks.kt").lines().filter { it.contains("\"") && it.contains("Reason") }.joinToString("\n")))
    }

    private fun source(name: String): String =
        listOf(File("src/main/java/io/github/brownkemosabe/dynamoscrobble/$name"), File("app/src/main/java/io/github/brownkemosabe/dynamoscrobble/$name")).first { it.exists() }.readText()

    @Test fun selectionSurvivesStorage() {
        val sel = DailySelection(
            "2026-12-17",
            DailyArtist("A", "Jazz", "1960s", true, "", "Kind of Blue", "", "known", 90, 1_700_000_000L),
            DailyAlbum("B", "T", 1970, "Funk", true, "", "", "", "known", 51, 1_700_000_000L),
        )
        assertEquals(sel, DailyPicker.decode(DailyPicker.encode(sel)))
        val old = DailyPicker.decode("""{"date":"2026-12-17","artist":{"n":"A","g":"Jazz"},"album":{"a":"B","t":"T","y":1970,"g":"Funk"}}""")
        assertNotNull(old)
        assertEquals("", old!!.album.mode)
    }

    // ---- lookups and history ----

    @Test fun birthdaysOfYourArtistsRankFirstCarryTheirPlayCountAndAreNotCappedAsPeople() {
        fun born(year: Int, name: String) = """{"year":$year,"text":"$name, American jazz pianist","pages":[{"normalizedtitle":"$name","description":"American jazz pianist"}]}"""
        val births = listOf(born(1950, "Own Artist"), born(1951, "Other One"), born(1952, "Other Two"), born(1953, "Other Three"), born(1954, "Own Second"))
        val json = """{"births":[${births.joinToString(",")}]}"""
        val plays = mapOf("own artist" to 41, "own second" to 1)
        val out = DiscoveryEngine.filterWikipediaOnThisDayMusicJson(
            json, "12-17", emptySet(), emptySet(), 0L, limit = 8, curYear = 2026, topArtists = setOf("own artist"), userPlays = plays,
        )
        assertEquals("Own Artist", out.first().title)
        assertTrue(out.first().subtitle.endsWith("You've played Own Artist 41 times."))
        assertEquals("Own Second", out[1].title)
        assertTrue(out[1].subtitle.endsWith("You've played Own Second 1 time."))
        val mine = out.filter { HistoryKinds.isMine(it.cacheKey) }
        assertEquals(2, mine.size)
        assertTrue(mine.none { HistoryKinds.isPerson(it.cacheKey) })
        assertEquals("mine", HistoryKinds.bucket(mine.first().cacheKey))
        // Plain people are still capped at three, and carry no play count.
        assertEquals(3, out.count { HistoryKinds.isPerson(it.cacheKey) })
        assertTrue(out.filter { HistoryKinds.isPerson(it.cacheKey) }.none { it.subtitle.contains("You've played") })
    }
}
