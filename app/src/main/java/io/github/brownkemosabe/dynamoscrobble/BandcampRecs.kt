package io.github.brownkemosabe.dynamoscrobble

import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.util.Locale

/**
 * Terms-safe Bandcamp recommendations backed strictly by open CC0 MusicBrainz data, ListenBrainz similar artists,
 * and the listener's own on-device scrobble history.
 *
 * Bandcamp's Acceptable Use and Moderation Policy prohibits automated scraping and data mining, and robots.txt bars
 * /search and /api. This helper never fetches Bandcamp web pages or APIs; it only resolves verified Bandcamp links
 * published in MusicBrainz url-rels and builds user-tapped external links.
 */
object BandcampRecs {
    const val LANE = "On Bandcamp"
    const val MAX_CHECKS = 10
    private const val MAX_ARTIST_SEEDS = 4
    private const val MAX_GENRE_SEEDS = 3

    private val SUBDOMAIN = Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.bandcamp\\.com$")
    private val RESERVED_HOSTS = setOf(
        "bandcamp.com", "www.bandcamp.com", "daily.bandcamp.com",
        "get.bandcamp.com", "support.bandcamp.com", "blog.bandcamp.com", "f4.bandcamp.com",
    )
    private val ALBUM_PATH = Regex("^/album/[A-Za-z0-9_-]+/?$")
    private val TRACK_PATH = Regex("^/track/[A-Za-z0-9_-]+/?$")
    private val SLUG_NON_WORD = Regex("[^a-z0-9]+")
    private val DISCOVER_SLUG_ALIASES = mapOf(
        "soul & r&b" to "r-b-soul",
        "r&b" to "r-b-soul",
        "rnb" to "r-b-soul",
        "film & stage" to "soundtrack",
    )
    private val MB_TAG_ALIASES = mapOf(
        "soul & r&b" to "r&b",
        "film & stage" to "soundtrack",
    )

    data class SeedPlan(
        val bandcampArtists: List<String>,
        val fallbackArtists: List<String>,
        val genres: List<String>,
    )

    data class CandidateArtist(
        val mbid: String,
        val name: String,
        val reason: String,
        val genre: String,
    )

