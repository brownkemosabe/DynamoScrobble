package io.github.brownkemosabe.dynamoscrobble

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabase.CursorFactory
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Cold-start cover speed for a Discover-sized set of albums, on real servers. Uses a scratch cache and database.
 * Runs only when asked: `am instrument -e coverSpeed 1 -e class ...CoverSpeedDeviceTest`.
 */
class CoverSpeedDeviceTest {
    private class Scratch(base: Context, private val id: String) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getCacheDir(): File = File(baseContext.cacheDir, id).apply { mkdirs() }
        override fun getFilesDir(): File = File(baseContext.cacheDir, "$id-files").apply { mkdirs() }
        override fun openOrCreateDatabase(n: String, m: Int, f: CursorFactory?) = super.openOrCreateDatabase("$id.db", m, f)
        override fun openOrCreateDatabase(n: String, m: Int, f: CursorFactory?, h: DatabaseErrorHandler?): SQLiteDatabase = super.openOrCreateDatabase("$id.db", m, f, h)
        /** Covers of music on the phone would answer at once and hide what the network does. */
        override fun getContentResolver(): android.content.ContentResolver = throw UnsupportedOperationException()
        override fun getDatabasePath(n: String): File = super.getDatabasePath("$id.db")
    }

    @Test fun coldCovers() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("coverSpeed") == "1")
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val id = "qa_covers_${System.nanoTime()}"
        val ctx = Scratch(base, id)
        val c = ArtworkRepository::class.java.getDeclaredConstructor(Context::class.java).apply { isAccessible = true }
        val repo = c.newInstance(ctx) as ArtworkRepository
        // Its own empty database, or covers found in an earlier run would answer from the app's.
        val made = DynamoDbHelper::class.java.declaredConstructors.first { it.parameterCount == 1 }.apply { isAccessible = true }.newInstance(ctx)
        ArtworkRepository::class.java.getDeclaredField("db").apply { isAccessible = true }.set(repo, made)
        try {
            val token = SecurePrefs.getSecret(base, "discogs_token")
            repo.warmConnections(); Thread.sleep(2_500) // as when the app opens
            val seen = java.util.Collections.synchronizedMap(LinkedHashMap<String, android.graphics.Bitmap>())
            fun round(name: String, asks: List<Triple<String, String, ArtHints>>) {
                val start = System.currentTimeMillis()
                val done = java.util.Collections.synchronizedList(ArrayList<Long>()); val missing = java.util.Collections.synchronizedList(ArrayList<String>())
                runBlocking {
                    withTimeoutOrNull(25_000L) {
                        asks.map { (a, b, h) ->
                            async(Dispatchers.IO) {
                                val bmp = repo.resolveBitmap(repo.buildCacheKey("album", a, b), "album", a, b, "", token, h)
                                if (bmp != null) { done.add(System.currentTimeMillis() - start); seen["$a / $b"] = bmp } else missing.add("$a - $b")
                            }
                        }.awaitAll()
                    }
                }
                val t = done.sorted()
                android.util.Log.i("CoverSpeed", "$name: found ${t.size}/${asks.size}, under 2 s ${t.count { it < 2_000 }}, first=${t.firstOrNull()} half=${t.getOrNull(asks.size / 2)} last=${t.lastOrNull()} missing=$missing")
            }
            round("one screen of songs", SONGS.take(12).map { (a, b) -> Triple(a, b, ArtHints(track = b)) })
            round("one screen of albums", ALBUMS.take(12).map { (a, b) -> Triple(a, b, ArtHints(albumKnown = true)) })
            round("rest of albums", ALBUMS.drop(12).map { (a, b) -> Triple(a, b, ArtHints(albumKnown = true)) })
            round("small labels", SMALL.map { (a, b) -> Triple(a, b, ArtHints(albumKnown = true)) })
            // Every cover with its name, so a person can check that each is the right one.
            val cell = 200; val cols = 8
            val sheet = android.graphics.Bitmap.createBitmap(cols * cell, ((seen.size + cols - 1) / cols).coerceAtLeast(1) * (cell + 24), android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(sheet); val ink = android.graphics.Paint().apply { color = android.graphics.Color.WHITE; textSize = 15f }
            seen.entries.forEachIndexed { i, (name, b) ->
                val x = i % cols * cell; val y = i / cols * (cell + 24)
                canvas.drawBitmap(b, null, android.graphics.Rect(x, y, x + cell - 4, y + cell - 4), null); canvas.drawText(name.take(28), x.toFloat(), y + cell + 12f, ink)
            }
            File(base.cacheDir, "cover_sheet.png").outputStream().use { sheet.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        } finally {
            File(base.cacheDir, id).deleteRecursively()
            File(base.cacheDir, "$id-files").deleteRecursively()
            base.deleteDatabase("$id.db")
        }
    }

    private companion object {
        val SONGS = listOf("Sade" to "Hang On to Your Love", "Detroit Emeralds" to "Feel The Need In Me", "Kirk Knuffke" to "Safety Shoes", "Lucille Spann" to "Women's Lib",
            "Idris Muhammad" to "Kabsha", "Stevie Wonder" to "Pastime Paradise", "Khruangbin" to "Time (You and I)", "Leo's Sunshipp" to "Madame Butterfly",
            "Steely Dan" to "Reelin' In The Years", "SWV" to "Rain", "Herbie Hancock" to "Chameleon", "Michael McDonald" to "I Keep Forgettin'")
        val SMALL = listOf("Mount Eerie" to "A Crow Looked at Me", "Grouper" to "Ruins", "Nala Sinephro" to "Space 1.8", "Hiroshi Yoshimura" to "Green",
            "Mammal Hands" to "Captured Spirits", "The Caretaker" to "An Empty Bliss Beyond This World", "Sam Gendel" to "Satin Doll", "Domenique Dumont" to "Comme Ça")
        val ALBUMS = listOf(
            "Miles Davis" to "Kind of Blue", "John Coltrane" to "A Love Supreme", "Curtis Mayfield" to "Curtis",
            "Marvin Gaye" to "What's Going On", "Stevie Wonder" to "Innervisions", "Joni Mitchell" to "Blue",
            "Nick Drake" to "Pink Moon", "Talk Talk" to "Spirit of Eden", "Can" to "Tago Mago", "Neu!" to "Neu!",
            "Fela Kuti" to "Zombie", "Television" to "Marquee Moon", "Portishead" to "Dummy", "Radiohead" to "In Rainbows",
            "Nina Simone" to "Pastel Blues", "Funkadelic" to "Maggot Brain", "Sly & The Family Stone" to "Fresh",
            "Donny Hathaway" to "Extension of a Man", "Alice Coltrane" to "Journey in Satchidananda", "Kate Bush" to "Hounds of Love",
            "The Cure" to "Disintegration", "Slowdive" to "Souvlaki", "Björk" to "Homogenic", "Bill Evans" to "Moon Beams",
        )
    }
}
