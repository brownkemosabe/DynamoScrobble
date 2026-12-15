package com.example.listenbrainzpoweramp

import android.content.Context
import androidx.preference.PreferenceManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

data class HistorySyncResult(
    val fetched: Int,
    val inserted: Int,
    val message: String,
)

data class LiveLbSnapshot(
    val nowPlayingArtist: String,
    val nowPlayingTrack: String,
    val nowPlayingSource: String,
    val insertedCount: Int,
)

class HistorySyncManager(
    private val context: Context,
    private val db: DynamoDbHelper,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .build(),
) {

    /**
     * Pulls raw scrobbles directly from ListenBrainz `/1/user/{user}/listens?count=1000`.
     * Uses a dedicated `lb_last_synced_ts` cursor so Spotify ZIP imports never block LB incremental pulls.
     */
    suspend fun syncLiveRecent(
        lbUsername: String,
        lbToken: String,
    ): LiveLbSnapshot {
        val user = lbUsername.trim()
        if (user.isBlank()) return LiveLbSnapshot("", "", "", 0)

        var npArtist = ""
        var npTrack = ""
        var npSource = ""
        val npReq = Request.Builder()
            .url("https://api.listenbrainz.org/1/user/${encPath(user)}/playing-now")
            .apply {
                if (lbToken.isNotBlank()) header("Authorization", "Token $lbToken")
                header("User-Agent", "DynamoScrobble/3.8")
            }.get().build()
        runCatching {
            executeCancellable(npReq) { resp -> if (resp.isSuccessful) resp.body?.string().orEmpty() else "" }
        }.getOrNull()?.takeIf { it.isNotBlank() }?.let { body ->
            runCatching {
                val arr = JSONObject(body).optJSONObject("payload")?.optJSONArray("listens")
                val meta = arr?.optJSONObject(0)?.optJSONObject("track_metadata")
                if (meta != null) {
                    npArtist = meta.optString("artist_name", "").trim()
                    npTrack = meta.optString("track_name", "").trim()
                    val info = meta.optJSONObject("additional_info")
                    npSource = info?.optString("media_player", "")?.takeIf { it.isNotBlank() }
                        ?: info?.optString("music_service", "")?.takeIf { it.isNotBlank() }
                        ?: "ListenBrainz"
                }
            }
        }

        val req = Request.Builder()
            .url("https://api.listenbrainz.org/1/user/${encPath(user)}/listens?count=30")
            .apply {
                if (lbToken.isNotBlank()) header("Authorization", "Token $lbToken")
                header("User-Agent", "DynamoScrobble/3.8")
            }.get().build()
        val bodyStr = runCatching {
            executeCancellable(req) { resp -> if (resp.isSuccessful) resp.body?.string().orEmpty() else "" }
        }.getOrDefault("")
        if (bodyStr.isBlank()) return LiveLbSnapshot(npArtist, npTrack, npSource, 0)

        val arr = runCatching { JSONObject(bodyStr).getJSONObject("payload").optJSONArray("listens") }.getOrNull()
            ?: return LiveLbSnapshot(npArtist, npTrack, npSource, 0)
        val rows = mutableListOf<HistoryListenRow>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val ts = item.optLong("listened_at", 0L)
            if (ts <= 0L) continue
            val meta = item.optJSONObject("track_metadata") ?: continue
            val artist = meta.optString("artist_name", "").trim()
            val title = meta.optString("track_name", "").trim()
            if (artist.isBlank() || title.isBlank()) continue
            val album = meta.optString("release_name", "").trim()
            val info = meta.optJSONObject("additional_info")
            val mbidMap = meta.optJSONObject("mbid_mapping")
            val spotifyUri = info?.optString("spotify_id", "").orEmpty()
            val player = resolveListenSource(info, spotifyUri)
            rows.add(
                HistoryListenRow(
                    id = 0L,
                    source = player,
                    artist = artist,
                    title = title,
                    album = album,
                    normArtist = TrackNormalizer.normalizeArtist(artist),
                    normTitle = TrackNormalizer.normalizeTitle(title),
                    durationMs = info?.optLong("duration_ms", 0L) ?: 0L,
                    listenedAt = ts,
                    recordingMbid = info?.optString("recording_mbid", "")?.takeIf { it.isNotBlank() }
                        ?: mbidMap?.optString("recording_mbid", "").orEmpty(),
                    releaseMbid = info?.optString("release_mbid", "")?.takeIf { it.isNotBlank() }
                        ?: mbidMap?.optString("release_mbid", "").orEmpty(),
                    spotifyUri = spotifyUri,
                    genres = emptyList(),
                    pillar = "",
                    theme = "",
                    loved = false,
                )
            )
        }
        val inserted = if (rows.isNotEmpty()) db.insertHistoryBatch(rows, dedupWindowSec = 120L) else 0
        return LiveLbSnapshot(npArtist, npTrack, npSource, inserted)
    }

    suspend fun syncListenBrainz(
        username: String,
        token: String,
        maxPages: Int = 10,
        fullBackfill: Boolean = false,
        onProgress: (String) -> Unit = {},
    ): HistorySyncResult {
        val user = username.trim()
        if (user.isBlank()) return HistorySyncResult(0, 0, "Connect ListenBrainz first")

        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        var fetchedTotal = 0
        var insertedTotal = 0
        var maxTsCursor: Long? = if (fullBackfill) {
            val oldest = db.oldestHistoryTs()
            if (oldest > 0L && db.historyCount() > 1000) oldest else null
        } else {
            null
        }
        val minTsStop = if (fullBackfill) 0L else prefs.getLong("lb_last_synced_ts", 0L)
        var newestSeenTs = minTsStop
        var completedWindow = false
        var aborted = false
        var rateLimitWaitSec = 0L

        for (page in 1..maxPages) {
            onProgress("Syncing ListenBrainz page $page ($fetchedTotal fetched)...")
            val url = buildString {
                append("https://api.listenbrainz.org/1/user/").append(encPath(user)).append("/listens?count=1000")
                if (maxTsCursor != null && maxTsCursor!! > 0L) {
                    append("&max_ts=").append(maxTsCursor)
                }
            }
            val req = Request.Builder().url(url).apply {
                if (token.isNotBlank()) header("Authorization", "Token $token")
                header("User-Agent", "DynamoScrobble/3.2")
            }.get().build()

            val bodyStr = runCatching {
                executeCancellable(req) { resp ->
                    if (!resp.isSuccessful) {
                        // 429 / 5xx: never treat as end-of-history. Respect Retry-After, then stop without moving the cursor.
                        aborted = true
                        resp.header("Retry-After")?.toLongOrNull()?.let { rateLimitWaitSec = it }
                        ""
                    } else resp.body?.string().orEmpty()
                }
            }.getOrElse {
                return HistorySyncResult(fetchedTotal, insertedTotal, "Network error: ${it.message}")
            }
            if (aborted) break
            if (bodyStr.isBlank()) break

            val payload = runCatching { JSONObject(bodyStr).getJSONObject("payload") }.getOrNull()
                ?: break
            val arr = payload.optJSONArray("listens") ?: break
            if (arr.length() == 0) break

            val rows = mutableListOf<HistoryListenRow>()
            var lowestTsInPage = Long.MAX_VALUE
            var reachedKnown = false

            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val ts = item.optLong("listened_at", 0L)
                if (ts <= 0L) continue
                if (ts > newestSeenTs) newestSeenTs = ts
                if (ts < lowestTsInPage) lowestTsInPage = ts
                if (!fullBackfill && minTsStop > 0L && ts <= minTsStop) {
                    reachedKnown = true
                    continue
                }

                val meta = item.optJSONObject("track_metadata") ?: continue
                val artist = meta.optString("artist_name", "").trim()
                val title = meta.optString("track_name", "").trim()
                if (artist.isBlank() || title.isBlank()) continue
                val album = meta.optString("release_name", "").trim()
                val info = meta.optJSONObject("additional_info")
                val mbidMap = meta.optJSONObject("mbid_mapping")

                val spotifyUri = info?.optString("spotify_id", "").orEmpty()
                val player = resolveListenSource(info, spotifyUri)
                val durMs = info?.optLong("duration_ms", 0L) ?: 0L
                val recMbid = info?.optString("recording_mbid", "")?.takeIf { it.isNotBlank() }
                    ?: mbidMap?.optString("recording_mbid", "").orEmpty()
                val relMbid = info?.optString("release_mbid", "")?.takeIf { it.isNotBlank() }
                    ?: mbidMap?.optString("release_mbid", "").orEmpty()

                rows.add(
                    HistoryListenRow(
                        id = 0L,
                        source = player,
                        artist = artist,
                        title = title,
                        album = album,
                        normArtist = TrackNormalizer.normalizeArtist(artist),
                        normTitle = TrackNormalizer.normalizeTitle(title),
                        durationMs = durMs,
                        listenedAt = ts,
                        recordingMbid = recMbid,
                        releaseMbid = relMbid,
                        spotifyUri = spotifyUri,
                        genres = emptyList(),
                        pillar = "",
                        theme = "",
                        loved = false,
                    )
                )
            }

            fetchedTotal += arr.length()
            if (rows.isNotEmpty()) {
                insertedTotal += db.insertHistoryBatch(rows, dedupWindowSec = 120L)
            }
            if (reachedKnown || arr.length() < 1000 || lowestTsInPage == Long.MAX_VALUE) {
                completedWindow = true
                break
            }
            maxTsCursor = lowestTsInPage
            delay(1_100L) // Respect ListenBrainz 1 req/sec rate limit
        }

        if (!aborted && newestSeenTs > minTsStop && (completedWindow || fullBackfill || minTsStop == 0L)) {
            prefs.edit().putLong("lb_last_synced_ts", newestSeenTs).apply()
        }
        if (aborted) {
            val wait = if (rateLimitWaitSec > 0L) " Try again in ${rateLimitWaitSec}s." else " Try again in a minute."
            return HistorySyncResult(fetchedTotal, insertedTotal, "ListenBrainz is busy right now.$wait")
        }
        return HistorySyncResult(fetchedTotal, insertedTotal, "Synced $insertedTotal new listen(s)")
    }

    private fun resolveListenSource(info: JSONObject?, spotifyUri: String): String {
        fun cleanField(key: String): String? =
            info?.optString(key, "")?.trim()?.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
        val raw = cleanField("media_player")
            ?: cleanField("music_service")
            ?: cleanField("music_service_name")
            ?: cleanField("listening_from")
        if (!raw.isNullOrBlank()) return raw
        if (spotifyUri.contains("spotify", ignoreCase = true)) return "Spotify"
        val origin = info?.optString("origin_url", "").orEmpty().lowercase(java.util.Locale.US)
        return when {
            "spotify" in origin -> "Spotify"
            "youtube" in origin || "youtu.be" in origin -> "YouTube Music"
            "tunein" in origin -> "TuneIn Radio"
            "music.apple" in origin -> "Apple Music"
            else -> "ListenBrainz"
        }
    }

    private fun encPath(segment: String): String =
        java.net.URLEncoder.encode(segment.trim(), "UTF-8").replace("+", "%20")

    private suspend fun <T> executeCancellable(req: Request, parser: (Response) -> T): T =
        suspendCancellableCoroutine { cont ->
            val call = httpClient.newCall(req)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { r ->
                        if (cont.isActive) {
                            runCatching { parser(r) }
                                .onSuccess { cont.resume(it) }
                                .onFailure { cont.resumeWith(Result.failure(it)) }
                        }
                    }
                }
            })
        }

    suspend fun syncLastFmRecent(
        client: LastFmClient,
        apiKey: String,
        username: String,
        maxPages: Int = 5,
        onProgress: (String) -> Unit = {},
    ): HistorySyncResult {
        if (apiKey.isBlank() || username.isBlank()) {
            return HistorySyncResult(0, 0, "Connect Last.fm first")
        }
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val savedCursor = prefs.getLong("lfm_last_synced_ts", 0L)
        val fromSec = (if (savedCursor > 0L) savedCursor else db.latestHistoryTs("Last.fm")).takeIf { it > 0L }
        var fetched = 0
        var inserted = 0
        var newestSeen = savedCursor
        var rateLimited = false
        var errMsg = ""
        for (page in 1..maxPages) {
            onProgress("Syncing Last.fm page $page ($fetched fetched)...")
            val res = client.getRecentTracksPage(apiKey, username, limit = 200, page = page, fromSec = fromSec)
            if (res.rateLimited) {
                rateLimited = true
                errMsg = res.errorMessage
                break
            }
            if (res.errorMessage.isNotBlank() && res.rows.isEmpty()) {
                errMsg = res.errorMessage
                break
            }
            if (res.rows.isEmpty()) break
            fetched += res.rows.size
            res.rows.maxOfOrNull { it.listenedAt }?.let { if (it > newestSeen) newestSeen = it }
            inserted += db.insertHistoryBatch(res.rows, dedupWindowSec = 120L)
            if (page >= res.totalPages || res.rows.size < 200) break
            delay(450L)
        }
        if (newestSeen > savedCursor && !rateLimited && errMsg.isBlank()) {
            prefs.edit().putLong("lfm_last_synced_ts", newestSeen).apply()
        }
        val msg = when {
            rateLimited -> "Last.fm rate limit reached - saved $inserted new plays so far. Try again in a minute."
            errMsg.isNotBlank() && fetched == 0 -> errMsg
            else -> "Last.fm: +$inserted new (${fetched - inserted} already cached)"
        }
        return HistorySyncResult(fetched, inserted, msg)
    }
}
