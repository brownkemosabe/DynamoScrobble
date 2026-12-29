package io.github.brownkemosabe.dynamoscrobble

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.OffsetDateTime
import java.time.LocalDateTime
import java.time.ZoneOffset

data class ImportedListen(
    val artist: String,
    val title: String,
    val album: String,
    val listenedAt: Long, // epoch seconds, UTC
    val recordingMbid: String,
    val spotifyUri: String,
    val durationMs: Long = 0L,
    val releaseMbid: String = "",
    /** Player name, only from a file this app wrote. */
    val source: String = "",
    val loved: Boolean = false,
)

data class ImportParseResult(
    val listens: List<ImportedListen>,
    val skippedNoIdentity: Int,
    val skippedNoTime: Int,
    val skippedBadTime: Int,
    val duplicatesInFile: Int,
    val minTs: Long,
    val maxTs: Long,
    /** Rows past [SelfHostedHistoryParser.MAX_ROWS] that were not read. */
    val truncated: Int = 0,
)

/**
 * Reads a listening-history export from another app: a JSON array, an object wrapping one array
 * ("listens", "data", "history", "items"), JSONL (one object per line) or CSV/TSV with a header row.
 * Pure JVM, never throws: unreadable input gives an empty result. Field names are matched case-insensitively.
 */
object SelfHostedHistoryParser {
    const val MAX_ROWS = 500_000
    private const val MAX_LINE = 100_000

    private val ARTIST = listOf("artist", "artist_name", "artistname", "creator")
    private val TITLE = listOf("title", "track", "track_name", "trackname", "name")
    private val ALBUM = listOf("album", "release_name", "releasename", "album_name")
    private val TIME = listOf("listened_at", "timestamp", "played_at", "playedat", "date", "time")
    private val MBID = listOf("recording_mbid", "recordingmbid", "mbid")
    private val SPOTIFY = listOf("spotify_uri", "spotifyuri")
    private val WRAPPERS = listOf("listens", "data", "history", "items")

    fun parse(text: String, fileName: String = ""): ImportParseResult {
        val rows = try { readRows(text.trimStart('\uFEFF'), fileName) } catch (_: Exception) { emptySequence() }
        return collect(rows)
    }

    /** Reads a file of any size a record at a time: CSV, or one JSON object per line. Null when it is neither. */
    fun parseLines(input: java.io.Reader): ImportParseResult? {
        val reader = java.io.PushbackReader(input, 1)
        var c = reader.read()
        while (c >= 0 && (c.toChar().isWhitespace() || c == 0xFEFF)) c = reader.read()
        if (c < 0 || c == '['.code) return null
        reader.unread(c)
        return if (c == '{'.code) parseJsonLines(reader) else parseCsvStream(reader)
    }

    private fun parseCsvStream(reader: java.io.Reader): ImportParseResult? {
        val records = sequence {
            val sb = StringBuilder(); var q = false
            while (true) {
                val c = reader.read()
                if (c < 0) { if (sb.isNotBlank()) yield(sb.toString()); break }
                val ch = c.toChar()
                if (ch == '"') q = !q
                if ((ch == '\n' || ch == '\r') && !q) { if (sb.isNotBlank()) yield(sb.toString()); sb.setLength(0) }
                else if (sb.length < MAX_LINE) sb.append(ch)
                else throw IllegalStateException("record too long")
            }
        }.iterator()
        return runCatching {
            if (!records.hasNext()) return null
            val first = records.next()
            val delim = if (first.count { it == '\t' } > first.count { it == ',' }) '\t' else ','
            val header = splitFields(first, delim).map { it.trim().lowercase() }
            if (header.size < 3) return null
            collect(records.asSequence().map { l -> val f = splitFields(l, delim); header.indices.associate { i -> header[i] to f.getOrElse(i) { "" } } })
        }.getOrNull()
    }

    private fun parseJsonLines(reader: java.io.Reader): ImportParseResult? {
        val lines = sequence {
            val sb = StringBuilder()
            while (true) {
                val c = reader.read()
                if (c == '\n'.code || c < 0) {
                    if (sb.isNotBlank()) yield(sb.toString().trim().trimStart('\uFEFF'))
                    sb.setLength(0)
                    if (c < 0) break
                } else if (sb.length < MAX_LINE) sb.append(c.toChar())
                else throw IllegalStateException("line too long")
            }
        }
        return runCatching { collect(lines.map { flatten(JSONObject(it)) }) }.getOrNull()
    }

    private fun collect(rows: Sequence<Map<String, String>>): ImportParseResult {
        var noId = 0; var noTime = 0; var badTime = 0; var dups = 0; var truncated = 0
        val seen = HashSet<String>()
        val out = ArrayList<ImportedListen>()
        var minTs = Long.MAX_VALUE; var maxTs = Long.MIN_VALUE
        for (r in rows) {
            if (out.size >= MAX_ROWS) { truncated++; continue }
            val artist = pick(r, ARTIST); val title = pick(r, TITLE)
            if (artist.isBlank() || title.isBlank()) { noId++; continue }
            val rawTime = pick(r, TIME)
            if (rawTime.isBlank()) { noTime++; continue }
            val ts = parseTime(rawTime)
            if (ts == null || ts <= 0L) { badTime++; continue }
            val key = "${artist.lowercase()}|${title.lowercase()}|$ts"
            if (!seen.add(key)) { dups++; continue }
            out.add(ImportedListen(artist, title, pick(r, ALBUM), ts, pick(r, MBID), pick(r, SPOTIFY),
                r["duration_ms"]?.toLongOrNull()?.takeIf { it in 1L..86_400_000L } ?: 0L, r["release_mbid"].orEmpty(), r["dynamo_source"].orEmpty().ifBlank { r["player"].orEmpty() }.take(60), r["dynamo_loved"] == "true" || r["loved"] == "true"))
            if (ts < minTs) minTs = ts
            if (ts > maxTs) maxTs = ts
        }
        return ImportParseResult(out, noId, noTime, badTime, dups, if (out.isEmpty()) 0L else minTs, if (out.isEmpty()) 0L else maxTs, truncated)
    }

