package io.github.brownkemosabe.dynamoscrobble

import java.net.URLEncoder
import java.util.Locale

/**
 * Pure, zero-network URL helpers for user-initiated Bandcamp links.
 *
 * Bandcamp's Acceptable Use and Moderation Policy prohibits automated scraping and data mining, and robots.txt bars
 * /search and /api. This helper never fetches Bandcamp web pages or APIs; it only builds external links that open
 * when the listener taps a button.
 */
object BandcampRecs {
    private val SLUG_NON_WORD = Regex("[^a-z0-9]+")
    private val DISCOVER_SLUG_ALIASES = mapOf(
        "soul & r&b" to "r-b-soul",
        "r&b" to "r-b-soul",
        "rnb" to "r-b-soul",
        "film & stage" to "soundtrack",
    )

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

    /** The genres to offer on Bandcamp: the listener's [own], most played first, and at least two even when they play only one. */
    fun topGenres(own: List<String>, nearby: List<String>, max: Int = 4, min: Int = 2): List<String> {
        val out = LinkedHashMap<String, String>()
        fun add(g: String) { if (discoverGenreUrl(g) != null) out.putIfAbsent(tagSlug(g), g) }
        own.forEach { if (out.size < max) add(it) }
        nearby.forEach { if (out.size < min) add(it) }
        return out.values.toList()
    }

    /** User-initiated Bandcamp search URL for the Bandcamp app or browser. Never fetched automatically. */
    fun searchUrl(query: String): String =
        "https://bandcamp.com/search?q=" + URLEncoder.encode(query.trim(), "UTF-8")
}
