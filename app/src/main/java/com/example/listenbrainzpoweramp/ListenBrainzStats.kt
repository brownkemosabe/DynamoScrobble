package com.example.listenbrainzpoweramp

import android.content.Context
import org.json.JSONObject
import java.net.URLEncoder

data class LbTopArtist(val rank: Int, val name: String, val listens: Long)
data class LbTopRecording(val rank: Int, val title: String, val artist: String, val listens: Long)
data class LbTopReleaseGroup(val rank: Int, val title: String, val artist: String, val listens: Long)
data class LbActivityBucket(val fromTs: Long, val toTs: Long, val listens: Long)

/**
 * One snapshot of the online account. [listens] is null when the count could not be read; [error] is a short generic
 * reason ("Offline", "Account not found") and never contains a token or a URL.
 */
data class LbStatsResult(
    val listens: Long? = null,
    val topArtists: List<LbTopArtist> = emptyList(),
    val fetchedAt: Long = 0L,
    val error: String? = null,
    val topRecordings: List<LbTopRecording> = emptyList(),
    val topReleaseGroups: List<LbTopReleaseGroup> = emptyList(),
    val activity: List<LbActivityBucket> = emptyList(),
    val fromCache: Boolean = false,
)

/**
 * Public, token-free account analytics.
 *
 * Every call is a plain GET with a User-Agent and nothing else: no Authorization header is ever attached. Responses are
 * cached per endpoint in SourceCache (6 hour TTL), requests are spaced at least one second apart across all endpoints,
 * and each payload is parsed by its own function so one changed shape cannot take down the others.
 */
object ListenBrainzStats {
    const val BASE_URL = "https://api.listenbrainz.org"
    const val CACHE_TTL_SEC = 6L * 3600L
    const val MIN_REQUEST_INTERVAL_MS = 1_000L

    private val gate = RateGate(MIN_REQUEST_INTERVAL_MS) { System.nanoTime() / 1_000_000L }

    @Volatile
    private var gatedCache: SourceCache? = null

    fun init(context: Context) {
        if (gatedCache != null) return
        synchronized(this) {
            if (gatedCache != null) return
            gatedCache = SourceCache.get(context.applicationContext)
                .withHttp(RateLimitedFetcher(OkHttpSourceFetcher(), gate))
        }
    }

    suspend fun fetch(username: String): LbStatsResult {
        val cache = gatedCache ?: return LbStatsResult(fetchedAt = nowSec(), error = "Unavailable")
        return fetchFrom(cache, username)
    }

    /** Same as [fetch] but against an explicit cache (tests, or a caller that already holds one). */
    internal suspend fun fetchFrom(cache: SourceCache, username: String): LbStatsResult {
        val user = username.trim()
        if (user.isEmpty()) return LbStatsResult(fetchedAt = nowSec(), error = "No account")

        val count = fetchOne(cache, "lb-listen-count", listenCountUrl(user), ::parseListenCount)
        val artists = fetchOne(cache, "lb-artists", statsUrl("artists", user), ::parseTopArtists)
        val recordings = fetchOne(cache, "lb-recordings", statsUrl("recordings", user), ::parseTopRecordings)
        val releaseGroups = fetchOne(cache, "lb-release-groups", statsUrl("release-groups", user), ::parseTopReleaseGroups)
        val activity = fetchOne(cache, "lb-listening-activity", statsUrl("listening-activity", user), ::parseListeningActivity)

        val errors: List<String?> =
            listOf(count.error, artists.error, recordings.error, releaseGroups.error, activity.error)
        val error = errors.firstOrNull { it != null }
        val fetchedAt = maxOf(
            count.fetchedAt,
            artists.fetchedAt,
            recordings.fetchedAt,
            releaseGroups.fetchedAt,
            activity.fetchedAt,
        )
        return LbStatsResult(
            listens = count.value,
            topArtists = artists.value.orEmpty(),
            fetchedAt = fetchedAt,
            error = error,
            topRecordings = recordings.value.orEmpty(),
            topReleaseGroups = releaseGroups.value.orEmpty(),
            activity = activity.value.orEmpty(),
            fromCache = count.fromCache || artists.fromCache || recordings.fromCache ||
                releaseGroups.fromCache || activity.fromCache,
        )
    }

