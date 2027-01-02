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
    /** [clockAheadSec] is set only when the play's time was refused as too far ahead: how far the phone's clock is ahead of the server's. 0 = not known. */
    data class RetryableError(val code: Int?, val message: String, val clockAheadSec: Long? = null) : SubmitResult()
}

/**
 * The real time of a play the server refused as being in the future, or null when it cannot be known. The clock must still be wrong
 * when the server answers: a difference read after it was put right says nothing about the play.
 */
internal fun correctedPlayTime(listenedAt: Long, clockAheadSec: Long, phoneNowSec: Long): Long? {
    if (clockAheadSec <= RepeatGuard.CLOCK_SLACK_SEC) return null
    return (listenedAt - clockAheadSec).takeIf { it in 1_000_000_000L..(phoneNowSec - clockAheadSec + 60L) }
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
    private val nowMs: () -> Long = System::currentTimeMillis,
    /** Told when a play made under a wrong clock is given its real time: artist, title, old time, new time. */
    private val onTimeCorrected: (String, String, Long, Long) -> Unit = { _, _, _, _ -> },
) {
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
    fun release(held: File?) { synchronized(QUEUE_LOCK) { held?.delete() } }

    /** Plays saved but never settled join the queue once no request can still be using them. */
    internal fun adoptHeld(atMs: Long = nowMs()) = synchronized(QUEUE_LOCK) {
        queueDir.listFiles { f -> f.isFile && f.name.endsWith(".hold") && atMs - f.lastModified() >= HOLD_STALE_MS }
            ?.forEach { it.renameTo(File(queueDir, it.name.removeSuffix(".hold") + ".json")) }
    }

    suspend fun submitSingleAndFlushQueue(rawToken: String, payload: ListenPayload, held: File? = null): SubmitResult {
        // Deleted by the listener while the ids were being looked up: it is not sent.
        fun deleted() = held != null && !held.exists() && !File(queueDir, held.name.removeSuffix(".hold") + ".json").exists()
        if (deleted()) return SubmitResult.Success
        val (result, sent) = submitSingle(rawToken, payload, held)
        // Deleted while it was on its way: a failed send must not put it back in the queue.
        if (deleted()) dropQueued { json ->
            val o = JSONObject(json)
            o.optLong("listened_at") == sent.listenedAt && o.optJSONObject("track_metadata")?.optString("track_name") == payload.toJsonObject().optJSONObject("track_metadata")?.optString("track_name")
        }
        release(held)
        if (result is SubmitResult.Success) flushQueue(rawToken)
        return result
    }

    /** Sends one play; it is in the queue afterwards unless it was accepted or refused. Also returns the play as sent: its time may have been put right. */
    private suspend fun submitSingle(rawToken: String, payload: ListenPayload, held: File?): Pair<SubmitResult, ListenPayload> {
        val token = normalizeToken(rawToken)
        if (token.isEmpty()) {
            enqueue(payload)
            return SubmitResult.AuthError(401, "Missing ListenBrainz token (queued locally)") to payload
        }
        var sent = payload
        var result = postJson(token, singleBody(sent.toJsonObject()))
        realTime(result, payload.listenedAt ?: 0L)?.let { at ->
            sent = payload.copy(listenedAt = at)
            if (held != null) rewrite(held, sent.toJsonObject())
            onTimeCorrected(payload.artistName, payload.trackName, payload.listenedAt ?: 0L, at)
            result = postJson(token, singleBody(sent.toJsonObject()))
        }
        if (result is SubmitResult.RetryableError || result is SubmitResult.AuthError) enqueue(sent)
        return result to sent
    }

    private fun singleBody(play: JSONObject): String =
        JSONObject().put("listen_type", "single").put("payload", JSONArray().put(play)).toString()

    /** The time to send instead, when [result] refused [listenedAt] as being in the future and the real time is known. */
    private fun realTime(result: SubmitResult, listenedAt: Long): Long? =
        (result as? SubmitResult.RetryableError)?.clockAheadSec?.let { correctedPlayTime(listenedAt, it, nowMs() / 1000L) }

    /** Replaces a saved play. One that was deleted meanwhile stays deleted. */
    private fun rewrite(file: File, play: JSONObject) {
        synchronized(QUEUE_LOCK) {
            if (!file.exists()) return
            val tmp = File(queueDir, "${file.name}.tmp")
            runCatching { tmp.writeText(play.toString()); check(tmp.renameTo(file)) }.onFailure { tmp.delete() }
        }
    }

    /** Sends everything that waits. One at a time in the whole app, so the service and the background job never send the same queue. */
    suspend fun flushQueue(rawToken: String): Int = FLUSH_LOCK.withLock {
        val token = normalizeToken(rawToken)
        if (token.isEmpty()) return@withLock 0
        adoptHeld()

        val snapshotFiles = synchronized(QUEUE_LOCK) {
            queueDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
                ?.sortedBy { it.name }
                ?: emptyList()
        }
        if (snapshotFiles.isEmpty()) return@withLock 0

        var flushedCount = 0
        for (batch in snapshotFiles.chunked(200)) {
            val validEntries = mutableListOf<Pair<File, JSONObject>>()
            synchronized(QUEUE_LOCK) {
                for (f in batch) {
                    if (!f.exists()) continue
                    val parsed = runCatching { JSONObject(f.readText()) }.getOrNull()
                    if (parsed == null || !parsed.has("track_metadata") || !parsed.has("listened_at")) {
                        Log.w(TAG, "Deleting corrupted queue file: ${f.name}")
                        f.delete()
                        continue
                    }
                    // Dated later than now: made under a wrong clock that has been put right since. It waits for its time and holds up nobody.
                    if (parsed.optLong("listened_at") > nowMs() / 1000L + RepeatGuard.CLOCK_SLACK_SEC) continue
                    validEntries.add(f to parsed)
                }
            }
            if (validEntries.isEmpty()) continue

            val items = JSONArray().apply { validEntries.forEach { put(it.second) } }
            val body = JSONObject().apply {
                put("listen_type", if (items.length() == 1) "single" else "import")
                put("payload", items)
            }.toString()

            val res = postJson(token, body)
            if (res is SubmitResult.Success) {
                synchronized(QUEUE_LOCK) {
                    validEntries.forEach { it.first.delete() }
                }
                flushedCount += validEntries.size
                continue
            }
            val badTime = res is SubmitResult.RetryableError && res.clockAheadSec != null
            if (res !is SubmitResult.ClientRejected && !badTime) break
            // One play the server will not take refuses the whole batch: send them one by one.
            for ((file, obj) in validEntries) {
                var single = postJson(token, singleBody(obj))
                val from = obj.optLong("listened_at")
                realTime(single, from)?.let { at ->
                    obj.put("listened_at", at)
                    rewrite(file, obj)
                    val meta = obj.optJSONObject("track_metadata")
                    onTimeCorrected(meta?.optString("artist_name").orEmpty(), meta?.optString("track_name").orEmpty(), from, at)
                    single = postJson(token, singleBody(obj))
                }
                when (val one = single) {
                    is SubmitResult.Success -> {
                        synchronized(QUEUE_LOCK) { file.delete() }
                        flushedCount++
                    }
                    is SubmitResult.ClientRejected -> {
                        ServiceStatusStore.log("ListenBrainz refused a waiting play (${one.code}): ${one.message}")
                        synchronized(QUEUE_LOCK) { file.delete() }
                    }
                    is SubmitResult.AuthError -> return@withLock flushedCount
                    // Its time cannot be put right yet: it stays, and the others go on.
                    is SubmitResult.RetryableError -> if (one.clockAheadSec == null) return@withLock flushedCount
                }
            }
        }
        return@withLock flushedCount
    }

    /** Takes plays out of the queue before they are sent: the listener deleted them. */
    fun dropQueued(matches: (String) -> Boolean): Int = synchronized(QUEUE_LOCK) {
        queueDir.listFiles { f -> f.isFile && (f.name.endsWith(".json") || f.name.endsWith(".hold")) }
            ?.count { f -> runCatching { matches(f.readText()) }.getOrDefault(false) && f.delete() } ?: 0
    }

    /** Anything to send, counting a play that was saved when Android stopped the app. */
    fun hasWaiting(): Boolean = synchronized(QUEUE_LOCK) {
        queueDir.listFiles { f -> f.isFile && (f.name.endsWith(".json") || f.name.endsWith(".hold")) }?.isNotEmpty() == true
    }

    fun queuedCount(): Int {
        synchronized(QUEUE_LOCK) {
            return queueDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.size ?: 0
        }
    }

    internal fun enqueue(payload: ListenPayload) { write(payload, ".json") }

    private fun write(payload: ListenPayload, ending: String): File? {
        val ts = payload.listenedAt ?: (System.currentTimeMillis() / 1000L)
        val fileName = "${ts.toString().padStart(12, '0')}_${UUID.randomUUID()}$ending"
        val tmp = File(queueDir, "$fileName.tmp")
        val target = File(queueDir, fileName)
        return synchronized(QUEUE_LOCK) {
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
                    // Only ListenBrainz's own "this listen is wrong" is final. Any other answer may come from something in between.
                    resp.code == 400 && serverError(respText).isNotBlank() -> {
                        val why = serverError(respText)
                        if (why.contains("listened_at") && why.contains("too high", ignoreCase = true)) {
                            val server = resp.headers.getDate("Date")?.time
                            SubmitResult.RetryableError(400, why, if (server == null) 0L else (nowMs() - server) / 1000L)
                        } else SubmitResult.ClientRejected(400, why)
                    }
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

    /** The reason ListenBrainz gives in its JSON answer; blank for a page that is not from it. */
    private fun serverError(body: String): String = runCatching { JSONObject(body).optString("error") }.getOrDefault("").take(200)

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

        /** Shared by every client in the app: several are made, and they all work on the same files. */
        private val QUEUE_LOCK = Any()
        private val FLUSH_LOCK = Mutex()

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

/** Gives a play on the phone, and its copy waiting for Last.fm, the time it was really played, so a sync does not bring it in a second time. */
internal fun DynamoDbHelper.correctPlayTime(artist: String, title: String, from: Long, to: Long) {
    val db = writableDatabase
    val where = "norm_artist = ? AND norm_title = ? AND listened_at = ?"
    val play = arrayOf(TrackNormalizer.normalizeArtist(artist), TrackNormalizer.normalizeTitle(title), from.toString())
    db.updateWithOnConflict("scrobble_history", android.content.ContentValues().apply { put("listened_at", to) }, where, play, android.database.sqlite.SQLiteDatabase.CONFLICT_IGNORE)
    for (row in getPendingBatch("LASTFM", 500)) {
        val json = runCatching { JSONObject(row.payloadJson) }.getOrNull() ?: continue
        val meta = json.optJSONObject("track_metadata") ?: continue
        if (row.listenedAt != from || meta.optString("artist_name") != artist || meta.optString("track_name") != title) continue
        if (json.has("listened_at")) json.put("listened_at", to)
        db.update("pending_scrobbles", android.content.ContentValues().apply { put("listened_at", to); put("payload_json", json.toString()) }, "id = ?", arrayOf(row.id.toString()))
    }
    marksChanged()
}
