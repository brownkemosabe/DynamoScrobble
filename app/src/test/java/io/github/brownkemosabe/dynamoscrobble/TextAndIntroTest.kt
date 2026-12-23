package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TextAndIntroTest {
    private val root = File(".").canonicalFile.let { if (it.name == "app") it.parentFile else it }
    private fun garble(s: String) = String(s.toByteArray(Charsets.UTF_8), charset("windows-1252"))
    private fun latin(s: String) = String(s.toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1)

    private val names = listOf("Björk", "Sigur Rós", "Café Tacvba", "Motörhead", "Beyoncé", "Кино", "Βαγγέλης", "宇多田ヒカル", "방탄소년단", "लता मंगेशकर",
        "أم كلثوم", "Don’t Stop", "“Heroes”", "Łona", "Dvořák", "Ólafur Arnalds", "🔥 Mixtape", "Hüsker Dü", "愛")

    @Test fun garbledNamesAreRepairedInEveryScript() {
        for (n in names) {
            assertEquals(n, TextFix.fixMojibake(latin(n)))
            val g = garble(n)
            if ('\uFFFD' !in g) assertEquals(n, TextFix.fixMojibake(g))
            assertTrue(n, TextFix.looksGarbled(latin(n)))
        }
        assertEquals("Café • Björk", TextFix.fixMojibake("CafÃ© • Björk"))
    }

    @Test fun goodTextIsNeverTouched() {
        for (n in names + listOf("CAFÉ…", "Live at the CAFÉ”", "« café »", "“IRMÔ”", "“IRMÃ”", "São Paulo", "Ça Ira", "À la carte", "ÉÉÉ", "naïve – déjà vu", "Ângela", "ÄÖÜ", "10°C • 5€", "Señor Coconut")) {
            assertEquals(n, TextFix.fixMojibake(n)); assertFalse(n, TextFix.looksGarbled(n))
        }
    }

    @Test fun importedFilesInOlderEncodingsAreReadRight() {
        val t = "artist,title,time\nBjörk,Jóga,1700000000"
        for (b in listOf(t.toByteArray(), byteArrayOf(-17, -69, -65) + t.toByteArray(), t.toByteArray(charset("windows-1252")), byteArrayOf(-1, -2) + t.toByteArray(Charsets.UTF_16LE)))
            assertEquals(t, TextFix.decodeBytes(b))
    }

    @Test fun historyRowsAreRepairedWithTheirKeys() {
        val r = HistoryListenRow(0L, "Import", "BjÃ¶rk", "JÃ³ga", "", "x", "y", 0L, 1L, "", "", "", emptyList(), "", "", false).repaired()
        assertEquals(listOf("Björk", "Jóga", TrackNormalizer.normalizeArtist("Björk"), TrackNormalizer.normalizeTitle("Jóga")), listOf(r.artist, r.title, r.normArtist, r.normTitle))
    }

    /** Strict rule: no garbled text in anything that ships or is published. */
    @Test fun nothingShippedIsGarbled() {
        val bad = Regex("\uFFFD|\u00C3[\u0080-\u00BF]|\u00E2\u20AC|\u00C2[\u00A0-\u00BF]")
        val files = listOf("README.md", "PRIVACY.md", "NOTICE", "CHANGELOG.md", "HISTORY.md", "CONTRIBUTING.md", "SECURITY.md").map { File(root, it) } +
            File(root, "app/src/main/res").walk().filter { it.extension == "xml" } + File(root, "app/src/main/assets").walk().filter { it.isFile } + File(root, "docs").walk().filter { it.extension == "md" }
        val hits = files.flatMap { f -> f.readLines().withIndex().filter { bad.containsMatchIn(it.value) }.map { "${f.name}:${it.index + 1}" } }
        // One changelog line may show an example of garbled text while describing the repair.
        assertTrue(hits.toString(), hits.all { it.startsWith("CHANGELOG") || it.startsWith("HISTORY") })
        val src = File(root, "app/src/main/java").walk().filter { it.extension == "kt" && it.name != "TextFix.kt" }
        assertEquals(emptyList<String>(), src.filter { bad.containsMatchIn(it.readText()) }.map { it.name }.toList())
    }

    @Test fun albumIntroSaysWhatItIsAndWhoPlays() {
        val facts = "Label: Columbia.\nPersonnel: Teo Macero (producer), Herbie Hancock (piano), Ron Carter (bass), Harvey Mason (drums, percussion), Tony Williams (drums)."
        assertEquals("With Herbie Hancock (piano), Ron Carter (bass), Harvey Mason (drums, percussion).", DailyPicker.personnelLine(facts))
        assertEquals("A 1973 jazz-funk album.\nWith Herbie Hancock (piano), Ron Carter (bass), Harvey Mason (drums, percussion).", DailyPicker.albumCardText("A 1973 jazz-funk album.", facts))
        assertTrue(DailyPicker.albumCardText("", facts).startsWith("Released on Columbia.\nWith "))
        assertEquals("With Teo Macero (producer).", DailyPicker.personnelLine("Personnel: Teo Macero (producer)."))
        assertEquals("", DailyPicker.albumCardText("", ""))
    }

    @Test fun musicBrainzCreditsNameTheMostHeardPlayers() {
        fun rel(type: String, name: String, vararg a: String) = """{"type":"$type","attributes":[${a.joinToString(",") { "\"$it\"" }}],"artist":{"name":"$name"}}"""
        val json = """{"relations":[${rel("producer", "P")}],"media":[{"tracks":[{"recording":{"relations":[${rel("instrument", "A", "bass")},${rel("instrument", "B", "guest", "Drums")}]}},{"recording":{"relations":[${rel("instrument", "B", "drums")},${rel("vocal", "C")}]}}]}]}"""
        assertEquals("B (drums), A (bass), C (vocals), P (producer)", AlbumCredits.line(json))
        assertEquals("", AlbumCredits.line("busy"))
        val rels = """{"releases":[{"id":"no","title":"Head Hunters Live","artist-credit":[{"artist":{"name":"Herbie Hancock"}}]},{"id":"yes","title":"Head Hunters","artist-credit":[{"artist":{"name":"Herbie Hancock"}}]}]}"""
        assertEquals("yes", AlbumCredits.releaseId(rels, "Herbie Hancock", "Head Hunters"))
        assertEquals("", AlbumCredits.releaseId(rels, "Someone Else", "Head Hunters"))
    }

    @Test fun aSavedTokenIsAConnectionUnlessRefused() {
        for (ok in listOf("", "Connected as someone", "Network error: timeout", "ListenBrainz unavailable (HTTP 503)")) assertFalse(ok, lbTokenRejected(ok))
        for (no in listOf("Invalid token", "HTTP 401", "HTTP 403")) assertTrue(no, lbTokenRejected(no))
        val now = File(root, "app/src/main/java/io/github/brownkemosabe/dynamoscrobble/SettingsActivity.kt").readText()
        assertTrue("pillAccount.setOnClickListener { openListenBrainzAccount() }" in now)
    }

    @Test fun lovedStateIsReadForTheRightSong() {
        val j = """{"feedback":[{"recording_mbid":"a","score":0},{"recording_mbid":"b","score":1}]}"""
        assertEquals(listOf(false, true, null, null), listOf(parseLoved(j, "a"), parseLoved(j, "b"), parseLoved(j, "c"), parseLoved("", "a")))
    }

    /** Core behaviour that must never drift: plays that reach ListenBrainz elsewhere (a linked Spotify account) feed the app. */
    @Test fun listenBrainzPullsStayWired() {
        val d = File(root, "app/src/main/java/io/github/brownkemosabe/dynamoscrobble")
        fun src(n: String) = File(d, n).readText()
        val main = src("SettingsActivity.kt")
        assertTrue("live check while the app is open", main.substringAfter("var tick = 0").substringBefore("delay(15_000L)").let { "tabNow" in it && "tabTrends" in it && "syncNowLive" in it })
        assertTrue("radios follow", "refreshRadios()" in main)
        assertTrue("on return to the app", main.substringAfter("override fun onResume()").contains("syncNowLive(showToast = false)"))
        val jobs = src("BackgroundJobs.kt")
        assertTrue("background check", "setPeriodic(6L * 3_600_000L" in jobs && listOf("syncListenBrainz(", "syncRecentWindow(", "reconcileStep(").all { it in jobs })
        assertTrue("gaps are filled", "LIVE_COUNT) BackgroundJobs.scheduleLbSyncNow" in src("SettingsNow.kt"))
        assertTrue("Discover refresh syncs too", "scheduleLbSyncNow" in src("SettingsDiscover.kt"))
        assertTrue("Spotify plays keep their name", "return \"Spotify\"" in src("HistorySyncManager.kt"))
    }

    @Test fun unknownTrackLengthStillCountsForLocalPlayers() {
        fun first(unknown: Long): Boolean {
            val sm = ScrobbleStateMachine(clockMs = { 0L })
            val a = sm.onTrackChanged(track = TrackInfo("p", "A", "T", "", 0L, unknownLengthMs = unknown), initialPosSec = 0, isPlayingNow = true, reqs = MetadataRequirements())
            return a.any { it is EngineAction.ScheduleScrobble && it.delayMs == ScrobbleStateMachine.UNKNOWN_LENGTH_MS }
        }
        assertTrue(first(ScrobbleStateMachine.UNKNOWN_LENGTH_MS)); assertFalse(first(0L))
    }

    @Test fun findSimilarNamesOnlyWhatIsSupported() {
        assertEquals("More from X", ReasonCheck.radioReason(ReasonCheck.Fit.SAME_ARTIST, "X", ""))
        assertEquals("From a radio built around X", ReasonCheck.radioReason(ReasonCheck.Fit.UNKNOWN, "X", ""))
        assertNull(ReasonCheck.radioReason(ReasonCheck.Fit.CLASH, "X", "Rock"))
    }
}
