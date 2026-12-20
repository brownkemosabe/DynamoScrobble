package com.example.listenbrainzpoweramp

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
}
