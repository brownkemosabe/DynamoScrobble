package io.github.brownkemosabe.dynamoscrobble

import org.json.JSONObject

/** Gives a recommended track the sleeve of its own record, by id, from ListenBrainz's answer about the recording. */
object PickSleeves {
    /** The 250 px front of the release ListenBrainz files the recording under, or "" when that release has none. */
    fun sleeve(recording: JSONObject?): String {
        val r = recording?.optJSONObject("release") ?: return ""
        val id = r.optLong("caa_id", 0L); val of = r.optString("caa_release_mbid")
        return if (id > 0L && ArtistFiles.isId(of)) "https://coverartarchive.org/release/$of/$id-250.jpg" else ""
    }

    /** Tracks nobody knows anything about keep their place: a missing answer is not a missing sleeve. */
    fun settle(tracks: List<DiscoveryPick>, files: Map<String, JSONObject>): List<DiscoveryPick> {
        val (known, bare) = tracks.map { p ->
            val f = files[p.recordingMbid] ?: return@map p to true
            val url = sleeve(f)
            val genre = if (p.genres.isEmpty()) GenreVocab.fromTags(ArtistFiles.fromRecording(f, p.artist)?.genres.orEmpty()) else ""
            // The record named on the card is the one on the picture.
            val album = if (url.isBlank()) p.album else f.optJSONObject("release")?.optString("name").orEmpty().ifBlank { p.album }
            p.copy(imageUrl = url.ifBlank { p.imageUrl }, album = album, genres = if (genre.isBlank()) p.genres else listOf(genre)) to url.isNotBlank()
        }.partition { it.second }
        return (known + bare).map { it.first }
    }

    /** True for an address found here. It is the surest picture of the record but not the fastest server, so quicker sources go first. */
    fun isSleeve(url: String) = url.startsWith("https://coverartarchive.org/")
}
