package io.github.brownkemosabe.dynamoscrobble

import android.os.SystemClock
import kotlinx.coroutines.delay

/**
 * Spaces requests to one service at least [minIntervalMs] apart, however many callers ask at once.
 * Callers are served in the order they reserve a slot. The default clock is monotonic (it ignores the user changing the
 * phone's date or time zone), so a clock change can neither stall the gate nor let a burst through.
 * Suspending code calls [await]; blocking code on a background thread calls [awaitBlocking].
 */
class RateGate(private val minIntervalMs: Long, private val clock: () -> Long = MONOTONIC) {
    private val lock = Any()
    private var nextAllowedAt = Long.MIN_VALUE

    /** Takes the next free slot and returns how long to wait for it (milliseconds, 0 when it is free now). */
    private fun reserve(): Long = synchronized(lock) {
        val now = clock()
        val start = if (nextAllowedAt == Long.MIN_VALUE) now else maxOf(now, nextAllowedAt)
        nextAllowedAt = start + minIntervalMs
        start - now
    }

    suspend fun await() {
        val wait = reserve()
        if (wait > 0L) delay(wait)
    }

    fun awaitBlocking() {
        val wait = reserve()
        if (wait > 0L) Thread.sleep(wait)
    }

    companion object {
        /** Milliseconds since boot, never goes backwards. */
        val MONOTONIC: () -> Long = { SystemClock.elapsedRealtime() }
    }
}

/** One gate per outside service, shared by every lane, cover lookup and tag lookup in the app. */
object ServiceGates {
    val MUSICBRAINZ = RateGate(1_100L)
    val DISCOGS = RateGate(1_050L)
    /** ListenBrainz asks each app for no more than one call a second. Look-ups and radios share this; sending plays never waits for them. */
    val LISTENBRAINZ = RateGate(1_050L)
    /** Its experimental service is another server with its own count. */
    val LISTENBRAINZ_LABS = RateGate(1_050L)
    val MUSIC_MAP = RateGate(3_000L)
}
