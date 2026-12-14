package com.example.listenbrainzpoweramp

import android.content.Context
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.util.Locale

data class EnaoCoord(val x: Double, val y: Double, val cluster: String)

class TagEnrichmentEngine(
    private val context: Context,
    private val db: DynamoDbHelper,
    private val lastFmClient: LastFmClient = LastFmClient(),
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
    ): Int {
        var fetched = 0
        val now = System.currentTimeMillis() / 1000L
        val ttl = 30L * 24L * 3600L

        for (artist in artists.distinct()) {
            if (fetched >= maxToFetch) break
            val norm = TrackNormalizer.normalizeArtist(artist)
            if (norm.isBlank()) continue
            val existing = db.getArtistTags(norm)
            if (existing != null && (now - existing.updatedAt) < ttl && existing.tags.isNotEmpty()) {
                continue
            }

            val rawTags = if (lastFmApiKey.isNotBlank()) {
                fetched += 1
                delay(350L)
                lastFmClient.getArtistTopTags(lastFmApiKey, TrackNormalizer.primaryArtist(artist))
            } else {
                emptyList()
            }
            val cleaned = cleanFolksonomyTags(rawTags)
            val coord = findEnaoCoord(cleaned)
            db.upsertArtistTags(
                ArtistTagsEntry(
                    normArtist = norm,
                    displayArtist = artist,
                    tags = cleaned,
                    genres = cleaned.take(5),
                    enaoX = coord?.x,
                    enaoY = coord?.y,
                    enaoCluster = coord?.cluster.orEmpty(),
                    updatedAt = now,
                )
            )
        }
        return fetched
    }

    fun findEnaoCoord(tags: List<String>): EnaoCoord? {
        for (t in tags) {
            val low = t.lowercase(Locale.US)
            enaoMap[low]?.let { return it }
        }
        for (t in tags) {
            val low = t.lowercase(Locale.US)
            enaoMap.entries.firstOrNull { (k, _) -> low.contains(k) || k.contains(low) }?.let { return it.value }
        }
        return null
    }

    companion object {
        private val BLOCKLIST = setOf(
            "seen live", "favorites", "favourite", "favourites", "albums i own", "my music",
            "spotify", "awesome", "love", "check out", "under 2000 listeners", "female vocalists",
            "male vocalists", "beautiful", "chill", "amazing", "best", "good", "00s", "90s",
            "80s", "70s", "60s", "2000s", "2010s", "2020s", "usa", "uk", "british", "american",
        )

        fun cleanFolksonomyTags(raw: List<String>): List<String> =
            raw.map { it.trim().lowercase(Locale.US) }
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
