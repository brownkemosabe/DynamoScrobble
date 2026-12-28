package io.github.brownkemosabe.dynamoscrobble

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A deleted play goes and stays gone, on a real database of its own. No account is used. */
class DeletePlayDeviceTest {
    private class Own(base: Context, private val id: String) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(n: String, m: Int): SharedPreferences = super.getSharedPreferences("$id-$n", m)
        override fun openOrCreateDatabase(n: String, m: Int, f: SQLiteDatabase.CursorFactory?) = super.openOrCreateDatabase("$id.db", m, f)
        override fun openOrCreateDatabase(n: String, m: Int, f: SQLiteDatabase.CursorFactory?, h: DatabaseErrorHandler?): SQLiteDatabase = super.openOrCreateDatabase("$id.db", m, f, h)
        override fun getDatabasePath(n: String): File = super.getDatabasePath("$id.db")
    }

    @Test fun aDeletedPlayDoesNotComeBack() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val id = "qa_delete_${System.nanoTime()}"; val ctx = Own(base, id)
        val db = DynamoDbHelper::class.java.declaredConstructors.first { it.parameterCount == 1 }.apply { isAccessible = true }.newInstance(ctx) as DynamoDbHelper
        try {
            val now = System.currentTimeMillis() / 1000L
            fun row(source: String, at: Long, title: String = "Pier") = HistoryListenRow(0L, source, "Halden", title, "North", TrackNormalizer.normalizeArtist("Halden"), TrackNormalizer.normalizeTitle(title), 200_000L, at, "", "", "", emptyList(), "", "", false)
            // One play heard by two sources, an older play of the same song, and another song.
            assertEquals(4, db.insertHistoryExact(listOf(row("spotify.com", now - 1000), row("Poweramp", now - 900), row("spotify.com", now - 90_000), row("spotify.com", now - 1000, "Quay"))))
            db.enqueuePending("LASTFM", """{"listened_at":${now - 1000},"track_metadata":{"artist_name":"Halden","track_name":"Pier"}}""", now - 1000)
            val shown = db.queryHistoryPageKeyset(beforeTs = null, beforeId = null, sourceFilter = null, searchQuery = "Pier", limit = 10).first()
            val rows = db.samePlays(shown)
            assertEquals("the folded copy goes with it", 2, rows.size)
            val before = db.historyVersion.value
            db.deletePlays(rows, listOf(DeletePlay.Remote(now - 1001, "m", "Halden", "Pier")))
            assertEquals(2, db.historyCount()); assertTrue(db.historyVersion.value > before)
            assertEquals(0, db.pendingCount("LASTFM"))
            assertEquals("a sync does not bring it back", 0, db.insertHistoryBatch(listOf(row("listenbrainz", now - 1001), row("spotify.com", now - 900))))
            assertEquals("nor an import", 0, db.insertHistoryExact(listOf(row("Poweramp", now - 900))))
            assertEquals("an end-stamped import of it stays out", 0, db.insertHistoryBatch(listOf(row("Apple Music", now - 850)), endStamped = true))
            assertEquals("a new play of the song is kept", 1, db.insertHistoryBatch(listOf(row("spotify.com", now - 10))))
        } finally { db.close(); base.deleteDatabase("$id.db"); base.deleteSharedPreferences("$id-${base.packageName}_preferences") }
    }

    @Test fun aHiddenCopyGoesToo() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val id = "qa_hidden_${System.nanoTime()}"; val ctx = Own(base, id)
        val db = DynamoDbHelper::class.java.declaredConstructors.first { it.parameterCount == 1 }.apply { isAccessible = true }.newInstance(ctx) as DynamoDbHelper
        try {
            val now = System.currentTimeMillis() / 1000L
            fun row(source: String, at: Long, title: String, ms: Long) = HistoryListenRow(0L, source, "Halden", title, "North", TrackNormalizer.normalizeArtist("Halden"), TrackNormalizer.normalizeTitle(title), ms, at, "", "", "", emptyList(), "", "", false)
            // A paused song held twice 25 minutes apart, one held under two spellings, and an older play that stays.
            db.insertHistoryExact(listOf(row("ListenBrainz", now - 9_000, "Pier", 0L), row("spotify.com", now - 7_500, "Pier", 200_000L),
                row("ListenBrainz", now - 3_000, "On The Quay", 0L), row("spotify.com", now - 2_800, "Quay", 200_000L), row("spotify.com", now - 90_000, "Pier", 200_000L)))
            for (title in listOf("Pier", "Quay")) {
                val shown = db.queryHistoryPageKeyset(beforeTs = null, beforeId = null, sourceFilter = null, searchQuery = title, limit = 10).first { it.id !in db.copyIds() }
                val rows = db.samePlays(shown)
                assertEquals(title, 2, rows.size)
                db.deletePlays(rows, emptyList())
            }
            assertEquals(1, db.historyCount()); assertTrue(db.copyIds().isEmpty())
        } finally { db.close(); base.deleteDatabase("$id.db"); base.deleteSharedPreferences("$id-${base.packageName}_preferences") }
    }
}
