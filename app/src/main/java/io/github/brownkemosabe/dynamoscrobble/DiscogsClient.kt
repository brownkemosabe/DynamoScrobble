package io.github.brownkemosabe.dynamoscrobble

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
    /** Discogs community counts for the master (collectors who own / want it). */
    val have: Int = 0,
    val want: Int = 0,
    val masterId: Long = 0L,
) {
    /** One line for a card: what the Discogs community says, then any edition note worth showing. */
    fun cardLine(): String =
        listOf(DiscogsCommunity.line(have, want), cleanFormatInfo(formats)).filter { it.isNotBlank() }.joinToString(" • ")
}

/** An item from the user's own Discogs collection or wantlist. */
data class DiscogsOwnedRelease(
    val artist: String,
    val album: String,
    val year: String,
    val genres: List<String>,
    val styles: List<String>,
    val masterId: Long,
)

/** What the Discogs community and credits add to one album. */
data class DiscogsAlbumNotes(
    val recordingNote: String = "",
    val credits: String = "",
    val ratingAverage: Double = 0.0,
    val ratingCount: Int = 0,
    val label: String = "",
) {
    fun asDetail(): String = buildString {
        if (label.isNotBlank()) append("Label: ").append(label).append(".\n")
        if (credits.isNotBlank()) append("Personnel: ").append(credits).append(".\n")
        if (recordingNote.isNotBlank()) append("Notes: ").append(recordingNote).append("\n")
        if (ratingCount >= 10) append("Rating ").append(String.format(java.util.Locale.US, "%.1f", ratingAverage)).append(" / 5 (").append(ratingCount).append(")\n")
    }.trim()
}

object DiscogsCommunity {
    private fun compact(n: Int) = if (n >= 1000) String.format(java.util.Locale.US, "%.1fk", n / 1000.0).replace(".0k", "k") else n.toString()

    /**
     * Plain English: "In 63.4k collections • 29.7k want it". When want clearly outruns have: "Rare: 1.9k want it, 616 have it".
     * Hidden when nothing is reported. [have] = collections holding the album, [want] = people wanting it.
     */
    fun line(have: Int, want: Int): String {
        if (have <= 0 && want <= 0) return ""
        val gem = want >= 500 && want > have * 3 / 2
        if (gem) return "Rare: ${compact(want)} want it" + if (have > 0) ", ${compact(have)} have it" else ""
        val inCollections = if (have == 1) "In 1 collection" else "In ${compact(have)} collections"
        return when {
            have <= 0 -> "${compact(want)} want it"
            want <= 0 -> inCollections
            else -> "$inCollections \u2022 ${compact(want)} want it"
        }
    }
}

object DiscogsParsers {
    private val NON_MUSICAL_ROLE = Regex("design|photograph|liner|artwork|illustrat|cover|lacquer|master|art direction|layout|typography|coordinator", RegexOption.IGNORE_CASE)

    /** "Richard Davis (2)" + "Bass" -> "Richard Davis (bass)". Keeps players, producers and engineers; drops cover and liner credits. */
    fun creditsLine(extraArtists: org.json.JSONArray?, max: Int = 5): String {
        if (extraArtists == null) return ""
        val seen = linkedSetOf<String>()
        for (i in 0 until extraArtists.length()) {
            val e = extraArtists.optJSONObject(i) ?: continue
            val name = e.optString("name", "").replace(Regex("\\s*\\(\\d+\\)$"), "").replace("*", "").trim()
            val role = e.optString("role", "").split(",").map { it.trim() }.map { it.replace(Regex("\\s*\\[[^\\]]*\\]"), "").trim() }.firstOrNull { it.isNotBlank() && !NON_MUSICAL_ROLE.containsMatchIn(it) && !it.startsWith("Written", true) && !it.startsWith("Composed", true) && !it.startsWith("Lyrics", true) }.orEmpty()
            if (name.isBlank() || role.isBlank()) continue
            seen.add("$name (${role.lowercase(java.util.Locale.US)})")
        }
        // Musicians before the studio crew; each group keeps the order of the sleeve.
        return seen.sortedBy { !AlbumCredits.isPlayer(it.substringAfterLast('(').trimEnd(')')) }.take(max).joinToString(", ")
    }

    /** Credits of a release: those of the whole record, or gathered from its tracks when only the tracks carry them. */
    fun releaseCredits(rel: JSONObject): String {
        val all = org.json.JSONArray()
        fun add(a: org.json.JSONArray?) { for (i in 0 until (a?.length() ?: 0)) all.put(a!!.opt(i)) }
        add(rel.optJSONArray("extraartists"))
        val tracks = rel.optJSONArray("tracklist")
        for (i in 0 until (tracks?.length() ?: 0)) add(tracks!!.optJSONObject(i)?.optJSONArray("extraartists"))
        return creditsLine(all)
    }

