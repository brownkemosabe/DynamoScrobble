package io.github.brownkemosabe.dynamoscrobble

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** Singles and soundtracks on Wikipedia. Artist and track names are made up. */
class SingleAndSoundtrackCoverTest {
    private fun f(title: String, about: String, vararg aliases: String) = FastCovers.Companion.Found(title, about, "https://x/$title", aliases.toList())
    private fun single(artist: String, title: String, vararg p: FastCovers.Companion.Found) = FastCovers.pickPage(p.toList(), FastCovers.Page(artist, title, single = true))
    private fun album(artist: String, name: String, vararg p: FastCovers.Companion.Found) = FastCovers.pickPage(p.toList(), FastCovers.Page(artist, name))

    @Test fun aSingleIsAskedForByItsOwnNames() {
        assertEquals(listOf("Paper Moons (Nora Vale song)", "Paper Moons (song)", "Paper Moons"), FastCovers.titlesFor(FastCovers.Page("Nora Vale", "Paper Moons - 2011 Remaster", single = true)))
        assertTrue(FastCovers.titlesFor(FastCovers.Page("A|B", "C#", single = true)).isEmpty())
        assertTrue(FastCovers.titlesFor(FastCovers.Page("Nora Vale", "x".repeat(5_000), single = true)).isEmpty())
    }

    @Test fun onlyThisArtistsSingleWillDo() {
        val own = f("Paper Moons (Nora Vale song)", "1989 single by Nora Vale")
        assertEquals("https://x/Paper Moons (Nora Vale song)", single("Nora Vale", "Paper Moons", f("Paper Moons", "1969 film by Nora Vale"), own))
        assertNotNull(single("The Lanterns", "Ember", f("Ember (song)", "1971 song by the Lanterns")))
        assertNotNull(single("Nora Vale", "Ember", f("Ember", "1981 single by the Lanterns and Nora Vale")))
        assertNotNull(single("Nora Vale", "Ember", f("Ember", "2003 single by Nora Vale featuring Kit Dunn")))
        assertNotNull("one act with an and in its name", single("Salt & Cedar", "Ember", f("Ember", "1970 song by Salt & Cedar")))
        assertNull("another artist", single("Kit Dunn", "Paper Moons", own))
        assertNull("part of another name", single("Nora", "Paper Moons", own))
        assertNull("another song", single("Nora Vale", "Paper", own))
        assertNull("a live take", single("Nora Vale", "Paper Moons (Live)", own))
        assertNull("the writer is not the performer", single("Kit Dunn", "Ember", f("Ember (song)", "1942 song written by Kit Dunn")))
        assertNull("first sung by someone else", single("Kit Dunn", "Ember", f("Ember (song)", "1995 song by Nora Vale, originally by Kit Dunn")))
        assertNull("an album", single("Nora Vale", "Paper Moons", f("Paper Moons (album)", "1989 studio album by Nora Vale")))
        assertNull("nobody named", single("Nora Vale", "Paper Moons", f("Paper Moons (song)", "1995 single")))
        for (about in listOf("", "Topics referred to by the same term", "single by", "song by   ", "single ".repeat(2_000))) assertNull(single("Nora Vale", "Paper Moons", f("Paper Moons", about)))
        assertNull(single("", "Paper Moons", own)); assertNull(single("Nora Vale", "???", f("???", "1989 single by Nora Vale")))
    }

    @Test fun aReRecordedSingleIsAnotherRecord() {
        val old = f("Ember (Nora Vale song)", "2008 single by Nora Vale", "Ember (Nora's Version)", "Ember (song)")
        assertNotNull(single("Nora Vale", "Ember", old))
        assertNull(single("Nora Vale", "Ember (Nora's Version)", old))
    }

