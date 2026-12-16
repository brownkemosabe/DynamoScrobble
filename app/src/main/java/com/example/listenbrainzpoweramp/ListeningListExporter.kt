package com.example.listenbrainzpoweramp

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Formats Listening List entries into CSV and JSON schemas compatible with
 * Soundiiz, TuneMyMusic, and Playlist Buddy without manual column remapping.
 */
object ListeningListExporter {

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
