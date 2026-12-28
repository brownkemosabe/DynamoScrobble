package io.github.brownkemosabe.dynamoscrobble

import android.util.Log
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

data class ListenPayload(
    val listenedAt: Long?, // null for playing_now, epoch seconds for single/import
    val artistName: String,
    val trackName: String,
    val releaseName: String,
    val durationMs: Long,
    val releaseMbid: String = "",
    val artistMbids: List<String> = emptyList(),
    val recordingMbid: String = "",
    val trackNumber: String = "",
    val mediaPlayer: String = LocalPlayers.UNKNOWN_LABEL,
    /** Not sent anywhere: see [TrackInfo.needsProof]. */
    val needsProof: Boolean = false,
) {
    fun toJsonObject(): JSONObject {
        val additionalInfo = JSONObject().apply {
            put("media_player", mediaPlayer)
            put("submission_client", "DynamoScrobble")
            put("submission_client_version", AppMeta.VERSION_NAME)
            if (durationMs > 0L) {
                put("duration_ms", durationMs)
            }
            if (releaseMbid.isNotEmpty()) {
                put("release_mbid", releaseMbid)
            }
            if (artistMbids.isNotEmpty()) {
                put("artist_mbids", JSONArray(artistMbids))
            }
            if (recordingMbid.isNotEmpty()) {
                put("recording_mbid", recordingMbid)
            }
            val cleanTrackNo = trackNumber.substringBefore('/').trim()
            val trackInt = cleanTrackNo.toIntOrNull()
            if (trackInt != null && trackInt > 0) {
                put("tracknumber", trackInt)
            }
        }

        val trackMeta = JSONObject().apply {
            put("artist_name", artistName)
            put("track_name", trackName)
            if (releaseName.isNotEmpty()) {
                put("release_name", releaseName)
            }
            put("additional_info", additionalInfo)
        }

        return JSONObject().apply {
            if (listenedAt != null && listenedAt > 0L) {
                put("listened_at", listenedAt)
            }
            put("track_metadata", trackMeta)
        }
    }
}

sealed class SubmitResult {
    data object Success : SubmitResult()
    data class AuthError(val code: Int, val message: String) : SubmitResult()
    data class ClientRejected(val code: Int, val message: String) : SubmitResult()
    data class RetryableError(val code: Int?, val message: String) : SubmitResult()
}

data class TokenValidationResult(
    val valid: Boolean,
    val username: String? = null,
    val message: String,
)

