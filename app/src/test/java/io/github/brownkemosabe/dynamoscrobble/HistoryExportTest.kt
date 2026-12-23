package io.github.brownkemosabe.dynamoscrobble

import kotlinx.coroutines.runBlocking
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.StringReader
import java.io.StringWriter
import java.time.LocalDate
import java.time.ZoneId

class HistoryExportTest {
    private val t0 = 1_700_000_000L
    private fun row(i: Int, title: String = "Song \"$i\", part\n2", source: String = "Poweramp") = HistoryListenRow(
        id = i.toLong(), source = source, artist = "Björk", title = title, album = "Al, bum", normArtist = "bjork", normTitle = "x", durationMs = 200_000L + i,
        listenedAt = t0 + i, recordingMbid = "r$i", releaseMbid = "l$i", spotifyUri = "", genres = emptyList(), pillar = "", theme = "", loved = false)

    @Test fun everythingExportedComesBack() {
        val w = StringWriter()
        assertEquals(50, HistoryExport.write((1..50).asSequence().map { row(it) }, w, csv = false))
        val r = SelfHostedHistoryParser.parseLines(StringReader(w.toString()))!!
        assertEquals(50, r.listens.size)
        val x = r.listens.first()
        assertEquals(listOf("Björk", "Song \"1\", part\n2", "Al, bum", t0 + 1, "r1", 200_001L, "l1", "Poweramp"),
            listOf(x.artist, x.title, x.album, x.listenedAt, x.recordingMbid, x.durationMs, x.releaseMbid, x.source))
        assertEquals(r.listens, SelfHostedHistoryParser.parse(w.toString()).listens)
    }

    @Test fun csvComesBackToo() {
        val w = StringWriter()
        HistoryExport.write(sequenceOf(row(1), row(2)), w, csv = true)
        val r = SelfHostedHistoryParser.parse(w.toString())
        assertEquals(listOf("Song \"1\", part\n2", "Song \"2\", part\n2"), r.listens.map { it.title })
        assertEquals(t0 + 1, r.listens.first().listenedAt)
    }

    @Test fun aFileThatIsNotLinesIsRefused() {
        assertNull(SelfHostedHistoryParser.parseLines(StringReader("[{\"artist\":\"A\"},\n{\"artist\":\"B\"}]")))
        assertNull(SelfHostedHistoryParser.parseLines(StringReader("{" + "x".repeat(200_000))))
    }

    @Test fun chosenDatesSurvivePackingAndCoverBothDays() {
        val a = LocalDate.of(2026, 3, 28); val b = LocalDate.of(2026, 3, 30)
        val r = TrendsRange.custom(b, a)
        assertTrue(TrendsRange.isCustom(r)); for (x in listOf(7, 30, 365, -1)) assertTrue(!TrendsRange.isCustom(x))
        assertEquals(a to b, TrendsRange.days(r))
        assertEquals(LocalDate.of(2005, 1, 1) to LocalDate.of(2026, 12, 31), TrendsRange.days(TrendsRange.custom(LocalDate.of(2005, 1, 1), LocalDate.of(2026, 12, 31))))
        // Clocks go forward on 29 March 2026 in London: three days, one hour short.
        val (s, e) = TrendsRange.bounds(r, ZoneId.of("Europe/London"))
        assertEquals(3 * 86_400L - 3_600L, e - s)
        assertEquals("28 Mar to 30 Mar 2026", TrendsRange.label(r))
    }

    @Test fun weekChangeNeedsEnoughToCompare() {
        assertEquals(50, WeekRecap(150, 100, 0, 0, null).change)
        assertEquals(-25, WeekRecap(75, 100, 0, 0, null).change)
        assertNull(WeekRecap(75, 3, 0, 0, null).change)
    }

    @Test fun loveIsSentTheWayListenBrainzDocumentsIt() = runBlocking {
        var seen = ""
        val http = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.request(); val b = okio.Buffer().also { r.body!!.writeTo(it) }
            seen = "${r.method} ${r.url} ${r.header("Authorization")} ${b.readUtf8()}"
            okhttp3.Response.Builder().request(r).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("OK").body("{}".toResponseBody()).build()
        }.build()
        val c = ListenBrainzClient(File(System.getProperty("java.io.tmpdir"), "love_test"), "http://test.invalid", http)
        assertEquals(SubmitResult.Success, c.submitFeedback("tok", "mb-1", 1))
        assertTrue(seen, seen.startsWith("POST http://test.invalid/1/feedback/recording-feedback Token tok ") && "\"recording_mbid\":\"mb-1\"" in seen && "\"score\":1" in seen)
        assertTrue(c.submitFeedback("tok", "", 1) is SubmitResult.ClientRejected)
    }

    @Test fun aDoubleTapOpensOneSheet() {
        assertTrue(SheetGate.pass(10_000L)); assertTrue(!SheetGate.pass(10_100L)); assertTrue(SheetGate.pass(10_500L))
    }
}
