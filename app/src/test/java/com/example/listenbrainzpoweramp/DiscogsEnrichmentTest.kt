package com.example.listenbrainzpoweramp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscogsEnrichmentTest {
    @Test
    fun communityLineFlagsRareAlbums() {
        assertEquals("", DiscogsCommunity.line(0, 0))
        assertEquals("33.3k want • 35.6k own", DiscogsCommunity.line(35572, 33282))
        assertEquals("Rare: 1.9k want • 616 own", DiscogsCommunity.line(616, 1855))
        assertEquals("12 want • 40 own", DiscogsCommunity.line(40, 12))
    }

    @Test
    fun creditsKeepPlayersAndEngineersDropCoverAndLinerCredits() {
        // Shape taken from a live Discogs release response (Eric Dolphy, Out To Lunch!).
        val arr = JSONObject("""{"x":[
            {"name":"Eric Dolphy","role":"Alto Saxophone, Flute, Bass Clarinet, Written By"},
            {"name":"Richard Davis (2)","role":"Bass"},
            {"name":"Reid Miles","role":"Design [Cover], Photography By [Cover Photo]"},
            {"name":"Anthony Williams","role":"Drums"},
            {"name":"Alfred Bennett Spellman, Jr.","role":"Liner Notes"},
            {"name":"Rudy Van Gelder","role":"Engineer [Recording]"}]}""").getJSONArray("x")
        assertEquals("Eric Dolphy (alto saxophone), Richard Davis (bass), Anthony Williams (drums), Rudy Van Gelder (engineer)", DiscogsParsers.creditsLine(arr))
    }

    @Test
    fun recordingNoteTakesTheSessionSentenceOnly() {
        assertEquals("Recorded February 25, 1964 at Van Gelder Studio, Englewood Cliffs, New Jersey.",
            DiscogsParsers.recordingNote("Recorded February 25, 1964 at Van Gelder Studio, Englewood Cliffs, New Jersey."))
        assertEquals("", DiscogsParsers.recordingNote("Great record. Buy it."))
    }

    @Test
    fun wantlistAndCollectionPagesParse() {
        val wants = """{"pagination":{"items":1,"pages":1},"wants":[{"basic_information":{"title":"Empyrean Isles","year":1964,"master_id":123,
            "artists":[{"name":"Herbie Hancock"}],"genres":["Jazz"],"styles":["Post Bop"]}}]}"""
        val owned = DiscogsParsers.parseOwned(wants, "wants")
        assertEquals(1, owned.size)
        assertEquals("Herbie Hancock", owned[0].artist)
        assertEquals("1964", owned[0].year)
        assertEquals(listOf("Post Bop"), owned[0].styles)
        // An empty account (what a live empty account returns) and a wrong key both give an empty list, not a crash.
        assertTrue(DiscogsParsers.parseOwned("""{"pagination":{"items":0},"releases":[]}""", "releases").isEmpty())
        assertTrue(DiscogsParsers.parseOwned("not json", "wants").isEmpty())
        assertTrue(DiscogsParsers.parseOwned(wants, "releases").isEmpty())
    }
}
