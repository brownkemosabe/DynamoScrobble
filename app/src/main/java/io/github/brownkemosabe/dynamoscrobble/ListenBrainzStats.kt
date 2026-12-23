package io.github.brownkemosabe.dynamoscrobble

import android.content.Context
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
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
 * cached per endpoint in SourceCache (1 hour TTL, 5 minutes for the listen count), requests are spaced a moment apart across all endpoints,
 * and each payload is parsed by its own function so one changed shape cannot take down the others.
 */
object ListenBrainzStats {
    const val BASE_URL = "https://api.listenbrainz.org"
    /** Top lists and charts: the server recomputes these on its own schedule, so an hourly check is enough to catch it. */
    const val CACHE_TTL_SEC = 3600L
    /** The listen count is live on the server. */
    const val COUNT_TTL_SEC = 5L * 60L
    const val MIN_REQUEST_INTERVAL_MS = 200L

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

        // Side by side: the card is as slow as the slowest answer, not the sum of all five.
        val (count, artists, recordings, releaseGroups, activity) = coroutineScope {
            val countD = async { fetchOne(cache, "lb-listen-count", listenCountUrl(user), COUNT_TTL_SEC, ::parseListenCount) }
            val artistsD = async { fetchOne(cache, "lb-artists", statsUrl("artists", user), parser = ::parseTopArtists) }
            val recordingsD = async { fetchOne(cache, "lb-recordings", statsUrl("recordings", user), parser = ::parseTopRecordings) }
            val releaseGroupsD = async { fetchOne(cache, "lb-release-groups", statsUrl("release-groups", user), parser = ::parseTopReleaseGroups) }
            val activityD = async { fetchOne(cache, "lb-listening-activity", statsUrl("listening-activity", user), parser = ::parseListeningActivity) }
            FiveOutcomes(countD.await(), artistsD.await(), recordingsD.await(), releaseGroupsD.await(), activityD.await())
        }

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

    data class Charts(val decades: List<Pair<Int, Long>>, val genreHours: List<LbGenreHour>, val artistPoints: List<LbArtistPoint>, val period: Pair<Long, Long>? = null)

    /** The three chart payloads for one range ("week", "month", "year", "all_time"). A failed one is just empty. */
    suspend fun fetchCharts(username: String, range: String): Charts {
        val cache = gatedCache
        val user = username.trim()
        if (cache == null || user.isEmpty()) return Charts(emptyList(), emptyList(), emptyList())
        suspend fun <T : Any> get(kind: String, parser: (String) -> List<T>): List<T> =
            fetchOne(cache, "lb-$kind-$range", chartUrl(kind, user, range)) { parser(it).ifEmpty { null } }.value.orEmpty()
        return coroutineScope {
            val eras = async { get("era-activity", LbCharts::parseDecades) }
            val genres = async { get("genre-activity", LbCharts::parseGenreHours) }
            val artists = async { get("artist-evolution-activity", LbCharts::parseArtistPoints) }
            samePeriod(user, range, Charts(eras.await(), genres.await(), artists.await()))
        }
    }

    /** The server refreshes each chart separately. Only those covering the same dates are shown under one date line. */
    private fun samePeriod(user: String, range: String, charts: Charts): Charts {
        fun period(kind: String) = LbCharts.parsePeriod(gatedCache?.get(SourceCache.cacheKey("lb-$kind-$range", chartUrl(kind, user, range)))?.body.orEmpty())
        val eras = period("era-activity")
        val genres = period("genre-activity")
        val artists = period("artist-evolution-activity")
        // The newest dates win; anything older is stale.
        val latest = listOfNotNull(eras, genres, artists).maxByOrNull { it.second } ?: return charts
        return Charts(
            if (eras == latest) charts.decades else emptyList(),
            if (genres == latest) charts.genreHours else emptyList(),
            if (artists == latest) charts.artistPoints else emptyList(),
            latest,
        )
    }

    /** Only what the card shows: the listen count and top artists, asked side by side. */
    suspend fun fetchCard(username: String): LbStatsResult {
        val cache = gatedCache ?: return LbStatsResult(fetchedAt = nowSec(), error = "Unavailable")
        val user = username.trim()
        if (user.isEmpty()) return LbStatsResult(fetchedAt = nowSec(), error = "No account")
        return coroutineScope {
            val countD = async { fetchOne(cache, "lb-listen-count", listenCountUrl(user), COUNT_TTL_SEC, ::parseListenCount) }
            val artistsD = async { fetchOne(cache, "lb-artists", statsUrl("artists", user), parser = ::parseTopArtists) }
            val count = countD.await(); val artists = artistsD.await()
            LbStatsResult(
                listens = count.value, topArtists = artists.value.orEmpty(), fetchedAt = maxOf(count.fetchedAt, artists.fetchedAt),
                error = count.error ?: artists.error, fromCache = count.fromCache || artists.fromCache,
            )
        }
    }

    private fun chartUrl(kind: String, user: String, range: String) = statsUrl(kind, user) + "?range=$range"

    /** The charts as last stored, however old, so they can be drawn at once while a fresh copy is fetched. */
    fun storedCharts(username: String, range: String): Charts? {
        val cache = gatedCache ?: return null
        val user = username.trim()
        fun body(kind: String) = cache.get(SourceCache.cacheKey("lb-$kind-$range", chartUrl(kind, user, range)))?.body.orEmpty()
        val charts = Charts(
            LbCharts.parseDecades(body("era-activity")),
            LbCharts.parseGenreHours(body("genre-activity")),
            LbCharts.parseArtistPoints(body("artist-evolution-activity")),
        ).let { samePeriod(user, range, it) }
        return charts.takeIf { it.decades.isNotEmpty() || it.genreHours.isNotEmpty() || it.artistPoints.isNotEmpty() }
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
        ttlSec: Long = CACHE_TTL_SEC,
        parser: (String) -> T?,
    ): Outcome<T> {
        val key = SourceCache.cacheKey(source, url)
        return when (val result = cache.fetch(key, url, ttlSec, parser)) {
            is FetchResult.Ok -> Outcome(result.value, null, result.fromCache, result.fetchedAt)
            is FetchResult.Stale -> Outcome(result.value, null, true, result.fetchedAt)
            is FetchResult.Unavailable -> Outcome(null, result.reason, false, 0L)
        }
    }

    private data class FiveOutcomes<A, B, C, D, E>(val a: A, val b: B, val c: C, val d: D, val e: E)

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
