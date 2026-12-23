package io.github.brownkemosabe.dynamoscrobble

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ReleaseGroupBatcherTest {
    private fun group(id: String, artist: String, title: String, type: String = "Album", secondary: String = "") =
        """{"id":"$id","title":"$title","primary-type":"$type","secondary-types":[${if (secondary.isBlank()) "" else "\"$secondary\""}],"artist-credit":[{"name":"$artist"}]}"""
    private fun body(count: Int, vararg g: String) = """{"count":$count,"release-groups":[${g.joinToString(",")}]}"""

    @Test fun aScreenOfCoversSharesOneRequestAndEachGetsItsOwn() = runBlocking {
        val calls = AtomicInteger()
        val b = ReleaseGroupBatcher(CoroutineScope(Dispatchers.IO), {}, { _, _ ->
            calls.incrementAndGet(); body(12, *(1..12).map { group("id$it", "Artist$it", "Album$it") }.toTypedArray())
        })
        val got = withTimeout(5_000) { (1..12).map { n -> async { b.find("Artist$n", "Album$n") } }.awaitAll() }
        assertEquals((1..12).map { listOf("id$it") }, got.map { it.ids })
        assertEquals(1, calls.get())
    }

    @Test fun anotherArtistsAlbumOfTheSameNameIsNotUsed() {
        val groups = ReleaseGroupBatcher.parse(body(2, group("x", "Someone Else", "Curtis"), group("y", "Curtis Mayfield", "Curtis")))!!.first
        assertEquals(listOf("y"), ReleaseGroupBatcher.pick(groups, "Curtis Mayfield", "Curtis"))
        assertEquals(emptyList<String>(), ReleaseGroupBatcher.pick(groups, "Nina Simone", "Curtis"))
    }

    @Test fun partOfAWordIsNotAMatch() {
        val groups = ReleaseGroupBatcher.parse(body(1, group("x", "Candi Staton", "Candi Staton")))!!.first
        assertEquals(emptyList<String>(), ReleaseGroupBatcher.pick(groups, "Can", "Can"))
    }

    @Test fun aNeighboursAlbumInTheSharedAnswerIsNotUsed() = runBlocking {
        val b = ReleaseGroupBatcher(CoroutineScope(Dispatchers.IO), {}, { _, _ -> body(1, group("plain", "Weezer", "Weezer")) })
        val got = withTimeout(5_000) { listOf(async { b.find("Weezer", "Weezer") }, async { b.find("Weezer", "Weezer (Green Album)") }).awaitAll() }
        assertEquals(listOf(listOf("plain"), emptyList()), got.map { it.ids })
    }

    @Test fun aCutOffAnswerWithoutAMatchIsNotNoAlbum() = runBlocking {
        val b = ReleaseGroupBatcher(CoroutineScope(Dispatchers.IO), {}, { _, _ -> body(500, group("x", "Other", "Thing")) })
        val got = withTimeout(5_000) { listOf(async { b.find("A1", "One") }, async { b.find("B2", "Two") }).awaitAll() }
        assertTrue(got.all { it.failed })
        assertTrue(withTimeout(5_000) { b.find("C3", "Three") }.failed)
    }

    @Test fun exactStudioAlbumComesFirst() {
        val groups = ReleaseGroupBatcher.parse(body(3, group("live", "Joni Mitchell", "Blue", secondary = "Live"),
            group("long", "Joni Mitchell", "Blue Motel Room"), group("album", "Joni Mitchell", "Blue")))!!.first
        assertEquals(listOf("album", "live"), ReleaseGroupBatcher.pick(groups, "Joni Mitchell", "Blue"))
    }

    @Test fun aCutOffAnswerIsAskedAgainAndAFailureIsNotNoAlbum() = runBlocking {
        val cut = ReleaseGroupBatcher(CoroutineScope(Dispatchers.IO), {}, { q, _ ->
            if (" OR " in q) body(500, group("a", "A1", "One")) else body(1, group("b", "B2", "Two"))
        })
        val got = withTimeout(5_000) { listOf(async { cut.find("A1", "One") }, async { cut.find("B2", "Two") }).awaitAll() }
        assertEquals(listOf(listOf("a"), listOf("b")), got.map { it.ids })
        val down = ReleaseGroupBatcher(CoroutineScope(Dispatchers.IO), {}, { _, _ -> null })
        assertTrue(withTimeout(5_000) { down.find("A", "B") }.failed)
        val broken = ReleaseGroupBatcher(CoroutineScope(Dispatchers.IO), {}, { _, _ -> error("boom") })
        assertTrue(withTimeout(5_000) { broken.find("A", "B") }.failed)
    }

    @Test fun aCancelledLookupDoesNotStallTheNext() = runBlocking {
        val b = ReleaseGroupBatcher(CoroutineScope(Dispatchers.IO), {}, { _, _ -> body(1, group("z", "Z", "Zed")) })
        val j = launch { b.find("Q", "Gone") }
        delay(10); j.cancelAndJoin(); delay(150)
        assertEquals(listOf("z"), withTimeout(5_000) { b.find("Z", "Zed") }.ids)
    }

    @Test fun quotesCannotBreakOutOfTheQuery() {
        assertEquals("""(releasegroup:"\"Heroes\"" AND artist:"a\\b")""", ReleaseGroupBatcher.clause("a\\b", "\"Heroes\""))
        assertNull(ReleaseGroupBatcher.parse("""{"error":"busy"}"""))
    }
}
