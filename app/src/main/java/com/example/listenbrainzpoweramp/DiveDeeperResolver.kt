package com.example.listenbrainzpoweramp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** Where "Dive deeper" sends the user, and what kind of page it is (for the on-screen hint). */
data class DiveLink(val url: String, val label: String)

/**
 * Finds a real, open-access page about an artist or genre instead of blindly opening a search.
 * Order for artists: Wikipedia article (verified to be about a musician) -> Discogs artist page
 * (only if the profile is substantial) -> MusicBrainz artist page (covers almost every artist and links out
 * to their official site, Bandcamp, Wikipedia, Discogs) -> open web search.
 * Never throws. Every network step is time-boxed.
 */
object DiveDeeperResolver {
    private const val UA = "DynamoScrobble/0.410 (+https://github.com/brownkemosabe/DynamoScrobble)"
    private val http = OkHttpClient.Builder()
        .callTimeout(6, TimeUnit.SECONDS)
        .build()

    private val MUSIC_TERMS = Regex(
        "\\b(music|musician|musical|singer|songwriter|band|rapper|composer|pianist|saxophonist|trumpeter|guitarist|bassist|drummer|vocalist|violinist|conductor|orchestra|ensemble|duo|trio|quartet|jazz|blues|soul|funk|rock|hip hop|album|disc jockey|record producer)\\b",
        RegexOption.IGNORE_CASE,
    )

    /** True when a Wikipedia summary is about a musical act (not a disambiguation page, not a person who just shares the name). */
    fun looksMusical(type: String, description: String, extract: String): Boolean =
        !type.equals("disambiguation", true) && MUSIC_TERMS.containsMatchIn(description + " " + extract.take(400))

    /** "Miles Davis (trumpeter)" matches "Miles Davis"; "Miles Davis Jr." does not. */
    fun titleMatches(wikiTitle: String, artist: String): Boolean {
        val base = wikiTitle.substringBefore(" (").trim()
        val a = TrackNormalizer.normalizeArtist(artist)
        return a.isNotBlank() && TrackNormalizer.normalizeArtist(base) == a
    }

    fun searchUrl(query: String): String =
        "https://duckduckgo.com/?q=" + URLEncoder.encode(query, "UTF-8")

    suspend fun artistPage(artist: String, discogs: DiscogsClient?, discogsToken: String): DiveLink =
        withContext(Dispatchers.IO) {
            val name = TrackNormalizer.primaryArtist(artist).ifBlank { artist }.trim()
            val wiki = withTimeoutOrNull(9_000) { runCatching { wikipediaArtist(name) }.getOrNull() }
            if (wiki != null) return@withContext wiki
            if (discogs != null && discogsToken.isNotBlank()) {
                val dg = withTimeoutOrNull(9_000) { runCatching { discogs.findProfiledArtistPage(discogsToken, name) }.getOrNull() }
                if (!dg.isNullOrBlank()) return@withContext DiveLink(dg, "Discogs")
            }
            val mb = withTimeoutOrNull(7_000) { runCatching { musicBrainzArtist(name) }.getOrNull() }
            if (mb != null) return@withContext mb
            DiveLink(searchUrl("$name musician"), "the web")
        }

    suspend fun genrePage(genre: String): DiveLink = withContext(Dispatchers.IO) {
        val wiki = withTimeoutOrNull(9_000) {
            runCatching {
                val title = firstWikipediaTitle("$genre music") ?: firstWikipediaTitle(genre)
                title?.let { summaryUrl(it) }
            }.getOrNull()
        }
        wiki?.let { DiveLink(it, "Wikipedia") } ?: DiveLink(searchUrl("$genre music genre history"), "the web")
    }

    // --- Wikipedia ---------------------------------------------------------------------------

    private fun wikipediaArtist(name: String): DiveLink? {
        val titles = wikipediaTitles(name, 4)
        for (title in titles) {
            if (!titleMatches(title, name)) continue
            val summary = getJson("https://en.wikipedia.org/api/rest_v1/page/summary/" + wikiPath(title)) as? JSONObject ?: continue
            if (!looksMusical(summary.optString("type"), summary.optString("description"), summary.optString("extract"))) continue
            val page = summary.optJSONObject("content_urls")?.optJSONObject("desktop")?.optString("page").orEmpty()
            if (page.isNotBlank()) return DiveLink(page, "Wikipedia")
        }
        return null
    }

    private fun wikipediaTitles(query: String, limit: Int): List<String> {
        val q = URLEncoder.encode(query, "UTF-8")
        val arr = getJson("https://en.wikipedia.org/w/api.php?action=opensearch&search=$q&limit=$limit&namespace=0&format=json") as? JSONArray
            ?: return emptyList()
        val titles = arr.optJSONArray(1) ?: return emptyList()
        return (0 until titles.length()).map { titles.optString(it) }.filter { it.isNotBlank() }
    }

    private fun firstWikipediaTitle(query: String): String? = wikipediaTitles(query, 1).firstOrNull()

    private fun summaryUrl(title: String): String = "https://en.wikipedia.org/wiki/" + wikiPath(title)

    private fun wikiPath(title: String): String = URLEncoder.encode(title.replace(' ', '_'), "UTF-8").replace("+", "%20")

    // --- MusicBrainz -------------------------------------------------------------------------

    private fun musicBrainzArtist(name: String): DiveLink? {
        val q = URLEncoder.encode("artist:\"$name\"", "UTF-8")
        val obj = getJson("https://musicbrainz.org/ws/2/artist?query=$q&fmt=json&limit=3") as? JSONObject ?: return null
        val artists = obj.optJSONArray("artists") ?: return null
        val target = TrackNormalizer.normalizeArtist(name)
        for (i in 0 until artists.length()) {
            val a = artists.optJSONObject(i) ?: continue
            if (a.optInt("score", 0) >= 90 && TrackNormalizer.normalizeArtist(a.optString("name")) == target) {
                val id = a.optString("id")
                if (id.isNotBlank()) return DiveLink("https://musicbrainz.org/artist/$id", "MusicBrainz")
            }
        }
        return null
    }

    private fun getJson(url: String): Any? = runCatching {
        val req = Request.Builder().url(url).header("User-Agent", UA).header("Accept", "application/json").get().build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val body = resp.body?.string().orEmpty()
            if (body.startsWith("[")) JSONArray(body) else JSONObject(body)
        }
    }.getOrNull()
}
