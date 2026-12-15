package com.example.listenbrainzpoweramp

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.util.TreeMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

data class LastFmCredentials(
    val apiKey: String,
    val apiSecret: String,
    val sessionKey: String,
    val username: String = "",
) {
    val canRead: Boolean get() = apiKey.isNotBlank()
    val canWrite: Boolean get() = apiKey.isNotBlank() && apiSecret.isNotBlank() && sessionKey.isNotBlank()
}

data class SimilarArtistMatch(
    val name: String,
    val mbid: String,
    val matchScore: Double,
)

data class SimilarTrackMatch(
    val artist: String,
    val title: String,
    val mbid: String,
    val matchScore: Double,
)

class LastFmClient(
    private val baseUrl: String = "https://ws.audioscrobbler.com/2.0/",
    private val httpClient: OkHttpClient = defaultClient(),
) {
    fun computeApiSig(params: Map<String, String>, apiSecret: String): String {
        val sorted = TreeMap<String, String>()
        for ((k, v) in params) {
            if (k != "format" && k != "callback") {
                sorted[k] = v
            }
        }
        val sb = StringBuilder()
        for ((k, v) in sorted) {
            sb.append(k).append(v)
        }
        sb.append(apiSecret)
        val digest = MessageDigest.getInstance("MD5").digest(sb.toString().toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    suspend fun getAuthToken(apiKey: String, apiSecret: String): Pair<String?, String> {
        if (apiKey.isBlank() || apiSecret.isBlank()) return null to "Enter Last.fm API Key and Secret first"
        val params = mutableMapOf(
            "method" to "auth.getToken",
            "api_key" to apiKey.trim(),
        )
        params["api_sig"] = computeApiSig(params, apiSecret.trim())
        params["format"] = "json"
        return try {
            val url = buildUrl(params)
            executeCancellable(Request.Builder().url(url).get().build()) { resp ->
                val body = resp.body?.string().orEmpty()
                val json = JSONObject(body)
                val token = json.optString("token", "").takeIf { it.isNotBlank() }
                if (token != null) token to "OK"
                else null to json.optString("message", "HTTP ${resp.code}")
            }
        } catch (e: Exception) {
            null to (e.message ?: "Network error")
        }
    }

    suspend fun getSession(apiKey: String, apiSecret: String, token: String): Pair<LastFmCredentials?, String> {
        val params = mutableMapOf(
            "method" to "auth.getSession",
            "api_key" to apiKey.trim(),
            "token" to token.trim(),
        )
        params["api_sig"] = computeApiSig(params, apiSecret.trim())
        params["format"] = "json"
        return try {
            executeCancellable(Request.Builder().url(buildUrl(params)).get().build()) { resp ->
                val body = resp.body?.string().orEmpty()
                val json = JSONObject(body)
                val sess = json.optJSONObject("session")
                val key = sess?.optString("key", "").orEmpty()
                val name = sess?.optString("name", "").orEmpty()
                if (key.isNotBlank()) {
                    LastFmCredentials(apiKey.trim(), apiSecret.trim(), key, name) to "Connected as $name"
                } else {
                    null to json.optString("message", "Authorization not completed yet")
                }
            }
        } catch (e: Exception) {
            null to (e.message ?: "Network error")
        }
    }

    suspend fun updateNowPlaying(creds: LastFmCredentials, payload: ListenPayload): SubmitResult {
        if (!creds.canWrite) return SubmitResult.AuthError(401, "Last.fm not connected")
        val params = mutableMapOf(
            "method" to "track.updateNowPlaying",
            "api_key" to creds.apiKey,
            "sk" to creds.sessionKey,
            "artist" to payload.artistName,
            "track" to payload.trackName,
        )
        if (payload.releaseName.isNotBlank()) params["album"] = payload.releaseName
        if (payload.durationMs >= 1000L) params["duration"] = (payload.durationMs / 1000L).toString()
        if (payload.recordingMbid.isNotBlank()) params["mbid"] = payload.recordingMbid
        return postSigned(creds, params)
    }

    /**
     * Submits up to 50 scrobbles at once, enforcing Last.fm's hard 14-day timestamp cutoff.
     */
    suspend fun scrobbleBatch(
        creds: LastFmCredentials,
        payloads: List<ListenPayload>,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): SubmitResult {
        if (!creds.canWrite) return SubmitResult.AuthError(401, "Last.fm not connected")
        val cutoff = nowSec - FOURTEEN_DAYS_SEC
        val eligible = payloads.filter { (it.listenedAt ?: 0L) >= cutoff }.take(50)
        if (eligible.isEmpty()) return SubmitResult.Success

        val params = mutableMapOf(
            "method" to "track.scrobble",
            "api_key" to creds.apiKey,
            "sk" to creds.sessionKey,
        )
        eligible.forEachIndexed { idx, p ->
            params["artist[$idx]"] = p.artistName
            params["track[$idx]"] = p.trackName
            params["timestamp[$idx]"] = (p.listenedAt ?: nowSec).toString()
            if (p.releaseName.isNotBlank()) params["album[$idx]"] = p.releaseName
            if (p.durationMs >= 1000L) params["duration[$idx]"] = (p.durationMs / 1000L).toString()
            if (p.recordingMbid.isNotBlank()) params["mbid[$idx]"] = p.recordingMbid
        }
        return postSigned(creds, params)
    }

    suspend fun setTrackLove(creds: LastFmCredentials, artist: String, track: String, love: Boolean): Boolean {
        if (!creds.canWrite) return false
        val params = mutableMapOf(
            "method" to if (love) "track.love" else "track.unlove",
            "api_key" to creds.apiKey,
            "sk" to creds.sessionKey,
            "artist" to artist,
            "track" to track,
        )
        return postSigned(creds, params) is SubmitResult.Success
    }

    suspend fun getArtistTopTags(apiKey: String, artist: String, limit: Int = 15): List<String> {
        if (apiKey.isBlank() || artist.isBlank()) return emptyList()
        val params = mapOf(
            "method" to "artist.getTopTags",
            "api_key" to apiKey.trim(),
            "artist" to artist,
            "autocorrect" to "1",
            "format" to "json",
        )
        return runCatching {
            executeCancellable(Request.Builder().url(buildUrl(params)).get().build()) { resp ->
                if (!resp.isSuccessful) return@executeCancellable emptyList()
                val arr = JSONObject(resp.body?.string().orEmpty())
                    .optJSONObject("toptags")
                    ?.optJSONArray("tag") ?: return@executeCancellable emptyList()
                val out = mutableListOf<String>()
                for (i in 0 until minOf(arr.length(), limit)) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val count = obj.optInt("count", 0)
                    val name = obj.optString("name", "").trim()
                    if (name.isNotBlank() && count >= 5) out.add(name)
                }
                out
            }
        }.getOrDefault(emptyList())
    }

    suspend fun getSimilarArtists(apiKey: String, artist: String, limit: Int = 20): List<SimilarArtistMatch> {
        if (apiKey.isBlank() || artist.isBlank()) return emptyList()
        val params = mapOf(
            "method" to "artist.getSimilar",
            "api_key" to apiKey.trim(),
            "artist" to artist,
            "limit" to limit.toString(),
            "autocorrect" to "1",
            "format" to "json",
        )
        return runCatching {
            executeCancellable(Request.Builder().url(buildUrl(params)).get().build()) { resp ->
                if (!resp.isSuccessful) return@executeCancellable emptyList()
                val arr = JSONObject(resp.body?.string().orEmpty())
                    .optJSONObject("similarartists")
                    ?.optJSONArray("artist") ?: return@executeCancellable emptyList()
                List(arr.length()) { i ->
                    val o = arr.optJSONObject(i)
                    SimilarArtistMatch(
                        name = o?.optString("name", "").orEmpty(),
                        mbid = o?.optString("mbid", "").orEmpty(),
                        matchScore = o?.optString("match", "0")?.toDoubleOrNull() ?: 0.0,
                    )
                }.filter { it.name.isNotBlank() }
            }
        }.getOrDefault(emptyList())
    }

    suspend fun getSimilarTracks(apiKey: String, artist: String, track: String, limit: Int = 15): List<SimilarTrackMatch> {
        if (apiKey.isBlank() || artist.isBlank() || track.isBlank()) return emptyList()
        val params = mapOf(
            "method" to "track.getSimilar",
            "api_key" to apiKey.trim(),
            "artist" to artist,
            "track" to track,
            "limit" to limit.toString(),
            "autocorrect" to "1",
            "format" to "json",
        )
        return runCatching {
            executeCancellable(Request.Builder().url(buildUrl(params)).get().build()) { resp ->
                if (!resp.isSuccessful) return@executeCancellable emptyList()
                val arr = JSONObject(resp.body?.string().orEmpty())
                    .optJSONObject("similartracks")
                    ?.optJSONArray("track") ?: return@executeCancellable emptyList()
                List(arr.length()) { i ->
                    val o = arr.optJSONObject(i)
                    val a = o?.optJSONObject("artist")?.optString("name", "").orEmpty()
                    SimilarTrackMatch(
                        artist = a,
                        title = o?.optString("name", "").orEmpty(),
                        mbid = o?.optString("mbid", "").orEmpty(),
                        matchScore = o?.optString("match", "0")?.toDoubleOrNull() ?: o?.optDouble("match", 0.0) ?: 0.0,
                    )
                }.filter { it.artist.isNotBlank() && it.title.isNotBlank() }
            }
        }.getOrDefault(emptyList())
    }

    suspend fun getArtistTopTracks(apiKey: String, artist: String, limit: Int = 5): List<SimilarTrackMatch> {
        if (apiKey.isBlank() || artist.isBlank()) return emptyList()
        val params = mapOf(
            "method" to "artist.getTopTracks",
            "api_key" to apiKey.trim(),
            "artist" to artist,
            "limit" to limit.toString(),
            "autocorrect" to "1",
            "format" to "json",
        )
        return runCatching {
            executeCancellable(Request.Builder().url(buildUrl(params)).get().build()) { resp ->
                if (!resp.isSuccessful) return@executeCancellable emptyList()
                val arr = JSONObject(resp.body?.string().orEmpty())
                    .optJSONObject("toptracks")
                    ?.optJSONArray("track") ?: return@executeCancellable emptyList()
                List(arr.length()) { i ->
                    val o = arr.optJSONObject(i)
                    val a = o?.optJSONObject("artist")?.optString("name", "").orEmpty().ifBlank { artist }
                    SimilarTrackMatch(
                        artist = a,
                        title = o?.optString("name", "").orEmpty(),
                        mbid = o?.optString("mbid", "").orEmpty(),
                        matchScore = 1.0 - (i * 0.05),
                    )
                }.filter { it.title.isNotBlank() }
            }
        }.getOrDefault(emptyList())
    }

    data class RecentTracksPageResult(
        val rows: List<HistoryListenRow>,
        val totalPages: Int,
        val rateLimited: Boolean,
        val errorMessage: String = "",
    )

    suspend fun getRecentTracks(
        apiKey: String,
        username: String,
        limit: Int = 200,
        page: Int = 1,
        fromSec: Long? = null,
    ): List<HistoryListenRow> = getRecentTracksPage(apiKey, username, limit, page, fromSec).rows

    suspend fun getRecentTracksPage(
        apiKey: String,
        username: String,
        limit: Int = 200,
        page: Int = 1,
        fromSec: Long? = null,
    ): RecentTracksPageResult {
        if (apiKey.isBlank() || username.isBlank()) {
            return RecentTracksPageResult(emptyList(), 0, rateLimited = false, errorMessage = "Last.fm not configured")
        }
        val params = mutableMapOf(
            "method" to "user.getRecentTracks",
            "api_key" to apiKey.trim(),
            "user" to username.trim(),
            "limit" to limit.toString(),
            "page" to page.toString(),
            "format" to "json",
        )
        if (fromSec != null && fromSec > 0L) params["from"] = fromSec.toString()
        return runCatching {
            executeCancellable(Request.Builder().url(buildUrl(params)).get().build()) { resp ->
                parseRecentTracksJson(resp.code, resp.body?.string().orEmpty())
            }
        }.getOrElse {
            RecentTracksPageResult(emptyList(), 0, rateLimited = false, errorMessage = it.message ?: "Network error")
        }
    }

    private suspend fun postSigned(creds: LastFmCredentials, params: MutableMap<String, String>): SubmitResult {
        params["api_sig"] = computeApiSig(params, creds.apiSecret)
        params["format"] = "json"
        val form = FormBody.Builder().apply {
            for ((k, v) in params) add(k, v)
        }.build()
        val req = Request.Builder()
            .url(baseUrl)
            .header("User-Agent", "DynamoScrobble/3.0")
            .post(form)
            .build()
        return try {
            executeCancellable(req) { resp ->
                val body = resp.body?.string().orEmpty()
                val json = runCatching { JSONObject(body) }.getOrNull()
                val errCode = json?.optInt("error", 0) ?: 0
                if (resp.isSuccessful && errCode == 0) {
                    SubmitResult.Success
                } else if (errCode in listOf(4, 9, 10, 14, 26)) {
                    SubmitResult.AuthError(errCode, json?.optString("message", "Last.fm auth error") ?: "HTTP ${resp.code}")
                } else if (errCode in listOf(11, 16, 29) || resp.code >= 500 || resp.code == 429) {
                    // Temporary service error / rate limit: keep queued and retry later.
                    SubmitResult.RetryableError(resp.code, json?.optString("message", body.take(120)) ?: "HTTP ${resp.code}")
                } else if (errCode != 0 || resp.code in 400..499) {
                    // Any other Last.fm error (invalid params, bad signature, ...) will never succeed on retry.
                    SubmitResult.ClientRejected(resp.code, json?.optString("message", body.take(120)) ?: "HTTP ${resp.code}")
                } else {
                    SubmitResult.RetryableError(resp.code, json?.optString("message", body.take(120)) ?: "HTTP ${resp.code}")
                }
            }
        } catch (e: Exception) {
            SubmitResult.RetryableError(null, e.message ?: e.javaClass.simpleName)
        }
    }

    private fun buildUrl(params: Map<String, String>): String {
        val sb = StringBuilder(baseUrl).append("?")
        var first = true
        for ((k, v) in params) {
            if (!first) sb.append("&")
            first = false
            sb.append(java.net.URLEncoder.encode(k, "UTF-8"))
                .append("=")
                .append(java.net.URLEncoder.encode(v, "UTF-8"))
        }
        return sb.toString()
    }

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

    companion object {
        const val FOURTEEN_DAYS_SEC = 14L * 24L * 3600L

        internal fun parseRecentTracksJson(httpCode: Int, raw: String): RecentTracksPageResult {
            if (httpCode == 429) {
                return RecentTracksPageResult(emptyList(), 0, rateLimited = true, errorMessage = "Last.fm rate limit (HTTP 429)")
            }
            val root = runCatching { JSONObject(raw) }.getOrNull()
            val errCode = root?.optInt("error", 0) ?: 0
            if (errCode > 0) {
                return RecentTracksPageResult(
                    emptyList(),
                    0,
                    rateLimited = (errCode == 29),
                    errorMessage = root?.optString("message", "Last.fm error $errCode") ?: "Last.fm error $errCode",
                )
            }
            if (httpCode !in 200..299) {
                return RecentTracksPageResult(emptyList(), 0, rateLimited = false, errorMessage = "Last.fm HTTP $httpCode")
            }
            if (root == null) {
                return RecentTracksPageResult(emptyList(), 0, rateLimited = false, errorMessage = "Invalid Last.fm response")
            }
            val recentObj = root.optJSONObject("recenttracks")
                ?: return RecentTracksPageResult(emptyList(), 0, rateLimited = false)
            val totalPages = recentObj.optJSONObject("@attr")?.optString("totalPages")?.toIntOrNull() ?: 1
            val arr = recentObj.optJSONArray("track")
                ?: return RecentTracksPageResult(emptyList(), totalPages, rateLimited = false)
            val out = mutableListOf<HistoryListenRow>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optJSONObject("@attr")?.optString("nowplaying") == "true") continue
                val ts = o.optJSONObject("date")?.optString("uts")?.toLongOrNull() ?: continue
                val artist = o.optJSONObject("artist")?.optString("#text", "").orEmpty().trim()
                val title = o.optString("name", "").trim()
                val album = o.optJSONObject("album")?.optString("#text", "").orEmpty().trim()
                if (artist.isBlank() || title.isBlank()) continue
                out.add(
                    HistoryListenRow(
                        id = 0L,
                        source = "Last.fm",
                        artist = artist,
                        title = title,
                        album = album,
                        normArtist = TrackNormalizer.normalizeArtist(artist),
                        normTitle = TrackNormalizer.normalizeTitle(title),
                        durationMs = 0L,
                        listenedAt = ts,
                        recordingMbid = o.optString("mbid", ""),
                        releaseMbid = "",
                        spotifyUri = "",
                        genres = emptyList(),
                        pillar = "",
                        theme = "",
                        loved = false,
                    )
                )
            }
            return RecentTracksPageResult(out, totalPages, rateLimited = false)
        }

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .build()
    }
}
