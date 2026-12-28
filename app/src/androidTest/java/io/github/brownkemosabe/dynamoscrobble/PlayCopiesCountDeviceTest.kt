package io.github.brownkemosabe.dynamoscrobble

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Counts, on the real history, how many plays are copies. Writes figures only, never names. Runs when asked: -e copies 1 */
class PlayCopiesCountDeviceTest {
    @Test fun count() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("copies") == "1")
        val db = DynamoDbHelper.get(InstrumentationRegistry.getInstrumentation().targetContext)
        val out = db.leftOutIds(); val now = System.currentTimeMillis() / 1000L
        val t0 = android.os.SystemClock.elapsedRealtime()
        val all = PlayCopies.read(db.readableDatabase, 0L); val t1 = android.os.SystemClock.elapsedRealtime()
        val copies = PlayCopies.find(all.filter { it.id !in out }); val t2 = android.os.SystemClock.elapsedRealtime()
        android.util.Log.i("Copies", "read ${all.size} in ${t1 - t0} ms, found ${copies.size} in ${t2 - t1} ms")
        for ((name, days) in listOf("7 days" to 7, "30 days" to 30, "1 year" to 365, "all" to 40_000)) {
            val rows = all.filter { it.at >= now - days * 86_400L && it.id !in out }
            android.util.Log.i("Copies", "$name: ${rows.size} plays, ${rows.count { it.id in copies }} copies")
        }
        val byId = all.associateBy { it.id }
        android.util.Log.i("Copies", "copies by source: " + copies.groupingBy { byId.getValue(it).source.take(24) }.eachCount().entries.sortedByDescending { it.value }.take(6))
        android.util.Log.i("Copies", "plays by source: " + all.groupingBy { it.source.take(24) }.eachCount().entries.sortedByDescending { it.value }.take(8))
        val y = java.time.ZoneId.systemDefault()
        android.util.Log.i("Copies", "copies by year: " + copies.groupingBy { java.time.Instant.ofEpochSecond(byId.getValue(it).at).atZone(y).year }.eachCount().toSortedMap())
    }
}
