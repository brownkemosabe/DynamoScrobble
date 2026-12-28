package io.github.brownkemosabe.dynamoscrobble

import org.json.JSONArray
import org.json.JSONObject

/** Trends as it was last drawn, so the page opens with it and not with blanks. It is counted again at once, and says so. */
internal class SavedTrends(val range: Int, val report: TrendsReport, val plays: Int, val newArtists: Int, val groups: Set<String>, val palette: String) {
    companion object {
        const val KEY = "trends.page.v1"

        private fun shares(l: List<CountShare>) = JSONArray().also { a -> l.forEach { a.put(JSONArray().put(it.name).put(it.count).put(it.percent)) } }
        private fun <T> JSONArray?.each(f: (JSONArray) -> T): List<T> = if (this == null) emptyList() else (0 until length()).map { f(getJSONArray(it)) }
        private fun JSONObject.shares(k: String) = optJSONArray(k).each { CountShare(it.getString(0), it.getInt(1), it.getInt(2)) }
        private fun ints(l: List<Int>) = JSONArray().also { a -> l.forEach { a.put(it) } }
        private fun JSONArray.ints() = (0 until length()).map { getInt(it) }

        fun encode(s: SavedTrends): String = s.report.let { r ->
            JSONObject().put("range", s.range).put("plays", s.plays).put("new", s.newArtists).put("palette", s.palette)
                .put("groups", JSONArray(s.groups.toList()))
                .put("total", r.totalListens).put("hours", r.totalHours).put("artists", r.uniqueArtists).put("tracks", r.uniqueTracks)
                .put("pillars", shares(r.pillars)).put("genres", shares(r.genres)).put("styles", shares(r.styles)).put("players", shares(r.players))
                .put("topArtists", shares(r.topArtists)).put("peak", r.peakHour ?: -1).put("byHour", ints(r.hourlyCounts))
                .put("topTracks", JSONArray().also { a -> r.topTracks.forEach { a.put(JSONArray().put(it.artist).put(it.title).put(it.count).put(it.spotifyUri).put(it.recordingMbid).put(it.album)) } })
                .put("topAlbums", JSONArray().also { a -> r.topAlbums.forEach { a.put(JSONArray().put(it.artist).put(it.album).put(it.count).put(it.spotifyUri).put(it.recordingMbid).put(it.releaseMbid)) } })
                .put("days", JSONArray().also { a -> r.dailyCounts.forEach { a.put(JSONArray().put(it.first).put(it.second)) } })
                .put("tagged", r.taggedListens).put("genreCount", r.genreCount).put("playerPlays", r.playerPlays).put("lastPlay", r.lastPlayAt)
                .apply { r.evolution?.let { e -> put("evolution", JSONObject().put("first", e.first.toEpochDay()).put("last", e.last.toEpochDay())
                    .put("rows", JSONArray().also { a -> e.rows.forEach { a.put(JSONArray().put(it.artist).put(ints(it.counts))) } })) } }
                .toString()
        }

        /** Null for anything missing or unreadable: the page then waits for its figures, as on a first run. */
        fun decode(raw: String?): SavedTrends? = runCatching {
            val o = JSONObject(raw!!)
            val r = TrendsReport(o.getInt("total"), o.getDouble("hours"), o.getInt("artists"), o.getInt("tracks"), o.shares("pillars"), emptyList(), o.shares("genres"), o.shares("styles"),
                o.shares("players"), o.shares("topArtists"), o.getJSONArray("topTracks").each { TopTrackSummary(it.getString(0), it.getString(1), it.getInt(2), it.getString(3), it.getString(4), it.getString(5)) },
                o.getInt("peak").takeIf { it >= 0 }, o.getJSONArray("byHour").ints(), null, null, o.getJSONArray("days").each { it.getLong(0) to it.getInt(1) }, o.getInt("tagged"), emptyList(),
                o.getJSONArray("topAlbums").each { TopAlbumSummary(it.getString(0), it.getString(1), it.getInt(2), it.getString(3), it.getString(4), it.getString(5)) })
            r.genreCount = o.getInt("genreCount"); r.playerPlays = o.getInt("playerPlays"); r.lastPlayAt = o.getLong("lastPlay")
            r.evolution = o.optJSONObject("evolution")?.let { e -> ArtistEvolution(java.time.LocalDate.ofEpochDay(e.getLong("first")), java.time.LocalDate.ofEpochDay(e.getLong("last")),
                e.getJSONArray("rows").each { ArtistEvolution.Row(it.getString(0), it.getJSONArray(1).ints()) }) }
            val g = o.getJSONArray("groups")
            SavedTrends(o.getInt("range"), r, o.getInt("plays"), o.getInt("new"), (0 until g.length()).mapTo(HashSet()) { g.getString(it) }, o.getString("palette"))
        }.getOrNull()?.takeIf { it.report.totalListens > 0 }
    }
}
