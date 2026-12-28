package io.github.brownkemosabe.dynamoscrobble

import android.content.Context
import android.net.Uri
import android.util.JsonReader
import android.util.JsonToken
import java.io.InputStream
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipInputStream

data class SpotifyImportStats(
    val filesScanned: Int,
    val parsedRows: Int,
    val insertedRows: Int,
    val skippedShortOrPodcast: Int,
    val followedArtistsSeeded: Int = 0,
)

object SpotifyImportParser {

    private val ISO_FORMATS = listOf(
        "yyyy-MM-dd'T'HH:mm:ss'Z'",
        "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
        "yyyy-MM-dd HH:mm",
    )

    fun importFromUri(
        context: Context,
        uri: Uri,
        db: DynamoDbHelper,
        onProgress: (String) -> Unit = {},
    ): SpotifyImportStats {
        val name = uri.lastPathSegment.orEmpty().lowercase(Locale.US)
        val isZip = name.endsWith(".zip") ||
            context.contentResolver.getType(uri)?.contains("zip", ignoreCase = true) == true

        var filesScanned = 0
        var parsedTotal = 0
        var insertedTotal = 0
        var skippedTotal = 0
        var followedTotal = 0

        context.contentResolver.openInputStream(uri)?.use { raw ->
            if (isZip) {
                ZipInputStream(raw.buffered()).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        val ename = entry.name.lowercase(Locale.US)
                        if (!entry.isDirectory && ename.endsWith(".json")) {
                            when {
                                ename.contains("streaming_history_audio") ||
                                    ename.contains("endsong") ||
                                    ename.contains("streaminghistory_music") -> {
                                    filesScanned += 1
                                    onProgress("Reading ${entry.name.substringAfterLast('/')}...")
                                    val (p, ins, skip) = parseJsonStream(zis, db)
                                    parsedTotal += p
                                    insertedTotal += ins
                                    skippedTotal += skip
                                }
                                ename.contains("follow") || ename.contains("yourlibrary") -> {
                                    filesScanned += 1
                                    onProgress("Seeding followed artists from ${entry.name.substringAfterLast('/')}...")
                                    val rawBytes = zis.readBytes()
                                    followedTotal += CatalogSeedRepository.importSpotifyFollowStream(
                                        rawBytes.inputStream(), db
                                    )
                                }
                            }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            } else {
                filesScanned = 1
                val rawBytes = raw.readBytes()
                val textHead = rawBytes.decodeToString(0, minOf(rawBytes.size, 256), false).trimStart()
                if (name.contains("follow") || name.contains("library") || textHead.startsWith("{")) {
                    onProgress("Seeding followed Spotify artists...")
                    followedTotal = CatalogSeedRepository.importSpotifyFollowStream(rawBytes.inputStream(), db)
                } else {
                    onProgress("Reading JSON history...")
                    val (p, ins, skip) = parseJsonStream(rawBytes.inputStream(), db)
                    parsedTotal += p
                    insertedTotal += ins
                    skippedTotal += skip
                }
            }
        }

        return SpotifyImportStats(filesScanned, parsedTotal, insertedTotal, skippedTotal, followedTotal)
    }

    /**
     * Streams a Spotify JSON array using JsonReader (<5 MB RAM even on 50 MB files).
     */
    fun parseJsonStream(input: InputStream, db: DynamoDbHelper): Triple<Int, Int, Int> {
        val reader = JsonReader(InputStreamReader(input, Charsets.UTF_8))
        var parsed = 0
        var inserted = 0
        var skipped = 0
        val batch = ArrayList<HistoryListenRow>(500)

        runCatching {
            reader.beginArray()
            while (reader.hasNext()) {
                if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                    reader.skipValue()
                    skipped += 1
                    continue
                }
                val row = runCatching { readSingleObject(reader) }.getOrNull()
                if (row == null) {
                    skipped += 1
                } else {
                    parsed += 1
                    batch.add(row)
                    if (batch.size >= 500) {
                        inserted += db.insertHistoryBatch(batch, dedupWindowSec = 120L, endStamped = true)
                        batch.clear()
                    }
                }
            }
            reader.endArray()
        }
        if (batch.isNotEmpty()) {
            inserted += db.insertHistoryBatch(batch, dedupWindowSec = 120L, endStamped = true)
        }
        return Triple(parsed, inserted, skipped)
    }

