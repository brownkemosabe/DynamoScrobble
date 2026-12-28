package io.github.brownkemosabe.dynamoscrobble

import java.text.Normalizer
import java.util.Locale

object TrackNormalizer {

    private val PLACEHOLDER_ARTIST = Regex(
        "^(?:<\\s*unknown\\s*>|\\[\\s*unknown\\s*\\]|\\(\\s*unknown\\s*\\)|unknown(?:\\s+artists?)?|artist\\s+unknown|no\\s+artist|<\\s*no\\s+artist\\s*>|" +
            "various(?:\\s+artists?)?|va|n/?a|none|null|untitled|-+|\\?+)$",
        RegexOption.IGNORE_CASE,
    )

    /**
     * True for names a player writes when a file has no artist tag ("Unknown artist", "<unknown>", "Various Artists"). They are
     * not people or bands, so they must never be picked, recommended from or shown as a favourite.
     */
    fun isPlaceholderArtist(raw: String?): Boolean = raw == null || raw.isBlank() || PLACEHOLDER_ARTIST.matches(raw.trim())

    private val EDITION_SUFFIX = Regex(
        "\\s*[\\(\\[]\\s*(remaster(?:ed)?(?:\\s+\\d{4})?|\\d{4}\\s+remaster(?:ed)?|deluxe(?:\\s+edition)?|expanded(?:\\s+edition)?|special\\s+edition|explicit|clean|single|apple\\s+music\\s+edition|bonus\\s+track(?:s)?|mono|stereo|from\\s+\"[^\"]+\")\\s*[\\)\\]]",
        RegexOption.IGNORE_CASE,
    )
    private val DASH_REMASTER = Regex(
        "\\s+[-–—]\\s*(?:\\d{4}\\s+)?(?:remaster(?:ed)?|radio\\s+edit|single\\s+version|album\\s+version|mono|stereo).*$",
        RegexOption.IGNORE_CASE,
    )
    private val FEAT_SUFFIX = Regex(
        "(?:\\s*[\\(\\[]\\s*(?:feat\\.?|ft\\.?|featuring|with)\\s+[^\\)\\]]+[\\)\\]]?|\\s+(?:feat\\.?|ft\\.?|featuring)\\s+.+$)",
        RegexOption.IGNORE_CASE,
    )
    private val NON_ALNUM = Regex("[^\\p{L}\\p{Nd}\\s]")
    private val MULTI_SPACE = Regex("\\s+")

    /**
     * Most names are plain letters, digits and simple punctuation that none of the rules below touch. Those need one pass over
     * the characters and no regular expressions. Null means the full rules must decide.
     */
    private fun plain(raw: String): String? {
        val out = StringBuilder(raw.length)
        for (i in raw.indices) {
            val c = raw[i]
            when {
                c in 'a'..'z' || c in '0'..'9' -> out.append(c)
                c in 'A'..'Z' -> out.append(c + 32)
                // Brackets and dashes can start an edition or guest note; anything beyond plain ASCII needs Unicode rules.
                c !in ' '..'~' || c == '(' || c == '[' || c == '-' -> return null
                out.isNotEmpty() && out[out.length - 1] != ' ' -> out.append(' ')
            }
        }
        if (out.isNotEmpty() && out[out.length - 1] == ' ') out.setLength(out.length - 1)
        return if (out.startsWith("feat") || out.startsWith("ft") || out.contains(" feat") || out.contains(" ft")) null else out.toString()
    }

    /** What makes two album titles the same record. A title made only of symbols, such as "\u00f7", stands for itself. */
    fun albumKey(raw: String): String = normalizeTitle(raw).ifEmpty { raw.trim().lowercase(Locale.US) }

    fun normalizeTitle(raw: String): String = plain(raw) ?: normalizeTitleFully(raw)

    internal fun normalizeTitleFully(raw: String): String {
        var s = Normalizer.normalize(raw.trim(), Normalizer.Form.NFKC)
        s = EDITION_SUFFIX.replace(s, "")
        s = DASH_REMASTER.replace(s, "")
        s = FEAT_SUFFIX.replace(s, "")
        s = NON_ALNUM.replace(s, " ")
        return MULTI_SPACE.replace(s, " ").trim().lowercase(Locale.US)
    }

    fun normalizeArtist(raw: String): String {
        var s = Normalizer.normalize(raw.trim(), Normalizer.Form.NFKC)
        s = FEAT_SUFFIX.replace(s, "")
        s = s.replace(Regex("^the\\s+", RegexOption.IGNORE_CASE), "")
        s = NON_ALNUM.replace(s, " ")
        return MULTI_SPACE.replace(s, " ").trim().lowercase(Locale.US)
    }

    fun primaryArtist(raw: String): String {
        var s = FEAT_SUFFIX.replace(raw.trim(), "").trim()
        // Split only on explicit semicolon multi-artist delimiters so "Simon & Garfunkel" stays intact
        val semiSplit = s.split(Regex("\\s*;\\s*"))
        if (semiSplit.size > 1 && semiSplit[0].length >= 2) {
            s = semiSplit[0].trim()
        }
        return s
    }

    fun cleanAppleMusicAlbum(rawAlbum: String): String {
        return rawAlbum.trim()
            .replace(Regex("\\s*-\\s*Single$", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s*-\\s*EP$", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s*\\(Apple Music Edition\\)$", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    fun buildKey(artist: String, title: String): String =
        "${normalizeArtist(artist)}|${normalizeTitle(title)}"
}