    private fun pick(row: Map<String, String>, names: List<String>): String {
        for (n in names) row[n]?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        return ""
    }

    private fun readRows(text: String, fileName: String): Sequence<Map<String, String>> {
        val t = text.trim()
        if (t.isEmpty()) return emptySequence()
        if (t.startsWith("[")) return fromArray(JSONArray(t))
        if (t.startsWith("{")) {
            // JSONL (several objects, one per line) is checked first: org.json would read only the first object of such text.
            val objectLines = t.lineSequence().map { it.trim() }.filter { it.startsWith("{") }.toList()
            if (objectLines.size > 1 && objectLines.all { it.endsWith("}") }) {
                return objectLines.asSequence().mapNotNull { runCatching { flatten(JSONObject(it)) }.getOrNull() }
            }
            val whole = runCatching { JSONObject(t) }.getOrNull()
            if (whole != null) {
                for (w in WRAPPERS) whole.optJSONArray(w)?.let { return fromArray(it) }
                val firstArray = whole.keys().asSequence().mapNotNull { whole.optJSONArray(it) }.firstOrNull()
                if (firstArray != null) return fromArray(firstArray)
                return sequenceOf(flatten(whole))
            }
            return t.lineSequence().map { it.trim() }.filter { it.startsWith("{") }
                .mapNotNull { runCatching { flatten(JSONObject(it)) }.getOrNull() }
        }
        return fromCsv(t).asSequence()
    }

    private fun fromArray(a: JSONArray): Sequence<Map<String, String>> =
        (0 until a.length()).asSequence().mapNotNull { a.optJSONObject(it)?.let(::flatten) }

    /** Lower-cases keys; ListenBrainz-style "track_metadata" / "additional_info" objects are folded in. */
    private fun flatten(o: JSONObject): Map<String, String> {
        val m = HashMap<String, String>()
        fun put(obj: JSONObject) {
            for (k in obj.keys()) {
                val v = obj.opt(k)
                if (v is JSONObject) { if (k == "track_metadata" || k == "additional_info") put(v) }
                else if (v != null && v != JSONObject.NULL) m.putIfAbsent(k.lowercase(), v.toString())
            }
        }
        put(o)
        return m
    }

    private fun fromCsv(t: String): List<Map<String, String>> {
        val lines = splitCsvRecords(t)
        if (lines.size < 2) return emptyList()
        val delim = if (lines[0].count { it == '\t' } > lines[0].count { it == ',' }) '\t' else ','
        val header = splitFields(lines[0], delim).map { it.trim().lowercase() }
        return lines.drop(1).filter { it.isNotBlank() }.map { l ->
            val f = splitFields(l, delim)
            header.indices.associate { i -> header[i] to f.getOrElse(i) { "" } }
        }
    }

    /** Splits on newlines that are not inside double quotes. */
    internal fun records(t: String): List<String> = splitCsvRecords(t)

    private fun splitCsvRecords(t: String): List<String> {
        val out = ArrayList<String>(); val sb = StringBuilder(); var q = false
        for (c in t) {
            if (c == '"') q = !q
            if ((c == '\n' || c == '\r') && !q) { if (sb.isNotEmpty()) { out.add(sb.toString()); sb.setLength(0) } }
            else sb.append(c)
        }
        if (sb.isNotEmpty()) out.add(sb.toString())
        return out
    }

    internal fun splitFields(line: String, delim: Char): List<String> {
        val out = ArrayList<String>(); val sb = StringBuilder(); var q = false; var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                c == '"' && q && i + 1 < line.length && line[i + 1] == '"' -> { sb.append('"'); i++ }
                c == '"' -> q = !q
                c == delim && !q -> { out.add(sb.toString()); sb.setLength(0) }
                else -> sb.append(c)
            }
            i++
        }
        out.add(sb.toString())
        return out
    }

    /** Epoch seconds, epoch milliseconds (13+ digits) or ISO-8601 (with offset, "Z", or none = UTC). Null when unreadable. */
    internal fun parseTime(raw: String): Long? {
        val s = raw.trim()
        val parsed: Long? = if (s.all { it.isDigit() }) {
            val n = s.toLongOrNull() ?: return null
            when {
                s.length >= 19 -> n / 1_000_000_000L // nanoseconds
                s.length >= 16 -> n / 1_000_000L // microseconds
                s.length >= 13 -> n / 1000L // milliseconds
                else -> n
            }
        } else s.toDoubleOrNull()?.let { if (it >= 1e12) (it / 1000.0).toLong() else it.toLong() }
            ?: runCatching { OffsetDateTime.parse(s).toEpochSecond() }.getOrNull()
            ?: runCatching { Instant.parse(s).epochSecond }.getOrNull()
            ?: runCatching { LocalDateTime.parse(s.replace(' ', 'T')).toEpochSecond(ZoneOffset.UTC) }.getOrNull()
        // Only plausible listening times: 1 Jan 2000 up to one day from now. Anything else is a bad time, never stored.
        val now = System.currentTimeMillis() / 1000L
        return parsed?.takeIf { it in 946_684_800L..(now + 86_400L) }
    }
}
