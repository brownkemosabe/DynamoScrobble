package io.github.brownkemosabe.dynamoscrobble

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every figure leaves the same plays out, on a real database of its own. */
class LeftOutPlaysDeviceTest {
    private class Own(base: Context, private val id: String) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(n: String, m: Int): SharedPreferences = super.getSharedPreferences("$id-$n", m)
        override fun openOrCreateDatabase(n: String, m: Int, f: SQLiteDatabase.CursorFactory?) = super.openOrCreateDatabase("$id.db", m, f)
        override fun openOrCreateDatabase(n: String, m: Int, f: SQLiteDatabase.CursorFactory?, h: DatabaseErrorHandler?): SQLiteDatabase = super.openOrCreateDatabase("$id.db", m, f, h)
        override fun getDatabasePath(n: String): File = super.getDatabasePath("$id.db")
    }

    @Test fun everyFigureAgreesOnWhatIsMusic() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val id = "qa_leftout_${System.nanoTime()}"; val ctx = Own(base, id)
        val db = DynamoDbHelper::class.java.declaredConstructors.first { it.parameterCount == 1 }.apply { isAccessible = true }.newInstance(ctx) as DynamoDbHelper
        try {
            val now = System.currentTimeMillis() / 1000L; var t = now - 3_000L
            fun row(source: String, artist: String, title: String, mbid: String = "", album: String = "", uri: String = "") = HistoryListenRow(0L, source, artist, title, album, TrackNormalizer.normalizeArtist(artist),
                TrackNormalizer.normalizeTitle(title), 200_000L, t.also { t -= 400L }, mbid, "", uri, emptyList(), "", "", false)
            val talk = listOf(row("youtube.com", "Some Host Needs A Friend", "Guest One (Full Episode)"), row("youtube.com", "Some Host Needs A Friend", "Guest Two - Full Episode"), row("youtube.com", "Some Host Needs A Friend", "A Host Announces A Thing"),
                row("spotify.com", "Some Show", "A guest", uri = "spotify:episode:1"), row("com.netflix.mediaclient", "A Series", "Part 1"))
            val music = listOf(row("youtube.com", "The Barn Owls", "Live At The Barn"), row("youtube.com", "The Barn Owls", "Second Set"), row("youtube.com", "Comedian", "The Podcast Sketch", mbid = "11111111-1111-1111-1111-111111111111"),
                row("Poweramp", "Tern", "Episode", album = "High Pasture"), row("spotify.com", "Halden", "Pier", album = "North"))
            assertEquals(10, db.insertHistoryExact(talk + music))
            assertEquals(5, db.leftOutIds().size)
            assertEquals("nothing is deleted", 10, db.historyCount())
            val zone = ZoneId.systemDefault()
            fun all() = db.withMusicSince(0L) { r -> r.map { it.artist }.toSet() }
            assertEquals(setOf("The Barn Owls", "Comedian", "Tern", "Halden"), all())
            assertEquals(4, db.listeningProfile(now, zone).artists); assertEquals(5, db.listeningProfile(now, zone).songs); assertEquals(2, db.listeningProfile(now, zone).albums)
            assertEquals(5, db.weekRecap(now - 6 * 86_400L, now).plays)
            assertEquals(4, db.getArtistPlayCounts().size); assertEquals(4, db.getArtistTasteStats(now).size); assertEquals(5, db.songTotals().size); assertEquals(5, db.musicCountSince(0L))
            // The listener's word beats the rule, both ways, and can be taken back.
            val before = db.historyVersion.value
            androidx.preference.PreferenceManager.getDefaultSharedPreferences(ctx).edit().putStringSet(MusicMarks.NOT_MUSIC, setOf(TrackNormalizer.normalizeArtist("The Barn Owls"))).putStringSet(MusicMarks.IS_MUSIC, setOf(TrackNormalizer.normalizeArtist("Some Host Needs A Friend"))).commit()
            db.marksChanged(); assertTrue(db.historyVersion.value > before)
            assertEquals(setOf("Some Host Needs A Friend", "Comedian", "Tern", "Halden"), all()); assertEquals(6, db.musicCountSince(0L))
            androidx.preference.PreferenceManager.getDefaultSharedPreferences(ctx).edit().clear().commit(); db.marksChanged()
            assertEquals(5, db.musicCountSince(0L))
            // The real database is whole.
            DynamoDbHelper.get(base).readableDatabase.rawQuery("PRAGMA quick_check(3)", null).use { c -> c.moveToFirst(); assertEquals("ok", c.getString(0)) }
        } finally { db.close(); base.deleteDatabase("$id.db"); base.deleteSharedPreferences("$id-${base.packageName}_preferences") }
    }
}
