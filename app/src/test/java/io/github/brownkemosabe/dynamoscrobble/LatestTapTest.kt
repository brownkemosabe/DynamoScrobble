package io.github.brownkemosabe.dynamoscrobble

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LatestTapTest {
    @Test fun aSlowFirstTapIsFollowedByTheLastOneOnly() = runBlocking {
        val taps = LatestTap(); val sent = ArrayList<String>(); val slow = CompletableDeferred<Unit>()
        val a = taps.next("x"); val first = async { taps.run("x", a) { slow.await(); sent.add("on"); 1 } }
        yield()
        val b = taps.next("x"); val second = async { taps.run("x", b) { sent.add("off"); 2 } }
        val c = taps.next("x"); val third = async { taps.run("x", c) { sent.add("on again"); 3 } }
        yield(); slow.complete(Unit)
        assertEquals(1, first.await()); assertNull(second.await()); assertEquals(3, third.await())
        assertEquals(listOf("on", "on again"), sent)
    }

    @Test fun differentSongsDoNotWaitForEachOther() = runBlocking {
        val taps = LatestTap(); val slow = CompletableDeferred<Unit>()
        val a = taps.next("x"); val first = async { taps.run("x", a) { slow.await(); 1 } }
        yield()
        assertEquals(2, taps.run("y", taps.next("y")) { 2 })
        slow.complete(Unit); assertEquals(1, first.await())
    }

    @Test fun aFailedTapDoesNotBlockTheNext() = runBlocking {
        val taps = LatestTap()
        assertEquals("boom", runCatching { taps.run<Int>("x", taps.next("x")) { error("boom") } }.exceptionOrNull()?.message)
        assertEquals(5, taps.run("x", taps.next("x")) { 5 })
    }
}
