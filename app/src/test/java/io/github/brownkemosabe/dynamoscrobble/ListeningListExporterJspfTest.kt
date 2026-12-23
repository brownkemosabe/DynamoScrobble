package io.github.brownkemosabe.dynamoscrobble

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class ListeningListExporterJspfTest {

    private val validMbid = "6f5c1a2b-3d4e-4f60-8a9b-0c1d2e3f4a5b"

    private fun item(
        id: Long = 1L,
        artist: String = "Artist",
        title: String = "Title",
        album: String = "Album",
        sourceHint: String = "",
        mbid: String = validMbid,
        spotifyUri: String = "",
        addedAt: Long = 1_700_000_000L,
        notes: String = "",
    ) = ListeningListItem(
        id = id,
        artist = artist,
        title = title,
        album = album,
        sourceHint = sourceHint,
        recordingMbid = mbid,
        spotifyUri = spotifyUri,
        addedAt = addedAt,
        notes = notes,
    )

    private fun export(items: List<ListeningListItem>, creator: String = "Karan") =
        ListeningListExporter.toJspf(items, creator, Instant.parse("2026-12-18T10:15:30Z"))

    @Test
    fun writesTheExpectedSchema() {
        val result = export(listOf(item(notes = "a note", spotifyUri = "spotify:track:abc", sourceHint = "Poweramp")))
        assertEquals(1, result.included)
        assertEquals(0, result.omitted)

        val playlist = JSONObject(result.json).getJSONObject("playlist")
        assertEquals("DynamoScrobble Listening List", playlist.getString("title"))
        assertEquals("Karan", playlist.getString("creator"))
        assertEquals("2026-12-18T10:15:30Z", playlist.getString("date"))

        val playlistExt = playlist.getJSONObject("extension")
            .getJSONObject("https://musicbrainz.org/doc/jspf#playlist")
        assertFalse(playlistExt.getBoolean("public"))
        assertEquals("Karan", playlistExt.getString("creator"))

        val track = playlist.getJSONArray("track").getJSONObject(0)
        assertEquals("Title", track.getString("title"))
        assertEquals("Artist", track.getString("creator"))
        assertEquals("Album", track.getString("album"))
        val identifiers = track.getJSONArray("identifier")
        assertEquals(1, identifiers.length())
        assertEquals("https://musicbrainz.org/recording/$validMbid", identifiers.getString(0))

        val trackExt = track.getJSONObject("extension")
            .getJSONObject("https://musicbrainz.org/doc/jspf#track")
        assertEquals("2023-11-14T22:13:20Z", trackExt.getString("added_at"))
        assertEquals("Karan", trackExt.getString("added_by"))
        val meta = trackExt.getJSONObject("additional_metadata")
        assertEquals("a note", meta.getString("notes"))
        assertEquals("spotify:track:abc", meta.getString("spotify_uri"))
        assertEquals("Poweramp", meta.getString("source_hint"))
    }

    @Test
    fun filtersInvalidUuidsAndBlankTitlesAndCountsThem() {
        val result = export(
            listOf(
                item(id = 1, title = "Good"),
                item(id = 2, title = "Bad mbid", mbid = "not-a-uuid"),
                item(id = 3, title = "   "),
                item(id = 4, title = "Good too", mbid = validMbid.uppercase()),
            )
        )
        assertEquals(2, result.included)
        assertEquals(2, result.omitted)
        val tracks = JSONObject(result.json).getJSONObject("playlist").getJSONArray("track")
        assertEquals(2, tracks.length())
        assertEquals("Good", tracks.getJSONObject(0).getString("title"))
        // A valid UUID in upper case is normalised, never emitted as-is.
        assertEquals(
            "https://musicbrainz.org/recording/$validMbid",
            tracks.getJSONObject(1).getJSONArray("identifier").getString(0),
        )
    }

    @Test
    fun preservesInputOrder() {
        val result = export(listOf(item(title = "First"), item(title = "Second"), item(title = "Third")))
        val tracks = JSONObject(result.json).getJSONObject("playlist").getJSONArray("track")
        assertEquals("First", tracks.getJSONObject(0).getString("title"))
        assertEquals("Second", tracks.getJSONObject(1).getString("title"))
        assertEquals("Third", tracks.getJSONObject(2).getString("title"))
    }

    @Test
    fun escapesQuotesNewlinesAndUnicode() {
        val tricky = "He said \"hi\"\nline two \\ ünïcode"
        val result = export(listOf(item(title = tricky)))
        val track = JSONObject(result.json).getJSONObject("playlist").getJSONArray("track").getJSONObject(0)
        assertEquals(tricky, track.getString("title"))
    }

    @Test
    fun blankOptionalFieldsAreLeftOut() {
        val result = export(listOf(item(album = "", notes = "", spotifyUri = "", sourceHint = "", addedAt = 0L)))
        val track = JSONObject(result.json).getJSONObject("playlist").getJSONArray("track").getJSONObject(0)
        assertFalse(track.has("album"))
        val trackExt = track.getJSONObject("extension")
            .getJSONObject("https://musicbrainz.org/doc/jspf#track")
        assertFalse(trackExt.has("added_at"))
        assertFalse(trackExt.has("additional_metadata"))
    }

    @Test
    fun emptyListIsValidJsonWithNoTracks() {
        val result = export(emptyList())
        assertEquals(0, result.included)
        assertEquals(0, result.omitted)
        val playlist = JSONObject(result.json).getJSONObject("playlist")
        assertEquals(0, playlist.getJSONArray("track").length())
        assertTrue(playlist.has("extension"))
    }
}
