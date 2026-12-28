package io.github.brownkemosabe.dynamoscrobble

import android.content.Context
import android.net.Uri
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Locale
import java.util.zip.ZipInputStream

object AppleMusicImportParser {

    fun importFromUri(
        context: Context,
        uri: Uri,
        db: DynamoDbHelper,
        onProgress: (String) -> Unit = {},
    ): SpotifyImportStats {
        var filesScanned = 0
        var parsedRows = 0
        var insertedRows = 0
        var skipped = 0

        val mime = context.contentResolver.getType(uri).orEmpty().lowercase(Locale.US)
        val isZip = mime.contains("zip") || uri.toString().lowercase(Locale.US).endsWith(".zip")

        context.contentResolver.openInputStream(uri)?.use { rawIn ->
            if (isZip) {
                ZipInputStream(rawIn).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        val name = entry.name.lowercase(Locale.US)
                        if (!entry.isDirectory && name.endsWith(".csv") &&
                            ("play activity" in name || "listening" in name || "apple" in name)
                        ) {
                            filesScanned += 1
                            onProgress("Reading ${entry.name.substringAfterLast('/')}...")
                            val stats = parseCsvStream(zis, db, onProgress)
                            parsedRows += stats.parsedRows
                            insertedRows += stats.insertedRows
                            skipped += stats.skippedShortOrPodcast
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            } else {
                filesScanned = 1
                onProgress("Reading Apple Music CSV...")
                val stats = parseCsvStream(rawIn, db, onProgress)
                parsedRows += stats.parsedRows
                insertedRows += stats.insertedRows
                skipped += stats.skippedShortOrPodcast
            }
        }
        return SpotifyImportStats(filesScanned, parsedRows, insertedRows, skipped)
    }

    private fun parseCsvStream(
        stream: InputStream,
        db: DynamoDbHelper,
        onProgress: (String) -> Unit,
    ): SpotifyImportStats {
        val reader = BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8))
        val firstLineRaw = readLogicalCsvRow(reader) ?: return SpotifyImportStats(1, 0, 0, 0)
        val headers = parseCsvRow(firstLineRaw.removePrefix("\uFEFF"))
            .map { it.trim().lowercase(Locale.US) }

        fun idx(vararg candidates: String): Int =
            candidates.firstNotNullOfOrNull { cand ->
                headers.indexOfFirst { it == cand }.takeIf { it >= 0 }
            } ?: -1

        val iArtist = idx("artist name", "artist")
        val iContainerArtist = idx("container artist name", "album artist name")
        val iTrack = idx("song name", "content name", "title", "track name")
        val iAlbum = idx("album name", "container name", "album")
        val iTs = idx("event end timestamp", "event start timestamp", "date played", "timestamp")
        val iDur = idx("play duration milliseconds", "media duration in milliseconds", "duration_ms")
        val iEventType = idx("event type")

        if (iTrack < 0 || iTs < 0) return SpotifyImportStats(1, 0, 0, 0)

        val batch = ArrayList<HistoryListenRow>(1_000)
        var parsed = 0
        var inserted = 0
        var skipped = 0

        while (true) {
            val rawRow = readLogicalCsvRow(reader) ?: break
            if (rawRow.isBlank()) continue
            val cols = parseCsvRow(rawRow)
            if (iEventType >= 0) {
                val ev = cols.getOrElse(iEventType) { "" }.trim().uppercase(Locale.US)
                if (ev.isNotEmpty() && ev != "PLAY_END") {
                    skipped += 1
                    continue
                }
            }
            val durMs = if (iDur >= 0) cols.getOrElse(iDur) { "" }.trim().toLongOrNull() ?: 0L else 60_000L
            if (durMs < 30_000L) {
                skipped += 1
                continue
            }
            val track = cols.getOrElse(iTrack) { "" }.trim()
            val artist = cols.getOrElse(iArtist) { "" }.trim().ifBlank {
                if (iContainerArtist >= 0) cols.getOrElse(iContainerArtist) { "" }.trim() else ""
            }
            if (artist.isBlank() || track.isBlank()) {
                skipped += 1
                continue
            }
            val tsSec = parseIsoTimestamp(cols.getOrElse(iTs) { "" }.trim())
            if (tsSec <= 0L) {
                skipped += 1
                continue
            }
            val album = if (iAlbum >= 0) cols.getOrElse(iAlbum) { "" }.trim() else ""
            parsed += 1
            batch.add(
                HistoryListenRow(
                    id = 0L,
                    source = "Apple Music",
                    artist = artist,
                    title = track,
                    album = album,
                    normArtist = TrackNormalizer.normalizeArtist(artist),
                    normTitle = TrackNormalizer.normalizeTitle(track),
                    durationMs = durMs,
                    listenedAt = tsSec,
                    recordingMbid = "",
                    releaseMbid = "",
                    spotifyUri = "",
                    genres = emptyList(),
                    pillar = "",
                    theme = "",
                    loved = false,
                )
            )
            if (batch.size >= 1_000) {
                inserted += db.insertHistoryBatch(batch, dedupWindowSec = 180L, endStamped = true)
                batch.clear()
                onProgress("Imported $parsed Apple Music plays ($inserted new)...")
            }
        }
        if (batch.isNotEmpty()) {
            inserted += db.insertHistoryBatch(batch, dedupWindowSec = 180L, endStamped = true)
        }
        return SpotifyImportStats(1, parsed, inserted, skipped)
    }

    private const val MAX_ROW_CONTINUATION_LINES = 50
    private const val MAX_LOGICAL_ROW_CHARS = 64 * 1024

    private fun parseIsoTimestamp(raw: String): Long {
        runCatching { return Instant.parse(raw).epochSecond }
        runCatching { return java.time.OffsetDateTime.parse(raw).toEpochSecond() }
        runCatching {
            return java.time.LocalDateTime.parse(raw.trim().replace(' ', 'T')).toEpochSecond(java.time.ZoneOffset.UTC)
        }
        return raw.trim().toLongOrNull()?.let { if (it > 10_000_000_000L) it / 1000L else it } ?: 0L
    }

    private fun readLogicalCsvRow(reader: BufferedReader): String? {
        val first = reader.readLine() ?: return null
        val sb = StringBuilder(first)
        var quoteCount = first.count { it == '"' }
        var extraLines = 0
        while (quoteCount % 2 == 1) {
            val next = reader.readLine() ?: break
            sb.append('\n').append(next)
            quoteCount += next.count { it == '"' }
            extraLines += 1
            if (extraLines > MAX_ROW_CONTINUATION_LINES || sb.length > MAX_LOGICAL_ROW_CHARS) {
                // Runaway quote: drop this row rather than swallow the rest of the file.
                return ""
            }
        }
        return sb.toString()
    }

    private fun parseCsvRow(line: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            if (ch == '"') {
                if (inQuotes && i + 1 < line.length && line[i + 1] == '"') {
                    cur.append('"')
                    i += 1
                } else {
                    inQuotes = !inQuotes
                }
            } else if (ch == ',' && !inQuotes) {
                out.add(cur.toString())
                cur.setLength(0)
            } else {
                cur.append(ch)
            }
            i += 1
        }
        out.add(cur.toString())
        return out
    }
}
