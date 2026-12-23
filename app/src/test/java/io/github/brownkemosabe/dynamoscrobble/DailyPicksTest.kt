package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate

class DailyPicksTest {
    private fun assetText(name: String): String {
        val f = listOf(File("src/main/assets/$name"), File("app/src/main/assets/$name")).first { it.exists() }
        return f.readText()
    }

    private val artists = Canon.parseArtists(assetText("canon_artists.json"))
    private val albums = Canon.parseAlbums(assetText("canon_albums.json"))

    private fun ctx(
        date: String = "2026-12-17",
        scrobbles: Int = 0,
        topGenres: List<String> = emptyList(),
        plays: Map<String, Int> = emptyMap(),
        playedAlbums: Set<String> = emptySet(),
        dismissed: Set<String> = emptySet(),
        recentArtists: Set<String> = emptySet(),
        recentAlbums: Set<String> = emptySet(),
        tasteArtists: List<TasteArtist> = emptyList(),
        tasteAlbums: List<TasteAlbum> = emptyList(),
        install: String = "install-A",
    ) = DailyContext(date, install, scrobbles, topGenres, plays, playedAlbums, dismissed, recentArtists, recentAlbums, tasteArtists, tasteAlbums)

    // ---- bundled lists ----

    @Test fun bundledListsLoadAndUseTheUniversalVocabulary() {
        assertEquals(192, artists.size)
        assertEquals(157, albums.size)
        assertEquals(110, artists.count { it.tier == "gateway" })
        assertEquals(65, albums.count { it.tier == "deep" })
        artists.forEach { assertTrue("artist genre ${it.genre}", it.genre in GenreVocab.UNIVERSAL) }
        albums.forEach { assertTrue("album genre ${it.genre}", it.genre in GenreVocab.UNIVERSAL) }
        assertTrue(albums.all { it.year in 1900..2030 })
    }

    // ---- stability ----

    @Test fun sameDateAndInstallGiveTheSamePicks() {
        val c = ctx(scrobbles = 5_000, topGenres = listOf("Jazz", "Blues"))
        val a = DailyPicker.select(c, artists, albums)
        val b = DailyPicker.select(c, artists, albums)
        assertEquals(a, b)
        // Input order of the candidate lists does not matter.
        assertEquals(a.artist.name, DailyPicker.select(c, artists.reversed(), albums.reversed()).artist.name)
    }

    @Test fun nextDateGivesDifferentPicks() {
        val days = (0 until 30).map { LocalDate.parse("2026-12-17").plusDays(it.toLong()).toString() }
        val picks = days.map { DailyPicker.select(ctx(date = it), artists, albums) }
        for (i in 1 until picks.size) assertNotEquals("day $i repeats day ${i - 1}", picks[i - 1], picks[i])
        assertTrue(picks.map { it.artist.name }.toSet().size >= 20)
        assertTrue(picks.map { it.album.title }.toSet().size >= 20)
    }

    @Test fun differentInstallsGetDifferentPicksOnTheSameDay() {
        val a = DailyPicker.select(ctx(install = "one"), artists, albums)
        val b = DailyPicker.select(ctx(install = "two"), artists, albums)
        assertNotEquals(a, b)
    }

    // ---- mix rule ----

    @Test fun smallLibraryWithNoSeedsIsAlwaysWildcard() {
        for (d in 0 until 60) {
            val date = LocalDate.parse("2026-01-01").plusDays(d.toLong()).toString()
            val s = DailyPicker.select(ctx(date = date, scrobbles = 150), artists, albums)
            assertFalse(s.artist.fromTaste)
            assertFalse(s.album.fromTaste)
        }
    }

    @Test fun withTasteAboutSeventyPercentAreTasteAdjacent() {
        var taste = 0
        val n = 400
        for (d in 0 until n) {
            val date = LocalDate.parse("2025-01-01").plusDays(d.toLong()).toString()
            if (DailyPicker.useTaste(ctx(date = date, scrobbles = 3_000, topGenres = listOf("Jazz")), "artist")) taste++
        }
        val share = taste * 100.0 / n
        assertTrue("taste share $share", share in 62.0..78.0)
    }

    @Test fun tasteAdjacentPicksSitNextToFavouriteGenresNotInsideThem() {
        val adjacent = GenreVocab.adjacentTo(listOf("Jazz")).toSet()
        assertFalse("Jazz" in adjacent)
        var seen = 0
        for (d in 0 until 120) {
            val date = LocalDate.parse("2025-01-01").plusDays(d.toLong()).toString()
            val c = ctx(date = date, scrobbles = 3_000, topGenres = listOf("Jazz"))
            val s = DailyPicker.select(c, artists, albums)
            if (s.artist.fromTaste) { seen++; assertTrue(s.artist.name, s.artist.genre in adjacent); assertEquals("Jazz", s.artist.nearGenre) }
            if (s.album.fromTaste) assertTrue(s.album.title, s.album.genre in adjacent)
        }
        assertTrue(seen > 50)
    }

