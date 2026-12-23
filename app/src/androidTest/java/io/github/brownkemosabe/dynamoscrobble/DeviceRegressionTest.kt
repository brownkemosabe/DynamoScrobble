package io.github.brownkemosabe.dynamoscrobble

import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabase.CursorFactory
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Runs on a real device, where the JVM unit tests cannot reach: Android's ICU regex engine and a real SQLite.
 * Both gaps let v0.432 (regex) and v0.433 (missing app_state table) crash Discover while 284 JVM tests passed.
 * Uses a scratch database name only; never touches the real dynamoscrobble.db.
 */
class DeviceRegressionTest {

    /** Redirects the helper to a scratch DB file and makes applicationContext return this wrapper. */
    private class ScratchContext(base: Context, private val name: String) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun openOrCreateDatabase(n: String, mode: Int, f: CursorFactory?): SQLiteDatabase =
            super.openOrCreateDatabase(name, mode, f)
        override fun openOrCreateDatabase(n: String, mode: Int, f: CursorFactory?, h: android.database.DatabaseErrorHandler?): SQLiteDatabase =
            super.openOrCreateDatabase(name, mode, f, h)
        override fun getDatabasePath(n: String) = super.getDatabasePath(name)
    }

    private fun helperFor(ctx: Context): DynamoDbHelper {
        val c = DynamoDbHelper::class.java.getDeclaredConstructor(Context::class.java)
        c.isAccessible = true
        return c.newInstance(ctx)
    }

    @Test
    fun v8DatabaseWithoutAppStateSelfHeals() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "qa_selfheal_${System.nanoTime()}.db"
        val ctx = ScratchContext(base, name)
        try {
            // Reproduce the field state: stamped v8, no app_state, no source_cache.
            ctx.openOrCreateDatabase(name, 0, null).use { raw ->
                raw.execSQL("CREATE TABLE scrobble_history (id INTEGER PRIMARY KEY)")
                raw.version = 8
            }
            val db = helperFor(ctx)
            assertNull(db.getAppState("discover_picks"))          // used to throw "no such table: app_state"
            db.putAppState("discover_picks", "[]")
            assertEquals("[]", db.getAppState("discover_picks"))
            db.close()
        } finally {
            base.deleteDatabase(name)
        }
    }

    @Test
    fun freshDatabaseHasAppState() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "qa_fresh_${System.nanoTime()}.db"
        val ctx = ScratchContext(base, name)
        try {
            val db = helperFor(ctx)
            db.putAppState("k", "v")
            assertEquals("v", db.getAppState("k"))
            db.close()
        } finally {
            base.deleteDatabase(name)
        }
    }

    @Test
    fun reasonTextSurvivesDashesAndColonsOnAndroidIcu() {
        val corpus = listOf(
            "Because you love Jazz: jazz", "Because you play a lot of Jazz - jazz", "Similar to X \u2013 x",
            "Fans of A \u2014 a: b", ": leading colon", "a: b: c", "x - y - z", "", "   ", "Because you love Rock: rock (rock, rock)",
            "1961 \u2022 Birthday: Name, American singer", "Sharon Jones & The Dap-Kings -",
        )
        for (s in corpus) {
            PickText.dedupeReason(s)
            PickText.historyText(s)
            PickText.historyKind(s)
            PickText.historyBlurb(s, "Title")
            PickText.historyCardMeta(s, "1961", "Jazz")
            PickText.scrubSources(s)
            PickText.asSentence(s)
            TextFix.clean(s); TextFix.line(s); TextFix.trimSeparators(s); TextFix.fixMojibake(s)
            TextFix.dropOrphanSentences(s); TextFix.decodeEntities(s); TextFix.completeSentences(s, 120); TextFix.shorten(s, 40)
        }
        assertTrue(PickText.dedupeReason("Because you love Jazz: jazz").isNotBlank())
    }

    @Test
    fun importInsertKeepsCloseRepeatsAndSkipsExactDuplicates() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "qa_import_${System.nanoTime()}.db"
        val ctx = ScratchContext(base, name)
        try {
            val db = helperFor(ctx)
            fun row(ts: Long) = HistoryListenRow(0L, "Import", "QA Band", "Song", "", "qa band", "song", 0L, ts, "", "", "", emptyList(), "", "", false)
            // Two genuine plays 90 s apart both survive; the identical row is skipped; a second run adds nothing.
            assertEquals(2, db.insertHistoryExact(listOf(row(1_700_000_000L), row(1_700_000_090L), row(1_700_000_000L))))
            assertEquals(0, db.insertHistoryExact(listOf(row(1_700_000_000L), row(1_700_000_090L))))
            // Already synced from another source within 3 s: an imported copy is skipped.
            db.insertHistoryExact(listOf(row(1_700_100_000L).copy(source = "ListenBrainz")))
            assertEquals(0, db.insertHistoryExact(listOf(row(1_700_100_001L))))
            db.close()
        } finally {
            base.deleteDatabase(name)
        }
    }

    /** v0.438: the YouTube music gate builds several regexes at class load. A pattern ICU rejects would crash every YouTube play. */
    @Test
    fun youtubeMusicGateRunsOnAndroidIcu() {
        fun v(artist: String, title: String, ms: Long, album: String = "") =
            MediaMetadataParser.parseRaw(ScrobbleSource.YOUTUBE_MUSIC, artist, title, album, ms, videoApp = true)
        val song = v("ArtistVEVO", "Maceo Parker - Pass the Peas (Official Video)", 240_000)
        assertEquals("Maceo Parker", song?.artist)
        assertEquals("Pass the Peas", song?.title)
        assertTrue(v("Nina Simone - Topic", "Feeling Good", 177_000) != null)
        assertTrue(v("Band", "Song (Live) [Live]", 200_000, "Album") != null)
        assertNull(v("Chan", "Honest Review of a phone", 600_000))
        assertNull(v("Pod", "Episode 42 - Jazz history", 3_000_000))
        assertNull(v("Radio", "lofi beats - relax", 0))
        assertNull(v("Vlogger", "My day in Mumbai", 300_000))
        assertEquals("Song", YoutubeMusicGate.cleanTitle("Song [HD]"))
        // Odd input must never throw.
        for (t in listOf("", " ", "(", "[", "\\", "- - -", "\u2013", "a".repeat(5000))) {
            runCatching { MediaMetadataParser.parseRaw(ScrobbleSource.YOUTUBE_MUSIC, t, t, t, 100_000, videoApp = true) }.getOrThrow()
        }
    }

    /** v0.439: the history filter uses a lookbehind and negative lookaheads. ICU must accept them and give the same answers as the JVM. */
    @Test
    fun historyFilterRunsOnAndroidIcu() {
        assertTrue(!MusicRelevance.isMusicEvent("The initial production version of the Boeing 707 makes its first flight.", "Four-engined single-aisle airliner family", "Boeing 707"))
        assertTrue(!MusicRelevance.isMusicEvent("About 30 million watched General Hospital, in American soap opera history.", "American television soap opera", "General Hospital"))
        assertTrue(!MusicRelevance.isMusicEvent("A band of warriors killed Count Gerhard III.", "Danish nobleman", "Niels Ebbesen"))
        assertTrue(MusicRelevance.isMusicEvent("The Doors released their eponymous debut album.", "American rock band", "The Doors"))
        assertTrue(MusicRelevance.isMusicEvent("Katharine Lee Bates writes America the Beautiful, a song.", "American patriotic song", "America the Beautiful"))
        assertTrue(MusicRelevance.isSensitiveEvent("An airliner crashes into a mountain, killing 159."))
        for (t in listOf("", "(", "[", "\\", "a".repeat(5000))) MusicRelevance.isMusicEvent(t, t, t)
    }

    /** Export, wipe, import gives the same plays; importing again over them adds nothing. Weekly figures and the local filter use the same rows. */
    @Test
    fun exportImportWeekAndLocalFilterOnARealDatabase() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val a = "qa_exp_${System.nanoTime()}.db"; val b = "qa_imp_${System.nanoTime()}.db"
        val now = 1_790_000_000L; val day = 86_400L
        val players = listOf("Musicolet", "Poweramp", "Spotify", "Symfonium", "YouTube Music")
        // 60,000 plays, one every 20 minutes back from now: 72 a day. Artists change slowly, so some are first heard this week.
        val rows = (0 until 60_000).map { i ->
            val t = now - i * 1_200L
            val artist = "Artist ${(t / day) % 900}"; val title = "Song \"${i % 5_000}\", part\n2"
            HistoryListenRow(0L, players[i % 5], artist, title, "Al, bum", TrackNormalizer.normalizeArtist(artist), TrackNormalizer.normalizeTitle(title), 200_000L,
                t, "r$i", "", "", emptyList(), "", "", loved = i == 7)
        }
        try {
            val db = helperFor(ScratchContext(base, a)); val copy = helperFor(ScratchContext(base, b))
            assertEquals(60_000, rows.chunked(2_000).sumOf { db.insertHistoryExact(it) })
            // Playlists: totals, search, and edits that are stored and removed.
            val totals = db.allSongTotals()
            assertEquals(rows.map { it.normArtist to it.normTitle }.toSet().size, totals.size)
            assertEquals(60_000, totals.sumOf { it.plays })
            for (r in listOf(Recipe.DEEPER, Recipe.RECENT_FINDS)) assertTrue(r.name, db.makePlaylist(r, 1L, emptyList(), now).size > 3)
            assertTrue(db.findSongs("artist 12 song").isNotEmpty()); assertTrue(db.findSongs("100%_nothing").isEmpty())
            val p = SavedPlaylist("one", "Mix", totals.take(3).map { it.track })
            db.savePlaylist(p); db.savePlaylist(p.copy(name = "Mix 2")); assertEquals(listOf(p.copy(name = "Mix 2")), db.savedPlaylists())
            db.deletePlaylist("one"); assertTrue(db.savedPlaylists().isEmpty())
            val w = java.io.StringWriter()
            assertEquals(60_000, db.withHistorySince(0L) { HistoryExport.write(it, w, csv = false) })
            val back = SelfHostedHistoryParser.parseLines(java.io.StringReader(w.toString()))!!.listens.map { l ->
                HistoryListenRow(0L, l.source, l.artist, l.title, l.album, TrackNormalizer.normalizeArtist(l.artist), TrackNormalizer.normalizeTitle(l.title), l.durationMs,
                    l.listenedAt, l.recordingMbid, l.releaseMbid, l.spotifyUri, emptyList(), "", "", l.loved)
            }
            assertEquals(60_000, back.chunked(2_000).sumOf { copy.insertHistoryExact(it) })
            assertEquals("a second import adds nothing", 0, back.take(5_000).let { db.insertHistoryExact(it) })
            fun all(d: DynamoDbHelper) = d.withHistorySince(0L) { s -> s.map { listOf(it.source, it.artist, it.title, it.album, it.listenedAt, it.durationMs, it.recordingMbid, it.loved) }.toList() }
            assertEquals(all(db), all(copy))
            // Chosen dates: the end is not included.
            val range = db.withHistorySince(now - 3 * day, now - 2 * day) { it.count() }
            assertEquals(rows.count { it.listenedAt >= now - 3 * day && it.listenedAt < now - 2 * day }, range)
            // Week card against a plain count of the same rows.
            val start = now - 6 * day - 5_000L
            val t0 = System.currentTimeMillis(); val week = db.weekRecap(start, now); val took = System.currentTimeMillis() - t0
            assertEquals(rows.count { it.listenedAt >= start }, week.plays)
            assertEquals(rows.count { it.listenedAt >= start - 7 * day && it.listenedAt < now - 7 * day }, week.playsBefore)
            val before = rows.filter { it.listenedAt < start }.map { it.normArtist }.toSet()
            assertEquals(rows.filter { it.listenedAt >= start }.map { it.normArtist }.toSet().count { it !in before }, week.newArtists)
            assertTrue("week card took $took ms", took < 1_500)
            // Local filter: every local player, no streaming app.
            val local = db.queryHistoryPageKeyset(null, null, DynamoDbHelper.LOCAL_FILTER, "", 500).map { it.source }.toSet()
            assertEquals(setOf("Musicolet", "Poweramp", "Symfonium"), local)
            assertTrue(db.songMarks(rows[7].normArtist, rows[7].normTitle).second)
            db.setLoved(rows[7].normArtist, rows[7].normTitle, false)
            assertTrue(!db.songMarks(rows[7].normArtist, rows[7].normTitle).second)
            db.close(); copy.close()
        } finally { base.deleteDatabase(a); base.deleteDatabase(b) }
    }
}
