package io.github.brownkemosabe.dynamoscrobble

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** One row of the per-source cache. [body] is null only for a row that was touched but never stored a body. */
data class SourceCacheEntry(
    val key: String,
    val source: String,
    val url: String = "",
    val etag: String = "",
    val lastModified: String = "",
    val fetchedAt: Long,
    val ttlSec: Long,
    val body: String? = null,
)

/** Result of one HTTP attempt, with the validators needed for a conditional GET. */
sealed class HttpOutcome {
    data class Ok(val body: String, val etag: String = "", val lastModified: String = "") : HttpOutcome()
    data object NotModified : HttpOutcome()
    data class Failure(val code: Int?, val reason: String) : HttpOutcome()
}

/** The network seam: production uses OkHttp, tests use a fake. */
interface HttpFetcher {
    suspend fun get(url: String, etag: String?, lastModified: String?): HttpOutcome
}

/** The storage seam: production is the SQLite table, tests use an in-memory fake. */
interface SourceCacheStore {
    fun get(key: String): SourceCacheEntry?
    fun put(entry: SourceCacheEntry)
    fun touch(key: String, fetchedAt: Long, etag: String, lastModified: String)
    fun clearAll()
    fun sizeBytes(): Long
    fun prune(maxBytes: Long)
}

enum class CacheFreshness { MISSING, FRESH, STALE }

/** What a caller gets back. A stale value is always labelled as stale, never presented as fresh. */
sealed class FetchResult<out T> {
    data class Ok<T>(val value: T, val fromCache: Boolean, val fetchedAt: Long = 0L) : FetchResult<T>()
    data class Stale<T>(val value: T, val reason: String, val fetchedAt: Long = 0L) : FetchResult<T>()
    data class Unavailable(val reason: String) : FetchResult<Nothing>()
}

/**
 * Fresh/stale decision for a cached row. Pure: the same inputs always give the same answer, so it is unit-tested
 * directly instead of through the database.
 */
object SourceCachePolicy {
    /** [notBefore]: the listener asked again at this moment, so an older copy is stale whatever its lifetime. */
    fun classify(entry: SourceCacheEntry?, nowSec: Long, notBefore: Long = 0L): CacheFreshness = when {
        entry == null || entry.body == null -> CacheFreshness.MISSING
        entry.fetchedAt < notBefore -> CacheFreshness.STALE
        nowSec - entry.fetchedAt < entry.ttlSec -> CacheFreshness.FRESH
        else -> CacheFreshness.STALE
    }
}

/** Cache keys are opaque handles, never secrets. This guard rejects anything that looks like one being pasted in. */
object CacheKeys {
    private val FORBIDDEN = listOf("token", "secret", "password", "api_key", "apikey", "session", "auth", "bearer")

    fun check(key: String) {
        require(key.isNotBlank()) { "cache key is blank" }
        require(key.none { it.isWhitespace() }) { "cache key has whitespace" }
        val lower = key.lowercase(Locale.US)
        require(FORBIDDEN.none { lower.contains(it) }) { "cache key must not carry a credential" }
    }
}

/**
 * Per-source cache with TTL, conditional GET (ETag / Last-Modified), stale-while-error and single-flight.
 *
 * Concurrency contract:
 * - one fetch per key at a time (ConcurrentHashMap of Deferred);
 * - a shared generation counter (fence) is bumped by [clearAll] and on account switch, so an HTTP answer that arrives
 *   after the clear is discarded instead of repopulating the cache;
 * - [clearAll] also completes every in-flight fetch as discarded, so waiters stop waiting.
 */