    @Test fun recommendationsFeedTheTastePool() {
        val recs = listOf(TasteArtist("Zzyzx Quartet", "Jazz"))
        val hits = (0 until 200).count { d ->
            val date = LocalDate.parse("2025-01-01").plusDays(d.toLong()).toString()
            DailyPicker.select(ctx(date = date, scrobbles = 3_000, topGenres = listOf("Jazz"), tasteArtists = recs), artists, albums).artist.name == "Zzyzx Quartet"
        }
        assertTrue("recommended artist never chosen", hits > 20)
    }

    // ---- exclusions ----

    @Test fun artistsWithTenPlusPlaysAreNeverChosen() {
        val plays = artists.associate { DailyPicker.artistKey(it.name) to 10 }.toMutableMap()
        val free = artists[7]
        plays[DailyPicker.artistKey(free.name)] = 2
        for (d in 0 until 20) {
            val date = LocalDate.parse("2026-03-01").plusDays(d.toLong()).toString()
            assertEquals(free.name, DailyPicker.select(ctx(date = date, plays = plays), artists, albums).artist.name)
        }
    }

    @Test fun scrobbledAlbumsAreNeverChosen() {
        val played = albums.drop(1).map { DailyPicker.albumKey(it.artist, it.title) }.toSet()
        val only = albums.first()
        for (d in 0 until 20) {
            val date = LocalDate.parse("2026-03-01").plusDays(d.toLong()).toString()
            val s = DailyPicker.select(ctx(date = date, playedAlbums = played), artists, albums)
            // Artist of the day may not share the artist, so skip days where the only album would clash.
            if (!DailyPicker.sameArtist(s.artist.name, only.artist)) assertEquals(only.title, s.album.title)
        }
    }

    @Test fun hiddenItemsAreNeverChosen() {
        val first = DailyPicker.select(ctx(), artists, albums)
        val dismissed = setOf(
            TrackNormalizer.buildKey(first.artist.name, first.artist.name),
            TrackNormalizer.buildKey(first.album.artist, first.album.title),
        )
        val second = DailyPicker.select(ctx(dismissed = dismissed), artists, albums)
        assertNotEquals(first.artist.name, second.artist.name)
        assertNotEquals(first.album.title, second.album.title)
    }

    @Test fun artistAndAlbumAreByDifferentArtists() {
        for (d in 0 until 365) {
            val date = LocalDate.parse("2026-01-01").plusDays(d.toLong()).toString()
            val s = DailyPicker.select(ctx(date = date, scrobbles = 2_000, topGenres = listOf("Jazz", "Soul & R&B")), artists, albums)
            assertFalse("${s.artist.name} vs ${s.album.artist}", DailyPicker.sameArtist(s.artist.name, s.album.artist))
        }
        assertTrue(DailyPicker.sameArtist("Bill Evans", "Bill Evans Trio"))
        assertFalse(DailyPicker.sameArtist("Bill Evans", "Evans"))
    }

    @Test fun lastSixtyDaysAreRespected() {
        val today = "2026-12-17"
        val first = DailyPicker.select(ctx(date = today), artists, albums)
        // Logged 30 days ago: excluded. Logged 61 days ago: free again.
        val log = DailyPicker.appendLog(emptyList(), first.copy(dateKey = "2026-11-17"), "2026-11-17")
        val recent = DailyPicker.recentKeys(log, today, "artist")
        assertTrue(DailyPicker.artistKey(first.artist.name) in recent)
        val again = DailyPicker.select(ctx(date = today, recentArtists = recent, recentAlbums = DailyPicker.recentKeys(log, today, "album")), artists, albums)
        assertNotEquals(first.artist.name, again.artist.name)
        assertNotEquals(first.album.title, again.album.title)

        val old = DailyPicker.appendLog(emptyList(), first.copy(dateKey = "2026-10-17"), "2026-10-17")
        assertTrue(DailyPicker.recentKeys(old, today, "artist").isEmpty())
        // Today's own entry is not an exclusion when the day is re-chosen (a hidden pick).
        val sameDay = DailyPicker.appendLog(emptyList(), first, today)
        assertTrue(DailyPicker.recentKeys(sameDay, today, "artist").isEmpty())
        // Re-logging today replaces, not duplicates.
        assertEquals(2, DailyPicker.appendLog(sameDay, first, today).size)
    }