class ListenBrainzClient(
    private val queueDir: File,
    private val baseUrl: String = "https://api.listenbrainz.org",
    private val httpClient: OkHttpClient = defaultClient(),
) {
    private val queueLock = Any()
    private val flushMutex = Mutex()

    init {
        if (!queueDir.exists()) {
            queueDir.mkdirs()
        }
    }

    fun normalizeToken(raw: String): String =
        raw.trim()
            .removePrefix("Token ")
            .removePrefix("token ")
            .replace("\r", "")
            .replace("\n", "")
            .trim()

    suspend fun validateToken(rawToken: String): TokenValidationResult {
        val token = normalizeToken(rawToken)
        if (token.isEmpty()) {
            return TokenValidationResult(false, null, "Token is empty")
        }
        return try {
            val req = Request.Builder()
                .url("$baseUrl/1/validate-token")
                .header("Authorization", "Token $token")
                .get()
                .build()
            executeCancellable(req) { resp ->
                val bodyStr = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    TokenValidationResult(false, null, "HTTP ${resp.code}: ${bodyStr.take(120)}")
                } else if (!bodyStr.trimStart().startsWith("{")) {
                    TokenValidationResult(false, null, "Server temporarily unavailable (non-JSON response)")
                } else {
                    val json = JSONObject(bodyStr)
                    val valid = json.optBoolean("valid", false)
                    val user = json.optString("user_name", "").takeIf { it.isNotEmpty() }
                    if (valid) {
                        TokenValidationResult(true, user, "Connected as ${user ?: "valid user"}")
                    } else {
                        TokenValidationResult(false, null, json.optString("message", "Invalid token"))
                    }
                }
            }
        } catch (e: Exception) {
            TokenValidationResult(false, null, "Network error: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    suspend fun submitPlayingNow(rawToken: String, payload: ListenPayload): SubmitResult {
        val token = normalizeToken(rawToken)
        if (token.isEmpty()) return SubmitResult.AuthError(401, "Missing ListenBrainz token")
        val body = JSONObject().apply {
            put("listen_type", "playing_now")
            put("payload", JSONArray().put(payload.copy(listenedAt = null).toJsonObject()))
        }.toString()
        return postJson(token, body)
    }

    /**
     * Saves a play to disk before anything slow happens, so it survives if Android stops the app during the ID lookup or
     * the request. [submitSingleAndFlushQueue] settles it; one left behind is sent with the next queue flush. Sending the
     * same play twice is harmless: ListenBrainz keeps one listen per time and song.
     */
    fun hold(payload: ListenPayload): File? = write(payload, ".hold")

    /** Drops a saved play that needs no sending. */
    fun release(held: File?) { synchronized(queueLock) { held?.delete() } }

    /** Plays saved but never settled join the queue once no request can still be using them. */
    internal fun adoptHeld(nowMs: Long = System.currentTimeMillis()) = synchronized(queueLock) {
        queueDir.listFiles { f -> f.isFile && f.name.endsWith(".hold") && nowMs - f.lastModified() >= HOLD_STALE_MS }
            ?.forEach { it.renameTo(File(queueDir, it.name.removeSuffix(".hold") + ".json")) }
    }

    suspend fun submitSingleAndFlushQueue(rawToken: String, payload: ListenPayload, held: File? = null): SubmitResult {
        // Deleted by the listener while the ids were being looked up: it is not sent.
        fun deleted() = held != null && !held.exists() && !File(queueDir, held.name.removeSuffix(".hold") + ".json").exists()
        if (deleted()) return SubmitResult.Success
        val result = submitSingle(rawToken, payload)
        // Deleted while it was on its way: a failed send must not put it back in the queue.
        if (deleted()) dropQueued { json ->
            val o = JSONObject(json)
            o.optLong("listened_at") == payload.listenedAt && o.optJSONObject("track_metadata")?.optString("track_name") == payload.toJsonObject().optJSONObject("track_metadata")?.optString("track_name")
        }
        release(held)
        if (result is SubmitResult.Success) flushQueue(rawToken)
        return result
    }

    /** Sends one play; it is in the queue afterwards unless it was accepted or refused. */
    private suspend fun submitSingle(rawToken: String, payload: ListenPayload): SubmitResult {
        val token = normalizeToken(rawToken)
        if (token.isEmpty()) {
            enqueue(payload)
            return SubmitResult.AuthError(401, "Missing ListenBrainz token (queued locally)")
        }

        val body = JSONObject().apply {
            put("listen_type", "single")
            put("payload", JSONArray().put(payload.toJsonObject()))
        }.toString()

        return when (val result = postJson(token, body)) {
            is SubmitResult.RetryableError, is SubmitResult.AuthError -> {
                enqueue(payload)
                result
            }
            is SubmitResult.Success, is SubmitResult.ClientRejected -> result
        }
    }

    suspend fun flushQueue(rawToken: String): Int = flushMutex.withLock {
        val token = normalizeToken(rawToken)
        if (token.isEmpty()) return@withLock 0
        adoptHeld()

        val snapshotFiles = synchronized(queueLock) {
            queueDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
                ?.sortedBy { it.name }
                ?: emptyList()
        }
        if (snapshotFiles.isEmpty()) return@withLock 0

        var flushedCount = 0
        for (batch in snapshotFiles.chunked(200)) {
            val validEntries = mutableListOf<Pair<File, JSONObject>>()
            synchronized(queueLock) {
                for (f in batch) {
                    if (!f.exists()) continue
                    val parsed = runCatching { JSONObject(f.readText()) }.getOrNull()
                    if (parsed == null || !parsed.has("track_metadata") || !parsed.has("listened_at")) {
                        Log.w(TAG, "Deleting corrupted queue file: ${f.name}")
                        f.delete()
                        continue
                    }
                    validEntries.add(f to parsed)
                }
            }
            if (validEntries.isEmpty()) continue

            val items = JSONArray().apply { validEntries.forEach { put(it.second) } }
            val body = JSONObject().apply {
                put("listen_type", if (items.length() == 1) "single" else "import")
                put("payload", items)
            }.toString()

            when (val res = postJson(token, body)) {
                is SubmitResult.Success -> {
                    synchronized(queueLock) {
                        validEntries.forEach { it.first.delete() }
                    }
                    flushedCount += validEntries.size
                }
                is SubmitResult.ClientRejected -> {
                    Log.e(TAG, "Batch rejected (${res.code}): ${res.message}; isolating items")
                    for ((file, obj) in validEntries) {
                        val singleBody = JSONObject().apply {
                            put("listen_type", "single")
                            put("payload", JSONArray().put(obj))
                        }.toString()
                        when (postJson(token, singleBody)) {
                            is SubmitResult.Success -> {
                                synchronized(queueLock) { file.delete() }
                                flushedCount++
                            }
                            is SubmitResult.ClientRejected -> {
                                Log.w(TAG, "Dropping invalid queued listen: ${file.name}")
                                synchronized(queueLock) { file.delete() }
                            }
                            is SubmitResult.AuthError, is SubmitResult.RetryableError -> return@withLock flushedCount
                        }
                    }
                }
                is SubmitResult.AuthError, is SubmitResult.RetryableError -> break
            }
        }
        return@withLock flushedCount
    }

    /** Takes plays out of the queue before they are sent: the listener deleted them. */
    fun dropQueued(matches: (String) -> Boolean): Int = synchronized(queueLock) {
        queueDir.listFiles { f -> f.isFile && (f.name.endsWith(".json") || f.name.endsWith(".hold")) }
            ?.count { f -> runCatching { matches(f.readText()) }.getOrDefault(false) && f.delete() } ?: 0
    }

    fun queuedCount(): Int {
        synchronized(queueLock) {
            return queueDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.size ?: 0
        }
    }

    internal fun enqueue(payload: ListenPayload) { write(payload, ".json") }

    private fun write(payload: ListenPayload, ending: String): File? {
        val ts = payload.listenedAt ?: (System.currentTimeMillis() / 1000L)
        val fileName = "${ts.toString().padStart(12, '0')}_${UUID.randomUUID()}$ending"
        val tmp = File(queueDir, "$fileName.tmp")
        val target = File(queueDir, fileName)
        return synchronized(queueLock) {
            try {
                tmp.writeText(payload.copy(listenedAt = ts).toJsonObject().toString())
                if (!tmp.renameTo(target)) {
                    target.writeText(tmp.readText())
                    tmp.delete()
                }
                target
            } catch (e: Exception) {
                Log.e(TAG, "Failed to enqueue listen: ${e.message}")
                tmp.delete()
                null
            }
        }
    }

    /** Love (1) or clear (0) for one recording on the listener's own account. Needs a MusicBrainz recording id. */
    suspend fun submitFeedback(rawToken: String, recordingMbid: String, score: Int): SubmitResult {
        val token = normalizeToken(rawToken)
        if (token.isEmpty()) return SubmitResult.AuthError(401, "Missing ListenBrainz token")
        if (recordingMbid.isBlank()) return SubmitResult.ClientRejected(400, "No MusicBrainz recording id")
        return postJson(token, JSONObject().put("recording_mbid", recordingMbid).put("score", score).toString(), "/1/feedback/recording-feedback")
    }

    private suspend fun postJson(token: String, jsonBody: String, path: String = "/1/submit-listens"): SubmitResult {
        return try {
            val req = Request.Builder()
                .url("$baseUrl$path")
                .header("Authorization", "Token $token")
                .post(jsonBody.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            executeCancellable(req) { resp ->
                val respText = resp.body?.string().orEmpty()
                when {
                    resp.isSuccessful -> SubmitResult.Success
                    resp.code == 401 || resp.code == 403 ->
                        SubmitResult.AuthError(resp.code, parseServerError(respText, resp.code))
                    resp.code in 400..499 && resp.code != 429 ->
                        SubmitResult.ClientRejected(resp.code, parseServerError(respText, resp.code))
                    else ->
                        SubmitResult.RetryableError(resp.code, parseServerError(respText, resp.code))
                }
            }
        } catch (e: IOException) {
            SubmitResult.RetryableError(null, e.message ?: "Network error")
        } catch (e: Exception) {
            SubmitResult.RetryableError(null, e.message ?: e.javaClass.simpleName)
        }
    }

    private suspend fun <T> executeCancellable(req: Request, parser: (Response) -> T): T =
        suspendCancellableCoroutine { cont ->
            val call = httpClient.newCall(req)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) {
                        cont.resumeWith(Result.failure(e))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val result = response.use(parser)
                        if (cont.isActive) {
                            cont.resume(result)
                        }
                    } catch (e: Throwable) {
                        if (cont.isActive) {
                            cont.resumeWith(Result.failure(e))
                        }
                    }
                }
            })
        }

    private fun parseServerError(body: String, code: Int): String {
        if (body.isBlank()) return "HTTP $code"
        return runCatching {
            val obj = JSONObject(body)
            obj.optString("error").ifBlank { body.take(200) }
        }.getOrDefault(body.take(200))
    }

    companion object {
        /** Longer than any lookup and request together. */
        const val HOLD_STALE_MS = 120_000L

        private const val TAG = "ListenBrainzClient"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        /** Shares the open connections but never the queue: a play must not wait behind covers or suggestions. */
        fun defaultClient(): OkHttpClient = AppHttp.builder()
            .dispatcher(okhttp3.Dispatcher())
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .build()
    }
}