    /** True only for direct https://<artist-or-label>.bandcamp.com artist, album or track URLs. */
    fun isBandcampUrl(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > 300) return false
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        if (!"https".equals(uri.scheme, ignoreCase = true)) return false
        if (uri.rawUserInfo != null || uri.port != -1 || uri.rawQuery != null || uri.rawFragment != null) return false
        val host = uri.host?.lowercase(Locale.US) ?: return false
        if (host in RESERVED_HOSTS) return false
        if (!SUBDOMAIN.matches(host)) return false
        val path = uri.rawPath.orEmpty()
        if (path.contains("..") || path.contains("//")) return false
        return path.isEmpty() || path == "/" || ALBUM_PATH.matches(path) || TRACK_PATH.matches(path)
    }

    /** Extracts the best active Bandcamp link from a MusicBrainz entity JSON with url-rels. */
    fun extractBandcampUrl(mbJson: String): String? {
        if (mbJson.isBlank()) return null
        val rels = runCatching { JSONObject(mbJson).optJSONArray("relations") }.getOrNull() ?: return null
        var best: String? = null
        var bestRank = -1
        for (i in 0 until rels.length()) {
            val rel = rels.optJSONObject(i) ?: continue
            if (rel.optBoolean("ended", false)) continue
            val raw = rel.optJSONObject("url")?.optString("resource", "").orEmpty().trim()
            if (!isBandcampUrl(raw)) continue
            val uri = runCatching { URI(raw) }.getOrNull() ?: continue
            val path = uri.rawPath.orEmpty()
            val cleanPath = path.trimEnd('/').ifEmpty { "/" }
            val normalized = "https://${uri.host.lowercase(Locale.US)}$cleanPath"
            val rank = when {
                ALBUM_PATH.matches(path) -> 3
                TRACK_PATH.matches(path) -> 2
                else -> 1
            }
            if (rank > bestRank) {
                bestRank = rank
                best = normalized
            }
        }
        return best
    }

    /** Extracts up to 3 genre names from a MusicBrainz artist JSON with tags. */
    fun extractGenres(mbJson: String): List<String> {
        val tags = runCatching { JSONObject(mbJson).optJSONArray("tags") }.getOrNull() ?: return emptyList()
        val ordered = (0 until tags.length())
            .mapNotNull { tags.optJSONObject(it) }
            .sortedByDescending { it.optInt("count", 0) }
            .mapNotNull { it.optString("name", "").trim().takeIf { n -> n.isNotBlank() } }
        val (broad, _) = TagEnrichmentEngine.splitGenresAndStyles(ordered)
        val universal = GenreVocab.fromTags(ordered)
        return (listOf(universal).filter { it.isNotBlank() } + broad)
            .distinctBy { it.lowercase(Locale.US) }
            .take(3)
    }

    /** Clean Bandcamp discover tag slug (e.g. "Post Rock" -> "post-rock", "Soul & R&B" -> "r-b-soul"). */
    fun tagSlug(genre: String): String {
        val clean = genre.trim().lowercase(Locale.US)
        if (clean.isBlank()) return ""
        DISCOVER_SLUG_ALIASES[clean]?.let { return it }
        return SLUG_NON_WORD.replace(clean, "-").trim('-')
    }

    /** User-initiated Bandcamp discover URL for a genre. Never fetched automatically by the app. */
    fun discoverGenreUrl(genre: String): String? {
        val slug = tagSlug(genre)
        if (slug.isBlank() || slug.length > 60) return null
        return "https://bandcamp.com/discover/$slug"
    }

    /** User-initiated Bandcamp search URL for the Bandcamp app or browser. Never fetched automatically. */
    fun searchUrl(query: String): String =
        "https://bandcamp.com/search?q=" + URLEncoder.encode(query.trim(), "UTF-8")

    /**
     * Chooses seeds from available scrobble data.
     * Bandcamp scrobbles lead when present; overall scrobbles and genre tags fill in; starter genres handle empty history.
     */
    fun seedPlan(
        artistStats: List<ArtistStat>,
        bandcampArtists: List<String>,
        genreTags: List<String>,
        daySeed: Long = 0L,
    ): SeedPlan {
        val bc = bandcampArtists
            .map { TextFix.line(it).trim() }
            .filter { YoutubeMusicGate.plausibleArtist(it) && !TrackNormalizer.isPlaceholderArtist(it) }
            .distinctBy { ArtistNovelty.key(it) }
            .take(MAX_ARTIST_SEEDS)
        val bcKeys = bc.map { ArtistNovelty.key(it) }.toSet()
        val fallback = artistStats
            .filter { YoutubeMusicGate.plausibleArtist(it.displayArtist) && !TrackNormalizer.isPlaceholderArtist(it.displayArtist) }
            .sortedWith(compareByDescending<ArtistStat> { it.plays30 }.thenByDescending { it.plays })
            .map { TextFix.line(it.displayArtist).trim() }
            .filter { ArtistNovelty.key(it) !in bcKeys }
            .distinctBy { ArtistNovelty.key(it) }
            .take(MAX_ARTIST_SEEDS)
        val genres = genreTags
            .map { it.trim() }
            .filter { it.length in 3..32 && !it.equals("Unclassified", true) && tagSlug(it).isNotBlank() }
            .distinctBy { tagSlug(it) }
            .take(MAX_GENRE_SEEDS)
            .ifEmpty { listOf(StarterTaste.genre(daySeed)) }
        return SeedPlan(bc, fallback, genres)
    }

    /** Parses MusicBrainz artist tag-search JSON into unheard candidate artists. */
    fun parseMusicBrainzArtists(
        json: String,
        knownArtistKeys: Set<String>,
        genre: String,
        reason: String,
        limit: Int = 8,
    ): List<CandidateArtist> {
        if (json.isBlank()) return emptyList()
        val arr = runCatching { JSONObject(json).optJSONArray("artists") }.getOrNull() ?: return emptyList()
        val seen = HashSet<String>()
        val out = ArrayList<CandidateArtist>()
        for (i in 0 until arr.length()) {
            if (out.size >= limit) break
            val a = arr.optJSONObject(i) ?: continue
            if (a.optInt("score", 0) < 70) continue
            val id = a.optString("id", "").trim()
            val name = TextFix.line(a.optString("name", "")).trim()
            val key = ArtistNovelty.key(name)
            if (id.length != 36 || name.isBlank() || key.isBlank()) continue
            if (TrackNormalizer.isPlaceholderArtist(name) || !YoutubeMusicGate.plausibleArtist(name)) continue
            if (key in knownArtistKeys || !seen.add(key)) continue
            out.add(CandidateArtist(mbid = id, name = name, reason = reason, genre = genre))
        }
        return out
    }

    /** Validates and builds a Bandcamp DiscoveryPick. Returns null if the URL is not a direct Bandcamp link. */
    fun buildPick(
        artist: String,
        url: String,
        reason: String,
        genres: List<String>,
        title: String = artist,
        album: String = "",
        entityType: String = "artist",
        year: String = "",
    ): DiscoveryPick? {
        val cleanArtist = TextFix.line(artist).trim()
        val cleanTitle = TextFix.line(title).trim()
        val cleanUrl = url.trim()
        if (!isBandcampUrl(cleanUrl) || !TrendsQa.realName(cleanArtist) || cleanTitle.isBlank()) return null
        return DiscoveryPick(
            artist = cleanArtist,
            title = cleanTitle,
            album = TextFix.line(album).trim(),
            lane = LANE,
            reason = reason.trim().ifBlank { "Independent release on Bandcamp" },
            entityType = entityType,
            year = year.trim(),
            genres = genres.filter { it.isNotBlank() }.distinct().take(2),
            sourceUrl = cleanUrl,
        )
    }

    /**
     * Builds the Bandcamp URL query for MusicBrainz artist tag search.
     * Escapes quotes and backslashes so a genre name cannot break Lucene query syntax.
     */
    /**
     * Builds the MusicBrainz artist tag-search URL.
     * Escapes quotes and backslashes so a genre name cannot break Lucene query syntax.
     * [recentOnly] restricts to artists formed/born from 2008 onward (Bandcamp's launch year), avoiding pre-2008 stadium acts.
     */
    fun artistTagSearchUrl(genre: String, limit: Int = 12, recentOnly: Boolean = false): String? {
        val raw = genre.trim().lowercase(Locale.US)
        val aliased = MB_TAG_ALIASES[raw] ?: raw
        val clean = aliased.replace("\\", "").replace("\"", "").replace(Regex("[():]"), " ").trim()
        if (clean.isBlank()) return null
        val expr = if (recentOnly) "tag:\"$clean\" AND begin:[2008 TO *]" else "tag:\"$clean\""
        val q = URLEncoder.encode(expr, "UTF-8")
        return "https://musicbrainz.org/ws/2/artist?query=$q&limit=${limit.coerceIn(1, 25)}&fmt=json"
    }

    fun artistUrlRelsUrl(mbid: String): String? {
        val id = mbid.trim()
        if (!MBID.matches(id)) return null
        return "https://musicbrainz.org/ws/2/artist/$id?inc=url-rels+tags&fmt=json"
    }

    private val MBID = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
}
