package io.github.brownkemosabe.dynamoscrobble

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** A JSPF playlist plus how many entries were written and how many were left out (invalid MBID or blank title). */
data class JspfExport(val json: String, val included: Int, val omitted: Int)

/**
 * Formats Listening List entries into CSV and JSON schemas compatible with
 * Soundiiz, TuneMyMusic, and Playlist Buddy without manual column remapping,
 * and into JSPF for ListenBrainz playlist import.
 */
object ListeningListExporter {

    /** The JSPF extension namespace for playlist and track extras. */
    private const val JSPF_PLAYLIST_EXT = "https://musicbrainz.org/doc/jspf#playlist"
    private const val JSPF_TRACK_EXT = "https://musicbrainz.org/doc/jspf#track"
    private const val MB_RECORDING_PREFIX = "https://musicbrainz.org/recording/"

    /**
     * Strict lowercase recording UUID. The deployed ListenBrainz import accepts the array identifier form
     * ["https://musicbrainz.org/recording/<uuid>"], so that is the only form written here.
     */
    private val RECORDING_UUID = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

    private val ISO_UTC: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).withZone(ZoneOffset.UTC)

    /**
     * JSPF for the ListenBrainz playlist import endpoint.
     *
     * Entries are kept in list order. An entry is written only when its title is non-blank and its recording MBID is a
     * valid UUID (normalised to lowercase); everything else is counted in [JspfExport.omitted] instead of being
     * dropped silently. [creator] is written as the playlist creator and as each track's added_by.
     * [instant] is the playlist date.
     *
     * The JSON is valid even when nothing qualifies ([JspfExport.included] == 0, empty track array); callers that need
     * a non-empty import must check [JspfExport.included] before saving.
     */
    fun toJspf(items: List<ListeningListItem>, creator: String, instant: Instant): JspfExport {
        val tracks = JSONArray()
        var included = 0
        var omitted = 0
        for (item in items) {
            val title = item.title.trim()
            val mbid = item.recordingMbid.trim().lowercase(Locale.US)
            if (title.isEmpty() || !RECORDING_UUID.matches(mbid)) {
                omitted++
                continue
            }
            val track = JSONObject().apply {
                put("title", title)
                if (item.artist.isNotBlank()) put("creator", item.artist.trim())
                if (item.album.isNotBlank()) put("album", item.album.trim())
                put("identifier", JSONArray().put(MB_RECORDING_PREFIX + mbid))
            }
            val trackExt = JSONObject().apply {
                if (item.addedAt > 0L) put("added_at", ISO_UTC.format(Instant.ofEpochSecond(item.addedAt)))
                put("added_by", creator)
                val meta = JSONObject()
                if (item.notes.isNotBlank()) meta.put("notes", item.notes.trim())
                if (item.spotifyUri.isNotBlank()) meta.put("spotify_uri", item.spotifyUri.trim())
                if (item.sourceHint.isNotBlank()) meta.put("source_hint", item.sourceHint.trim())
                if (meta.length() > 0) put("additional_metadata", meta)
            }
            track.put("extension", JSONObject().put(JSPF_TRACK_EXT, trackExt))
            tracks.put(track)
            included++
        }
        val playlist = JSONObject().apply {
            put("title", "DynamoScrobble Listening List")
            put("creator", creator)
            put("date", ISO_UTC.format(instant.truncatedTo(ChronoUnit.SECONDS)))
            put("extension", JSONObject().put(JSPF_PLAYLIST_EXT, JSONObject().apply {
                put("public", false)
                put("creator", creator)
            }))
            put("track", tracks)
        }
        return JspfExport(JSONObject().put("playlist", playlist).toString(2), included, omitted)
    }

    fun toCsv(items: List<ListeningListItem>): String {
        val sb = StringBuilder()
        sb.append("title,artist,album,timestamp,mbid\n")
        for (item in items) {
            sb.append(csvEscape(item.title)).append(',')
            sb.append(csvEscape(item.artist)).append(',')
            sb.append(csvEscape(item.album)).append(',')
            sb.append(csvEscape(formatIsoUtc(item.addedAt))).append(',')
            sb.append(csvEscape(item.recordingMbid)).append('\n')
        }
        return sb.toString()
    }

    fun toJson(items: List<ListeningListItem>): String {
        val arr = JSONArray()
        for (item in items) {
            val obj = JSONObject()
            obj.put("title", item.title)
            obj.put("artist", item.artist)
            obj.put("album", item.album)
            obj.put("timestamp", formatIsoUtc(item.addedAt))
            obj.put("mbid", item.recordingMbid)
            if (item.spotifyUri.isNotBlank()) {
                obj.put("spotify_uri", item.spotifyUri)
            }
            arr.put(obj)
        }
        return arr.toString(2)
    }

    private fun csvEscape(raw: String): String {
        val s = raw.replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ')
        return if (s.contains(',') || s.contains('"')) {
            "\"" + s.replace("\"", "\"\"") + "\""
        } else {
            s
        }
    }

    private fun formatIsoUtc(epochSec: Long): String {
        if (epochSec <= 0L) return ""
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return fmt.format(Date(epochSec * 1000L))
    }
}
