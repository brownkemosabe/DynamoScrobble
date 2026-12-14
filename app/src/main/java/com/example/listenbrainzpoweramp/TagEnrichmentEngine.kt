package com.example.listenbrainzpoweramp

import android.content.Context
import kotlinx.coroutines.delay
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

data class EnaoCoord(val x: Double, val y: Double, val cluster: String)

class TagEnrichmentEngine(
    private val context: Context,
    private val db: DynamoDbHelper,
    private val lastFmClient: LastFmClient = LastFmClient(),
    private val discogsClient: DiscogsClient = DiscogsClient(),
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build(),
) {
    private val enaoMap: Map<String, EnaoCoord> by lazy { loadEnaoMap() }

    private fun loadEnaoMap(): Map<String, EnaoCoord> = runCatching {
        val raw = context.assets.open("enao_genres.json").bufferedReader().use { it.readText() }
        val genresObj = JSONObject(raw).getJSONObject("genres")
        val out = mutableMapOf<String, EnaoCoord>()
        val keys = genresObj.keys()
        while (keys.hasNext()) {
            val k = keys.next().lowercase(Locale.US)
            val o = genresObj.getJSONObject(k)
            out[k] = EnaoCoord(o.getDouble("x"), o.getDouble("y"), o.optString("cluster", ""))
        }
        out
    }.getOrDefault(emptyMap())

    suspend fun enrichTopArtists(
        lastFmApiKey: String,
        artists: List<String>,
        maxToFetch: Int = 25,
        discogsToken: String = "",
    ): Int {
        var fetched = 0
        val now = System.currentTimeMillis() / 1000L
        val ttl = 30L * 24L * 3600L

        for (artist in artists.distinct()) {
            if (fetched >= maxToFetch) break
            val norm = TrackNormalizer.normalizeArtist(artist)
            if (norm.isBlank()) continue
            val existing = db.getArtistTags(norm)
            val alreadyHasDiscogs = existing?.enaoCluster?.endsWith("|dg") == true
            if (existing != null && (now - existing.updatedAt) < ttl && existing.tags.isNotEmpty() &&
                (discogsToken.isBlank() || alreadyHasDiscogs)
            ) {
                continue
            }

            val primary = TrackNormalizer.primaryArtist(artist)
            val discogsResult = if (discogsToken.isNotBlank()) {
                delay(1_100L)
                discogsClient.lookupGenresAndStylesWithStatus(discogsToken, primary)
            } else {
                DiscogsLookupResult(emptyList(), ok = true)
            }
            if (discogsResult.rateLimited) {
                delay(4_000L)
            }

            val rawTags = if (lastFmApiKey.isNotBlank()) {
                fetched += 1
                delay(350L)
                discogsResult.tags + lastFmClient.getArtistTopTags(lastFmApiKey, primary)
            } else {
                fetched += 1
                delay(1_100L) // Respect MusicBrainz 1 req/sec rate limit
                discogsResult.tags + fetchMusicBrainzArtistTags(primary)
            }
            val cleaned = cleanFolksonomyTags(rawTags)
            if (cleaned.isEmpty() && !discogsResult.ok) {
                continue // Do not poison 30-day cache on transient/429 failure
            }
            val mergedTags = if (existing != null && existing.tags.isNotEmpty()) {
                (cleaned + existing.tags).distinct()
            } else {
                cleaned
            }
            val coord = findEnaoCoord(mergedTags)
            val baseCluster = coord?.cluster.orEmpty()
            val clusterTag = if (discogsToken.isNotBlank() && discogsResult.ok && discogsResult.tags.isNotEmpty()) {
                "${baseCluster}|dg"
            } else {
                baseCluster
            }
            db.upsertArtistTags(
                ArtistTagsEntry(
                    normArtist = norm,
                    displayArtist = artist,
                    tags = mergedTags,
                    genres = mergedTags.take(5),
                    enaoX = coord?.x,
                    enaoY = coord?.y,
                    enaoCluster = clusterTag,
                    updatedAt = now,
                )
            )
        }
        return fetched
    }

    private fun fetchMusicBrainzArtistTags(artist: String): List<String> {
        if (artist.isBlank()) return emptyList()
        val encoded = URLEncoder.encode("artist:\"$artist\"", "UTF-8")
        val url = "https://musicbrainz.org/ws/2/artist?query=$encoded&limit=1&fmt=json"
        val req = Request.Builder().url(url)
            .header("User-Agent", "DynamoScrobble/3.1 (https://github.com/brownkemosabe/DynamoScrobble)")
            .get().build()
        return runCatching {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                val artists = JSONObject(resp.body?.string().orEmpty()).optJSONArray("artists") ?: return@use emptyList()
                val first = artists.optJSONObject(0) ?: return@use emptyList()
                val tags = first.optJSONArray("tags") ?: return@use emptyList()
                val scored = mutableListOf<Pair<String, Int>>()
                for (i in 0 until tags.length()) {
                    val t = tags.optJSONObject(i) ?: continue
                    val name = t.optString("name", "").trim()
                    val count = t.optInt("count", 0)
                    if (name.isNotBlank() && count > 0) scored.add(name to count)
                }
                scored.sortedByDescending { it.second }.take(8).map { it.first }
            }
        }.getOrDefault(emptyList())
    }

    fun findEnaoCoord(tags: List<String>): EnaoCoord? {
        for (t in tags) {
            val low = t.lowercase(Locale.US)
            enaoMap[low]?.let { return it }
        }
        // Word-boundary match preferring longer/more specific keys (prevents "folk metal" -> "folk")
        val sortedKeys = enaoMap.entries.sortedByDescending { it.key.length }
        for (t in tags) {
            val low = t.lowercase(Locale.US)
            sortedKeys.firstOrNull { (k, _) ->
                k.length >= 4 && Regex("\\b${Regex.escape(k)}\\b").containsMatchIn(low)
            }?.let { return it.value }
        }
        return null
    }

    fun findNearbyEnaoGenres(tag: String, limit: Int = 4): List<String> {
        val origin = findEnaoCoord(listOf(tag)) ?: return emptyList()
        val lowTag = tag.trim().lowercase(Locale.US)
        return enaoMap.entries
            .filter { (k, c) ->
                val dx = c.x - origin.x
                val dy = c.y - origin.y
                k != lowTag && (dx * dx + dy * dy) > 0.0001
            }
            .sortedBy { (_, c) ->
                val dx = c.x - origin.x
                val dy = c.y - origin.y
                dx * dx + dy * dy
            }
            .take(limit)
            .map { (k, _) -> k.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.US) else it.toString() } }
    }

    fun findExtrapolatedGenre(targetX: Double, targetY: Double, excludeGenres: Set<String>): String? {
        val cx = targetX.coerceIn(0.0, 1.0)
        val cy = targetY.coerceIn(0.0, 1.0)
        return enaoMap.entries
            .filter { (k, _) -> k !in excludeGenres }
            .minByOrNull { (_, c) ->
                val dx = c.x - cx
                val dy = c.y - cy
                dx * dx + dy * dy
            }?.key
    }

    companion object {
        private val BLOCKLIST = setOf(
            "seen live", "favorites", "favourite", "favourites", "albums i own", "my music",
            "spotify", "awesome", "love", "check out", "under 2000 listeners", "female vocalists",
            "male vocalists", "beautiful", "chill", "amazing", "best", "good", "00s", "90s",
            "80s", "70s", "60s", "2000s", "2010s", "2020s", "usa", "uk", "british", "american",
        )

        private val ALIASES = mapOf(
            "synth-pop" to "synthpop",
            "hip hop" to "hip-hop",
            "rock & roll" to "rock and roll",
            "funk / soul" to "funk",
            "stage & screen" to "soundtrack",
        )

        fun cleanFolksonomyTags(raw: List<String>): List<String> =
            raw.flatMap { token ->
                val trimmed = token.trim().lowercase(Locale.US)
                when {
                    trimmed == "folk, world, & country" -> listOf("folk", "world", "country")
                    trimmed == "funk / soul" -> listOf("funk", "soul")
                    else -> listOf(ALIASES[trimmed] ?: trimmed)
                }
            }
                .filter { tag ->
                    tag.length >= 2 &&
                        tag !in BLOCKLIST &&
                        !tag.startsWith("under ") &&
                        !tag.matches(Regex("^\\d{4}s?$"))
                }
                .distinct()

        fun deriveTheme(tags: List<String>, enao: EnaoCoord?, source: String): String {
            if (source.contains("TuneIn", ignoreCase = true)) return "Radio Discovery"
            val joined = tags.joinToString(" ").lowercase(Locale.US)
            return when {
                "ambient" in joined || "post-rock" in joined || "shoegaze" in joined || "downtempo" in joined ||
                    "lo-fi" in joined || (enao != null && enao.y < 0.35) -> "Atmospheric & Late Night"
                "acoustic" in joined || "folk" in joined || "singer-songwriter" in joined || "sufi" in joined ->
                    "Acoustic & Intimate"
                "metal" in joined || "punk" in joined || "hard rock" in joined || "grunge" in joined ||
                    "drum and bass" in joined || (enao != null && enao.y >= 0.72) -> "High-Energy & Anthemic"
                "jazz" in joined || "soul" in joined || "funk" in joined || "blues" in joined ->
                    "Groove & Soul"
                tags.isNotEmpty() -> "Mainstream & Eclectic"
                else -> "Untagged"
            }
        }

        fun derivePillar(
            tags: List<String>,
            localGenres: List<String>,
            enao: EnaoCoord?,
            pillars: List<UserPillar>,
            source: String,
        ): String {
            val pool = (localGenres + tags).map { it.lowercase(Locale.US) }
            for (p in pillars) {
                if (p.keywords.any { kw -> pool.any { t -> t.contains(kw) } }) {
                    return p.name
                }
            }
            if (enao != null && enao.cluster.isNotBlank()) return enao.cluster
            if (source.contains("TuneIn", ignoreCase = true)) return "Radio & Discovery"
            return "Unclassified"
        }
    }
}
