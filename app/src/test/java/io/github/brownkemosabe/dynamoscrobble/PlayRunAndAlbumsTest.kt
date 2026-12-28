package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayRunAndAlbumsTest {
    private var at = 1_766_000_000L
    private fun play(artist: String, title: String, album: String, release: String = "") = HistoryListenRow(
        id = 0L, source = "Musicolet", artist = artist, title = title, album = album, normArtist = TrackNormalizer.normalizeArtist(artist),
        normTitle = TrackNormalizer.normalizeTitle(title), durationMs = 200_000L, listenedAt = at.also { at -= 200L }, recordingMbid = "", releaseMbid = release,
        spotifyUri = "", genres = emptyList(), pillar = "", theme = "", loved = false,
    )
    private fun albums(rows: List<HistoryListenRow>) = TrendsCalculator.computeStream(rows.asSequence(), emptyMap(), emptyList()).topAlbums

    @Test fun oneSittingWithAnAlbumIsOneRow() {
        val rows = listOf(play("Tern", "A", "High Pasture"), play("Tern", "B", "High Pasture (Deluxe Edition)"), play("Halden", "C", "Pier"), play("Tern", "D", "High Pasture"))
        val runs = PlayRun.group(rows, 8)
        assertEquals(listOf(2, 1, 1), runs.map { it.plays.size })
        assertEquals("A", runs[0].latest.title)
    }

    @Test fun playsWithoutAnAlbumOrByOthersStayApart() {
        assertEquals(2, PlayRun.group(listOf(play("Tern", "A", ""), play("Tern", "B", "")), 8).size)
        assertEquals(2, PlayRun.group(listOf(play("Tern", "A", "Greatest Hits"), play("Halden", "B", "Greatest Hits")), 8).size)
        assertTrue(PlayRun.group(emptyList(), 8).isEmpty())
    }

    @Test fun theLastRunIsWholeWhenTheListIsFull() {
        val rows = List(5) { play("Tern", "T$it", "High Pasture") } + List(4) { play("Halden", "H$it", "Pier") } + play("Mirel", "X", "Glasshouse")
        assertEquals(listOf(5, 4), PlayRun.group(rows, 2).map { it.plays.size })
    }

    @Test fun topAlbumsJoinEditionsAndLeaveOutPlaceholders() {
        val rows = List(3) { play("Tern", "T$it", "High Pasture") } + List(2) { play("Tern", "R$it", "High Pasture (Remastered)") } +
            List(4) { play("Halden", "H$it", "Pier") } + List(9) { play("Unknown artist", "U$it", "Mystery") } + List(9) { play("Mirel", "M$it", "Unknown") } + List(9) { play("Mirel", "N$it", "") }
        assertEquals(listOf(Triple("Tern", "High Pasture", 5), Triple("Halden", "Pier", 4)), albums(rows).map { Triple(it.artist, it.album, it.count) })
        assertEquals("order of the rows does not matter", albums(rows).map { it.count }, albums(rows.reversed()).map { it.count })
    }

    @Test fun sameAlbumNameByTwoArtistsIsTwoAlbums() =
        assertEquals(listOf(2, 1), albums(listOf(play("Tern", "A", "Live"), play("Tern", "B", "Live"), play("Halden", "C", "Live"))).map { it.count })

    @Test fun aCompilationIsOneAlbumAcrossItsArtists() {
        val rows = List(12) { a -> List(2 + a % 2) { play("Singer $a", "S$a$it", "The Soundtrack", "rel-1") } }.flatten() + List(20) { play("Tern", "T$it", "High Pasture") }
        assertEquals(listOf("The Soundtrack" to 30, "High Pasture" to 20), albums(rows).map { it.album to it.count })
    }

    @Test fun symbolTitlesAreRealAndDifferent() {
        val rows = List(3) { play("Ed", "A$it", "+") } + List(4) { play("Ed", "B$it", "\u00f7") } + List(9) { play("Ed", "C$it", "-") }
        assertEquals(listOf("\u00f7" to 4, "+" to 3), albums(rows).map { it.album to it.count })
        assertEquals(listOf(3, 4, 9), PlayRun.group(rows, 8).map { it.plays.size })
    }

    @Test fun aRunCutOffByTheLimitSaysSo() {
        val rows = List(6) { play("Tern", "T$it", "High Pasture") }
        assertTrue(PlayRun.group(rows, 8, more = true).last().goesOn)
        assertTrue(!PlayRun.group(rows, 8).last().goesOn)
        assertTrue("a run closed by the next one is complete", PlayRun.group(rows + play("Halden", "H", "Pier"), 1, more = true).none { it.goesOn })
    }

    @Test fun aWrongReleaseIdDoesNotSplitAnAlbumOrJoinTwo() {
        val rows = List(5) { play("Bea", "Y$it", "Album Y", "rel-y") } + List(5) { play("Bea", "Z$it", "Album Y", "rel-z") } + List(8) { play("Ann", "Q$it", "Quiet", "rel-z") }
        assertEquals(listOf(Triple("Bea", "Album Y", 10), Triple("Ann", "Quiet", 8)), albums(rows).map { Triple(it.artist, it.album, it.count) })
    }

    @Test fun aCompilationNeverShowsAPlaceholderArtist() {
        val rows = List(3) { play("Ann", "A$it", "The Soundtrack", "rel-1") } + List(2) { play("Bea", "B$it", "The Soundtrack", "rel-1") } + List(5) { play("Various Artists", "V$it", "The Soundtrack", "rel-1") }
        assertEquals(listOf("Ann" to 10), albums(rows).map { it.artist to it.count })
    }

    @Test fun aRunKeepsItsIdentityWhileTheReadMovesOn() {
        val rows = List(6) { play("Tern", "T$it", "High Pasture") }
        assertTrue(PlayRun(rows.take(5)).keys.any { it in PlayRun(rows.drop(1)).keys })
        assertTrue(PlayRun(rows.take(3)).keys.none { it in PlayRun(rows.drop(3)).keys })
    }
}