    @Test fun anAlbumNeverTakesASinglesCover() {
        assertNull(album("Nora Vale", "Paper Moons", f("Paper Moons (Nora Vale song)", "1989 single by Nora Vale")))
        assertNull(album("Nora Vale", "Paper Moons", f("Paper Moons", "1989 single by Nora Vale from the album Ember")))
        assertNotNull(album("Six Kites", "Ember", f("Ember (album)", "1997 single album by Six Kites")))
        assertTrue(ArtHints(albumKnown = true).isAlbum); assertFalse(ArtHints(albumKnown = true).isLoneSong)
        assertFalse("the single hint wins over a filled-in album", ArtHints(albumKnown = true, single = true).isAlbum)
        assertTrue(ArtHints(track = "Ember").isLoneSong); assertFalse("no word about what the name is", ArtHints().isLoneSong)
    }

    @Test fun soundtrackNamesAreRecognised() {
        for (n in listOf("Dust Road (Music From The Soundtrack)", "Dust Road [Original Motion Picture Soundtrack]", "Dust Road (Original Soundtrack) [Deluxe Edition]", "Dust Road (O.S.T.)", "Dust Road (OST)", "Dust Road OST",
            "Dust Road - Original Motion Picture Soundtrack", "Dust Road: Music from the Motion Picture", "Dust Road: Original Soundtrack Album", "Dust Road (Songs from the Netflix Series)", "Dust Road (Soundtrack)")) assertEquals(n, "Dust Road", FastCovers.soundtrackOf(n))
        for (n in listOf("Dust Road", "Dust Road (Live)", "Dust Road (Deluxe Edition)", "Soundtrack", "(Original Soundtrack)", "The Cost", "Music From the Hills", "", "(".repeat(190), "(soundtrack".repeat(2_000))) assertNull(n.take(40), FastCovers.soundtrackOf(n))
    }

    @Test fun aSoundtrackIsFoundUnderTheFilmsName() {
        val film = f("Dust Road", "1969 film by Kit Dunn"); val record = f("Dust Road (soundtrack)", "1969 soundtrack album by various artists")
        val name = "Dust Road (Music From The Soundtrack)"
        assertTrue("Dust Road (soundtrack)" in FastCovers.titlesFor(FastCovers.Page("Various", name)))
        for (a in listOf("Various", "Various Artists", "VA")) assertEquals(a, "https://x/Dust Road (soundtrack)", album(a, name, film, record))
        assertNull("another artist", album("Nora Vale", name, film, record))
        assertNull("an album of that name that is no soundtrack", album("Nora Vale", name, f("Dust Road (album)", "1999 studio album by Nora Vale")))
        assertNotNull(album("Nora Vale", name, f("Dust Road (album)", "1984 soundtrack and studio album by Nora Vale")))
        assertNotNull(album("Nora Vale", name, f("Dust Road (album)", "1984 studio album by Nora Vale", "Dust Road (soundtrack)")))
        assertNull("nobody named", album("Various", name, f("Dust Road (soundtrack)", "1994 soundtrack album")))
    }

