package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfHostedHistoryParserTest {
    private val t0 = 1_765_929_600L

    @Test fun jsonArrayWithAliases() {
        val r = SelfHostedHistoryParser.parse("""[{"artist_name":"Band A","trackName":"Song 1","releaseName":"LP","listened_at":$t0,"recording_mbid":"m1"}]""")
        assertEquals(1, r.listens.size)
        val l = r.listens[0]
        assertEquals("Band A", l.artist); assertEquals("Song 1", l.title); assertEquals("LP", l.album)
        assertEquals(t0, l.listenedAt); assertEquals("m1", l.recordingMbid)
    }

    @Test fun wrappedArrayAndNestedTrackMetadata() {
        val r = SelfHostedHistoryParser.parse("""{"listens":[{"listened_at":$t0,"track_metadata":{"artist_name":"B","track_name":"S","release_name":"R"}}]}""")
        assertEquals(1, r.listens.size); assertEquals("B", r.listens[0].artist); assertEquals("R", r.listens[0].album)
    }

    @Test fun jsonLines() {
        val r = SelfHostedHistoryParser.parse("{\"artist\":\"A\",\"title\":\"T1\",\"timestamp\":$t0}\n{\"artist\":\"A\",\"title\":\"T2\",\"timestamp\":${t0 + 5}}\n")
        assertEquals(2, r.listens.size); assertEquals(t0, r.minTs); assertEquals(t0 + 5, r.maxTs)
    }

    @Test fun csvCommaAndTabAndQuotes() {
        val c = SelfHostedHistoryParser.parse("artist,track,played_at\n\"Doe, Jane\",\"Say \"\"Hi\"\"\",$t0\nB,S,${t0 + 1}\n")
        assertEquals(2, c.listens.size); assertEquals("Doe, Jane", c.listens[0].artist); assertEquals("Say \"Hi\"", c.listens[0].title)
        val tsv = SelfHostedHistoryParser.parse("artist\ttitle\ttime\nA\tT\t$t0\n")
        assertEquals(1, tsv.listens.size)
    }

    @Test fun timeFormats() {
        assertEquals(t0, SelfHostedHistoryParser.parseTime("$t0"))
        assertEquals(t0, SelfHostedHistoryParser.parseTime("${t0}000"))
        assertEquals(1_765_929_600L, SelfHostedHistoryParser.parseTime("2025-12-17T00:00:00Z"))
        assertEquals(1_765_929_600L, SelfHostedHistoryParser.parseTime("2025-12-17T05:30:00+05:30"))
        assertEquals(null, SelfHostedHistoryParser.parseTime("yesterday"))
        assertEquals(t0, SelfHostedHistoryParser.parseTime("${t0}000000")) // microseconds
        assertEquals(t0, SelfHostedHistoryParser.parseTime("${t0}000000000")) // nanoseconds
        assertEquals(null, SelfHostedHistoryParser.parseTime("1000")) // 1970: not a listening time
        assertEquals(null, SelfHostedHistoryParser.parseTime("99999999999999999999"))
    }

    @Test fun skipsAreCounted() {
        val r = SelfHostedHistoryParser.parse("""[{"artist":"","title":"T","time":$t0},{"artist":"A","title":"T"},{"artist":"A","title":"T","time":"soon"},{"artist":"A","title":"Ok","time":$t0}]""")
        assertEquals(1, r.listens.size); assertEquals(1, r.skippedNoIdentity); assertEquals(1, r.skippedNoTime); assertEquals(1, r.skippedBadTime)
    }

    @Test fun inFileDuplicatesCollapse() {
        val r = SelfHostedHistoryParser.parse("""[{"artist":"A","title":"T","time":$t0},{"artist":"a","title":"t","time":$t0},{"artist":"A","title":"T","time":${t0 + 90}}]""")
        assertEquals(2, r.listens.size); assertEquals(1, r.duplicatesInFile)
    }

    @Test fun emptyAndMalformedNeverThrow() {
        assertTrue(SelfHostedHistoryParser.parse("").listens.isEmpty())
        assertTrue(SelfHostedHistoryParser.parse("[{\"artist\":").listens.isEmpty())
        assertTrue(SelfHostedHistoryParser.parse("not a history file").listens.isEmpty())
    }

    @Test fun bomIsIgnoredAndRowCapReportsTruncation() {
        val big = StringBuilder("\uFEFF[")
        for (i in 0 until SelfHostedHistoryParser.MAX_ROWS + 3) { if (i > 0) big.append(','); big.append("{\"artist\":\"A\",\"title\":\"T$i\",\"time\":${t0 + i}}") }
        big.append("]")
        val r = SelfHostedHistoryParser.parse(big.toString())
        assertEquals(SelfHostedHistoryParser.MAX_ROWS, r.listens.size); assertEquals(3, r.truncated)
    }
}
