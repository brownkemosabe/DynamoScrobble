package com.example.listenbrainzpoweramp

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

data class DiscogsLookupResult(
    val tags: List<String>,
    val ok: Boolean,
    val rateLimited: Boolean = false,
)

data class DiscogsMasterRelease(
    val artist: String,
    val album: String,
    val year: String,
    val label: String,
    val styles: List<String>,
    val genres: List<String> = emptyList(),
    val coverUrl: String = "",
    val formats: String = "",
)

class DiscogsClient(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .build(),
) {
    /** Discogs marks name variants with "*" and duplicates with "(2)"; neither belongs in the UI. */
    private fun cleanDiscogsName(raw: String): String =
        raw.replace(Regex("\\s*\\(\\d+\\)$"), "").replace("*", "").replace(Regex("\\s+"), " ").trim()

    private companion object {
        const val MAX_STYLES_FOR_STYLE_MATCH = 3
    }


    suspend fun verifyToken(rawToken: String): Pair<Boolean, String> {
        val token = rawToken.trim()
        if (token.isEmpty()) return false to "Discogs token is empty"
        val req = Request.Builder()
            .url("https://api.discogs.com/oauth/identity")
            .header("Authorization", "Discogs token=$token")
            .header("User-Agent", "DynamoScrobble/3.2 +https://github.com/brownkemosabe/DynamoScrobble")
            .get()
            .build()
        return runCatching {
            executeCancellable(req) { resp ->
                if (!resp.isSuccessful) {
                    false to "HTTP ${resp.code}"
                } else {
                    val user = JSONObject(resp.body?.string().orEmpty()).optString("username", "").trim()
                    if (user.isNotBlank()) true to "Connected as $user"
                    else false to "Invalid Discogs token"
                }
            }
        }.getOrElse { false to (it.message ?: "Network error") }
    }

    suspend fun lookupGenresAndStyles(rawToken: String, artist: String, titleOrAlbum: String = ""): List<String> =
        lookupGenresAndStylesWithStatus(rawToken, artist, titleOrAlbum).tags

    suspend fun lookupGenresAndStylesWithStatus(rawToken: String, artist: String, titleOrAlbum: String = ""): DiscogsLookupResult {
        val token = rawToken.trim()
        if (token.isEmpty() || artist.isBlank()) return DiscogsLookupResult(emptyList(), ok = true)
        val url = buildString {
            append("https://api.discogs.com/database/search?artist=")
            append(URLEncoder.encode(artist, "UTF-8"))
            if (titleOrAlbum.isNotBlank()) {
                append("&release_title=").append(URLEncoder.encode(titleOrAlbum, "UTF-8"))
            }
            append("&type=release&per_page=3")
        }
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Discogs token=$token")
            .header("User-Agent", "DynamoScrobble/3.2 +https://github.com/brownkemosabe/DynamoScrobble")
            .get()
            .build()
        return runCatching {
            executeCancellable(req) { resp ->
                if (resp.code == 429) {
                    return@executeCancellable DiscogsLookupResult(emptyList(), ok = false, rateLimited = true)
                }
                if (!resp.isSuccessful) {
                    return@executeCancellable DiscogsLookupResult(emptyList(), ok = false)
                }
                val results = JSONObject(resp.body?.string().orEmpty()).optJSONArray("results")
                    ?: return@executeCancellable DiscogsLookupResult(emptyList(), ok = true)
                val tags = LinkedHashSet<String>()
                for (i in 0 until results.length()) {
                    val item = results.optJSONObject(i) ?: continue
                    val genres = item.optJSONArray("genre")
                    if (genres != null) {
                        for (g in 0 until genres.length()) {
                            genres.optString(g).trim().takeIf { it.isNotBlank() }?.let { tags.add(it) }
                        }
                    }
                    val styles = item.optJSONArray("style")
                    if (styles != null) {
                        for (s in 0 until styles.length()) {
                            styles.optString(s).trim().takeIf { it.isNotBlank() }?.let { tags.add(it) }
                        }
                    }
                }
                DiscogsLookupResult(tags.toList(), ok = true)
            }
        }.getOrElse { DiscogsLookupResult(emptyList(), ok = false) }
    }

    suspend fun searchLandmarkReleasesByStyle(
        rawToken: String,
        style: String,
        limit: Int = 4,
    ): List<DiscogsMasterRelease> {
        val token = rawToken.trim()
        if (token.isEmpty() || style.isBlank()) return emptyList()
        val url = "https://api.discogs.com/database/search?style=${URLEncoder.encode(style, "UTF-8")}" +
            "&type=master&sort=have&sort_order=desc&per_page=${(limit * 6).coerceAtMost(30)}"
        return queryDiscogsMasters(token, url, styleFilter = style, defaultLabel = "", limit = limit)
    }

    suspend fun searchLandmarkReleasesByEraAndStyle(
        rawToken: String,
        style: String,
        yearRange: String,
        limit: Int = 4,
    ): List<DiscogsMasterRelease> {
        val token = rawToken.trim()
        if (token.isEmpty() || style.isBlank() || yearRange.isBlank()) return emptyList()
        val url = "https://api.discogs.com/database/search?style=${URLEncoder.encode(style, "UTF-8")}" +
            "&year=${URLEncoder.encode(yearRange, "UTF-8")}" +
            "&type=master&sort=have&sort_order=desc&per_page=${(limit * 5).coerceAtMost(25)}"
        return queryDiscogsMasters(token, url, styleFilter = style, defaultLabel = "", limit = limit)
    }

    suspend fun searchLandmarkReleasesByLabel(
        rawToken: String,
        label: String,
        limit: Int = 3,
    ): List<DiscogsMasterRelease> {
        val token = rawToken.trim()
        if (token.isEmpty() || label.isBlank()) return emptyList()
        val url = "https://api.discogs.com/database/search?label=${URLEncoder.encode(label, "UTF-8")}" +
            "&type=master&sort=have&sort_order=desc&per_page=$limit"
        return queryDiscogsMasters(token, url, styleFilter = null, defaultLabel = label, limit = limit)
    }

    private suspend fun queryDiscogsMasters(
        token: String,
        url: String,
        styleFilter: String?,
        defaultLabel: String,
        limit: Int,
    ): List<DiscogsMasterRelease> {
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Discogs token=$token")
            .header("User-Agent", "DynamoScrobble/0.400 +https://github.com/brownkemosabe/DynamoScrobble")
            .get()
            .build()
        return runCatching {
            executeCancellable(req) { resp ->
                if (!resp.isSuccessful) return@executeCancellable emptyList()
                val results = JSONObject(resp.body?.string().orEmpty()).optJSONArray("results")
                    ?: return@executeCancellable emptyList()
                val out = mutableListOf<DiscogsMasterRelease>()
                for (i in 0 until results.length()) {
                    val item = results.optJSONObject(i) ?: continue
                    val fullTitle = item.optString("title", "").trim()
                    val splitIdx = fullTitle.indexOf(" - ")
                    if (splitIdx <= 0) continue
                    val artist = cleanDiscogsName(fullTitle.substring(0, splitIdx))
                    val album = fullTitle.substring(splitIdx + 3).trim()
                    if (artist.isBlank() || album.isBlank()) continue
                    val year = item.optString("year", "").trim()
                    val label = item.optJSONArray("label")?.optString(0)?.trim().orEmpty().ifBlank { defaultLabel }
                    val styles = mutableListOf<String>()
                    val stArr = item.optJSONArray("style")
                    if (stArr != null) {
                        for (s in 0 until stArr.length()) {
                            stArr.optString(s).trim().takeIf { it.isNotBlank() }?.let { styles.add(it) }
                        }
                    }
                    val genres = mutableListOf<String>()
                    val gArr = item.optJSONArray("genre")
                    if (gArr != null) {
                        for (g in 0 until gArr.length()) {
                            gArr.optString(g).trim().takeIf { it.isNotBlank() }?.let { genres.add(it) }
                        }
                    }
                    if (styleFilter != null) {
                        if (styles.none { it.equals(styleFilter, ignoreCase = true) }) continue
                        if (styles.size > MAX_STYLES_FOR_STYLE_MATCH) continue
                    }
                    val cover = item.optString("cover_image", "")
                        .ifBlank { item.optString("thumb", "") }
                        .trim()
                        .takeUnless { it.endsWith("spacer.gif") }
                        .orEmpty()
                    val fmtArr = item.optJSONArray("format")
                    val fmtList = if (fmtArr != null) {
                        (0 until minOf(fmtArr.length(), 3)).mapNotNull { k ->
                            fmtArr.optString(k).trim().takeIf { it.isNotBlank() }
                        }
                    } else emptyList()
                    out.add(
                        DiscogsMasterRelease(
                            artist = artist,
                            album = album,
                            year = year,
                            label = label,
                            styles = styles,
                            genres = genres,
                            coverUrl = cover,
                            formats = fmtList.joinToString(", "),
                        )
                    )
                }
                out.take(limit)
            }
        }.getOrDefault(emptyList())
    }

    suspend fun fetchArtistBioSnippet(rawToken: String, artist: String): String {
        val token = rawToken.trim()
        if (token.isEmpty() || artist.isBlank()) return ""
        val searchUrl = "https://api.discogs.com/database/search?q=${URLEncoder.encode(artist, "UTF-8")}&type=artist&per_page=1"
        val searchReq = Request.Builder()
            .url(searchUrl)
            .header("Authorization", "Discogs token=$token")
            .header("User-Agent", "DynamoScrobble/3.5 +https://github.com/brownkemosabe/DynamoScrobble")
            .get()
            .build()
        val artistId = runCatching {
            executeCancellable(searchReq) { resp ->
                if (!resp.isSuccessful) 0L
                else JSONObject(resp.body?.string().orEmpty()).optJSONArray("results")?.optJSONObject(0)?.optLong("id", 0L) ?: 0L
            }
        }.getOrDefault(0L)
        if (artistId <= 0L) return ""

        val detailReq = Request.Builder()
            .url("https://api.discogs.com/artists/$artistId")
            .header("Authorization", "Discogs token=$token")
            .header("User-Agent", "DynamoScrobble/3.5 +https://github.com/brownkemosabe/DynamoScrobble")
            .get()
            .build()
        val rawProfile = runCatching {
            executeCancellable(detailReq) { resp ->
                if (!resp.isSuccessful) "" else JSONObject(resp.body?.string().orEmpty()).optString("profile", "")
            }
        }.getOrDefault("")
        if (rawProfile.isBlank()) return ""
        // Discogs writes artist links as [a123456] (ID only). Resolve a few to names so sentences stay readable.
        val ids = Regex("\\[a(\\d+)\\]").findAll(rawProfile).map { it.groupValues[1] }.distinct().take(4).toList()
        val names = mutableMapOf<String, String>()
        for (id in ids) {
            val req = Request.Builder()
                .url("https://api.discogs.com/artists/$id")
                .header("Authorization", "Discogs token=$token")
                .header("User-Agent", "DynamoScrobble/3.5 +https://github.com/brownkemosabe/DynamoScrobble")
                .get().build()
            val nm = runCatching {
                executeCancellable(req) { resp ->
                    if (!resp.isSuccessful) "" else JSONObject(resp.body?.string().orEmpty()).optString("name", "")
                }
            }.getOrDefault("")
            if (nm.isNotBlank()) names[id] = nm.replace(Regex("\\s*\\(\\d+\\)$"), "")
        }
        return cleanDiscogsProfileText(rawProfile, names)
    }

    /**
     * Returns the public Discogs artist page URL only when the artist has a substantial profile (120+ readable characters),
     * so the user is never sent to an empty page. Null otherwise.
     */
    suspend fun findProfiledArtistPage(rawToken: String, artist: String): String? {
        val token = rawToken.trim()
        if (token.isEmpty() || artist.isBlank()) return null
        val searchReq = Request.Builder()
            .url("https://api.discogs.com/database/search?q=${URLEncoder.encode(artist, "UTF-8")}&type=artist&per_page=3")
            .header("Authorization", "Discogs token=$token")
            .header("User-Agent", "DynamoScrobble/0.410 +https://github.com/brownkemosabe/DynamoScrobble")
            .get().build()
        val hit = runCatching {
            executeCancellable(searchReq) { resp ->
                if (!resp.isSuccessful) null else {
                    val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("results")
                    val want = TrackNormalizer.normalizeArtist(artist)
                    var found: Pair<Long, String>? = null
                    if (arr != null) for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val title = o.optString("title", "").replace(Regex("\\s*\\(\\d+\\)$"), "")
                        if (TrackNormalizer.normalizeArtist(title) == want) { found = o.optLong("id", 0L) to o.optString("uri", ""); break }
                    }
                    found
                }
            }
        }.getOrNull() ?: return null
        val (id, _) = hit
        if (id <= 0L) return null
        val detailReq = Request.Builder()
            .url("https://api.discogs.com/artists/$id")
            .header("Authorization", "Discogs token=$token")
            .header("User-Agent", "DynamoScrobble/0.410 +https://github.com/brownkemosabe/DynamoScrobble")
            .get().build()
        val profile = runCatching {
            executeCancellable(detailReq) { resp ->
                if (!resp.isSuccessful) "" else JSONObject(resp.body?.string().orEmpty()).optString("profile", "")
            }
        }.getOrDefault("")
        val readable = cleanDiscogsProfileText(profile)
        return if (readable.length >= 120) "https://www.discogs.com/artist/$id" else null
    }

    internal fun cleanDiscogsProfileText(raw: String, idNames: Map<String, String> = emptyMap()): String {
        if (raw.isBlank()) return ""
        var s = raw
        // [a123456] -> resolved name (or dropped if unknown)
        s = Regex("\\[a(\\d+)\\]").replace(s) { m -> idNames[m.groupValues[1]] ?: "" }
        s = s
            // Preserve the readable label inside Discogs [a=Name], [l=Label], [m=Title], [r=Release] tags
            .replace(Regex("\\[(?:a|l|m|r|artist|label)=([^\\]]+)\\]", RegexOption.IGNORE_CASE), "$1")
            .replace(Regex("\\[url=[^\\]]+\\]([^\\[]*)\\[/url\\]", RegexOption.IGNORE_CASE), "$1")
            .replace(Regex("\\[/?[^\\]]+\\]"), "")
        s = TextFix.clean(s)
            .replace(Regex("\\s+([.,;:])"), "$1")
            .replace(Regex("\\s+"), " ")
            .trim()
        // Drop sentences that lost a name (e.g. "led by in the swing era", "'s first public appearance").
        val kept = TextFix.dropOrphanSentences(s).let { if (it.isBlank()) emptyList() else listOf(it) }
        return TextFix.shorten((if (kept.isEmpty()) s else kept.joinToString(" ")), 380)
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
}