    /** The whole way: a full screen goes out in requests Wikipedia accepts, and each name gets its own answer. */
    @Test fun aMixedScreenStaysWithinFiftyTitles() = runBlocking {
        val most = AtomicInteger()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val sent = okio.Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
            val titles = java.net.URLDecoder.decode(sent.substringAfter("titles="), "UTF-8").split("|")
            most.accumulateAndGet(titles.size) { a, b -> maxOf(a, b) }
            val pages = JSONArray()
            for (t in titles) Regex("^Tune(\\d+) \\(Singer\\d+ song\\)$").find(t)?.let { m ->
                pages.put(JSONObject().put("title", t).put("description", "1989 single by Singer${m.groupValues[1]}").put("thumbnail", JSONObject().put("source", "https://thumb.example/$t")))
            }
            if ("Dust Road (soundtrack)" in titles) pages.put(JSONObject().put("title", "Dust Road (soundtrack)").put("description", "1969 soundtrack album by various artists").put("thumbnail", JSONObject().put("source", "https://thumb.example/dust")))
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(JSONObject().put("query", JSONObject().put("pages", pages)).toString().toResponseBody()).build()
        }.build()
        val fast = FastCovers(CoroutineScope(Dispatchers.IO)) { url, body, _ -> http.newCall(Request.Builder().url(url).post(body.toRequestBody()).build()).execute().use { it.body!!.string() } }
        val singles = (1..30).map { async { fast.single("Singer$it", "Tune$it").value } }
        val albums = (1..30).map { async { fast.page("Singer$it", "Tune$it").value } }
        val film = async { fast.page("Various", "Dust Road (Music From The Soundtrack)").value }
        assertEquals((1..30).map { "https://thumb.example/Tune$it (Singer$it song)" }, singles.awaitAll())
        assertTrue("albums never take the single", albums.awaitAll().all { it == null })
        assertEquals("https://thumb.example/dust", film.await())
        assertTrue("${most.get()} titles", most.get() in 1..50)
    }
}

class NoPictureNoticeTest {
    @Test fun theArchivesOwnNoticeIsNotACover() {
        // The server answers 200 after sending the request on, as archive.org does.
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val to = if (chain.request().url.encodedPath.endsWith("/bare-item")) "https://archive.org/images/notfound2x.png" else chain.request().url.toString()
            Response.Builder().request(chain.request().newBuilder().url(to).build()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body("png".toResponseBody()).build()
        }.build()
        fun notice(url: String) = http.newCall(Request.Builder().url(url).build()).execute().use { ArtworkRepository.isNoPictureNotice(it.request.url) }
        assertTrue(notice("https://archive.org/services/img/bare-item"))
        assertFalse(notice("https://archive.org/services/img/real-item"))
    }

    @Test fun otherPicturesAreLeftAlone() {
        assertTrue(ArtworkRepository.isNoPictureNotice("https://archive.org/images/NotFound.png".toHttpUrl()))
        for (u in listOf("https://ia800.us.archive.org/12/items/mbid-1/mbid-1_thumb250.jpg", "https://coverartarchive.org/images/a.jpg", "https://notarchive.org/images/notfound.png", "https://archive.org/services/img/song_notfound", "https://archive.org/"))
            assertFalse(u, ArtworkRepository.isNoPictureNotice(u.toHttpUrl()))
    }
}

class WhenQuietTest {
    @Test fun aRunOfCoversIsTidiedOnceAfterTheLast() = runBlocking {
        val runs = AtomicInteger()
        val tidy = WhenQuiet(CoroutineScope(Dispatchers.IO), 300L) { runs.incrementAndGet() }
        repeat(10) { tidy.ask(); delay(20) }
        assertEquals("not while covers still arrive", 0, runs.get())
        delay(900); assertEquals(1, runs.get())
        tidy.ask(); delay(900); assertEquals("a later cover is tidied too", 2, runs.get())
    }

    @Test fun aFailedRunDoesNotStopTheNext() = runBlocking {
        val runs = AtomicInteger()
        val tidy = WhenQuiet(CoroutineScope(Dispatchers.IO), 20L) { if (runs.incrementAndGet() == 1) error("disk") }
        tidy.ask(); delay(400); tidy.ask(); delay(400)
        assertEquals(2, runs.get())
    }
}

class HistoryArtistNameTest {
    private fun event(text: String) = OnThisDayMusic.parse("<ul><li class=\"event\"><a href=\"/x\" class=\"date\">1989</a> $text</li></ul>", 1, 2, 2027, 0L).single()
    /** The artist found, or "" when the title stands in. */
    private fun artist(text: String) = event(text).let { if (it.artist == it.title) "" else it.artist }

