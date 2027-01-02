package io.github.brownkemosabe.dynamoscrobble

import android.content.Context
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/** One artist as ListenBrainz describes them: open MusicBrainz data, looked up by id, so no name has to be guessed. */
data class ArtistFile(val mbid: String, val name: String, val genres: List<String>)

/** Reads ListenBrainz's metadata answers. Pure, so hostile and odd answers can be tested without a phone. */
object ArtistFiles {
    private val ID = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    fun isId(s: String) = ID.matches(s)

    /** Most-voted first. Only tags MusicBrainz itself files as a genre count: "german" or "seen live" is not one. */
    internal fun genres(tags: JSONArray?, artistMbid: String? = null): List<String> {
        val votes = LinkedHashMap<String, Int>()
        for (i in 0 until (tags?.length() ?: 0)) {
            val t = tags!!.optJSONObject(i) ?: continue
            if (t.optString("genre_mbid").isBlank() || t.optInt("count") <= 0) continue
            if (artistMbid != null && t.optString("artist_mbid") != artistMbid) continue
            val name = t.optString("tag").trim()
            if (name.isNotBlank()) votes.merge(name, t.optInt("count"), ::maxOf)
        }
        val top = votes.values.maxOrNull() ?: return emptyList()
        // One vote is noise when another tag of the same artist has three or more.
        // Equal votes are common for smaller artists. Then the kind of music most of the votes point to goes first, not whichever came first.
        val kinds = HashMap<String, Int>()
        for ((t, n) in votes) GenreVocab.fromTag(t).takeIf { it.isNotBlank() }?.let { kinds.merge(it, n, Int::plus) }
        val kept = votes.entries.filter { top < 3 || it.value >= 2 }
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenByDescending { kinds[GenreVocab.fromTag(it.key)] ?: 0 }).map { it.key }
        return TagEnrichmentEngine.cleanFolksonomyTags(kept).take(8)
    }

    /** From /1/metadata/artist/. */
    fun artists(body: String): List<ArtistFile> = runCatching {
        val a = JSONArray(body)
        (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("artist_mbid").ifBlank { o.optString("mbid") }
            if (!isId(id)) null else ArtistFile(id, o.optString("name"), genres(o.optJSONObject("tag")?.optJSONArray("artist")))
        }
    }.getOrDefault(emptyList())

    /** Same name in two spellings: "Sharon Jones & The Dap-Kings" and "Sharon Jones and the Dap-Kings". */
    fun sameName(a: String, b: String): Boolean = plain(a).let { it.isNotBlank() && it == plain(b) }
    private fun plain(s: String) = TrackNormalizer.normalizeArtist(s).split(' ').filter { it != "and" && it != "the" && it != "und" && it != "et" && it != "y" }.joinToString(" ")

    /**
     * From /1/metadata/recording/: who [artist] is, told by a recording they are credited on. Null when the credit does not name them,
     * which happens when a play was matched to the wrong recording.
     */
    fun fromRecording(rec: JSONObject?, artist: String): ArtistFile? {
        val credit = rec?.optJSONObject("artist") ?: return null
        val tags = rec.optJSONObject("tag")?.optJSONArray("artist")
        val people = credit.optJSONArray("artists") ?: return null
        val all = (0 until people.length()).mapNotNull { people.optJSONObject(it) }
        val one = all.firstOrNull { sameName(it.optString("name"), artist) } ?: all.singleOrNull()?.takeIf { sameName(credit.optString("name"), artist) }
        if (one != null) {
            val id = one.optString("artist_mbid")
            return if (isId(id)) ArtistFile(id, one.optString("name"), genres(tags, id)) else null
        }
        // "Crosby & Nash" credited as two people: the pair's genres are what both are known for, and the pair has no id of its own.
        return if (all.size > 1 && sameName(credit.optString("name"), artist)) ArtistFile("", credit.optString("name"), genres(tags)) else null
    }
}

/** ListenBrainz answers callers it knows first. The listener's own token goes along when there is one, in the header and nowhere else. */
internal fun Request.Builder.knownToListenBrainz(context: Context): Request.Builder = apply {
    val token = runCatching { SecurePrefs.getSecret(context, "lb_token").trim() }.getOrDefault("")
    if (token.isNotBlank()) header("Authorization", "Token $token")
}

/**
 * Learns the genres of every artist in the history, fifty at a time, from the recording ids the plays already carry. One request here
 * replaces fifty name searches at one a second, and needs no account. Artists without an id are left to [TagEnrichmentEngine].
 */
class GenreFiller(context: Context, private val db: DynamoDbHelper) {
    private val app = context.applicationContext
    private val http by lazy { AppHttp.builder().callTimeout(25, java.util.concurrent.TimeUnit.SECONDS).build() }

    /** Artists looked up. Stops early at the first failed request; what is missing is asked for next time. */
    suspend fun run(maxRequests: Int): Int {
        if (!BUSY.tryLock()) return 0
        try {
            TagEnrichmentEngine(app, db).purgeLegacyTags()
            val now = System.currentTimeMillis() / 1000L
            val ids = MbidStore.artists(app)
            var learned = 0
            for (batch in db.artistsWithoutGenres(now, limit = maxRequests * BATCH).chunked(BATCH)) {
                kotlin.coroutines.coroutineContext.ensureActive()
                ServiceGates.LISTENBRAINZ.await()
                val body = post("https://api.listenbrainz.org/1/metadata/recording/", JSONObject()
                    .put("recording_mbids", JSONArray(batch.map { it.recordingMbid })).put("inc", "artist tag").toString()) ?: break
                val answer = runCatching { JSONObject(body) }.getOrNull() ?: break
                val found = HashMap<String, String>()
                val rows = batch.map { a ->
                    val file = ArtistFiles.fromRecording(answer.optJSONObject(a.recordingMbid), a.artist)
                    if (file != null && file.mbid.isNotBlank()) found[a.normArtist] = file.mbid
                    // No genre on record is an answer too: it is kept, and asked again after a month.
                    ArtistTagsEntry(a.normArtist, a.artist, file?.genres.orEmpty(), file?.genres.orEmpty().take(5), null, null, "", now)
                }
                ids.putAll(found)
                db.addArtistGenres(rows)
                learned += rows.count { it.tags.isNotEmpty() }
            }
            if (learned > 0) android.util.Log.i("Genres", "learned the genres of $learned artists")
            return learned
        } finally {
            BUSY.unlock()
        }
    }

    private suspend fun post(url: String, json: String): String? = kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO) {
        runCatching {
            http.newCall(Request.Builder().url(url).header("User-Agent", AppMeta.USER_AGENT).knownToListenBrainz(app).post(json.toRequestBody("application/json".toMediaType())).build())
                .execute().use { r -> HttpLimits.textOrEmpty(r, 4_000_000L).ifBlank { null } }
        }.onFailure { if (it is InterruptedException || it is java.io.InterruptedIOException && Thread.interrupted()) throw it }.getOrNull()
    }

    companion object {
        const val BATCH = 50
        private val BUSY = Mutex()
    }
}
