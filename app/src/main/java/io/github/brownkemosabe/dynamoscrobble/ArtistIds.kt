package io.github.brownkemosabe.dynamoscrobble

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder

/** The MusicBrainz id of an artist. Most are known already, from plays or from a list of similar artists; the rest are searched for, one a second. */
object ArtistIds {
    private val http by lazy { AppHttp.builder().callTimeout(20, java.util.concurrent.TimeUnit.SECONDS).build() }

    /** Exact name match only; a fuzzy "first hit" would be another artist. Blank when there is none or nobody answered. */
    suspend fun find(context: Context, name: String): String = findOrNull(context, name).orEmpty()

    /** As [find], with null when nobody answered. */
    suspend fun findOrNull(context: Context, name: String): String? {
        val key = TrackNormalizer.normalizeArtist(name)
        if (key.isBlank() || TrackNormalizer.isPlaceholderArtist(name)) return ""
        val store = MbidStore.artists(context)
        fun known() = when (val hit = store.get(key)) { is MbidStore.Hit.Found -> hit.id; MbidStore.Hit.KnownNone -> ""; MbidStore.Hit.Miss -> null }
        known()?.let { return it }
        fromOwnPlays(context, key, name)?.let { store.put(key, it); return it }
        ServiceGates.MUSICBRAINZ.await()
        known()?.let { return it } // another cover of the same artist may have found it while this one waited
        val q = URLEncoder.encode("artist:\"" + name.replace("\\", " ").replace("\"", " ").trim() + "\"", "UTF-8")
        val body = runInterruptible(Dispatchers.IO) {
            try {
                http.newCall(Request.Builder().url("https://musicbrainz.org/ws/2/artist?query=$q&limit=5&fmt=json").header("User-Agent", AppMeta.USER_AGENT).build())
                    .execute().use { HttpLimits.textOrEmpty(it) }
            } catch (e: java.io.IOException) { "" }
        }
        // Null is "nobody answered", which must not be remembered as "no such artist".
        return pick(body, key)?.also { store.put(key, it) }
    }

    /**
     * Ids for a whole row of artists: those on the phone, then the rest from the listener's own plays in one request. Who is still
     * missing after that needs [find]. Blank is never returned.
     */
    suspend fun findTogether(context: Context, names: List<String>): Map<String, String> {
        val store = MbidStore.artists(context)
        val out = LinkedHashMap<String, String>(); val ask = LinkedHashMap<String, String>()
        for (n in names) {
            val key = TrackNormalizer.normalizeArtist(n)
            when (val hit = store.get(key)) { is MbidStore.Hit.Found -> out[n] = hit.id; MbidStore.Hit.KnownNone -> {}; MbidStore.Hit.Miss -> if (key.isNotBlank()) ask[n] = key }
        }
        if (ask.isEmpty()) return out
        val recordings = runInterruptible(Dispatchers.IO) { ask.mapValues { (_, key) -> runCatching { DynamoDbHelper.get(context).recordingsOf(key, limit = 3) }.getOrDefault(emptyList()) } }
        val answer = askRecordings(context, recordings.values.flatten().distinct().take(50)) ?: return out
        val found = recordings.mapNotNull { (n, ids) -> mostNamed(ids.mapNotNull { ArtistFiles.fromRecording(answer.optJSONObject(it), n)?.mbid })?.let { n to it } }.toMap()
        store.putAll(found.mapKeys { ask.getValue(it.key) })
        return out + found
    }

    private suspend fun askRecordings(context: Context, ids: List<String>): JSONObject? {
        if (ids.isEmpty()) return null
        ServiceGates.LISTENBRAINZ.await()
        val body = runInterruptible(Dispatchers.IO) {
            try {
                val json = JSONObject().put("recording_mbids", org.json.JSONArray(ids)).put("inc", "artist").toString()
                http.newCall(Request.Builder().url("https://api.listenbrainz.org/1/metadata/recording/").header("User-Agent", AppMeta.USER_AGENT).knownToListenBrainz(context)
                    .post(json.toRequestBody("application/json".toMediaType())).build()).execute().use { HttpLimits.textOrEmpty(it) }
            } catch (e: java.io.IOException) { "" }
        }
        return runCatching { JSONObject(body) }.getOrNull()
    }

    /** Many artists share a name. The recordings this listener played say which one they mean. */
    private suspend fun fromOwnPlays(context: Context, key: String, name: String): String? {
        val ids = runInterruptible(Dispatchers.IO) { runCatching { DynamoDbHelper.get(context).recordingsOf(key) }.getOrDefault(emptyList()) }
        val o = askRecordings(context, ids) ?: return null
        return mostNamed(ids.mapNotNull { ArtistFiles.fromRecording(o.optJSONObject(it), name)?.mbid })
    }

    /** One play can be matched to the wrong recording, so the id most of them agree on counts. */
    internal fun mostNamed(ids: List<String>): String? = ids.filter { ArtistFiles.isId(it) }.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key

    internal fun pick(body: String, key: String): String? = runCatching {
        val a = JSONObject(body).getJSONArray("artists")
        (0 until a.length()).mapNotNull { a.optJSONObject(it) }
            .firstOrNull { it.optInt("score", 0) >= 90 && (TrackNormalizer.normalizeArtist(it.optString("name")) == key || ArtistFiles.sameName(it.optString("name"), key)) }
            ?.optString("id").orEmpty()
    }.getOrNull()
}