    @Test fun bandNamesStayWhole() {
        assertEquals("Goats at Rest", artist("&quot;Ember&quot; album released by Goats at Rest"))
        assertEquals("Nora in Bloom", artist("&quot;Ember&quot; album released by Nora in Bloom in the US"))
        assertEquals("Fern, Moss, Clay &amp; Stone".replace("&amp;", "&"), artist("&quot;Ember&quot; album released by Fern, Moss, Clay &amp; Stone"))
        assertEquals("Sand, Wind & Rain", artist("&quot;Ember&quot; album released by Sand, Wind &amp; Rain in 1989"))
        assertEquals("Sand, Wind & Rain", artist("Sand, Wind &amp; Rain release &quot;Ember&quot; album"))
        assertEquals("Goats at Rest", artist("Goats at Rest releases album &quot;Ember&quot;"))
    }

    @Test fun whatFollowsANameIsCut() {
        for (tail in listOf(" in 1989", " on June 3", " in the US", " on vinyl", " in London", " with orchestral backing", " and their band", ", his fifth", ", reaching number one", "; it sells well", "."))
            assertEquals(tail, "Nora Vale", artist("&quot;Ember&quot; album released by Nora Vale$tail"))
    }

    @Test fun aLabelIsNotAnArtist() {
        for (l in listOf("Columbia Records", "Sony Music Soundtrax", "Universal Music", "Ember Recordings", "EMI/Columbia", "Motown")) {
            assertEquals(l, "", artist("&quot;Ember&quot; album released by $l"))
            assertEquals(l, "", artist("$l releases &quot;Ember&quot; album"))
            assertEquals(l, "", HistoryKinds.coverArtist(event("$l releases &quot;Ember&quot; album").toPick()))
        }
        assertEquals("the artist is named too", "Nora Vale", artist("&quot;Ember&quot; by Nora Vale released by Columbia Records"))
        assertEquals("a name that ends in Music", "Velvet Music", artist("Velvet Music releases &quot;Ember&quot; album"))
    }

    @Test fun whenUnsureNobodyIsNamed() {
        for (who in listOf("Fern, the Painter", "Goats at the Harbour", "the", "N".repeat(400), ", , ,", "&amp;")) assertEquals(who.take(20), "", artist("&quot;Ember&quot; album released by $who"))
        assertEquals("", artist("In 1975, Salt &amp; Cedar release &quot;Ember&quot; album"))
    }

    @Test fun theEntrySaysWhetherItIsASingle() {
        fun single(text: String) = HistoryKinds.isSingle(event(text).toPick())
        assertTrue(single("&quot;Ember&quot; single released by Nora Vale"))
        assertTrue(single("Nora Vale releases &quot;Ember&quot;, the first single from the album &quot;Dust Road&quot;"))
        assertTrue(single("Nora Vale releases her song &quot;Ember&quot; from the album &quot;Dust Road&quot;"))
        assertFalse(single("Nora Vale releases album &quot;Ember&quot; with the hit single &quot;Dust Road&quot;"))
        assertFalse(single("Nora Vale releases &quot;Ember&quot;, her second album, with the single &quot;Dust Road&quot;"))
        assertFalse("a word inside the title", single("Nora Vale releases &quot;Single Song&quot; in London"))
        assertFalse("a concert", single("Nora Vale performs the song &quot;Ember&quot; in concert in London"))
        assertFalse("nothing named", single("Nora Vale releases a single in London"))
        assertFalse(HistoryKinds.isSingle(DiscoveryPick("Nora Vale", "Ember", "Ember", "Fresh", "1989 \u2022 Released 38 years ago: \"Ember\" single")))
        assertFalse(HistoryKinds.isSingle(DiscoveryPick("", "", "", "Today History", "", entityType = "history")))
        // The saved text is cleaned on the way to the screen.
        assertTrue(HistoryKinds.isSingle(event("&quot;Ember&quot; single released by Nora Vale").toPick().sanitized()))
        assertNotEquals("otd5_", HistoryKinds.OTD_PREFIX)
    }
}
