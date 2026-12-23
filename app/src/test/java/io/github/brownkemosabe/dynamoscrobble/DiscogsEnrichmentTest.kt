package io.github.brownkemosabe.dynamoscrobble

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscogsEnrichmentTest {
    @Test
    fun communityLineFlagsRareAlbums() {
        assertEquals("", DiscogsCommunity.line(0, 0))
        assertEquals("In 63.4k collections • 29.7k want it", DiscogsCommunity.line(63_400, 29_700))
        assertEquals("In 35.6k collections • 33.3k want it", DiscogsCommunity.line(35572, 33282))
        assertEquals("Rare: 1.9k want it, 616 have it", DiscogsCommunity.line(616, 1855))
        assertEquals("In 40 collections • 12 want it", DiscogsCommunity.line(40, 12))
        assertEquals("In 1 collection • 3 want it", DiscogsCommunity.line(1, 3))
        assertEquals("In 40 collections", DiscogsCommunity.line(40, 0))
        assertEquals("12 want it", DiscogsCommunity.line(0, 12))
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

class AlbumFactsTest {
    @org.junit.Test
    fun albumCardShowsLabelRecordingAndPlayersAsWholeItems() {
        val facts = "Label: Blue Note.\nPersonnel: Sonny Clark (piano), Butch Warren (bass), Billy Higgins (drums), Rudy Van Gelder (engineer), Dexter Gordon (tenor saxophone).\nNotes: Recorded August 27, 1962 at Van Gelder Studio."
        val text = DailyPicker.albumCardText("", facts)
        org.junit.Assert.assertTrue(text, text.lines().first().length <= DailyPicker.CARD_BLURB_CHARS && text.lines().last().length <= DailyPicker.PERSONNEL_CHARS)
        org.junit.Assert.assertTrue(text, text.contains("Blue Note") && text.contains("Sonny Clark (piano)"))
        org.junit.Assert.assertTrue(text, !text.endsWith(",") && !text.contains("…"))
        // A real description wins; no facts and no description gives nothing.
        org.junit.Assert.assertTrue(DailyPicker.albumCardText("A fine album.", facts).startsWith("A fine album.\nWith "))
        org.junit.Assert.assertEquals("", DailyPicker.albumCardText("", ""))
    }

    @org.junit.Test
    fun labelIsAFactLineInTheSheet() {
        val d = DiscogsAlbumNotes(recordingNote = "Recorded 1962.", credits = "A (piano)", label = "Blue Note").asDetail()
        val parts = PickText.parseDetail(d)
        org.junit.Assert.assertTrue(parts.facts.any { it.startsWith("Label: Blue Note") })
        org.junit.Assert.assertTrue(parts.facts.any { it.startsWith("Personnel:") })
    }
}
