package com.example.listenbrainzpoweramp

import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/** The IDs a match supplies. A blank recording id means no confident match. */
data class MbidMatch(val recordingMbid: String, val releaseMbid: String, val artistMbids: List<String>, val releaseName: String = "") {
    val found get() = recordingMbid.isNotBlank()
}

/**
 * Finds the nearest MusicBrainz recording for a scrobble that carries no ids, so ListenBrainz does not have to guess.
 * Only an exact artist and title match is accepted; a wrong id is worse than none because ListenBrainz trusts it.
 * Answers (including "no match") are kept on the device, so each track costs at most one request.
 */
class MbidMatcher(
    private val store: MbidStore,
    client: OkHttpClient,
    private val baseUrl: String = "https://api.listenbrainz.org",
) {
    // A hard call limit: cancelling a coroutine does not stop a blocking call, so the client itself must give up.
    private val client: OkHttpClient = client.newBuilder()
        .callTimeout(LOOKUP_BUDGET_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        .connectTimeout(LOOKUP_BUDGET_MS, java.util.concurrent.TimeUnit.MILLISECONDS).build()

    suspend fun resolve(token: String, artist: String, title: String): MbidMatch? {
        if (token.isBlank() || artist.isBlank() || title.isBlank()) return null
        val key = "rec|" + TrackNormalizer.normalizeArtist(artist) + "|" + TrackNormalizer.normalizeTitle(title)
        when (val hit = store.get(key)) {
            is MbidStore.Hit.Found -> return decode(hit.id)
            MbidStore.Hit.KnownNone -> return null
            MbidStore.Hit.Miss -> {}
        }
        val url = "$baseUrl/1/metadata/lookup/?artist_name=" + java.net.URLEncoder.encode(artist, "UTF-8") +
            "&recording_name=" + java.net.URLEncoder.encode(title, "UTF-8")
        val req = Request.Builder().url(url).header("User-Agent", AppMeta.USER_AGENT)
            .header("Authorization", "Token ${token.trim()}").get().build()
        // A scrobble must never wait on this: a slow lookup just means this one is sent as before.
        val body = withTimeoutOrNull(LOOKUP_BUDGET_MS) {
            runCatching {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    client.newCall(req).execute().use { r -> if (r.isSuccessful) r.body?.string().orEmpty() else null }
                }
            }.getOrNull()
        } ?: return null // network error or rate limit: not proof of "no match", so nothing is cached
        val match = parse(body, artist, title)
        store.put(key, if (match != null) encode(match) else "")
        return match
    }

    companion object {
        const val LOOKUP_BUDGET_MS = 4_000L

        fun parse(json: String, artist: String, title: String): MbidMatch? = runCatching {
            val o = JSONObject(json)
            val rec = o.optString("recording_mbid", "")
            if (rec.isBlank()) return null
            val sameArtist = TrackNormalizer.normalizeArtist(o.optString("artist_credit_name", "")) == TrackNormalizer.normalizeArtist(artist)
            val sameTitle = TrackNormalizer.normalizeTitle(o.optString("recording_name", "")) == TrackNormalizer.normalizeTitle(title)
            if (!sameArtist || !sameTitle) return null
            val arr = o.optJSONArray("artist_mbids")
            val artists = (0 until (arr?.length() ?: 0)).map { arr!!.optString(it) }.filter { it.isNotBlank() }
            MbidMatch(rec, o.optString("release_mbid", ""), artists, o.optString("release_name", ""))
        }.getOrNull()

        fun encode(m: MbidMatch) = listOf(m.recordingMbid, m.releaseMbid, m.artistMbids.joinToString(","), m.releaseName.replace("|", " ")).joinToString("|")

        fun decode(s: String): MbidMatch? {
            val p = s.split("|")
            if (p.size < 3 || p[0].isBlank()) return null
            return MbidMatch(p[0], p[1], p[2].split(",").filter { it.isNotBlank() }, p.getOrElse(3) { "" })
        }
    }
}