class SourceCache(
    private val store: SourceCacheStore,
    private val http: HttpFetcher,
    private val clock: () -> Long = { System.currentTimeMillis() / 1000L },
    private val fence: Fence = Fence(),
) {

    /** Shared by every view of this cache ([withHttp]) so a clear in one view fences writes from another. */
    class Fence {
        val lock = Any()

        @Volatile
        var generation: Long = 0L

        /** Shared by every view of this cache so a clear can release waiters created through [withHttp]. */
        internal val inFlight = ConcurrentHashMap<String, CompletableDeferred<NetworkOutcome>>()
    }

    internal sealed class NetworkOutcome {
        data class Body(val body: String) : NetworkOutcome()
        data class Failed(val reason: String) : NetworkOutcome()
        data object Discarded : NetworkOutcome()
    }

    /** Same store and fence, different network seam (e.g. a rate-limited fetcher for one API). */
    fun withHttp(http: HttpFetcher): SourceCache = SourceCache(store, http, clock, fence)

    fun get(key: String): SourceCacheEntry? = store.get(key)

    fun sizeBytes(): Long = store.sizeBytes()

    fun pruneTo(maxBytes: Long) = store.prune(maxBytes)

    suspend fun put(
        key: String,
        body: String,
        ttlSec: Long,
        url: String = "",
        etag: String = "",
        lastModified: String = "",
    ) {
        CacheKeys.check(key)
        val generation = fence.generation
        synchronized(fence.lock) {
            if (generation != fence.generation) return
            val entry = SourceCacheEntry(
                key = key,
                source = sourceOf(key),
                url = url,
                etag = etag,
                lastModified = lastModified,
                fetchedAt = clock(),
                ttlSec = ttlSec,
                body = body,
            )
            store.put(entry)
            // A write that cannot be read back is not a cache write; surface it instead of silently losing data.
            check(store.get(key)?.body == body) { "source cache write was not durable" }
        }
    }

    /**
     * Fresh cached value, or a network fetch with conditional GET, or the stale value labelled stale, or unavailable.
     * [parser] returning null means the cached or fetched body is unusable and is treated as a miss.
     */
    suspend fun <T> fetch(key: String, url: String, ttlSec: Long, notBefore: Long = 0L, parser: (String) -> T?): FetchResult<T> {
        CacheKeys.check(key)
        val entry = store.get(key)
        val freshness = SourceCachePolicy.classify(entry, clock(), notBefore)
        if (freshness == CacheFreshness.FRESH) {
            val cachedBody = entry?.body
            if (cachedBody != null) {
                val parsed = runCatching { parser(cachedBody) }.getOrNull()
                if (parsed != null) {
                    return FetchResult.Ok(parsed, fromCache = true, fetchedAt = entry?.fetchedAt ?: 0L)
                }
            }
        }
        val stale = if (freshness == CacheFreshness.STALE) entry else null
        return when (val outcome = singleFlight(key, url, ttlSec, stale)) {
            is NetworkOutcome.Body -> {
                val parsed = runCatching { parser(outcome.body) }.getOrNull()
                if (parsed != null) FetchResult.Ok(parsed, fromCache = false, fetchedAt = clock())
                else staleOrUnavailable(entry, parser, "Invalid response")
            }
            is NetworkOutcome.Failed -> staleOrUnavailable(entry, parser, outcome.reason)
            NetworkOutcome.Discarded -> FetchResult.Unavailable("Cache was cleared")
        }
    }

    /** Invalidates in-flight work, drops late writes and empties the store. Never touches history, queue or list. */
    fun clearAll() {
        val pending: List<CompletableDeferred<NetworkOutcome>>
        synchronized(fence.lock) {
            fence.generation++
            pending = fence.inFlight.values.toList()
            fence.inFlight.clear()
            store.clearAll()
        }
        pending.forEach { it.complete(NetworkOutcome.Discarded) }
    }

    private fun <T> staleOrUnavailable(entry: SourceCacheEntry?, parser: (String) -> T?, reason: String): FetchResult<T> {
        val body = entry?.body
        if (body != null) {
            val parsed = runCatching { parser(body) }.getOrNull()
            if (parsed != null) return FetchResult.Stale(parsed, reason, fetchedAt = entry?.fetchedAt ?: 0L)
        }
        return FetchResult.Unavailable(reason)
    }

    private suspend fun singleFlight(key: String, url: String, ttlSec: Long, stale: SourceCacheEntry?): NetworkOutcome {
        while (true) {
            fence.inFlight[key]?.let { return it.await() }
            val created = CompletableDeferred<NetworkOutcome>()
            val raced = fence.inFlight.putIfAbsent(key, created)
            if (raced != null) return raced.await()
            try {
                val outcome = load(key, url, ttlSec, stale)
                created.complete(outcome)
                return outcome
            } catch (t: Throwable) {
                created.complete(NetworkOutcome.Failed("Network unavailable"))
                throw t
            } finally {
                fence.inFlight.remove(key, created)
            }
        }
    }

    private suspend fun load(key: String, url: String, ttlSec: Long, stale: SourceCacheEntry?): NetworkOutcome {
        val generation = fence.generation
        val etag = stale?.etag?.takeIf { it.isNotBlank() }
        val lastModified = stale?.lastModified?.takeIf { it.isNotBlank() }
        val response = http.get(url, etag, lastModified)
        synchronized(fence.lock) {
            if (generation != fence.generation) return NetworkOutcome.Discarded
            return when (response) {
                is HttpOutcome.Ok -> {
                    if (response.body.isBlank() && !stale?.body.isNullOrBlank()) return NetworkOutcome.Failed("Nothing returned")
                    store.put(
                        SourceCacheEntry(
                            key = key,
                            source = sourceOf(key),
                            url = url,
                            etag = response.etag,
                            lastModified = response.lastModified,
                            fetchedAt = clock(),
                            ttlSec = ttlSec,
                            body = response.body,
                        )
                    )
                    if (store.get(key)?.body != response.body) return NetworkOutcome.Failed("Cache write failed")
                    NetworkOutcome.Body(response.body)
                }
                HttpOutcome.NotModified -> {
                    val cached = stale
                    val body = cached?.body
                    if (cached == null || body == null) {
                        NetworkOutcome.Failed("No cached copy")
                    } else {
                        store.touch(key, clock(), cached.etag, cached.lastModified)
                        NetworkOutcome.Body(body)
                    }
                }
                is HttpOutcome.Failure -> NetworkOutcome.Failed(response.reason)
            }
        }
    }

    companion object {
        const val DEFAULT_TTL_SEC = 6L * 3600L

        /** The saved Discover picks live here after migration, not in SharedPreferences. */
        const val DISCOVER_PICKS_KEY = "discover:picks"

        /**
         * Moves the large saved-picks JSON out of SharedPreferences exactly once: write the SQLite row,
         * read it back, and only then delete the preference. On any failure the preference is kept.
         */
        fun migrateDiscoverCache(context: android.content.Context): Boolean {
            val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
            val raw = prefs.getString("discover_cache", null) ?: return true
            return try {
                val db = DynamoDbHelper.get(context)
                if (db.getAppState(DISCOVER_PICKS_KEY) == null) db.putAppState(DISCOVER_PICKS_KEY, raw)
                // Whether this run wrote it or a newer set already exists, the durable copy is authoritative now.
                if (db.getAppState(DISCOVER_PICKS_KEY) != null) {
                    prefs.edit().remove("discover_cache").apply()
                    true
                } else false
            } catch (t: Throwable) {
                false
            }
        }

        private fun sourceOf(key: String): String = key.substringBefore(':').ifBlank { "unknown" }

        /**
         * Opaque cache key from non-secret parts: the source name plus a truncated SHA-256 of each part. Callers pass
         * a username, a URL or a query, never a token; hashing also keeps long URLs and odd characters out of the key.
         */
        fun cacheKey(source: String, vararg parts: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
            for (part in parts) {
                digest.update(part.toByteArray(StandardCharsets.UTF_8))
                digest.update(0.toByte())
            }
            val hex = digest.digest().joinToString("") { "%02x".format(it) }.take(32)
            return "${source.trim().lowercase(Locale.US)}:$hex"
        }

        @Volatile
        private var instance: SourceCache? = null

        fun get(context: android.content.Context): SourceCache =
            instance ?: synchronized(this) {
                instance ?: SourceCache(
                    DbSourceCacheStore(DynamoDbHelper.get(context)),
                    OkHttpSourceFetcher(),
                ).also { instance = it }
            }
    }
}

