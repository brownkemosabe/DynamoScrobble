package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class ListeningProfileTest {
    private fun albumsIn(rows: List<Triple<String, String, String>>) = AlbumGroups(rows.map { (a, t, r) -> AlbumPlays.of(a, t, r, 1, 1L) }).count()

    @Test fun emptyHistoryHasNoStreak() = assertEquals(Streaks(0, 0), ProfileCalc.streaks(emptyList(), 100))

    @Test fun streakSurvivesUntilTheDayAfter() {
        assertEquals(Streaks(3, 3), ProfileCalc.streaks(listOf(98, 99, 100), 100))
        assertEquals(Streaks(3, 3), ProfileCalc.streaks(listOf(97, 98, 99), 100))
        assertEquals(Streaks(0, 3), ProfileCalc.streaks(listOf(96, 97, 98), 100))
    }

    @Test fun longestIsKeptApartFromCurrent() = assertEquals(Streaks(1, 4), ProfileCalc.streaks(listOf(1, 2, 3, 4, 50, 100), 100))

    @Test fun futureDaysDoNotCount() = assertEquals(Streaks(1, 1), ProfileCalc.streaks(listOf(100, 101, 102), 100))

    @Test fun daysFollowTheLocalClockAcrossSummerTime() {
        val london = ZoneId.of("Europe/London")
        // 28 Mar 2026 23:30 GMT, then 29 Mar 23:30 BST: two neighbouring local days, 23 hours apart.
        val a = LocalDate.of(2026, 3, 28).atTime(23, 30).atZone(london).toEpochSecond()
        val b = LocalDate.of(2026, 3, 29).atTime(23, 30).atZone(london).toEpochSecond()
        assertEquals(listOf(LocalDate.of(2026, 3, 28).toEpochDay(), LocalDate.of(2026, 3, 29).toEpochDay()), ProfileCalc.localDays(sequenceOf(a, b), london))
    }

    @Test fun quarterHourBucketsKeepHalfAndQuarterHourZonesOnTheRightDay() {
        for (z in listOf("Asia/Kolkata", "Asia/Kathmandu", "Australia/Eucla")) {
            val zone = ZoneId.of(z)
            val midnight = LocalDate.of(2026, 12, 23).atStartOfDay(zone).toEpochSecond()
            for (ts in listOf(midnight - 1, midnight, midnight + 899)) {
                assertEquals(z, HistoryDays.dayOf(ts, zone), HistoryDays.dayOf(ts / 900 * 900, zone))
            }
        }
    }

    @Test fun samePlayFromTwoSourcesCountsOnceButARepeatCounts() {
        val t = 1_700_000_000L
        val s = ProfileCalc.songStats(listOf(SongPlay(t + 600, "Poweramp"), SongPlay(t + 1, "ListenBrainz"), SongPlay(t, "Poweramp")))
        assertEquals(2, s.count)
        assertEquals(t + 600, s.lastAt)
    }

    @Test fun dayLabels() {
        val today = LocalDate.of(2026, 12, 23)
        fun l(d: LocalDate) = HistoryDays.label(d, today, "Today", "Yesterday")
        assertEquals("Today", l(today))
        assertEquals("Yesterday", l(today.minusDays(1)))
        assertEquals("Thu 14 May", l(LocalDate.of(2026, 5, 14)))
        assertEquals("Sun 14 Dec 2025", l(LocalDate.of(2025, 12, 14)))
    }

    @Test fun aCompilationCountsOnceAndMixedRowsAreNotDoubled() {
        assertEquals(1, albumsIn((1..20).map { Triple("artist $it", "soul hits", "r1") }))
        assertEquals(1, albumsIn(listOf(Triple("a", "one", ""), Triple("a", "one", "r1"), Triple("a", "one", "r2"))))
        assertEquals(2, albumsIn(listOf(Triple("a", "greatest hits", ""), Triple("b", "greatest hits", ""))))
    }

    @Test fun placeholdersAreCaughtAfterNormalising() {
        for (n in listOf("N/A", "Unknown Artist", "<unknown>", "Various Artists")) assertEquals(n, false, TrendsQa.realNormalized(TrackNormalizer.normalizeArtist(n)))
        assertEquals(true, TrendsQa.realNormalized("nina simone"))
    }

    private val kolkata = ZoneId.of("Asia/Kolkata")
    private val noon = LocalDate.of(2026, 12, 24).atTime(12, 10).atZone(kolkata).toEpochSecond()

    @Test fun savedFiguresComeBackUnchanged() {
        val stamp = FiguresStamp.of("151517|1700000000", noon, kolkata)
        for (p in listOf(
            ListeningProfile(Streaks(3, 40), 10, 5, 4, Obsession("Sigur Rós", "A \"quoted\" | song", "", 7)),
            ListeningProfile(Streaks(0, 0), 0, 0, 0, null),
        )) assertEquals(stamp to p, SavedFigures.profile(SavedFigures.encode(stamp, p)))
        for (w in listOf(WeekRecap(90, 80, 4, 30, "Björk" to 6), WeekRecap(0, 0, 0, 0, null, hasPast = false))) {
            assertEquals(stamp to w, SavedFigures.week(SavedFigures.encode(stamp, w)))
        }
    }

    @Test fun unreadableSavedFiguresAreIgnored() {
        for (raw in listOf(null, "", "{}", "[]", "not json", "{\"plays\":\"1\",\"hour\":1}")) {
            assertEquals(null, SavedFigures.profile(raw))
            assertEquals(null, SavedFigures.week(raw))
        }
    }

    @Test fun savedFiguresAreOnlyCurrentForTheSamePlaysAndHour() {
        val saved = FiguresStamp.of("10|5", noon, kolkata)
        assertEquals(FiguresStamp.Match.SAME, saved.match(FiguresStamp.of("10|5", noon + 60, kolkata)))
        assertEquals(FiguresStamp.Match.SAME_DAY, saved.match(FiguresStamp.of("11|6", noon + 60, kolkata)))
        assertEquals(FiguresStamp.Match.SAME_DAY, saved.match(FiguresStamp.of("10|5", noon + 3_600, kolkata)))
        assertEquals("the day turned over", FiguresStamp.Match.OLDER, saved.match(FiguresStamp.of("10|5", noon + 12 * 3_600, kolkata)))
        assertEquals("another time zone", FiguresStamp.Match.OLDER, saved.match(FiguresStamp.of("10|5", noon, ZoneId.of("Asia/Dubai"))))
    }
}
