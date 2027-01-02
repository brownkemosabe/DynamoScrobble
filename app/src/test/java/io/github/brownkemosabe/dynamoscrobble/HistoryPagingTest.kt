package io.github.brownkemosabe.dynamoscrobble

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Reading a ListenBrainz history page by page, against a stand-in that pages as the real server does. */
class HistoryPagingTest {
    private val now = System.currentTimeMillis() / 1000L
    private val prefs = MemoryPrefs()
    private val context: Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getPackageName() = "test"
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
    }
    private val got = HashSet<Pair<Long, String>>()
    private var requests = 0
    private var ignoreMaxTs = false

    /** [listens] are times; the title tells listens of one second apart. */
    private fun sync(listens: List<Long>): HistorySyncManager {
        val all = listens.mapIndexed { i, t -> t to "Song $i" }.sortedByDescending { it.first }
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            val body = if (url.encodedPath.endsWith("listen-count")) """{"payload":{"count":${all.size}}}""" else {
                requests++
                val max = url.queryParameter("max_ts")?.toLong()?.takeIf { !ignoreMaxTs } ?: Long.MAX_VALUE
                val min = url.queryParameter("min_ts")?.toLong()
                val hit = all.filter { it.first < max && (min == null || it.first > min) }
                // With min_ts the real server counts from the oldest end.
                val page = if (min != null) hit.takeLast(1000) else hit.take(1000)
                JSONObject().put("payload", JSONObject().put("listens", JSONArray(page.map { (t, title) ->
                    JSONObject().put("listened_at", t).put("track_metadata", JSONObject().put("artist_name", "The Example Band").put("track_name", title))
                }))).toString()
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body.toResponseBody()).build()
        }.build()
        return HistorySyncManager(context, DynamoDbHelper.get(context), http, "http://test.invalid") { rows -> rows.count { got.add(it.listenedAt to it.title) } }
    }

    @Test fun aBusyMonthIsReadToItsNewestDay() = runTest {
        val month = (0 until 2_500).map { now - 60L - it * 900L } // 26 days
        val older = (0 until 1_500).map { now - 40 * 86_400L - it * 60L }
        val r = sync(month + older).syncRecentWindow("someone", "")
        assertEquals(2_500, r.inserted)
        assertEquals(month.toSet(), got.map { it.first }.toSet())
    }

    @Test fun listensThatShareASecondAtAPageEdgeAreAllRead() = runTest {
        val edge = now - 5_000L
        val listens = (0 until 998).map { now - 1_000L - it } + List(7) { edge } + (0 until 500).map { edge - 1L - it }
        val p = sync(listens).reconcileStep("someone", "", maxPages = 20)
        assertTrue(p.done); assertEquals(listens.size, got.size)
        assertFalse(prefs.getBoolean(HistorySyncManager.KEY_INCOMPLETE, false))
        got.clear()
        assertEquals(listens.size, sync(listens).syncRecentWindow("someone", "").inserted)
    }

    @Test fun aSecondTooFullToListIsSaidAndNotWalkedAgain() = runTest {
        val one = now - 90_000L
        val listens = (0 until 300).map { now - 100L - it } + List(1_500) { one } + (0 until 50).map { one - 1L - it }
        val s = sync(listens)
        val p = s.reconcileStep("someone", "", maxPages = 20)
        assertTrue(p.done); assertEquals("everything but the 500 nobody can read", 1_350, got.size)
        assertTrue(p.message, "cannot list them all" in p.message)
        requests = 0
        val again = s.reconcileStep("someone", "", maxPages = 20)
        assertEquals("no second walk", 0, requests)
        assertTrue("and still said", again.done && "cannot list them all" in again.message)
    }

    @Test fun theNewestFirstPullCountsNoListenTwice() = runTest {
        val edge = now - 5_000L
        val fresh = (0 until 998).map { now - 1_000L - it } + List(7) { edge } + (0 until 200).map { edge - 1L - it }
        prefs.edit().putLong("lb_last_synced_ts", edge - 201L).putLong(HistorySyncManager.KEY_EXPECTED, 10_000L).apply()
        val r = sync(fresh + listOf(edge - 201L)).syncListenBrainz("someone", "")
        assertEquals(fresh.size, r.inserted)
        assertEquals(10_000L + fresh.size, prefs.getLong(HistorySyncManager.KEY_EXPECTED, 0L))
    }

    @Test fun pagingAlwaysMovesDown() = runTest {
        assertEquals(LbPaging.Next(501L, false), LbPaging.next(1000, 500L, 900L, 1_000L))
        assertEquals(LbPaging.Next(500L, false), LbPaging.next(999, 500L, 900L, 1_000L))
        assertEquals(LbPaging.Next(500L, true), LbPaging.next(1000, 500L, 500L, 501L))
        // A server that ignores max_ts must not hold the walk in place.
        for (raw in listOf(1, 999, 1000, 5_000)) for (c in listOf(2L, 500L, 501L)) assertTrue(LbPaging.next(raw, 500L, 900L, c).maxTs < c)
        ignoreMaxTs = true
        sync((0 until 1_200).map { now - 10L - it }).syncRecentWindow("someone", "", maxPages = 6)
        assertEquals(6, requests)
    }
}

private class MemoryPrefs : SharedPreferences {
    private val m = HashMap<String, Any?>()
    override fun getAll(): MutableMap<String, *> = m
    override fun getString(k: String?, d: String?) = m[k] as String? ?: d
    override fun getStringSet(k: String?, d: MutableSet<String>?) = d
    override fun getInt(k: String?, d: Int) = m[k] as Int? ?: d
    override fun getLong(k: String?, d: Long) = m[k] as Long? ?: d
    override fun getFloat(k: String?, d: Float) = m[k] as Float? ?: d
    override fun getBoolean(k: String?, d: Boolean) = m[k] as Boolean? ?: d
    override fun contains(k: String?) = k in m
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun edit() = object : SharedPreferences.Editor {
        private fun put(k: String?, v: Any?) = apply2 { m[k!!] = v }
        private fun apply2(f: () -> Unit): SharedPreferences.Editor { f(); return this }
        override fun putString(k: String?, v: String?) = put(k, v)
        override fun putStringSet(k: String?, v: MutableSet<String>?) = put(k, v)
        override fun putInt(k: String?, v: Int) = put(k, v)
        override fun putLong(k: String?, v: Long) = put(k, v)
        override fun putFloat(k: String?, v: Float) = put(k, v)
        override fun putBoolean(k: String?, v: Boolean) = put(k, v)
        override fun remove(k: String?) = apply2 { m.remove(k) }
        override fun clear() = apply2 { m.clear() }
        override fun commit() = true
        override fun apply() = Unit
    }
}
