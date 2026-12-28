package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SameSongTest {
    private fun t(artist: String, title: String, id: String = "", album: String = "") = PlaylistTrack(artist, title, album, id)
    private fun same(a: PlaylistTrack, b: PlaylistTrack) = SameSong.same(a, b).also { assertEquals("both ways", it, SameSong.same(b, a)) }

    @Test fun oneSongUnderTwoCredits() {
        assertTrue(same(t("Crosby, Stills & Nash", "Wooden Ships"), t("Crosby, Stills, Nash & Young", "Wooden Ships")))
        assertTrue(same(t("Crosby, Stills, Nash, & Young", "Our House (CSNY)"), t("Crosby, Stills, Nash & Young", "Our House")))
        assertTrue(same(t("Gorillaz", "Clint Eastwood"), t("Gorillaz feat. Del the Funky Homosapien", "Clint Eastwood")))
        assertTrue(same(t("Gorillaz", "Clint Eastwood (feat. Del)"), t("Gorillaz", "Clint Eastwood")))
        assertTrue("a remaster is the same song", same(t("Yes", "Roundabout - 2003 Remaster"), t("Yes", "Roundabout")))
        assertTrue("one recording", same(t("A", "X", "id1"), t("B", "Y", "id1")))
    }

    @Test fun anotherPerformanceIsAnotherSong() {
        for (n in listOf("Roundabout (Live)", "Roundabout - Live at the Rainbow", "Roundabout (Acoustic)", "Roundabout - Someone Remix", "Roundabout (Demo)", "Roundabout (Instrumental)", "Roundabout (Re-recorded)")) assertFalse(n, same(t("Yes", "Roundabout"), t("Yes", n)))
        assertFalse("live and acoustic differ too", same(t("Yes", "Roundabout (Live)"), t("Yes", "Roundabout (Acoustic)")))
        assertTrue(same(t("Yes", "Roundabout (Live)"), t("Yes", "Roundabout (live)")))
    }

    @Test fun oneTitleByOtherArtistsIsAnotherSong() {
        assertFalse(same(t("Bing Crosby", "Our House"), t("Crosby, Stills, Nash & Young", "Our House")))
        assertFalse(same(t("Madness", "Our House"), t("Crosby, Stills, Nash & Young", "Our House")))
        assertFalse(same(t("Stevie Wonder & Paul McCartney", "Home"), t("Stevie Wonder & Someone", "Home")))
        assertFalse("symbols", same(t("Ed", "+"), t("Ed", "\u00f7")))
    }

    @Test fun aJointCreditDoesNotMakeTwoArtistsOne() {
        fun sizes(vararg a: String) = SameSong.groups(a.map { t(it, "Lush Life") }) { it }.map { it.size }
        assertEquals("both alone and together: three songs", listOf(1, 1, 1), sizes("Billy Strayhorn", "John Coltrane", "John Coltrane, Billy Strayhorn"))
        assertEquals("the order of names does not matter", listOf(1, 1, 2), sizes("Billy Strayhorn", "John Coltrane", "John Coltrane, Billy Strayhorn", "Billy Strayhorn & John Coltrane"))
        assertEquals("two duets with one singer", listOf(1, 1, 1), sizes("B.B. King", "B.B. King, Eric Clapton", "B.B. King, Tracy Chapman"))
        assertEquals("one guest", listOf(2), sizes("B.B. King", "B.B. King, Eric Clapton"))
        assertEquals("guests within guests", listOf(3), sizes("A One", "A One, B Two", "A One, B Two, C Three"))
    }

    @Test fun aLiveNoteCountsWhateverElseTheBracketSays() {
        for (n in listOf("One (Live with the San Francisco Symphony)", "One (Remix feat. Y)", "One (Live, 2011 Remaster)")) assertFalse(n, same(t("M", "One"), t("M", n)))
        for (n in listOf("One (Album Version)", "One (Mono Mix)", "One - 2003 Remastered Version", "One (2003 Remaster)")) assertTrue(n, same(t("M", "One"), t("M", n)))
    }

    @Test fun differentRecordingsKeepASoloAndADuetApart() {
        val solo = t("John Coltrane", "Lush Life", "id1"); val duet = t("John Coltrane & Johnny Hartman", "Lush Life", "id2")
        assertFalse(same(solo, duet)); assertTrue(SameSong.repeats(listOf(solo, duet)).isEmpty())
        assertTrue("no id to tell them apart", same(solo, duet.copy(recordingMbid = "")))
        assertTrue("the same names", same(solo, t("John Coltrane", "Lush Life", "id3")))
        assertEquals("a mix takes one", 1, SameSong.groups(listOf(solo, duet), byId = false) { it }.size)
        val i = SongIndex(listOf(solo, t("Yes", "Roundabout")))
        assertFalse(i.has(duet)); assertTrue(i.has(t("Yes", "Roundabout (2003 Remaster)"))); i.add(duet); assertTrue(i.has(duet))
    }

    @Test fun plainTitlesTakeTheShortWayToTheSameKey() {
        for (n in listOf("Roundabout", "Hello, It's Me", " Nuages ", "How Deep Is the Ocean?", "Caf\u00e9 & Co", "+", "Think feat. X", "A / B")) assertEquals(n, FastCovers.songKey(MbidMatcher.cleanTitle(n, "Yes")), SameSong.titleKey(n, "Yes"))
    }

    @Test fun playsAreJoinedAndTheFullestEntryIsKept() {
        fun s(a: String, title: String, plays: Int, id: String = "", album: String = "", first: Long, last: Long) = SongTotals(t(a, title, id, album), TrackNormalizer.normalizeArtist(a), plays, first, last)
        val r = SameSong.merge(listOf(s("Crosby, Stills & Nash", "Wooden Ships", 3, first = 5, last = 9), s("Halden", "Pier", 4, first = 1, last = 2), s("Crosby, Stills, Nash & Young", "Wooden Ships", 2, "id", "So Far", 3, 8)))
        assertEquals(listOf(5, 4), r.map { it.plays })
        assertEquals("id", r[0].track.recordingMbid); assertEquals("So Far", r[0].track.album); assertEquals(3L to 9L, r[0].first to r[0].last)
        assertEquals("the artist played most still limits the list", "crosby stills nash", r[0].artistKey)
        assertEquals(listOf("id", ""), PlaylistMaker.best(r).map { it.recordingMbid })
    }

    @Test fun repeatsAreFoundButNeverRemovedByReading() {
        val l = listOf(t("Yes", "Roundabout"), t("Halden", "Pier"), t("Yes", "Roundabout (2003 Remaster)"), t("Yes", "Roundabout"), t("Yes", "Roundabout (Live)"))
        assertEquals(listOf(2, 3), SameSong.repeats(l)); assertTrue(SameSong.repeats(emptyList()).isEmpty())
        val id = "11111111-1111-1111-1111-111111111111"
        val opened = PlaylistReader.parse("""{"playlist":{"title":"P","track":[{"creator":"Yes","title":"Roundabout","identifier":"https://musicbrainz.org/recording/$id"},{"creator":"Yes","title":"Roundabout","identifier":"https://musicbrainz.org/recording/$id"}]}}""", whole = true)!!
        assertEquals("a deliberate repeat stays", 2, opened.tracks.size)
    }

    @Test fun aKeptMixIsOfferedOnce() {
        val a = ReadyMix(Recipe.FRESH, listOf(t("Yes", "Roundabout"), t("Halden", "Pier"))); val b = ReadyMix(Recipe.DEEPER, a.tracks)
        val kept = SavedPlaylist("1", "New to you - 24 Dec 2026", a.tracks.reversed(), from = mixOrigin(a.recipe, a.tracks))
        assertEquals(listOf(Recipe.DEEPER), mixesToOffer(listOf(kept), listOf(a, b)).map { it.recipe })
        assertEquals("also after a restart", kept, SavedPlaylist.fromJson(kept.toJson()))
        assertEquals("deleted, it is on offer again", 2, mixesToOffer(emptyList(), listOf(a, b)).size)
        assertEquals("tomorrow's mix is another one", 2, mixesToOffer(listOf(kept), listOf(a.copy(tracks = a.tracks + t("Tern", "A")), b)).size)
        assertEquals("a shared name is not a double", 2, mixesToOffer(listOf(SavedPlaylist("2", "New to you", a.tracks)), listOf(a, b)).size)
        assertEquals("older saved lists still open", "", SavedPlaylist.fromJson("""{"id":"1","n":"x","lb":"","t":[]}""")!!.from)
    }
}
