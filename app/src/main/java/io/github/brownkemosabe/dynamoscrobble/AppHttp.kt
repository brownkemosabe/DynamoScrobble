package io.github.brownkemosabe.dynamoscrobble

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.Connection
import okhttp3.ConnectionPool
import okhttp3.EventListener
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response

/**
 * One set of connections for the whole app. MusicBrainz, ListenBrainz and the Cover Art Archive share one address, which starts to
 * ignore a phone that opens many connections at once; a single connection carries every request to a server side by side.
 */
object AppHttp {
    private val base: OkHttpClient by lazy {
        val door = OneDoor()
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
            .pingInterval(30, TimeUnit.SECONDS)
            .addInterceptor(ConnectRetry())
            .addInterceptor(door)
            .eventListenerFactory { door.listener }
            .build()
    }

    /** Set timeouts as each use needs; the connections stay shared. */
    fun builder(): OkHttpClient.Builder = base.newBuilder()
}

/** While no connection to a server is known to be open, one request opens it and the others wait to share it. */
class OneDoor(private val waitMs: Long = 12_000L, private val freshMs: Long = 45_000L, private val now: () -> Long = { System.nanoTime() / 1_000_000L }) : Interceptor {
    private class Door { val key = Semaphore(1); @Volatile var openedAt = Long.MIN_VALUE / 2 }

    private val doors = ConcurrentHashMap<String, Door>()
    private val holding = ConcurrentHashMap<Call, Door>()

    private fun release(call: Call, opened: Boolean) {
        val d = holding.remove(call) ?: return
        if (opened) d.openedAt = now()
        d.key.release()
    }

    /** The door opens as soon as the connection stands, not when the answer is in. */
    val listener = object : EventListener() {
        override fun connectionAcquired(call: Call, connection: Connection) = release(call, opened = true)
    }

    /** Waits in short steps, so a call that was cancelled or ran out of time leaves at once. */
    private fun waitFor(door: Door, call: Call): Boolean {
        val until = now() + waitMs
        do {
            if (call.isCanceled()) throw java.io.IOException("Canceled")
            if (door.key.tryAcquire(STEP_MS, TimeUnit.MILLISECONDS)) return true
        } while (now() < until && now() - door.openedAt > freshMs)
        return false
    }

    private companion object { const val STEP_MS = 100L }

    override fun intercept(chain: Interceptor.Chain): Response {
        val url = chain.request().url
        val door = doors.getOrPut("${url.host}:${url.port}") { Door() }
        val waited: Boolean
        val closed = now() - door.openedAt > freshMs
        val holds = closed && waitFor(door, chain.call())
        waited = closed && now() - door.openedAt <= freshMs
        if (holds) {
            // Opened by another request while this one waited: go straight through.
            if (now() - door.openedAt <= freshMs) door.key.release() else holding[chain.call()] = door
        }
        // Those who waited were let in together: MusicBrainz still gets one request a second.
        if (waited && url.host == "musicbrainz.org") ServiceGates.MUSICBRAINZ.awaitBlocking()
        try {
            return chain.proceed(chain.request()).also { door.openedAt = now() }
        } finally {
            release(chain.call(), opened = false)
        }
    }
}
