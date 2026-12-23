package io.github.brownkemosabe.dynamoscrobble

import org.json.JSONObject

/** The short summary of a public encyclopedia page: only what the page itself says. */
data class PageSummary(val type: String, val title: String, val description: String, val extract: String)

/**
 * Decides whether a looked-up page really is the artist or album asked for, and cuts a description from it.
 * Pure functions: the network call lives in [DailyPicksStore]. When nothing passes, no description is shown.
 */
object DailyEnrichment {
    fun parseSummary(json: String): PageSummary? = runCatching {
        val o = JSONObject(json)
        PageSummary(
            type = o.optString("type"),
            title = o.optString("title"),
            description = o.optString("description"),
            extract = o.optString("extract"),
        )
    }.getOrNull()

    private val GROUP_WORD = Regex("\\b(band|group|duo|trio|quartet|quintet|ensemble|collective|orchestra|supergroup)\\b", RegexOption.IGNORE_CASE)

    private fun baseTitle(t: String) = TrackNormalizer.normalizeArtist(t.replace(Regex("\\s*\\([^)]*\\)\\s*$"), ""))

    fun acceptsArtist(name: String, s: PageSummary): Boolean {
        if (s.type != "standard" || s.extract.isBlank()) return false
        if (baseTitle(s.title) != TrackNormalizer.normalizeArtist(name)) return false
        return MusicRelevance.isMusicPerson(s.description, "") || GROUP_WORD.containsMatchIn(s.description) ||
            (s.description.isBlank() && MusicRelevance.isMusicPerson("", s.extract.take(200)))
    }

    fun acceptsAlbum(artist: String, title: String, s: PageSummary): Boolean {
        if (s.type != "standard" || s.extract.isBlank()) return false
        if (baseTitle(s.title) != TrackNormalizer.normalizeArtist(title)) return false
        val isAlbum = Regex("\\balbum\\b", RegexOption.IGNORE_CASE).containsMatchIn(s.description) ||
            Regex("\\balbum\\b", RegexOption.IGNORE_CASE).containsMatchIn(s.extract.take(160))
        if (!isAlbum) return false
        val primary = TrackNormalizer.primaryArtist(artist).ifBlank { artist }
        val last = primary.trim().split(' ').last()
        return s.extract.contains(primary, ignoreCase = true) || s.description.contains(primary, ignoreCase = true) ||
            (last.length >= 4 && s.extract.contains(last, ignoreCase = true))
    }

    /** The first one or two whole sentences that fit in [maxChars]; never cut mid-sentence. Blank when no whole sentence fits. */
    fun blurbFrom(extract: String, maxChars: Int = 360): String {
        val t = TextFix.line(extract)
        val ends = TextFix.sentenceEnds(t).filter { it <= maxChars }.take(2)
        if (ends.isNotEmpty()) return t.substring(0, ends.last()).trim()
        return TextFix.completeSentences(t, maxChars)
    }

    fun artistTitleCandidates(name: String): List<String> = listOf(name, "$name (musician)", "$name (band)", "$name (singer)")
    fun albumTitleCandidates(artist: String, title: String): List<String> =
        listOf("$title (${TrackNormalizer.primaryArtist(artist).ifBlank { artist }} album)", "$title (album)", title)
}
