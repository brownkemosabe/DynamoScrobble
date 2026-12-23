package io.github.brownkemosabe.dynamoscrobble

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
    // Built once: these run for every card and every history row.
    private val TAGS = Regex("</?(?:b|i|u|em|strong|br|p|a|span|div|ul|ol|li|small|sup|sub)(?:\\s[^>]{0,60})?/?>", RegexOption.IGNORE_CASE)
    private val INVISIBLE = Regex("[\u200B\u200E\u200F\u2060\uFEFF\u00AD]")
    private val CONTROL = Regex("[\\p{Cc}&&[^\n\t]]")
    private val SPACES = Regex("[ \t]{2,}")
    private val LINE_BREAK = Regex("\\s*\n\\s*")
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
        s = s.replace(TAGS, " ")
        s = s.replace("\uFFFD", "")
            .replace(INVISIBLE, "")
            .replace(CONTROL, "")
            .replace('\u00A0', ' ')
        s = s.replace(SPACES, " ")
        return s.trim()
    }

    /** Single-line variant for titles, artists and chips. */
    fun line(raw: String?): String = clean(raw).replace(LINE_BREAK, " ")

    /** Characters a UTF-8 continuation byte turns into when it is read as Windows-1252. */
    private const val CONT = "[\u0080-\u00BF\u0152\u0153\u0160\u0161\u0178\u017D\u017E\u0192\u02C6\u02DC\u2013\u2014\u2018-\u201E\u2020-\u2022\u2026\u2030\u2039\u203A\u20AC\u2122]"

    /** Greek, Cyrillic, Arabic, Indic, Chinese, Japanese, Korean and emoji: two such groups in a row never happen in real text. */
    private val OTHER_SCRIPTS = Regex("(?:[\u00C4-\u00DF]$CONT|[\u00E0-\u00EF]$CONT{2}|\u00F0$CONT{3}){2,}|^(?:[\u00E0-\u00EF]$CONT{2}|\u00F0$CONT{3})$|\u00F0[\u0178\u009F]$CONT{2}")

    /** One garbled group inside otherwise good text. Only continuation characters that are not normal punctuation count. */
    private val GROUP = Regex("[\u00C2\u00C3\u00C5][\u0080-\u00A8\u00AA-\u00BA\u00BC-\u00BF\u00A9\u0152\u0153\u0160\u0161\u0178\u017D\u017E\u0192\u02C6]|\u00E2\u20AC$CONT")

    /** "BLÅ…", "CAFÉ”": a word in capitals that ends in an accented capital and a closing mark is real text. */
    private val CAPS_ENDING = Regex("[^\\p{Ll}\u00C2\u00C3\u00C5\u00E2]*\\p{Lu}[\u00C2\u00C3\u00C5][\u2013\u2014\u2018-\u201E\u2026\u203A][^\\p{Ll}\u00C2\u00C3\u00C5\u00E2]*")

    private fun suspicious(s: String) = MOJIBAKE_HINT.containsMatchIn(s) || OTHER_SCRIPTS.containsMatchIn(s)

    /**
     * Re-decode Latin-1 / Windows-1252 text that is really UTF-8. Up to two passes (double-encoded). When only part of the
     * text is garbled ("CafÃ© • Björk") just that part is repaired. Plain ASCII returns at once, so whole histories can go through.
     */
    fun fixMojibake(input: String): String {
        if (input.none { it.code >= 0x80 }) return input
        var s = input
        repeat(2) {
            if (!suspicious(s) || CAPS_ENDING.matches(s)) return s
            val fixed = redecode(s) ?: GROUP.replace(s) { m -> redecode(m.value) ?: m.value }
            if (fixed == s) return s
            s = fixed
        }
        return s
    }

    /** True when text still looks garbled. Used by tests and by the check of everything on screen. */
    fun looksGarbled(s: String): Boolean = '\uFFFD' in s || fixMojibake(s) != s

    /** Bytes of a file the listener picked: UTF-8 or UTF-16 with a mark, strict UTF-8, otherwise Windows-1252 as older programs write. */
    fun decodeBytes(b: ByteArray): String {
        fun at(i: Int) = if (i < b.size) b[i].toInt() and 0xFF else -1
        return when {
            at(0) == 0xEF && at(1) == 0xBB && at(2) == 0xBF -> String(b, 3, b.size - 3, Charsets.UTF_8)
            at(0) == 0xFF && at(1) == 0xFE -> String(b, 2, b.size - 2, Charsets.UTF_16LE)
            at(0) == 0xFE && at(1) == 0xFF -> String(b, 2, b.size - 2, Charsets.UTF_16BE)
            else -> try {
                Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(b)).toString()
            } catch (_: CharacterCodingException) { String(b, charset("windows-1252")) }
        }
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

/** Repairs garbled names on the way into and out of the history, and rebuilds the matching keys when something changed. */
internal fun HistoryListenRow.repaired(): HistoryListenRow {
    val a = TextFix.fixMojibake(artist); val t = TextFix.fixMojibake(title); val b = TextFix.fixMojibake(album)
    if (a == artist && t == title && b == album) return this
    return copy(artist = a, title = t, album = b, normArtist = TrackNormalizer.normalizeArtist(a), normTitle = TrackNormalizer.normalizeTitle(t))
}
