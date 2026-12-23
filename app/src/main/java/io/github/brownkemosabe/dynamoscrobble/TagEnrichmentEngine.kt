package io.github.brownkemosabe.dynamoscrobble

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
        artists: List<String>,
        maxToFetch: Int = 25,
    ): Int {
        purgeLegacyTags()
        var fetched = 0
        var failures = 0
        val now = System.currentTimeMillis() / 1000L
        val ttl = 30L * 24L * 3600L

        for (artist in artists.distinct()) {
            if (fetched >= maxToFetch) break
            val norm = TrackNormalizer.normalizeArtist(artist)
            if (norm.isBlank()) continue
            val existing = db.getArtistTags(norm)
            // An artist that had no tags is not asked again for a week (otherwise every refresh repeats the same calls).
            if (existing != null && existing.tags.isEmpty() && (now - existing.updatedAt) < 7L * 24L * 3600L) continue
            if (existing != null && (now - existing.updatedAt) < ttl && existing.tags.isNotEmpty()) {
                continue
            }

            val primary = TrackNormalizer.primaryArtist(artist)
            // Stored tags come only from MusicBrainz (open data). Discogs genres and styles are shown live, never kept.
            fetched += 1
            ServiceGates.MUSICBRAINZ.await() // shared MusicBrainz pacing (1 request per 1.1 s across the app)
            val rawTags = fetchMusicBrainzArtistTags(primary)
            if (rawTags == null) { // MusicBrainz did not answer: store nothing, and stop after three in a row
                if (++failures >= 3) break
                continue
            }
            failures = 0
            val cleaned = cleanFolksonomyTags(rawTags)
                        val mergedTags = if (existing != null && existing.tags.isNotEmpty()) {
                (cleaned + existing.tags).distinct()
            } else {
                cleaned
            }
            val coord = findEnaoCoord(mergedTags)
            val baseCluster = coord?.cluster.orEmpty()
            val clusterTag = baseCluster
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

    /** Tags stored before v0.446 may hold Discogs or Last.fm data, which may not be kept. Clear them once; they refill from MusicBrainz. */
    fun purgeLegacyTags() {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        if (prefs.getBoolean("tags_open_only_v2", false)) return
        runCatching { db.clearArtistTags() }.onSuccess { prefs.edit().putBoolean("tags_open_only_v2", true).apply() }
    }

    /** The artist's MusicBrainz tags; empty when MusicBrainz has none, null when it did not answer. */
    private fun fetchMusicBrainzArtistTags(artist: String): List<String>? {
        if (artist.isBlank()) return emptyList()
        val encoded = URLEncoder.encode("artist:\"$artist\"", "UTF-8")
        val url = "https://musicbrainz.org/ws/2/artist?query=$encoded&limit=5&fmt=json"
        val req = Request.Builder().url(url)
            .header("User-Agent", AppMeta.USER_AGENT)
            .get().build()
        return runCatching {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) null else parseArtistTags(resp.body?.string().orEmpty(), artist)
            }
        }.getOrNull()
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

    /** Bundled genre map as plain coordinates (lower-case genre name to x, y), for genre-drift suggestions. */
    fun enaoCoords(): Map<String, Pair<Double, Double>> = enaoMap.mapValues { it.value.x to it.value.y }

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
        /** Tags of the first hit that is really this artist (same name, search score 90 or more). Throws on a bad body. */
        fun parseArtistTags(body: String, artist: String): List<String> {
            val artists = JSONObject(body).getJSONArray("artists")
            val key = TrackNormalizer.normalizeArtist(artist)
            val hit = (0 until artists.length()).mapNotNull { artists.optJSONObject(it) }
                .firstOrNull { TrackNormalizer.normalizeArtist(it.optString("name", "")) == key && it.optInt("score", 0) >= 90 }
            val tags = hit?.optJSONArray("tags") ?: return emptyList()
            return (0 until tags.length()).mapNotNull { tags.optJSONObject(it) }
                .map { it.optString("name", "").trim() to it.optInt("count", 0) }
                .filter { it.first.isNotBlank() && it.second > 0 }
                .sortedByDescending { it.second }
                // One vote is noise when other tags for the artist have three or more.
                .let { list -> if (list.firstOrNull()?.second ?: 0 >= 3) list.filter { it.second >= 2 } else list }
                .take(8).map { it.first }
        }
        private val BLOCKLIST = setOf(
            "seen live", "favorites", "favourite", "favourites", "albums i own", "my music",
            "spotify", "awesome", "love", "check out", "under 2000 listeners", "female vocalists",
            "male vocalists", "beautiful", "chill", "amazing", "best", "good", "00s", "90s",
            "80s", "70s", "60s", "50s", "2000s", "2010s", "2020s", "usa", "uk", "british", "american",
            "cd", "vinyl", "lp", "album", "compilation", "reissue", "remastered", "mono", "stereo",
            "live", "english", "instrumental",
        )

        private val YEAR_IN_TAG = Regex("\\b(19|20)\\d\\d(s)?\\b")

        private val ALIASES = mapOf(
            "synth-pop" to "synthpop",
            "hip hop" to "hip-hop",
            "rock & roll" to "rock and roll",
            "funk / soul" to "funk",
            "stage & screen" to "soundtrack",
            "prog rock" to "progressive rock",
        )

        val STANDARD_GENRES: Map<String, String> = mapOf(
            "rock" to "Rock",
            "alternative" to "Alternative",
            "indie" to "Alternative",
            "jazz" to "Jazz",
            "blues" to "Blues",
            "soul" to "Soul",
            "r&b" to "Soul",
            "rnb" to "Soul",
            "funk" to "Funk",
            "electronic" to "Electronic",
            "electronica" to "Electronic",
            "ambient" to "Ambient",
            "folk" to "Folk",
            "acoustic" to "Folk",
            "singer-songwriter" to "Folk",
            "pop" to "Pop",
            "hip-hop" to "Hip-Hop",
            "hip hop" to "Hip-Hop",
            "rap" to "Hip-Hop",
            "classical" to "Classical",
            "metal" to "Metal",
            "reggae" to "Reggae",
            "country" to "Country",
            "indian" to "Indian",
            "world" to "World",
        )

        private val STYLE_PARENT_GENRES: List<Pair<Regex, String>> = listOf(
            Regex("\\b(jazz|bebop|bop|bossa|swing|dixieland)\\b") to "Jazz",
            Regex("\\b(blues)\\b") to "Blues",
            Regex("\\b(soul|motown|gospel)\\b") to "Soul",
            Regex("\\b(funk|afrobeat|disco)\\b") to "Funk",
            Regex("\\b(prog|progressive rock|krautrock|psychedelic rock|classic rock|hard rock|garage rock|rock and roll)\\b") to "Rock",
            Regex("\\b(alternative|indie|shoegaze|grunge|post-punk|post-rock|britpop|emo|dream pop)\\b") to "Alternative",
            Regex("\\b(electronic|idm|house|techno|trip-hop|downtempo|synth|chillwave|lo-fi)\\b") to "Electronic",
            Regex("\\b(ambient|drone|minimalism|soundscape)\\b") to "Ambient",
            Regex("\\b(folk|americana|bluegrass)\\b") to "Folk",
            Regex("\\b(metal|thrash|doom|death metal)\\b") to "Metal",
            Regex("\\b(hip-hop|rap|trap|boom bap)\\b") to "Hip-Hop",
            Regex("\\b(reggae|dub|ska|rocksteady)\\b") to "Reggae",
            Regex("\\b(hindustani|carnatic|sufi|ghazal|qawwali|bollywood|indian)\\b") to "Indian",
            Regex("\\b(classical|baroque|chamber|orchestral)\\b") to "Classical",
        )

        /**
         * Strictly separates broad Standard Genres from Specific Styles so Trends and Discover
         * never mix broad umbrellas (e.g. "Jazz", "Rock") with sub-styles (e.g. "Post-Bop", "Progressive Rock").
         */
        fun splitGenresAndStyles(rawTags: List<String>): Pair<List<String>, List<String>> {
            val cleaned = cleanFolksonomyTags(rawTags)
            val genres = LinkedHashSet<String>()
            val styles = LinkedHashSet<String>()
            for (tag in cleaned) {
                val broad = STANDARD_GENRES[tag]
                if (broad != null) {
                    genres.add(broad)
                    continue
                }
                val formattedStyle = tag.split(' ').joinToString(" ") { w ->
                    w.split('-').joinToString("-") { seg ->
                        seg.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.US) else it.toString() }
                    }
                }
                if (formattedStyle.isNotBlank()) {
                    styles.add(formattedStyle)
                    for ((rx, parent) in STYLE_PARENT_GENRES) {
                        if (rx.containsMatchIn(tag)) genres.add(parent)
                    }
                }
            }
            return genres.toList() to styles.toList()
        }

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
                        // Any year, or a note about the artist, is a MusicBrainz label and not a genre.
                        !tag.contains(YEAR_IN_TAG) && "victim" !in tag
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

        // One-word forms the group keywords would otherwise miss.
        private val COMPOUND_TAGS = mapOf(
            "electropop" to "electronic pop", "synth-pop" to "synth pop", "metalcore" to "heavy metal", "deathcore" to "death metal",
            "rockabilly" to "rock", "hardrock" to "hard rock", "softrock" to "soft rock", "britrock" to "rock",
            "hindustani classical" to "hindustani", "carnatic classical" to "carnatic", "indian classical" to "indian",
        )

        private fun wholeWordIndex(text: String, word: String): Int {
            if (word.isBlank()) return -1
            var i = text.lastIndexOf(word)
            while (i >= 0) {
                val before = i == 0 || !text[i - 1].isLetterOrDigit()
                val end = i + word.length
                if (before && (end == text.length || !text[end].isLetterOrDigit())) return i
                i = if (i == 0) -1 else text.lastIndexOf(word, i - 1)
            }
            return -1
        }

        fun derivePillar(
            tags: List<String>,
            localGenres: List<String>,
            enao: EnaoCoord?,
            pillars: List<UserPillar>,
            source: String,
        ): String {
            val pool = (localGenres + tags).map { it.lowercase(Locale.US) }
            // Tags arrive most-voted first, so the first tag that names a group decides. Within one tag the keyword that
            // ends last wins, then the longer one: "alternative r&b" is r&b, "alternative rock" is alternative.
            for (raw in pool) {
                val t = COMPOUND_TAGS[raw] ?: raw
                var best: Triple<Int, Int, String>? = null
                for (p in pillars) for (kw in p.keywords) {
                    val at = wholeWordIndex(t, kw)
                    if (at < 0) continue
                    val cand = Triple(at + kw.length, kw.length, p.name)
                    val b = best
                    if (b == null || cand.first > b.first || (cand.first == b.first && cand.second > b.second)) best = cand
                }
                best?.let { return it.third }
            }
            if (enao != null && enao.cluster.isNotBlank()) return enao.cluster
            if (source.contains("TuneIn", ignoreCase = true)) return "Radio & Discovery"
            return "Unclassified"
        }
    }
}