    private fun readSingleObject(reader: JsonReader): HistoryListenRow? {
        var tsStr = ""
        var endTimeStr = ""
        var msPlayed = 0L
        var offlineTs = 0L
        var trackName = ""
        var artistName = ""
        var albumName = ""
        var spotifyUri = ""
        var episodeName = ""
        var audiobookTitle = ""
        var incognito = false
        var skippedFlag = false

        reader.beginObject()
        while (reader.hasNext()) {
            val key = reader.nextName()
            if (reader.peek() == JsonToken.NULL) {
                reader.nextNull()
                continue
            }
            // Type-tolerant reads keep the reader aligned even when a field has an unexpected type.
            fun str(): String = when (reader.peek()) {
                JsonToken.STRING, JsonToken.NUMBER -> TextFix.fixMojibake(reader.nextString())
                else -> { reader.skipValue(); "" }
            }
            fun lng(): Long = when (reader.peek()) {
                JsonToken.NUMBER, JsonToken.STRING -> reader.nextString().toDoubleOrNull()?.toLong() ?: 0L
                else -> { reader.skipValue(); 0L }
            }
            fun bool(): Boolean = when (reader.peek()) {
                JsonToken.BOOLEAN -> reader.nextBoolean()
                else -> { reader.skipValue(); false }
            }
            when (key) {
                "ts" -> tsStr = str()
                "endTime" -> endTimeStr = str()
                "ms_played", "msPlayed" -> msPlayed = lng()
                "offline_timestamp" -> offlineTs = lng()
                "master_metadata_track_name", "trackName" -> trackName = str()
                "master_metadata_album_artist_name", "artistName" -> artistName = str()
                "master_metadata_album_album_name" -> albumName = str()
                "spotify_track_uri" -> spotifyUri = str()
                "episode_name" -> episodeName = str()
                "audiobook_title" -> audiobookTitle = str()
                "incognito_mode" -> incognito = bool()
                "skipped" -> skippedFlag = bool()
                else -> reader.skipValue()
            }
        }
        reader.endObject()

        if (incognito || episodeName.isNotBlank() || audiobookTitle.isNotBlank()) return null
        if (artistName.isBlank() || trackName.isBlank()) return null
        if (msPlayed < 30_000L) return null
        if (skippedFlag && msPlayed < 45_000L) return null

        val startTs = computeStartTimestamp(tsStr, endTimeStr, offlineTs, msPlayed)
        if (startTs <= 0L) return null

        return HistoryListenRow(
            id = 0L,
            source = "Spotify",
            artist = artistName.trim(),
            title = trackName.trim(),
            album = albumName.trim(),
            normArtist = TrackNormalizer.normalizeArtist(artistName),
            normTitle = TrackNormalizer.normalizeTitle(trackName),
            durationMs = msPlayed,
            listenedAt = startTs,
            recordingMbid = "",
            releaseMbid = "",
            spotifyUri = spotifyUri.trim(),
            genres = emptyList(),
            pillar = "",
            theme = "",
            loved = false,
        )
    }

    internal fun computeStartTimestamp(
        tsStr: String,
        endTimeStr: String,
        offlineTs: Long,
        msPlayed: Long,
    ): Long {
        if (offlineTs > 0L) {
            return if (offlineTs > 10_000_000_000L) offlineTs / 1000L else offlineTs
        }
        val raw = tsStr.ifBlank { endTimeStr }
        if (raw.isBlank()) return 0L
        val endSec = parseUtcEpochSec(raw)
        if (endSec <= 0L) return 0L
        return (endSec - (msPlayed / 1000L)).coerceAtLeast(1L)
    }

    private fun parseUtcEpochSec(raw: String): Long {
        runCatching { return java.time.Instant.parse(raw).epochSecond }
        runCatching { return java.time.OffsetDateTime.parse(raw).toEpochSecond() }
        for (pattern in ISO_FORMATS) {
            runCatching {
                val sdf = SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }
                val d = sdf.parse(raw)
                if (d != null) return d.time / 1000L
            }
        }
        return 0L
    }
}
