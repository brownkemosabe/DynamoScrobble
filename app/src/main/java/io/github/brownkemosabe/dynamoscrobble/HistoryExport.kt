package io.github.brownkemosabe.dynamoscrobble

import org.json.JSONObject
import java.io.Writer

/** Writes every stored play to a file the listener keeps. One play per line, so a history of any size needs little memory. */
object HistoryExport {
    /** ListenBrainz listen format, one JSON object per line. This app can read it back in. */
    fun jsonLine(r: HistoryListenRow): String {
        val info = JSONObject().put("submission_client", "DynamoScrobble").put("dynamo_source", r.source)
        if (r.loved) info.put("dynamo_loved", true)
        if (r.durationMs > 0L) info.put("duration_ms", r.durationMs)
        if (r.recordingMbid.isNotBlank()) info.put("recording_mbid", r.recordingMbid)
        if (r.releaseMbid.isNotBlank()) info.put("release_mbid", r.releaseMbid)
        if (r.spotifyUri.isNotBlank()) info.put("spotify_uri", r.spotifyUri)
        val meta = JSONObject().put("artist_name", r.artist).put("track_name", r.title)
        if (r.album.isNotBlank()) meta.put("release_name", r.album)
        return JSONObject().put("listened_at", r.listenedAt).put("track_metadata", meta.put("additional_info", info)).toString()
    }

    const val CSV_HEADER = "listened_at,played_at_utc,artist,title,album,player,duration_ms,recording_mbid,release_mbid,spotify_uri,loved"

    fun csvLine(r: HistoryListenRow): String = listOf(
        r.listenedAt.toString(), java.time.Instant.ofEpochSecond(r.listenedAt).toString(), r.artist, r.title, r.album,
        TrendsCalculator.formatPlayerDisplay(r.source, r.spotifyUri), r.durationMs.toString(), r.recordingMbid, r.releaseMbid, r.spotifyUri, r.loved.toString(),
    ).joinToString(",") { v -> if (v.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"" + v.replace("\"", "\"\"") + "\"" else v }

    fun write(rows: Sequence<HistoryListenRow>, out: Writer, csv: Boolean): Int {
        var n = 0
        if (csv) out.append(CSV_HEADER).append("\r\n")
        for (r in rows) { out.append(if (csv) csvLine(r) else jsonLine(r)).append(if (csv) "\r\n" else "\n"); n++ }
        out.flush()
        return n
    }
}