/** SQLite-backed store: every row lives in DynamoDbHelper's source_cache table. */
class DbSourceCacheStore(private val db: DynamoDbHelper) : SourceCacheStore {
    override fun get(key: String): SourceCacheEntry? = db.getSourceCache(key)
    override fun put(entry: SourceCacheEntry) = db.putSourceCache(entry)
    override fun touch(key: String, fetchedAt: Long, etag: String, lastModified: String) =
        db.touchSourceCache(key, fetchedAt, etag, lastModified)
    override fun clearAll() = db.clearSourceCache()
    override fun sizeBytes(): Long = db.sourceCacheSizeBytes()
    override fun prune(maxBytes: Long) = db.pruneSourceCache(maxBytes)
}

/** Production network seam. No credentials are ever attached: only a User-Agent. */
class OkHttpSourceFetcher(
    private val client: OkHttpClient = defaultClient(),
) : HttpFetcher {
    override suspend fun get(url: String, etag: String?, lastModified: String?): HttpOutcome =
        withContext(Dispatchers.IO) {
            val request = try {
                Request.Builder()
                    .url(url)
                    .header("User-Agent", AppMeta.USER_AGENT)
                    .apply {
                        if (!etag.isNullOrBlank()) header("If-None-Match", etag)
                        if (!lastModified.isNullOrBlank()) header("If-Modified-Since", lastModified)
                    }
                    .get()
                    .build()
            } catch (t: Throwable) {
                return@withContext HttpOutcome.Failure(null, "Invalid request")
            }
            try {
                client.newCall(request).execute().use { resp ->
                    when {
                        resp.code == 304 -> HttpOutcome.NotModified
                        resp.isSuccessful -> HttpOutcome.Ok(
                            body = resp.body?.string().orEmpty(),
                            etag = resp.header("ETag").orEmpty(),
                            lastModified = resp.header("Last-Modified").orEmpty(),
                        )
                        resp.code == 400 || resp.code == 404 -> HttpOutcome.Failure(resp.code, "Not found")
                        resp.code == 429 || resp.code >= 500 -> HttpOutcome.Failure(resp.code, "Server busy")
                        else -> HttpOutcome.Failure(resp.code, "HTTP error")
                    }
                }
            } catch (t: Throwable) {
                HttpOutcome.Failure(null, "Network unavailable")
            }
        }

    companion object {
        fun defaultClient(): OkHttpClient = AppHttp.builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
    }
}
