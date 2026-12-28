package io.github.brownkemosabe.dynamoscrobble

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RecordReturnsTest {
    private val before = TimeZone.getDefault()
    @Before fun zone() = TimeZone.setDefault(TimeZone.getTimeZone("Asia/Kolkata"))
    @After fun back() = TimeZone.setDefault(before)

    private fun at(text: String) = LocalDateTime.parse(text).atZone(ZoneId.systemDefault()).toEpochSecond()
    private fun play(time: String, artist: String, title: String, album: String, sec: Long = 200, source: String = "Musicolet", release: String = "") = HistoryListenRow(
        0L, source, artist, title, album, TrackNormalizer.normalizeArtist(artist), TrackNormalizer.normalizeTitle(title), sec * 1000L, at(time), "", release, "", emptyList(), "", "", false)
    private fun report(rows: List<HistoryListenRow>) = TrendsCalculator.computeStream(rows.sortedByDescending { it.listenedAt }.asSequence(), emptyMap(), emptyList())
    private fun returns(rows: List<HistoryListenRow>, min: Int = 2) = report(rows).returns!!.work(min)
    private fun RecordReturns.short() = items.map { it.name to it.days }

    @Test fun aDayNeedsTwoDifferentSongs() {
        val rows = listOf(play("2026-12-20T10:00", "Tern", "A", "High"), play("2026-12-20T10:05", "Tern", "B", "High"), play("2026-12-21T10:00", "Tern", "A", "High"), play("2026-12-21T10:05", "Tern", "C", "High"),
            // One song on repeat is one song.
            play("2026-12-22T10:00", "Tern", "A", "High"), play("2026-12-22T10:05", "Tern", "A", "High"), play("2026-12-22T10:09", "Tern", "A", "High"))
        assertEquals(listOf("High" to 2), returns(rows).short())
        val once = report(rows).returns!!
        assertTrue("worked out once, then remembered", once.work(2) === once.work(2))
        assertTrue(returns(rows, 3).songs)
    }

    @Test fun midnightAndTheListenersOwnZoneDecideTheDay() {
        val rows = listOf(play("2026-12-20T23:50", "Tern", "A", "High"), play("2026-12-20T23:58", "Tern", "B", "High"), play("2026-12-21T00:02", "Tern", "C", "High"), play("2026-12-21T00:06", "Tern", "D", "High"))
        assertEquals(listOf("High" to 2), returns(rows).short())
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
        assertTrue("the same moments fall on one day in Tokyo", returns(rows).items.isEmpty())
    }

    @Test fun aClockChangeNeitherSplitsNorJoinsDays() {
        TimeZone.setDefault(TimeZone.getTimeZone("Europe/London"))
        // 29 March 2026: the clock jumps from 01:00 to 02:00.
        val rows = listOf(play("2026-03-29T00:30", "Tern", "A", "High"), play("2026-03-29T23:40", "Tern", "B", "High"), play("2026-03-30T00:10", "Tern", "C", "High"), play("2026-03-30T00:20", "Tern", "D", "High"))
        assertEquals(listOf("High" to 2), returns(rows).short())
    }

    @Test fun onePlayFromTwoSourcesIsOneSong() {
        val rows = listOf("20", "21").flatMap { d -> listOf(play("2026-12-${d}T10:00", "Tern", "A", "High"), play("2026-12-${d}T10:03", "Tern", "A", "High", source = "ListenBrainz")) }
        assertTrue(returns(rows).songs)
    }

    @Test fun editionsAndSymbolTitlesAreGroupedLikeTopAlbums() {
        val rows = listOf(play("2026-12-20T10:00", "Ed", "A", "\u00f7"), play("2026-12-20T10:05", "Ed", "B", "\u00f7"), play("2026-12-21T10:00", "Ed", "A", "\u00f7"), play("2026-12-21T10:05", "Ed", "C", "\u00f7"), play("2026-12-20T11:00", "Ed", "D", "+"),
            play("2026-12-20T12:00", "Tern", "A", "High (Deluxe)"), play("2026-12-20T12:05", "Tern", "B", "High"), play("2026-12-21T12:00", "Tern", "A", "High"), play("2026-12-21T12:05", "Tern", "B", "High (Remastered)"))
        val r = report(rows)
        assertEquals(setOf("\u00f7" to 2, "High" to 2), r.returns!!.work(2).items.map { TrackNormalizer.albumKey(it.name).replace("high", "High") to it.days }.toSet())
        assertEquals(setOf(4, 4, 1), r.topAlbums.map { it.count }.toSet() + setOf(4))
    }

    @Test fun missingAlbumsAreCountedAndPlaceholdersLeftOut() {
        val rows = listOf("20", "21").flatMap { d -> listOf(play("2026-12-${d}T10:00", "Tern", "A", ""), play("2026-12-${d}T10:05", "Tern", "B", ""), play("2026-12-${d}T11:00", "Unknown artist", "X", "Y"), play("2026-12-${d}T11:05", "Unknown artist", "Z", "Y")) }
        val r = returns(rows)
        assertEquals(4, r.withoutAlbum); assertTrue(r.songs)
        assertEquals("songs take over, one play makes a day", listOf("A" to 2, "B" to 2), r.short().sortedBy { it.first })
    }

    @Test fun nothingAndOnePlay() {
        assertNull(report(emptyList()).returns)
        val one = returns(listOf(play("2026-12-20T10:00", "Tern", "A", "High")))
        assertTrue(one.items.isEmpty()); assertNull(one.sitting)
    }

    private fun sitting(vararg p: HistoryListenRow) = returns(p.toList()).sitting

    @Test fun aSittingIsFourDifferentSongsInARow() {
        val a = listOf("A", "B", "C", "D").mapIndexed { i, t -> play("2026-12-20T10:%02d".format(i * 4), "Tern", t, "High") }
        val s = sitting(*a.toTypedArray())!!
        assertEquals(4, s.songs); assertEquals(13, s.minutes); assertEquals(listOf("A", "B", "C", "D"), s.plays.map { it.title })
        assertNull("a repeat is not a new song", sitting(a[0], a[1], a[2], play("2026-12-20T10:12", "Tern", "C", "High")))
        assertNull("shuffle", sitting(a[0], a[1], play("2026-12-20T10:07", "Halden", "X", "Pier"), a[2], a[3]))
    }

    @Test fun thirtyMinutesOfSilenceEndASitting() {
        fun four(last: String, sec: Long) = arrayOf(play("2026-12-20T10:00", "Tern", "A", "High", sec), play("2026-12-20T10:04", "Tern", "B", "High", sec), play("2026-12-20T10:08", "Tern", "C", "High", sec), play(last, "Tern", "D", "High", sec))
        assertEquals("ends 10:12, starts 10:42", 4, sitting(*four("2026-12-20T10:42", 240))!!.songs)
        assertNull(sitting(*four("2026-12-20T10:43", 240)))
        val unknown = sitting(*four("2026-12-20T10:38", 0))!!
        assertNull("no length, no minutes", unknown.minutes)
        assertNull("without lengths only the starts are judged", sitting(*four("2026-12-20T10:39", 0)))
    }

    @Test fun aSecondReportOfAPlayDoesNotBreakASitting() {
        val a = listOf("A", "B", "C", "D").mapIndexed { i, t -> play("2026-12-20T10:%02d".format(i * 4), "Tern", t, "High") }
        assertEquals(4, sitting(a[0], a[1], play("2026-12-20T10:05", "Tern", "B", "", source = "ListenBrainz"), a[2], a[3])!!.songs)
        assertEquals(4, sitting(a[0], a[1], play("2026-12-20T10:03", "Tern", "B", "", source = "ListenBrainz"), a[2], a[3])!!.songs)
        assertNull("an unknown album in between is not a row", sitting(a[0], a[1], play("2026-12-20T10:06", "Halden", "X", ""), a[2], a[3]))
    }

    @Test fun aCompilationCanBeASitting() {
        val s = sitting(*listOf("A", "B", "C", "D").mapIndexed { i, t -> play("2026-12-20T10:%02d".format(i * 4), "Singer $t", t, "The Soundtrack", release = "rel-1") }.toTypedArray())
        assertEquals(4, s!!.songs)
    }

    @Test fun minimumDaysFollowTheLengthOfTheRange() {
        val d = LocalDate.of(2026, 1, 1)
        assertEquals(listOf(2, 2, 3, 3, 2, 3), listOf(7, 30, 365, -1, TrendsRange.custom(d, d.plusDays(29)), TrendsRange.custom(d, d.plusDays(30))).map { RecordReturns.minDays(it) })
    }

    @Test fun impossibleFiguresAreHidden() {
        val ok = returns(listOf("20", "21").flatMap { d -> listOf(play("2026-12-${d}T10:00", "Tern", "A", "High"), play("2026-12-${d}T10:05", "Tern", "B", "High")) })
        assertTrue(TrendsQa.returns(ok, 7))
        assertFalse(TrendsQa.returns(ok.copy(items = ok.items.map { it.copy(days = 8) }), 7))
        assertFalse(TrendsQa.returns(ok.copy(items = ok.items.map { it.copy(days = 1) }), 7))
        assertFalse("nothing is new in the whole history", TrendsQa.returns(ok.copy(items = ok.items.map { it.copy(isNew = true) }), -1))
    }
}
