package com.example.listenbrainzpoweramp

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * Display-safe text. Fixes the junk characters seen in Discover, History and Now:
 * - mojibake (UTF-8 bytes that were decoded as Windows-1252 / Latin-1, e.g. "CafÃ©" -> "Café")
 * - HTML entities (&amp; &#39; &eacute;) and stray tags from web APIs
 * - Discogs markup ([b], [a=Name]) and orphaned ID tags ([a12345])
 * - replacement chars, zero-width chars, control chars, doubled spaces
 * Never throws. Returns the input unchanged if nothing needs fixing.
 */
object TextFix {
    private val MOJIBAKE_HINT = Regex("[\u00C2\u00C3\u00C5\u00E2][\u0080-\u00BF\u0152\u0153\u0160\u0161\u0178\u017D\u017E\u0192\u02C6\u02DC\u2013\u2014\u2018-\u201E\u2020-\u2022\u2026\u2030\u2039\u203A\u20AC\u2122]")
    private val ENTITY = Regex("&(#x?[0-9a-fA-F]+|[a-zA-Z]+);")
    private val NAMED = mapOf(
        "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ",
        "ndash" to "\u2013", "mdash" to "\u2014", "hellip" to "\u2026", "rsquo" to "\u2019", "lsquo" to "\u2018",
        "rdquo" to "\u201D", "ldquo" to "\u201C", "eacute" to "\u00E9", "egrave" to "\u00E8", "agrave" to "\u00E0",
        "aacute" to "\u00E1", "uuml" to "\u00FC", "ouml" to "\u00F6", "auml" to "\u00E4", "ntilde" to "\u00F1",
        "ccedil" to "\u00E7", "iacute" to "\u00ED", "oacute" to "\u00F3", "uacute" to "\u00FA", "szlig" to "\u00DF",
    )

    fun clean(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        var s: String = raw
        s = fixMojibake(s)
        s = decodeEntities(s)
        // Only real HTML tags; titles like "<Untitled>" must survive.
        s = s.replace(Regex("</?(?:b|i|u|em|strong|br|p|a|span|div|ul|ol|li|small|sup|sub)(?:\\s[^>]{0,60})?/?>", RegexOption.IGNORE_CASE), " ")
        s = s.replace("\uFFFD", "")
            .replace(Regex("[\u200B\u200E\u200F\u2060\uFEFF\u00AD]"), "")
            .replace(Regex("[\\p{Cc}&&[^\n\t]]"), "")
            .replace('\u00A0', ' ')
        s = s.replace(Regex("[ \t]{2,}"), " ")
        return s.trim()
    }

    /** Single-line variant for titles, artists and chips. */
    fun line(raw: String?): String = clean(raw).replace(Regex("\\s*\n\\s*"), " ")

    /** Re-decode Latin-1 / Windows-1252 text that is really UTF-8. Up to two passes (double-encoded). */
    fun fixMojibake(input: String): String {
        var s = input
        repeat(2) {
            if (!MOJIBAKE_HINT.containsMatchIn(s)) return s
            val fixed = redecode(s) ?: return s
            if (fixed == s) return s
            s = fixed
        }
        return s
    }

    private fun redecode(s: String): String? {
        for (cs in listOf(charset("windows-1252"), Charsets.ISO_8859_1)) {
            val bytes = runCatching {
                val enc = cs.newEncoder().onUnmappableCharacter(CodingErrorAction.REPORT).onMalformedInput(CodingErrorAction.REPORT)
                val buf = enc.encode(java.nio.CharBuffer.wrap(s))
                ByteArray(buf.remaining()).also { buf.get(it) }
            }.getOrNull() ?: continue
            try {
                val dec = Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                val out = dec.decode(ByteBuffer.wrap(bytes)).toString()
                if (out.length < s.length) return out
            } catch (_: CharacterCodingException) {
                continue
            }
        }
        return null
    }

    private val ORPHAN = Regex("\\b(?:led|formed|founded|created|managed|produced|fronted) by\\s+(?:in|on|at|was|who)\\b|[\"\u201C],?[\"\u201D]")

    /** Drop sentences that lost a name when markup links were removed ("led by in the swing era", "'s first show", empty quotes). */
    fun dropOrphanSentences(text: String): String {
        val kept = text.split(Regex("(?<=[.!?])\\s+")).filterNot { sent ->
            val t = sent.trimStart()
            ORPHAN.containsMatchIn(sent) || t.startsWith("\u2019s ") || t.startsWith("'s ")
        }
        return if (kept.isEmpty()) text else kept.joinToString(" ")
    }

    fun decodeEntities(s: String): String {
        if (!s.contains('&')) return s
        return ENTITY.replace(s) { m ->
            val body = m.groupValues[1]
            when {
                body.startsWith("#x") || body.startsWith("#X") -> body.drop(2).toIntOrNull(16)?.let { cp(it) } ?: m.value
                body.startsWith("#") -> body.drop(1).toIntOrNull()?.let { cp(it) } ?: m.value
                else -> NAMED[body] ?: NAMED[body.lowercase()]?.let { v -> if (body.first().isUpperCase() && body.drop(1).all { it.isLowerCase() }) v.uppercase() else v } ?: m.value
            }
        }
    }

    private fun cp(code: Int): String? =
        if (code in 1..0x10FFFF && code !in 0xD800..0xDFFF) String(Character.toChars(code)) else null

    private val ABBREVIATIONS = setOf(
        "jr", "sr", "st", "dr", "mr", "mrs", "ms", "vs", "no", "inc", "co", "ltd", "feat", "ft", "prof",
        "gen", "col", "lt", "mt", "vol", "op", "ca", "approx", "dept", "est",
    )

    /** End offsets (exclusive) of every real sentence end in [t]. Skips "Dr.", "St.", "vs.", "No.", initials ("J.") and "..." */
    internal fun sentenceEnds(t: String): List<Int> {
        val out = mutableListOf<Int>()
        var i = 0
        while (i < t.length) {
            val c = t[i]
            if (c == '.' || c == '!' || c == '?') {
                var j = i + 1
                while (j < t.length && t[j] in "\"'\u201D\u2019)]") j++
                val atBoundary = j >= t.length || t[j].isWhitespace()
                var real = atBoundary
                if (real && c == '.') {
                    if (i > 0 && t[i - 1] == '.') real = false
                    val start = t.lastIndexOf(' ', i - 1) + 1
                    val token = t.substring(start, i).trimStart('(', '"', '\u201C', '\'')
                    val lower = token.lowercase(java.util.Locale.US)
                    if (lower in ABBREVIATIONS) real = false
                    if (token.length == 1 && token[0].isLetter() && token[0].isUpperCase()) real = false
                    if (Regex("^(?:[A-Za-z]\\.)+[A-Za-z]$").matches(token)) real = false
                }
                if (real) out.add(j)
                i = j
            } else i++
        }
        return out
    }

    /**
     * Longest run of whole sentences that fits in [maxChars]. Never ends mid-sentence and never adds "...".
     * If even the first sentence is too long, it is kept whole up to 1.5x the limit; past that nothing is returned
     * (the caller then shows no text rather than half a sentence). Text with no sentence punctuation at all and
     * within the limit is returned as is, with a full stop added.
     */
    fun completeSentences(text: String?, maxChars: Int): String {
        val t = line(text)
        if (t.isBlank() || maxChars <= 0) return ""
        val ends = sentenceEnds(t)
        ends.lastOrNull { it <= maxChars }?.let { return t.substring(0, it).trim() }
        if (ends.isEmpty()) {
            return if (t.length <= maxChars) (if (t.last() in ".!?") t else "$t.") else ""
        }
        val first = ends.first()
        return if (first <= maxChars * 3 / 2) t.substring(0, first).trim() else ""
    }

    /**
     * Shorten at a word boundary with an ellipsis. Never cuts mid-word, never returns a dangling "nam".
     */
    fun shorten(text: String, max: Int): String {
        if (text.length <= max) return text
        val cut = text.substring(0, max)
        val sp = cut.lastIndexOf(' ')
        val base = if (sp > max / 2) cut.substring(0, sp) else cut
        return base.trimEnd(' ', ',', ';', ':', '-') + "\u2026"
    }

    /** Drops separators left dangling at either end of a metadata part ("Sharon Jones & The Dap-Kings -" -> "...Dap-Kings"). */
    fun trimSeparators(s: String): String = line(s).trim(' ', '-', '\u2013', '\u2014', '\u2022', ',', ';', ':', '|').trim()

    /** Joins metadata parts with " \u2022 ", skipping blanks and dangling separators. */
    fun joinMeta(vararg parts: String): String = parts.map { trimSeparators(it) }.filter { it.isNotBlank() }.joinToString(" \u2022 ")
}

/** Clean every user-visible string on a pick (mojibake, entities, stray markup). */
fun DiscoveryPick.sanitized(): DiscoveryPick = copy(
    artist = TextFix.line(artist),
    title = TextFix.line(title),
    album = TextFix.line(album),
    reason = PickText.dedupeReason(TextFix.line(reason)),
    genres = genres.map { TextFix.line(it) }.filter { it.isNotBlank() },
    styles = styles.map { TextFix.line(it) }.filter { it.isNotBlank() },
    formatInfo = TextFix.line(formatInfo),
    editorialDetail = TextFix.clean(editorialDetail),
)