    internal fun listenCountUrl(username: String): String = "$BASE_URL/1/user/${pathSegment(username)}/listen-count"

    internal fun statsUrl(kind: String, username: String): String =
        "$BASE_URL/1/stats/user/${pathSegment(username)}/$kind"

    // --- Parsers: documented payload shapes only, each endpoint independent ----------------------------------

    fun parseListenCount(body: String): Long? = runCatching {
        JSONObject(body).optJSONObject("payload")?.optLong("count", -1L)?.takeIf { it >= 0L }
    }.getOrNull()

    fun parseTopArtists(body: String): List<LbTopArtist> = parseStatsList(body, "artists", "artist_name") { rank, o, name ->
        LbTopArtist(rank, name, o.optLong("listen_count", 0L))
    }

    fun parseTopRecordings(body: String): List<LbTopRecording> = parseStatsList(body, "recordings", "track_name") { rank, o, name ->
        LbTopRecording(rank, name, o.optString("artist_name", "").trim(), o.optLong("listen_count", 0L))
    }

    fun parseTopReleaseGroups(body: String): List<LbTopReleaseGroup> =
        parseStatsList(body, "release_groups", "release_group_name") { rank, o, name ->
            LbTopReleaseGroup(rank, name, o.optString("artist_name", "").trim(), o.optLong("listen_count", 0L))
        }

    fun parseListeningActivity(body: String): List<LbActivityBucket> = runCatching {
        val arr = JSONObject(body).optJSONObject("payload")?.optJSONArray("listening_activity") ?: return emptyList()
        val out = ArrayList<LbActivityBucket>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                LbActivityBucket(
                    fromTs = o.optLong("from_ts", 0L),
                    toTs = o.optLong("to_ts", 0L),
                    listens = o.optLong("listen_count", 0L),
                )
            )
        }
        out
    }.getOrDefault(emptyList())

    private fun <T> parseStatsList(
        body: String,
        arrayName: String,
        nameField: String,
        build: (rank: Int, o: JSONObject, name: String) -> T,
    ): List<T> = runCatching {
        val arr = JSONObject(body).optJSONObject("payload")?.optJSONArray(arrayName) ?: return emptyList()
        val out = ArrayList<T>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString(nameField, "").trim()
            if (name.isEmpty()) continue
            out.add(build(out.size + 1, o, name))
        }
        out
    }.getOrDefault(emptyList())

    private fun pathSegment(value: String): String =
        URLEncoder.encode(value.trim(), "UTF-8").replace("+", "%20")

    private fun nowSec(): Long = System.currentTimeMillis() / 1000L

    private class Outcome<T>(val value: T?, val error: String?, val fromCache: Boolean, val fetchedAt: Long)

    private suspend fun <T : Any> fetchOne(
        cache: SourceCache,
        source: String,
        url: String,
        parser: (String) -> T?,
    ): Outcome<T> {
        val key = SourceCache.cacheKey(source, url)
        return when (val result = cache.fetch(key, url, CACHE_TTL_SEC, parser)) {
            is FetchResult.Ok -> Outcome(result.value, null, result.fromCache, result.fetchedAt)
            is FetchResult.Stale -> Outcome(result.value, null, true, result.fetchedAt)
            is FetchResult.Unavailable -> Outcome(null, result.reason, false, 0L)
        }
    }

    /** Spaces every analytics request at least one second apart, whatever endpoint asks. */
    private class RateLimitedFetcher(
        private val inner: HttpFetcher,
        private val gate: RateGate,
    ) : HttpFetcher {
        override suspend fun get(url: String, etag: String?, lastModified: String?): HttpOutcome {
            gate.await()
            return inner.get(url, etag, lastModified)
        }
    }
}
