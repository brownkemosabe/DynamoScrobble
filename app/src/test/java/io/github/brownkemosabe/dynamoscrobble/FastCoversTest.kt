package io.github.brownkemosabe.dynamoscrobble

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class FastCoversTest {
    private fun f(title: String, about: String) = FastCovers.Companion.Found(title, about, "https://x/$title")
    private fun pick(artist: String, album: String, vararg p: FastCovers.Companion.Found) = FastCovers.pickPage(p.toList(), FastCovers.Page(artist, album))

    @Test fun aCoverIsTakenOnlyFromTheRightArtistsAlbum() {
        val blue = arrayOf(f("Blue", "Colour between violet and cyan"), f("Blue (Joni Mitchell album)", "1971 studio album by Joni Mitchell"), f("Blue (LeAnn Rimes album)", "1996 studio album by LeAnn Rimes"))
        assertEquals("https://x/Blue (Joni Mitchell album)", pick("Joni Mitchell", "Blue", *blue))
        assertEquals("https://x/Blue (Joni Mitchell album)", pick("Joni Mitchell", "Blue (2021 Remaster)", *blue))
        assertNull(pick("Eiffel 65", "Blue", *blue)); assertNull(pick("Mitchell Duo", "Blue", *blue))
        assertNull(pick("Can", "Soundtracks", f("Soundtracks", "1970 album by Candi Staton")))
        assertNull(pick("Weezer", "Weezer", f("Weezer (Green Album)", "2001 studio album by Someone Else")))
        assertNotNull(pick("Fela Kuti", "Zombie", f("Zombie (album)", "1977 album by Fela Kuti and Africa 70")))
        assertNull(pick("The Cranberries", "Zombie", f("Zombie", "Undead creature"), f("Zombie (album)", "1977 album by Fela Kuti")))
        val red = arrayOf(f("Red (Taylor Swift album)", "2012 studio album by Taylor Swift"), f("Red (Taylor's Version)", "2021 re-recorded album by Taylor Swift"))
        assertEquals("https://x/Red (Taylor Swift album)", pick("Taylor Swift", "Red", *red)); assertEquals("https://x/Red (Taylor's Version)", pick("Taylor Swift", "Red (Taylor's Version)", *red))
        assertNull(pick("Taylor Swift", "Red (Taylor's Version)", red[0])); assertNull(pick("Taylor Swift", "Red", red[1]))
        assertNotEquals(ArtworkRepository.albumCacheKey("Taylor Swift", "Red"), ArtworkRepository.albumCacheKey("Taylor Swift", "Red (Taylor's Version)"))
        assertNull("no name in the description proves nothing", pick("Sade", "Promise", f("Promise (Sade album)", "")))
    }

    @Test fun aPhotoIsOfAMusician() {
        assertNotNull(pick("Sade", "", f("Sade", "Topics referred to by the same term"), f("Sade (singer)", "British singer and songwriter (born 1959)")))
        assertNull(pick("Can", "", f("Can", "Metal container"))); assertNull(pick("Prince", "", f("Prince (album)", "1979 studio album by Prince")))
    }

    @Test fun songsAreMatchedToTheirOwnAnswer() {
        val ask = listOf("A" to "One", "B" to "Two", "C" to "Three").map { JSONObject().put("artist_name", it.first).put("release_name", "").put("track_name", it.second) }
        val id = "6KIS5YIZAyeiFNx1aE1OhY"
        val got = FastCovers.parseTracks("""[{"recording_mbid":null,"artist_name":"C","release_name":"","track_name":"Three","spotify_track_ids":["$id","bad id"]},{"artist_name":"A","release_name":"","track_name":"One","spotify_track_ids":[]}]""", ask)
        assertEquals(listOf(emptyList<String>(), null, listOf(id)), got)
        assertNull(FastCovers.parseTracks("<html>", ask))
        val page = """{"title":"Hang on to Your Love - 2024 Remaster","thumbnail_url":"https://image-cdn-fa.spotifycdn.com/image/a"}"""
        assertNotNull(FastCovers.oEmbedCover(page, "Hang On to Your Love")); assertNull(FastCovers.oEmbedCover(page, "Smooth Operator")); assertNull(FastCovers.oEmbedCover("{}", "x"))
    }

    @Test fun theAlbumOfASongMustBeTheSameSong() {
        val ask = listOf("Sade" to "Rain", "SWV" to "Rain", "X" to "Y").map { FastCovers.Song(it.first, "", it.second, "") }
        fun o(i: Int, a: String, t: String, r: String) = """{"index":$i,"artist_credit_name":"$a","recording_name":"$t","release_name":"$r"}"""
        assertEquals(listOf(null, "Release Some Tension", null), FastCovers.parseAlbums("[${o(1, "SWV", "Rain", "Release Some Tension")},${o(0, "Sade", "Other", "Promise")},${o(2, "X", "Y", "Greatest Hits")},null]", ask))
        assertNull(FastCovers.parseAlbums("{}", ask))
    }

    @Test fun bandcampIsReadOnlyFromTheLinkedAlbumPage() {
        assertEquals("https://some-label.bandcamp.com/album/quiet-one", FastCovers.bandcampPage("""{"url":{"resource":"https:\/\/some-label.bandcamp.com\/album\/quiet-one"}}"""))
        assertNull(FastCovers.bandcampPage("""{"resource":"https://some-label.bandcamp.com/"}""")); assertNull(FastCovers.bandcampPage("""{"resource":"https://bandcamp.com/search?q=x"}"""))
        val html = """<meta property="og:title" content="Quiet One, by Some Label"><meta property="og:image" content="https://f4.bcbits.com/img/a123456_5.jpg">"""
        assertEquals("https://f4.bcbits.com/img/a123456_2.jpg", FastCovers.bandcampCover(html, "Quiet One")); assertNull(FastCovers.bandcampCover(html, "Loud One"))
        assertNull(FastCovers.bandcampCover(html.replace("f4.bcbits.com", "evil.example"), "Quiet One"))
    }

    @Test fun aScreenOfCoversIsOneRequest() = runBlocking {
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val b = CallBatcher<Int, String>(CoroutineScope(Dispatchers.IO), 16) { q -> calls.incrementAndGet(); q.map { if (it == 3) null else "v$it" } }
        val got = (0 until 16).map { async(Dispatchers.IO) { b.ask(it) } }.awaitAll()
        assertTrue("${calls.get()} calls", calls.get() <= 2); assertEquals("v5", got[5].value); assertNull(got[3].value); assertFalse(got[3].failed)
        assertTrue(CallBatcher<Int, String>(CoroutineScope(Dispatchers.IO), 4) { null }.ask(1).failed)
    }

    @Test fun titlesFitOneWikipediaRequest() {
        assertTrue(FastCovers.PAGES * 3 <= 50)
        assertEquals(listOf("Aja", "Aja (album)", "Aja (Steely Dan album)"), FastCovers.titlesFor(FastCovers.Page("Steely Dan", "Aja [Remastered Edition]")))
        assertTrue(FastCovers.titlesFor(FastCovers.Page("A|B", "C#")).isEmpty())
    }
}
