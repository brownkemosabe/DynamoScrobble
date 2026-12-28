package io.github.brownkemosabe.dynamoscrobble

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Quick taps on one button, done in the order they were made. A tap that a later one has replaced is skipped, so the last tap is
 * always what is kept and what is sent.
 */
internal class LatestTap {
    private class Slot(var tap: Long = 0L, var users: Int = 0) { val gate = Mutex() }
    private val slots = HashMap<String, Slot>()

    /** Called on the tap itself, before any waiting. */
    fun next(key: String): Long = synchronized(slots) { slots.getOrPut(key) { Slot() }.run { users++; ++tap } }

    /** Runs [work] once earlier taps are done, or returns null when a later tap has taken over. Call once for each [next]. */
    suspend fun <T : Any> run(key: String, tap: Long, work: suspend () -> T): T? {
        val slot = synchronized(slots) { slots.getValue(key) }
        try {
            return slot.gate.withLock { if (synchronized(slots) { slot.tap } == tap) work() else null }
        } finally {
            synchronized(slots) { if (--slot.users == 0) slots.remove(key) }
        }
    }
}