    /** First sentence of the master's notes when it reads like session info ("Recorded ... at ..."). */
    fun recordingNote(notes: String): String {
        val flat = notes.replace(Regex("\\[[^\\]]*\\]"), "").replace(Regex("\\s+"), " ").trim()
        val sentence = Regex("[^.]*\\b(recorded|recording sessions?|sessions?)\\b[^.]*\\.", RegexOption.IGNORE_CASE).find(flat)?.value?.trim().orEmpty()
        return TextFix.completeSentences(sentence, 300)
    }

    /** Collection or wantlist page: `releases[]` or `wants[]`, each with `basic_information`. */
    fun parseOwned(json: String, listKey: String): List<DiscogsOwnedRelease> = runCatching {
        val arr = JSONObject(json).optJSONArray(listKey) ?: return emptyList()
        (0 until arr.length()).mapNotNull { i ->
            val b = arr.optJSONObject(i)?.optJSONObject("basic_information") ?: return@mapNotNull null
            val artist = b.optJSONArray("artists")?.optJSONObject(0)?.optString("name", "").orEmpty()
                .replace(Regex("\\s*\\(\\d+\\)$"), "").replace("*", "").trim()
            val album = b.optString("title", "").trim()
            if (artist.isBlank() || album.isBlank() || artist.equals("Various", true)) return@mapNotNull null
            fun strs(k: String): List<String> = b.optJSONArray(k)?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() } } ?: emptyList()
            DiscogsOwnedRelease(artist, album, b.optInt("year", 0).takeIf { it > 0 }?.toString().orEmpty(), strs("genres"), strs("styles"), b.optLong("master_id", 0L))
        }
    }.getOrDefault(emptyList())
}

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

        /** Discogs allows 60 requests a minute with a token; every lane, cover lookup and tag lookup shares this pacing. */
        val DISCOGS_GATE = ServiceGates.DISCOGS
    }


    suspend fun verifyToken(rawToken: String): Pair<Boolean, String> {
        val token = rawToken.trim()
        if (token.isEmpty()) return false to "Discogs token is empty"
        val req = Request.Builder()
            .url("https://api.discogs.com/oauth/identity")
            .header("Authorization", "Discogs token=$token")
            .header("User-Agent", AppMeta.USER_AGENT)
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
            .header("User-Agent", AppMeta.USER_AGENT)
            .get()
            .build()
        DISCOGS_GATE.await()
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
        page: Int = 1,
    ): List<DiscogsMasterRelease> {
        val token = rawToken.trim()
        if (token.isEmpty() || style.isBlank()) return emptyList()
        val url = "https://api.discogs.com/database/search?style=${URLEncoder.encode(style, "UTF-8")}" +
            "&type=master&sort=have&sort_order=desc&per_page=${(limit * 6).coerceAtMost(30)}&page=${page.coerceAtLeast(1)}"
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
        val cacheKey = "m|$url|$styleFilter|$defaultLabel|$limit"
        @Suppress("UNCHECKED_CAST")
        (ResponseMemo.get(cacheKey) as? List<DiscogsMasterRelease>)?.let { return it }
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Discogs token=$token")
            .header("User-Agent", AppMeta.USER_AGENT)
            .get()
            .build()
        DISCOGS_GATE.await()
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
                    // Discogs images are restricted data: never read or shown. Covers come from other sources.
                    val cover = ""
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
                            have = item.optJSONObject("community")?.optInt("have", 0) ?: 0,
                            want = item.optJSONObject("community")?.optInt("want", 0) ?: 0,
                            masterId = item.optLong("master_id", 0L).takeIf { it > 0 } ?: item.optLong("id", 0L),
                        )
                    )
                }
                out.take(limit)
            }
        }.getOrDefault(emptyList()).also { if (it.isNotEmpty()) ResponseMemo.put(cacheKey, it) }
    }

    private suspend fun getJson(token: String, url: String): String {
        (ResponseMemo.get("j|$url") as? String)?.let { return it }
        val req = Request.Builder().url(url)
            .header("Authorization", "Discogs token=${token.trim()}")
            .header("User-Agent", AppMeta.USER_AGENT).get().build()
        DISCOGS_GATE.await()
        return runCatching { executeCancellable(req) { r -> if (r.isSuccessful) r.body?.string().orEmpty() else "" } }.getOrDefault("")
            .also { if (it.isNotBlank()) ResponseMemo.put("j|$url", it) }
    }

    /** Discogs master id for an exact artist + album match, or 0. One call. */
    suspend fun findMasterId(token: String, artist: String, album: String): Long {
        if (token.isBlank() || artist.isBlank() || album.isBlank()) return 0L
        val url = "https://api.discogs.com/database/search?type=master&artist=${URLEncoder.encode(artist, "UTF-8")}" +
            "&release_title=${URLEncoder.encode(album, "UTF-8")}&per_page=5"
        val results = runCatching { JSONObject(getJson(token, url)).optJSONArray("results") }.getOrNull() ?: return 0L
        val wanted = TrackNormalizer.normalizeTitle(album)
        for (i in 0 until results.length()) {
            val o = results.optJSONObject(i) ?: continue
            // Discogs titles read "Artist - Album".
            val title = o.optString("title", "").substringAfter(" - ", "")
            if (TrackNormalizer.normalizeTitle(title) == wanted) return o.optLong("id", 0L)
        }
        return 0L
    }

    /** Liner-note style detail for one album: session note from the master, personnel and rating from its main release. 2 calls. */
    suspend fun fetchAlbumNotes(token: String, masterId: Long): DiscogsAlbumNotes? {
        if (token.isBlank() || masterId <= 0L) return null
        val master = runCatching { JSONObject(getJson(token, "https://api.discogs.com/masters/$masterId")) }.getOrNull()
        if (master == null || !master.has("main_release")) return null
        val note = DiscogsParsers.recordingNote(master.optString("notes", ""))
        val rel = runCatching { JSONObject(getJson(token, "https://api.discogs.com/releases/${master.optLong("main_release")}")) }.getOrNull()
            ?: return DiscogsAlbumNotes(recordingNote = note)
        val rating = rel.optJSONObject("community")?.optJSONObject("rating")
        return DiscogsAlbumNotes(
            recordingNote = note,
            credits = DiscogsParsers.releaseCredits(rel),
            ratingAverage = rating?.optDouble("average", 0.0) ?: 0.0,
            ratingCount = rating?.optInt("count", 0) ?: 0,
            label = rel.optJSONArray("labels")?.optJSONObject(0)?.optString("name", "").orEmpty()
                .replace(Regex("\\s*\\(\\d+\\)$"), "").trim(),
        )
    }

    /** The user's own collection or wantlist (first pages only). Empty for an empty or private account. */
    suspend fun fetchOwned(token: String, username: String, wantlist: Boolean, maxPages: Int = 2): List<DiscogsOwnedRelease> {
        if (token.isBlank() || username.isBlank()) return emptyList()
        val enc = java.net.URLEncoder.encode(username, "UTF-8")
        val out = mutableListOf<DiscogsOwnedRelease>()
        for (page in 1..maxPages) {
            val url = if (wantlist) "https://api.discogs.com/users/$enc/wants?per_page=100&page=$page"
            else "https://api.discogs.com/users/$enc/collection/folders/0/releases?per_page=100&page=$page&sort=added&sort_order=desc"
            val body = getJson(token, url)
            val batch = DiscogsParsers.parseOwned(body, if (wantlist) "wants" else "releases")
            out.addAll(batch)
            val pages = runCatching { JSONObject(body).optJSONObject("pagination")?.optInt("pages", 1) ?: 1 }.getOrDefault(1)
            if (page >= pages) break
            kotlinx.coroutines.delay(1_100L)
        }
        return out
    }

    suspend fun fetchArtistBioSnippet(rawToken: String, artist: String): String {
        val token = rawToken.trim()
        if (token.isEmpty() || artist.isBlank()) return ""
        val searchUrl = "https://api.discogs.com/database/search?q=${URLEncoder.encode(artist, "UTF-8")}&type=artist&per_page=1"
        val searchReq = Request.Builder()
            .url(searchUrl)
            .header("Authorization", "Discogs token=$token")
            .header("User-Agent", AppMeta.USER_AGENT)
            .get()
            .build()
        DISCOGS_GATE.await()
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
            .header("User-Agent", AppMeta.USER_AGENT)
            .get()
            .build()
        DISCOGS_GATE.await()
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
                .header("User-Agent", AppMeta.USER_AGENT)
                .get().build()
            DISCOGS_GATE.await()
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
            .header("User-Agent", AppMeta.USER_AGENT)
            .get().build()
        DISCOGS_GATE.await()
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
            .header("User-Agent", AppMeta.USER_AGENT)
            .get().build()
        DISCOGS_GATE.await()
        val profile = runCatching {
            executeCancellable(detailReq) { resp ->
                if (!resp.isSuccessful) "" else JSONObject(resp.body?.string().orEmpty()).optString("profile", "")
            }
        }.getOrDefault("")
        val readable = cleanDiscogsProfileText(profile, maxChars = 100_000)
        return if (readable.length >= 120) "https://www.discogs.com/artist/$id" else null
    }

    internal fun cleanDiscogsProfileText(raw: String, idNames: Map<String, String> = emptyMap(), maxChars: Int = 650): String {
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
        // Whole sentences only: a profile is never cut mid-sentence, and "Dive Deeper" opens the rest.
        return TextFix.completeSentences((if (kept.isEmpty()) s else kept.joinToString(" ")), maxChars)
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


/** Short-lived memory of Discogs answers, so repeat refreshes in one session skip the shared 1 request/s gate. */
internal object ResponseMemo {
    private const val TTL_MS = 6L * 3600 * 1000
    private const val MAX = 300
    private val map = object : LinkedHashMap<String, Pair<Long, Any>>(64, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Pair<Long, Any>>?) = size > MAX
    }
    @Synchronized fun get(key: String): Any? {
        val e = map[key] ?: return null
        if (System.currentTimeMillis() - e.first > TTL_MS) { map.remove(key); return null }
        return e.second
    }
    @Synchronized fun put(key: String, v: Any) { map[key] = System.currentTimeMillis() to v }
}
