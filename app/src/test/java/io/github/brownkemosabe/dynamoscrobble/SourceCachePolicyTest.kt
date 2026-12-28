package io.github.brownkemosabe.dynamoscrobble

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SourceCachePolicyTest {

    private class FakeStore : SourceCacheStore {
        val rows = LinkedHashMap<String, SourceCacheEntry>()

        @Synchronized
        override fun get(key: String): SourceCacheEntry? = rows[key]

        @Synchronized
        override fun put(entry: SourceCacheEntry) {
            rows[entry.key] = entry
        }

        @Synchronized
        override fun touch(key: String, fetchedAt: Long, etag: String, lastModified: String) {
            val old = rows[key] ?: return
            rows[key] = old.copy(
                fetchedAt = fetchedAt,
                etag = etag.ifBlank { old.etag },
                lastModified = lastModified.ifBlank { old.lastModified },
            )
        }

        @Synchronized
        override fun clearAll() = rows.clear()

        @Synchronized
        override fun sizeBytes(): Long = rows.values.sumOf { (it.body?.length ?: 0).toLong() }

        @Synchronized
        override fun prune(maxBytes: Long) {
            while (sizeBytes() > maxBytes && rows.isNotEmpty()) rows.remove(rows.keys.first())
        }
    }

    private class FakeHttp(
        var outcome: HttpOutcome = HttpOutcome.Ok("network", etag = "etag-2"),
        var gate: CompletableDeferred<Unit>? = null,
    ) : HttpFetcher {
        var calls = 0
        var lastEtag: String? = null
        var lastModified: String? = null

        override suspend fun get(url: String, etag: String?, lastModified: String?): HttpOutcome {
            calls++
            lastEtag = etag
            this.lastModified = lastModified
            gate?.await()
            return outcome
        }
    }

    private var now = 1_000L
    private val store = FakeStore()
    private val http = FakeHttp()
    private val cache = SourceCache(store, http, clock = { now })

    private fun entry(fetchedAt: Long, ttl: Long = 100L, body: String = "cached", etag: String = "etag-1") =
        SourceCacheEntry(
            key = "src:key",
            source = "src",
            url = "https://example.test/data",
            etag = etag,
            fetchedAt = fetchedAt,
            ttlSec = ttl,
            body = body,
        )

    @Test
    fun classifyIsPure() {
        assertEquals(CacheFreshness.MISSING, SourceCachePolicy.classify(null, now))
        assertEquals(CacheFreshness.FRESH, SourceCachePolicy.classify(entry(fetchedAt = now), now))
        assertEquals(CacheFreshness.STALE, SourceCachePolicy.classify(entry(fetchedAt = now - 101L), now))
        assertEquals(
            CacheFreshness.MISSING,
            SourceCachePolicy.classify(entry(fetchedAt = now).copy(body = null), now),
        )
    }

    @Test
    fun freshEntryIsServedFromCacheWithoutNetwork() = runBlocking {
        store.put(entry(fetchedAt = now))
        val result = cache.fetch("src:key", "https://example.test/data", 100L) { it }
        assertTrue(result is FetchResult.Ok && result.fromCache)
        assertEquals(0, http.calls)
    }

    @Test
    fun staleEntryRevalidatesWithConditionalGetAnd304TouchesIt() = runBlocking {
        store.put(entry(fetchedAt = now - 500L, etag = "etag-1"))
        http.outcome = HttpOutcome.NotModified
        val result = cache.fetch("src:key", "https://example.test/data", 100L) { it }
        assertEquals(FetchResult.Ok("cached", fromCache = false, fetchedAt = now), result)
        assertEquals("etag-1", http.lastEtag)
        assertEquals(now, store.get("src:key")?.fetchedAt)
        assertEquals(CacheFreshness.FRESH, SourceCachePolicy.classify(store.get("src:key"), now))
    }

    @Test
    fun staleEntrySurvivesANetworkFailureAsStale() = runBlocking {
        store.put(entry(fetchedAt = now - 500L))
        http.outcome = HttpOutcome.Failure(null, "Network unavailable")
        val result = cache.fetch("src:key", "https://example.test/data", 100L) { it }
        assertTrue(result is FetchResult.Stale && result.value == "cached" && result.reason == "Network unavailable")
    }

    @Test
    fun missWithNetworkFailureIsUnavailable() = runBlocking {
        http.outcome = HttpOutcome.Failure(404, "Not found")
        val result = cache.fetch("src:key", "https://example.test/data", 100L) { it }
        assertEquals(FetchResult.Unavailable("Not found"), result)
    }

    @Test
    fun unparseableBodyIsTreatedAsAMiss() = runBlocking {
        store.put(entry(fetchedAt = now))
        val result = cache.fetch("src:key", "https://example.test/data", 100L) { body -> body.toIntOrNull() }
        assertEquals(1, http.calls)
        assertTrue(result is FetchResult.Unavailable)
    }

    @Test
    fun successfulFetchWritesBodyValidatorsAndTimestamp() = runBlocking {
        http.outcome = HttpOutcome.Ok("network", etag = "etag-2", lastModified = "Wed, 21 Oct 2015 07:28:00 GMT")
        val result = cache.fetch("src:key", "https://example.test/data", 42L) { it }
        assertEquals(FetchResult.Ok("network", fromCache = false, fetchedAt = now), result)
        val saved = store.get("src:key")
        assertEquals("network", saved?.body)
        assertEquals("etag-2", saved?.etag)
        assertEquals(42L, saved?.ttlSec)
        assertEquals(now, saved?.fetchedAt)
    }

    @Test
    fun twoConcurrentFetchesShareOneNetworkCall() = runBlocking {
        http.gate = CompletableDeferred()
        val first = async(Dispatchers.Default) { cache.fetch("src:key", "https://example.test/data", 100L) { it } }
        while (http.calls == 0) yield()
        val second = async(Dispatchers.Default) { cache.fetch("src:key", "https://example.test/data", 100L) { it } }
        while (http.calls != 1) yield()
        http.gate?.complete(Unit)
        assertEquals("network", (first.await() as FetchResult.Ok).value)
        // The second caller may join the in-flight call or hit the just-written cache; either way only one network call runs.
        assertEquals("network", (second.await() as FetchResult.Ok).value)
        assertEquals(1, http.calls)
    }

    @Test
    fun clearDuringFetchDiscardsTheLateWrite() = runBlocking {
        http.gate = CompletableDeferred()
        val inFlight = async(Dispatchers.Default) { cache.fetch("src:key", "https://example.test/data", 100L) { it } }
        while (http.calls == 0) yield()
        cache.clearAll()
        http.gate?.complete(Unit)
        assertEquals(FetchResult.Unavailable("Cache was cleared"), inFlight.await())
        assertNull(store.get("src:key"))
    }

    @Test
    fun cacheKeysCarryNoSecretsAndAreStable() {
        val a = SourceCache.cacheKey("lb-stats", "https://api.example/u/alice")
        val b = SourceCache.cacheKey("lb-stats", "https://api.example/u/alice")
        val c = SourceCache.cacheKey("lb-stats", "https://api.example/u/bob")
        assertEquals(a, b)
        assertTrue(a != c)
        assertTrue(a.startsWith("lb-stats:"))
        assertFalse(a.contains("alice"))
        try {
            CacheKeys.check("lb:token-deadbeef")
            fail("a key that names a credential must be rejected")
        } catch (expected: IllegalArgumentException) {
            Unit
        }
        CacheKeys.check(a)
    }

    @Test fun aCopyFromBeforeTheListenerAskedAgainIsStale() {
        val e = SourceCacheEntry(key = "k", source = "s", url = "u", body = "b", fetchedAt = 1_000L, ttlSec = 3_600L)
        org.junit.Assert.assertEquals(CacheFreshness.FRESH, SourceCachePolicy.classify(e, 1_100L))
        org.junit.Assert.assertEquals(CacheFreshness.STALE, SourceCachePolicy.classify(e, 1_100L, notBefore = 1_050L))
        org.junit.Assert.assertEquals(CacheFreshness.FRESH, SourceCachePolicy.classify(e.copy(fetchedAt = 1_060L), 1_100L, notBefore = 1_050L))
    }
}