    @Test fun relaxesGracefullyWhenEverythingIsExcluded() {
        val plays = artists.associate { DailyPicker.artistKey(it.name) to 10 }
        val recent = artists.map { DailyPicker.artistKey(it.name) }.toSet()
        val s = DailyPicker.select(ctx(plays = plays, recentArtists = recent), artists, albums)
        assertTrue(s.artist.name.isNotBlank())
        assertTrue(s.album.title.isNotBlank())
    }

    @Test fun worksWithAnEmptyLibraryAndNoBundledList() {
        val s = DailyPicker.select(ctx(), artists, albums)
        assertTrue(s.artist.name.isNotBlank() && s.album.title.isNotBlank())
        val bare = DailyPicker.select(ctx(), emptyList(), emptyList())
        assertTrue(bare.artist.name.isNotBlank() && bare.album.title.isNotBlank())
        assertFalse(DailyPicker.sameArtist(bare.artist.name, bare.album.artist))
    }

    // ---- storage and text ----

    @Test fun selectionSurvivesStorage() {
        val s = DailyPicker.select(ctx(scrobbles = 900, topGenres = listOf("Rock")), artists, albums)
            .let { it.copy(artist = it.artist.copy(blurb = "A sentence."), album = it.album.copy(facts = "Personnel: X (bass).")) }
        assertEquals(s, DailyPicker.decode(DailyPicker.encode(s)))
        assertEquals(null, DailyPicker.decode("not json"))
        assertEquals(null, DailyPicker.decode(null))
    }

    @Test fun startWithComesFromTheBundledAlbumList() {
        val s = DailyPicker.select(ctx(), listOf(CanonArtist("Miles Davis", "Jazz", "1950s")), albums)
        assertEquals("Kind of Blue", s.artist.startWith)
    }

    @Test fun dailyTextIsPlainAndSourceFree() {
        val texts = mutableListOf<String>()
        val sel = DailyPicker.select(ctx(scrobbles = 900, topGenres = listOf("Jazz")), artists, albums)
        texts += DailyPicker.artistReason(sel.artist); texts += DailyPicker.albumReason(sel.album)
        texts += DailyPicker.artistReason(DailyArtist("A", "Jazz", fromTaste = true, nearGenre = "Blues"))
        texts += DailyPicker.albumReason(DailyAlbum("A", "B", 1970, "Funk", fromTaste = true))
        texts += DailyPicksStore.artistPick(sel).reason; texts += DailyPicksStore.albumPick(sel).reason
        texts += DailyPicksStore.artistPick(sel).editorialDetail; texts += DailyPicksStore.albumPick(sel).editorialDetail
        texts.forEach { assertFalse("service name in: $it", PickText.mentionsService(it)) }
    }

    // ---- description acceptance ----

    @Test fun artistDescriptionMustBeAboutAMusician() {
        val ok = PageSummary("standard", "Miles Davis", "American jazz trumpeter (1926-1991)", "Miles Davis was an American trumpeter. He led several groups.")
        assertTrue(DailyEnrichment.acceptsArtist("Miles Davis", ok))
        assertFalse(DailyEnrichment.acceptsArtist("Miles Davis", ok.copy(type = "disambiguation")))
        assertFalse(DailyEnrichment.acceptsArtist("Prince", PageSummary("standard", "Prince", "Title of nobility", "A prince is a male ruler.")))
        assertFalse(DailyEnrichment.acceptsArtist("Miles Davis", ok.copy(title = "Miles Davis (footballer)", description = "English footballer")))
        assertTrue(DailyEnrichment.acceptsArtist("Cream", PageSummary("standard", "Cream (band)", "British rock band", "Cream were a British rock band.")))
    }

    @Test fun albumDescriptionMustBeThatAlbumByThatArtist() {
        val ok = PageSummary("standard", "Kind of Blue", "1959 studio album by Miles Davis", "Kind of Blue is a studio album by Miles Davis.")
        assertTrue(DailyEnrichment.acceptsAlbum("Miles Davis", "Kind of Blue", ok))
        assertFalse(DailyEnrichment.acceptsAlbum("Someone Else", "Kind of Blue", ok))
        assertFalse(DailyEnrichment.acceptsAlbum("Miles Davis", "Kind of Blue", ok.copy(description = "Colour", extract = "Blue is a colour.")))
    }

    @Test fun blurbsAreWholeSentences() {
        val long = "Miles Davis was an American trumpeter and bandleader. He was a leading figure in the history of jazz and kept changing direction across five decades and then some more words that never end"
        val b = DailyEnrichment.blurbFrom(long, 120)
        assertEquals("Miles Davis was an American trumpeter and bandleader.", b)
        assertTrue(b.endsWith("."))
    }
}
