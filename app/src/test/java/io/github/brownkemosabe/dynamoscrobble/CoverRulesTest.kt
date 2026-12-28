package io.github.brownkemosabe.dynamoscrobble

import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoverRulesTest {
    private fun page(title: String) = """{"title":"$title","thumbnail_url":"https://image-cdn-fa.spotifycdn.com/image/a"}"""

    @Test fun theSameSongWithNotesIsAccepted() {
        for (t in listOf("Home", "home", "Home - 2011 Remaster", "Home - Remastered 2011", "Home (feat. Someone)", "Home (2004 Remaster)", "Home - Mono", "Home (feat. X) - 2011 Remastered Version")) {
            assertNotNull(t, FastCovers.oEmbedCover(page(t), "Home"))
        }
        assertNotNull(FastCovers.oEmbedCover(page("Home"), "Home (Remastered)"))
        assertNotNull("symbols", FastCovers.oEmbedCover(page("\u00f7"), "\u00f7"))
    }

    @Test fun anotherSongIsRefused() {
        for (t in listOf("Coming Home", "Home Again", "Take Me Home", "Home - Live at Leeds", "Home (Live)", "Home - Acoustic", "Home (Someone Remix)", "Homecoming", "Home, Pt. 2", "")) {
            assertNull(t, FastCovers.oEmbedCover(page(t), "Home"))
        }
        assertNull(FastCovers.oEmbedCover(page("Home"), "Coming Home"))
        assertNull(FastCovers.oEmbedCover(page("+"), "\u00f7"))
    }

    @Test fun onlyAlbumCoversFromMusicPlayersAreKept() {
        assertTrue(PlayerCover.usable(256, 256)); assertTrue(PlayerCover.usable(256, 250)); assertTrue(PlayerCover.usable(120, 120))
        assertFalse("video frame", PlayerCover.usable(256, 144)); assertFalse("icon", PlayerCover.usable(64, 64)); assertFalse(PlayerCover.usable(0, 0))
        assertEquals(setOf(ScrobbleSource.YOUTUBE_MUSIC, ScrobbleSource.TUNEIN_RADIO), ScrobbleSource.values().filterNot { PlayerCover.mayKeep(it) }.toSet())
    }

    /** A server that ignores the first [deaf] attempts to connect, then refuses, so the test needs no network. */
    private fun attempts(deaf: Int, waits: IntArray): Pair<Int, IOException> {
        val n = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor(ConnectRetry(waits)).retryOnConnectionFailure(false)
            .dns(object : okhttp3.Dns { override fun lookup(hostname: String) = listOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))) })
            .socketFactory(object : javax.net.SocketFactory() {
                override fun createSocket() = object : Socket() {
                    override fun connect(endpoint: SocketAddress?, timeout: Int) { if (n.incrementAndGet() <= deaf) throw SocketTimeoutException("failed to connect to x after ${timeout}ms") else throw java.net.ConnectException("refused") }
                }
                override fun createSocket(h: String?, p: Int) = createSocket(); override fun createSocket(h: InetAddress?, p: Int) = createSocket()
                override fun createSocket(h: String?, p: Int, l: InetAddress?, q: Int) = createSocket(); override fun createSocket(h: InetAddress?, p: Int, l: InetAddress?, q: Int) = createSocket()
            }).build()
        val e = try { client.newCall(Request.Builder().url("http://example.test/").build()).execute().close(); throw AssertionError("connected") } catch (e: IOException) { e }
        return n.get() to e
    }

    @Test fun aDeafServerIsAskedAgainButARefusalIsNot() {
        assertEquals(1, attempts(0, intArrayOf(10, 10, 10)).first)
        assertEquals(2, attempts(1, intArrayOf(10, 10, 10)).first)
        val (tries, error) = attempts(9, intArrayOf(10, 10, 10))
        assertEquals(3, tries); assertTrue(ConnectRetry.neverConnected(error))
    }

    @Test fun onlyAFailureToConnectIsRepeated() {
        assertFalse("the request may have arrived", ConnectRetry.neverConnected(SocketTimeoutException("Read timed out")))
        assertFalse(ConnectRetry.neverConnected(SocketTimeoutException("timeout")))
        assertFalse(ConnectRetry.neverConnected(java.net.UnknownHostException("failed to connect")))
    }

    /** Eight requests at once to a server with no open connection: they knock one at a time. */
    @Test fun connectionsToOneServerAreOpenedOneAtATime() {
        val open = AtomicInteger(); val most = AtomicInteger(); val total = AtomicInteger()
        val door = OneDoor(waitMs = 5_000L)
        val client = OkHttpClient.Builder().addInterceptor(door).eventListenerFactory { door.listener }.retryOnConnectionFailure(false)
            .dns(object : okhttp3.Dns { override fun lookup(hostname: String) = listOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))) })
            .socketFactory(object : javax.net.SocketFactory() {
                override fun createSocket() = object : Socket() {
                    override fun connect(endpoint: SocketAddress?, timeout: Int) {
                        total.incrementAndGet(); most.accumulateAndGet(open.incrementAndGet()) { a, b -> maxOf(a, b) }
                        Thread.sleep(30); open.decrementAndGet(); throw java.net.ConnectException("refused")
                    }
                }
                override fun createSocket(h: String?, p: Int) = createSocket(); override fun createSocket(h: InetAddress?, p: Int) = createSocket()
                override fun createSocket(h: String?, p: Int, l: InetAddress?, q: Int) = createSocket(); override fun createSocket(h: InetAddress?, p: Int, l: InetAddress?, q: Int) = createSocket()
            }).build()
        val threads = List(8) { Thread { runCatching { client.newCall(Request.Builder().url("http://one.test/$it").build()).execute().close() } }.apply { start() } }
        threads.forEach { it.join(10_000) }
        assertEquals("a failure lets the next one try", 8, total.get()); assertEquals(1, most.get())
    }
}
