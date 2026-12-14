package com.example.listenbrainzpoweramp

import kotlinx.coroutines.delay
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class HistorySyncResult(
    val fetched: Int,
    val inserted: Int,
    val message: String,
)

class HistorySyncManager(
    private val db: DynamoDbHelper,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build(),
) {

    /**
     * Pulls raw scrobbles directly from ListenBrainz `/1/user/{user}/listens?count=1000`.
     * Works immediately even when ListenBrainz batch `/1/stats` returns HTTP 204.
     */
    suspend fun syncListenBrainz(
        username: String,
        token: String,
        maxPages: Int = 10,
        fullBackfill: Boolean = false,
        onProgress: (String) -> Unit = {},
    ): HistorySyncResult {
        val user = username.trim()
        if (user.isBlank()) return HistorySyncResult(0, 0, "Connect ListenBrainz first")

        var fetchedTotal = 0
        var insertedTotal = 0
        var maxTsCursor: Long? = if (fullBackfill) {
            val oldest = db.oldestHistoryTs()
            if (oldest > 0L && db.historyCount() > 1000) oldest else null
        } else {
            null
        }
        val minTsStop = if (fullBackfill) 0L else db.latestHistoryTs()

        for (page in 1..maxPages) {
            onProgress("Syncing ListenBrainz page $page ($fetchedTotal fetched)...")
            val url = buildString {
                append("https://api.listenbrainz.org/1/user/").append(user).append("/listens?count=1000")
                if (maxTsCursor != null && maxTsCursor!! > 0L) {
                    append("&max_ts=").append(maxTsCursor)
                }
            }
            val req = Request.Builder().url(url).apply {
                if (token.isNotBlank()) header("Authorization", "Token $token")
                header("User-Agent", "DynamoScrobble/3.0")
            }.get().build()

            val bodyStr = runCatching {
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return HistorySyncResult(fetchedTotal, insertedTotal, "HTTP ${resp.code}")
                    resp.body?.string().orEmpty()
                }
            }.getOrElse {
                return HistorySyncResult(fetchedTotal, insertedTotal, "Network error: ${it.message}")
            }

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

                val player = info?.optString("media_player", "")?.takeIf { it.isNotBlank() }
                    ?: info?.optString("music_service", "")?.takeIf { it.isNotBlank() }
                    ?: "ListenBrainz"
                val durMs = info?.optLong("duration_ms", 0L) ?: 0L
                val recMbid = info?.optString("recording_mbid", "")?.takeIf { it.isNotBlank() }
                    ?: mbidMap?.optString("recording_mbid", "").orEmpty()
                val relMbid = info?.optString("release_mbid", "")?.takeIf { it.isNotBlank() }
                    ?: mbidMap?.optString("release_mbid", "").orEmpty()
                val spotifyUri = info?.optString("spotify_id", "").orEmpty()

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
            if (reachedKnown || arr.length() < 1000 || lowestTsInPage == Long.MAX_VALUE) break
            maxTsCursor = lowestTsInPage
            delay(1_100L) // Respect ListenBrainz 1 req/sec rate limit
        }

        return HistorySyncResult(fetchedTotal, insertedTotal, "Synced $insertedTotal new listen(s)")
    }

    suspend fun syncLastFmRecent(
        client: LastFmClient,
        apiKey: String,
        username: String,
        maxPages: Int = 5,
    ): HistorySyncResult {
        if (apiKey.isBlank() || username.isBlank()) {
            return HistorySyncResult(0, 0, "Last.fm not configured")
        }
        val fromSec = db.latestHistoryTs("Last.fm").takeIf { it > 0L }
        var fetched = 0
        var inserted = 0
        for (page in 1..maxPages) {
            val batch = client.getRecentTracks(apiKey, username, limit = 200, page = page, fromSec = fromSec)
            if (batch.isEmpty()) break
            fetched += batch.size
            inserted += db.insertHistoryBatch(batch, dedupWindowSec = 120L)
            if (batch.size < 200) break
            delay(350L)
        }
        return HistorySyncResult(fetched, inserted, "Last.fm: +$inserted listen(s)")
    }
}
