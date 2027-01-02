package io.github.brownkemosabe.dynamoscrobble

import kotlinx.coroutines.CoroutineScope
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * A picture for an artist, found by id. Guessing the name of a Wikipedia page fails for anyone whose page is called something else,
 * is in another language, or does not exist. ListenBrainz knows which Wikidata entry an artist is, and that entry names their photo.
 * An artist without a photo gets the sleeve of one of their albums instead. Whole screens share one request per step.
 */
internal class ArtistPhotos(
    scope: CoroutineScope,
    private val post: (url: String, json: String) -> String? = { _, _ -> null },
    /** Null when the server did not answer, "" for an empty answer. */
    private val get: (url: String) -> String?,
) {
    class Found(val url: String?, val failed: Boolean)

    private val entries = CallBatcher<String, String>(scope, 50) { ids ->
        get("https://api.listenbrainz.org/1/metadata/artist/?inc=artist&artist_mbids=" + ids.joinToString(","))?.let { body -> wikidataIds(body)?.let { m -> ids.map { m[it] } } }
    }
    private val photos = CallBatcher<String, String>(scope, 50) { ids ->
        get("https://www.wikidata.org/w/api.php?action=wbgetentities&format=json&props=claims&ids=" + ids.distinct().joinToString("%7C"))?.let { body -> photoNames(body)?.let { m -> ids.map { m[it] } } }
    }

    private val sleeves = CallBatcher<String, String>(scope, 20) { ids ->
        get("https://api.listenbrainz.org/1/metadata/artist/?inc=release_group&artist_mbids=" + ids.joinToString(","))?.let { body -> ownSleeves(body)?.let { m -> ids.map { m[it] } } }
    }

    private val leads = CallBatcher<String, String>(scope, 50) { ids ->
        post("https://api.listenbrainz.org/1/metadata/recording/", JSONObject().put("recording_mbids", JSONArray(ids)).put("inc", "artist").toString())
            ?.let { body -> ids.map { leadArtist(body, it) } }
    }

    /** The first artist credited on a recording. "Ada Moss & Bo Lind" is nobody's name, but the recording knows who they are. */
    suspend fun leadOf(recordingMbid: String): String = if (ArtistFiles.isId(recordingMbid)) leads.ask(recordingMbid).value.orEmpty() else ""

    /** The sleeve of one of the artist's own albums. */
    suspend fun sleeve(mbid: String): Found = if (!ArtistFiles.isId(mbid)) Found(null, false) else sleeves.ask(mbid).let { Found(it.value, it.failed) }

    suspend fun photo(mbid: String): Found {
        if (!ArtistFiles.isId(mbid)) return Found(null, false)
        val entry = entries.ask(mbid)
        val id = entry.value ?: return Found(null, entry.failed)
        val name = photos.ask(id)
        return Found(name.value?.let(::commonsUrl), name.failed)
    }

    companion object {
        private val ENTRY = Regex("^https?://www\\.wikidata\\.org/wiki/(Q\\d{1,12})$")

        fun wikidataIds(body: String): Map<String, String>? = runCatching {
            val a = JSONArray(body); val out = HashMap<String, String>()
            for (i in 0 until a.length()) {
                val o = a.optJSONObject(i) ?: continue
                val q = ENTRY.find(o.optJSONObject("rels")?.optString("wikidata").orEmpty())?.groupValues?.get(1) ?: continue
                out[o.optString("artist_mbid")] = q
            }
            out
        }.getOrNull()

        fun leadArtist(body: String, recording: String): String? = runCatching {
            JSONObject(body).getJSONObject(recording).getJSONObject("artist").getJSONArray("artists").getJSONObject(0).optString("artist_mbid").takeIf(ArtistFiles::isId)
        }.getOrNull()

        // Null from any of these means the answer was not what was asked for, which says nothing about the artist.

        /** P18 is Wikidata's "image". The entry's preferred one when it has several. */
        fun photoNames(body: String): Map<String, String>? = runCatching {
            val e = JSONObject(body).getJSONObject("entities"); val out = HashMap<String, String>()
            for (q in e.keys()) {
                val all = e.optJSONObject(q)?.optJSONObject("claims")?.optJSONArray("P18") ?: continue
                val rows = (0 until all.length()).mapNotNull { all.optJSONObject(it) }.filter { it.optString("rank") != "deprecated" }
                val best = rows.firstOrNull { it.optString("rank") == "preferred" } ?: rows.firstOrNull() ?: continue
                best.optJSONObject("mainsnak")?.optJSONObject("datavalue")?.optString("value")?.takeIf(::usable)?.let { out[q] = it }
            }
            out
        }.getOrNull()

        private val ON_COMMONS = Regex("^https://(?:commons\\.wikimedia\\.org/wiki/Special:FilePath/([^?]+)|(?:upload|thumb)\\.wikimedia\\.org/wikipedia/commons/(?:thumb/)?[0-9a-f]/[0-9a-f]{2}/([^/?]+))")

        /** The page that names a photo's author and licence, for a picture from Wikimedia Commons. Null for any other. */
        fun creditPage(imageUrl: String): String? = ON_COMMONS.find(imageUrl)?.let { m -> "https://commons.wikimedia.org/wiki/File:" + m.groupValues[1].ifBlank { m.groupValues[2] } }

        private val PICTURE = Regex("\\.(?:jpe?g|png|webp|tiff?)$", RegexOption.IGNORE_CASE)
        private val NOT_A_PHOTO = Regex("\\b(?:logo|signature|autograph|wordmark|grave|plaque|map)\\b", RegexOption.IGNORE_CASE)
        private fun usable(name: String) = name.length in 5..240 && PICTURE.containsMatchIn(name) && !NOT_A_PHOTO.containsMatchIn(name.replace('_', ' ')) && name.none { it in "|#<>[]{}\n" }

        fun commonsUrl(file: String) = "https://commons.wikimedia.org/wiki/Special:FilePath/" + URLEncoder.encode(file.replace(' ', '_'), "UTF-8") + "?width=250"

        /** By artist id: an album before a single, and only records the artist leads. A guest spot is not a picture of them. */
        fun ownSleeves(body: String): Map<String, String>? = runCatching {
            val a = JSONArray(body); val out = HashMap<String, String>()
            for (i in 0 until a.length()) {
                val o = a.optJSONObject(i) ?: continue
                val who = o.optString("artist_mbid"); val all = o.optJSONArray("release_group") ?: continue
                (0 until all.length()).mapNotNull { all.optJSONObject(it) }.filter { r ->
                    r.optLong("caa_id", 0L) > 0L && ArtistFiles.isId(r.optString("caa_release_mbid")) && r.optJSONArray("artists")?.optJSONObject(0)?.optString("artist_mbid") == who
                }.minByOrNull { when (it.optString("type")) { "Album" -> 0; "EP" -> 1; else -> 2 } }
                    ?.let { out[who] = "https://coverartarchive.org/release/${it.optString("caa_release_mbid")}/${it.optLong("caa_id")}-250.jpg" }
            }
            out
        }.getOrNull()
    }
}
