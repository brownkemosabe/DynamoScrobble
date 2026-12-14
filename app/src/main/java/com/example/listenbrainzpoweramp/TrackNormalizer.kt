package com.example.listenbrainzpoweramp

import java.text.Normalizer
import java.util.Locale

object TrackNormalizer {

    private val EDITION_SUFFIX = Regex(
        "\\s*[\\(\\[]\\s*(remaster(?:ed)?(?:\\s+\\d{4})?|\\d{4}\\s+remaster(?:ed)?|deluxe(?:\\s+edition)?|expanded(?:\\s+edition)?|special\\s+edition|explicit|clean|single|apple\\s+music\\s+edition|bonus\\s+track(?:s)?|mono|stereo|from\\s+\"[^\"]+\")\\s*[\\)\\]]",
        RegexOption.IGNORE_CASE,
    )
    private val DASH_REMASTER = Regex(
        "\\s+[-–—]\\s*(?:\\d{4}\\s+)?(?:remaster(?:ed)?|radio\\s+edit|single\\s+version|album\\s+version|mono|stereo).*$",
        RegexOption.IGNORE_CASE,
    )
    private val FEAT_SUFFIX = Regex(
        "\\s*[\\(\\[]?(?:feat\\.?|ft\\.?|featuring|with)\\s+[^\\)\\]]+[\\)\\]]?",
        RegexOption.IGNORE_CASE,
    )
    private val NON_ALNUM = Regex("[^\\p{L}\\p{Nd}\\s]")
    private val MULTI_SPACE = Regex("\\s+")

    fun normalizeTitle(raw: String): String {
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
        s = s.removePrefix("The ").removePrefix("the ")
        s = NON_ALNUM.replace(s, " ")
        return MULTI_SPACE.replace(s, " ").trim().lowercase(Locale.US)
    }

    fun primaryArtist(raw: String): String {
        var s = FEAT_SUFFIX.replace(raw.trim(), "").trim()
        // Split on explicit multi-artist delimiters when not part of known band names
        val commaSplit = s.split(Regex("\\s*;\\s*|\\s*&\\s*"))
        if (commaSplit.size > 1 && commaSplit[0].length >= 2) {
            s = commaSplit[0].trim()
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
