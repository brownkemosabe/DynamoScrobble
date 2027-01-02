package io.github.brownkemosabe.dynamoscrobble

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Collections

/** What is sent, kept and dropped. An interceptor stands in for the servers. */
class SendQueueTest {
    private val realNow = 1_700_000_000L
    private val tooHigh = """{"code":400,"error":"Value for key listened_at is too high."}"""
    private val dir: File = Files.createTempDirectory("send_queue").toFile()
    private val sent: MutableList<List<Long>> = Collections.synchronizedList(mutableListOf())

    private fun server(answer: (Request, List<Long>) -> Triple<Int, String, Boolean>) = OkHttpClient.Builder().addInterceptor { chain ->
        val r = chain.request()
        val body = okio.Buffer().also { r.body?.writeTo(it) }.readUtf8()
        val times = runCatching { JSONObject(body).getJSONArray("payload").let { a -> (0 until a.length()).map { a.getJSONObject(it).getLong("listened_at") } } }.getOrDefault(emptyList())
        sent.add(times)
        val (code, text, dated) = answer(r, times)
        Response.Builder().request(r).protocol(Protocol.HTTP_1_1).code(code).message("x").body(text.toResponseBody())
            .apply { if (dated) header("Date", java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(java.time.Instant.ofEpochSecond(realNow).atZone(java.time.ZoneOffset.UTC))) }.build()
    }.build()

    /** Refuses what the real server refuses: an hour or more ahead of its own clock. */
    private fun listenBrainz(dated: Boolean = true) = server { _, t -> if (t.any { it >= realNow + 3600L }) Triple(400, tooHigh, dated) else Triple(200, "{}", dated) }
    private fun client(http: OkHttpClient, phoneNow: Long = realNow, fixed: MutableList<Pair<Long, Long>> = mutableListOf()) =
        ListenBrainzClient(dir, "http://test.invalid", http, { phoneNow * 1000L }) { _, _, from, to -> fixed.add(from to to) }
    private fun play(at: Long, title: String = "Paper Lantern") = ListenPayload(at, "The Example Band", title, "", 240_000L)
    private fun waiting() = dir.listFiles()!!.map { JSONObject(it.readText()).getLong("listened_at") }.sorted()

    @Test fun aPlayMadeWithTheClockAheadIsSentWithItsRealTime() = runBlocking {
        val phone = realNow + 7_200L
        val fixed = mutableListOf<Pair<Long, Long>>()
        val c = client(listenBrainz(), phone, fixed)
        val p = play(phone - 120L)
        assertEquals(SubmitResult.Success, c.submitSingleAndFlushQueue("t", p, c.hold(p)))
        assertEquals(listOf(listOf(phone - 120L), listOf(realNow - 120L)), sent)
        assertEquals(listOf(phone - 120L to realNow - 120L), fixed)
        assertEquals(emptyList<Long>(), waiting())
    }

    @Test fun withoutAServerTimeThePlayIsKept() = runBlocking {
        val phone = realNow + 7_200L
        val c = client(listenBrainz(dated = false), phone)
        val p = play(phone - 120L)
        val r = c.submitSingleAndFlushQueue("t", p, c.hold(p))
        assertTrue(r is SubmitResult.RetryableError && r.clockAheadSec == 0L)
        assertEquals(listOf(phone - 120L), waiting())
    }

    @Test fun onePlayFromTheFutureHoldsUpNobody() = runBlocking {
        // The clock is right again; a play from before is dated two hours ahead.
        val c = client(listenBrainz())
        c.enqueue(play(realNow - 500L)); c.enqueue(play(realNow + 7_200L)); c.enqueue(play(realNow - 100L, "Second Song"))
        assertEquals(2, c.flushQueue("t"))
        assertEquals("not guessed at", listOf(realNow + 7_200L), waiting())
        assertEquals("and not asked about", 1, sent.size)
    }

    @Test fun aQueueFromAWrongClockIsPutRightOnePlayAtATime() = runBlocking {
        val phone = realNow + 90_000L
        val fixed = mutableListOf<Pair<Long, Long>>()
        val c = client(listenBrainz(), phone, fixed)
        c.enqueue(play(realNow - 9_000L, "Made Before")); c.enqueue(play(phone - 600L)); c.enqueue(play(phone - 300L, "Second Song"))
        assertEquals(3, c.flushQueue("t"))
        assertEquals(emptyList<Long>(), waiting())
        assertEquals(listOf(phone - 600L to realNow - 600L, phone - 300L to realNow - 300L), fixed)
    }

    @Test fun onlyListenBrainzItselfCanRefuseAPlayForGood() = runBlocking {
        for ((code, text) in listOf(400 to "<html>Bad Request</html>", 400 to "", 400 to "[]", 400 to "{}", 404 to """{"error":"no"}""", 408 to "", 413 to "<html>", 418 to "{}", 429 to "{}", 502 to "x")) {
            val c = client(server { _, _ -> Triple(code, text, false) })
            c.enqueue(play(realNow - 500L)); c.enqueue(play(realNow - 100L))
            assertEquals(0, c.flushQueue("t"))
            assertEquals("HTTP $code $text", 2, c.queuedCount())
            dir.listFiles()!!.forEach { it.delete() }
        }
        val c = client(server { _, t -> if (realNow - 500L in t) Triple(400, """{"code":400,"error":"bad artist"}""", false) else Triple(200, "{}", false) })
        c.enqueue(play(realNow - 500L)); c.enqueue(play(realNow - 100L))
        assertEquals("the good one goes, the refused one is dropped", 1, c.flushQueue("t"))
        assertEquals(0, c.queuedCount())
    }

    @Test fun twoClientsNeverSendTheSameQueue() = runBlocking {
        val http = server { _, _ -> Thread.sleep(150L); Triple(200, "{}", false) }
        val a = client(http); val b = client(http)
        repeat(5) { a.enqueue(play(realNow - 1_000L * (it + 1))) }
        val n = listOf(a, b).map { async(Dispatchers.IO) { it.flushQueue("t") } }.awaitAll()
        assertEquals(5, n.sum()); assertEquals(1, sent.size)
    }

    @Test fun aHeldPlayCountsAsWaiting() {
        val c = client(listenBrainz())
        assertFalse(c.hasWaiting())
        val held = c.hold(play(realNow))
        assertTrue(c.hasWaiting()); assertEquals(0, c.queuedCount())
        c.release(held)
        assertFalse(c.hasWaiting())
    }

    @Test fun lastFmRefusesOnlyInItsOwnWords() = runBlocking {
        val creds = LastFmCredentials("k", "s", "sk")
        suspend fun ask(code: Int, text: String) = LastFmClient("http://test.invalid/", server { _, _ -> Triple(code, text, false) }).scrobbleBatch(creds, listOf(play(realNow)), nowSec = realNow)
        for ((code, text) in listOf(403 to "<html>Blocked</html>", 404 to "", 408 to "timeout", 400 to "{}", 400 to "[1]", 403 to """{"error":"no"}""", 429 to "", 500 to ""))
            assertTrue("HTTP $code $text", ask(code, text) is SubmitResult.RetryableError)
        assertTrue(ask(400, """{"error":6,"message":"Invalid parameters"}""") is SubmitResult.ClientRejected)
        assertTrue(ask(403, """{"error":9,"message":"Invalid session key"}""") is SubmitResult.AuthError)
        assertTrue(ask(400, """{"error":29,"message":"Rate limit"}""") is SubmitResult.RetryableError)
        assertEquals(SubmitResult.Success, ask(200, "{}"))
    }
}
