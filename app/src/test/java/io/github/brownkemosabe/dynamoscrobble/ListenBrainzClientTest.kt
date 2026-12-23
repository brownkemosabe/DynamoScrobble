package io.github.brownkemosabe.dynamoscrobble

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class ListenBrainzClientTest {

    @Test fun aPlaySavedBeforeSendingIsNeverLost() = runBlocking {
        val dir = Files.createTempDirectory("lb_hold_test").toFile()
        val client = ListenBrainzClient(dir, "http://127.0.0.1:9")
        val play = ListenPayload(1_700_000_000L, "A", "T", "", 200_000L)
        fun names() = dir.listFiles()!!.map { it.name.substringAfterLast('.') }
        val held = client.hold(play)!!
        assertEquals(0, client.queuedCount())
        client.adoptHeld(); assertEquals(listOf("hold"), names()) // still in use
        // The app was stopped here: the next flush takes it over.
        client.adoptHeld(held.lastModified() + ListenBrainzClient.HOLD_STALE_MS)
        assertEquals(listOf("json"), names()); assertEquals(1, client.queuedCount())
        dir.listFiles()!!.forEach { it.delete() }
        // A normal send with no network: one queued copy, no leftover.
        assertTrue(client.submitSingleAndFlushQueue("t", play, client.hold(play)) is SubmitResult.RetryableError)
        assertEquals(listOf("json"), names())
    }

    @Test
    fun validateSubmitAndOfflineQueueFlushWorkEndToEnd() = runBlocking {
        val queueDir = Files.createTempDirectory("lb_queue_test").toFile()
        val capturedBodies = mutableListOf<Pair<String, String>>()

        val server = ServerSocket(0)
        val port = server.localPort
        val failNextSubmit = AtomicBoolean(true)

        val t = thread {
            while (!server.isClosed) {
                val sock = try {
                    server.accept()
                } catch (_: Exception) {
                    break
                }
                sock.use { s ->
                    val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                    val requestLine = reader.readLine() ?: return@use
                    var contentLength = 0
                    var line: String?
                    while (true) {
                        line = reader.readLine()
                        if (line.isNullOrEmpty()) break
                        if (line.startsWith("Content-Length:", ignoreCase = true)) {
                            contentLength = line.substringAfter(':').trim().toInt()
                        }
                    }
                    val bodyChars = CharArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val n = reader.read(bodyChars, read, contentLength - read)
                        if (n < 0) break
                        read += n
                    }
                    val body = String(bodyChars, 0, read)
                    capturedBodies.add(requestLine to body)

                    val (status, respJson) = when {
                        requestLine.startsWith("GET /1/validate-token") ->
                            "200 OK" to """{"valid":true,"user_name":"brownkemosabe"}"""
                        failNextSubmit.compareAndSet(true, false) -> {
                            "503 Service Unavailable" to """{"error":"temporarily unavailable"}"""
                        }
                        else -> "200 OK" to """{"status":"ok"}"""
                    }

                    val respBytes = respJson.toByteArray()
                    val out = s.getOutputStream()
                    out.write(
                        ("HTTP/1.1 $status\r\nContent-Type: application/json\r\nContent-Length: ${respBytes.size}\r\nConnection: close\r\n\r\n").toByteArray()
                    )
                    out.write(respBytes)
                    out.flush()
                }
            }
        }

        try {
            val client = ListenBrainzClient(queueDir, baseUrl = "http://127.0.0.1:$port")
            val v = client.validateToken("test-token-123")
            assertTrue(v.valid)
            assertEquals("brownkemosabe", v.username)

            val p1 = ListenPayload(
                listenedAt = 1_700_000_001L,
                artistName = "Caspian",
                trackName = "Moksha",
                releaseName = "The Four Trees",
                durationMs = 547_840L,
                recordingMbid = "0cdba064-9042-40f4-9862-28eee6206aa0",
            )
            val r1 = client.submitSingleAndFlushQueue("test-token-123", p1)
            assertTrue(r1 is SubmitResult.RetryableError)
            assertEquals(1, client.queuedCount())

            val p2 = p1.copy(listenedAt = 1_700_000_500L, trackName = "Some Are White Light")
            val r2 = client.submitSingleAndFlushQueue("test-token-123", p2)
            assertTrue(r2 is SubmitResult.Success)
            assertEquals(0, client.queuedCount())

            val flushedReq = capturedBodies.last().second
            val json = JSONObject(flushedReq)
            assertEquals("single", json.getString("listen_type"))
            assertEquals("Moksha", json.getJSONArray("payload").getJSONObject(0).getJSONObject("track_metadata").getString("track_name"))
        } finally {
            server.close()
            t.join(1000)
            queueDir.deleteRecursively()
        }
    }
}
