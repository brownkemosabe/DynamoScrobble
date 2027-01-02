package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Real list items from onthisday.com/music/events/december/20 (saved 20 Dec 2026). */
class OnThisDayMusicTest {
    private val html = """<ul>
<li class="event"><a href="/music/events/date/1600" class="date">1600</a> Ottario Rinuccini and Giulio Caccini&#039;s opera &quot;Euridice&quot; published</li>
<li class="event no-border"><a href="/music/events/date/1943" class="date">1943</a> &quot;Internationale&quot; is no longer used as USSR National Anthem</li>
<li class="event"><a href="/music/events/date/1967" class="date">1967</a> Ian Anderson and Glenn Cornick form rock group &quot;Jethro Tull&quot; in Blackpool, England</li>
<li class="event no-border"><a href="/music/events/date/1968" class="date">1968</a> EMI/Columbia releases &quot;S. F. Sorrow&quot;, the fourth studio album by the English rock band the Pretty Things; produced by Norman Smith, it is considered the first &quot;rock opera&quot; ever released, but is not a commercial success <a href="https://www.classical-music.com/rock/pretty-things-sf-sorrow" title="The doomed masterpiece that beat The Who to the rock opera – then sank without trace - BBC Music" target="_blank" rel="noopener" class="ref">[1]</a></li>
<li class="event"><a href="/music/events/date/1976" class="date">1976</a> Richard Adler and Will Holt&#039;s musical &quot;Music Is&quot;, based on William Shakespeare&#039;s &quot;Twelfth Night&quot;, opens at St James Theater, NYC; runs for 8 performances</li>
<li class="event"><a href="/music/events/date/1979" class="date">1979</a> Garry Sherman and Peter Udell&#039;s musical &quot;Comin&#039; Uptown&quot;, based on Charles Dickens&#039; &quot;A Christmas Carol&quot;, and starring Gregory Hines, opens at the Winter Garden Theater, NYC; runs for 45 performances</li>
<li class="event"><a href="/music/events/date/1981" class="date">1981</a> Harry Krieger and Tom Eyen&#039;s musical &quot;Dreamgirls&quot; opens at the Imperial Theater, NYC; runs for 1522 performances, wins 6 Tony Awards, 5 Drama Desk Awards, and 2 Grammy Awards</li>
</ul>"""

    @Test fun keepsOnlyConcertsAndReleases() {
        val ev = OnThisDayMusic.parse(html, 12, 20, 2026, 0L, limit = 20)
        assertEquals(1, ev.size)
        val sorrow = ev.single()
        assertTrue(sorrow.year == 1968 && sorrow.title.contains("S. F. Sorrow"))
        assertEquals("Anniversary", HistoryKinds.typeLabel(sorrow.sourceLabel))
        assertTrue(sorrow.cacheKey.startsWith(HistoryKinds.OTD_PREFIX))
        assertTrue(HistoryKinds.isCurrent(sorrow.cacheKey))
    }

    @Test fun cardsLinkToTheirSource() {
        val ev = OnThisDayMusic.parse(html, 12, 20, 2026, 0L).first()
        assertEquals("https://www.onthisday.com/music/events/december/20", ev.toPick().sourceUrl)
        assertTrue(HistoryKinds.sourceUrl("wiki9_births_1956|Anita Ward", "12-20", "Anita Ward").endsWith("/wiki/Anita_Ward"))
    }

    @Test fun anUnexpectedPageGivesNothing() {
        assertTrue(OnThisDayMusic.parse("<html>blocked</html>", 12, 20, 2026, 0L).isEmpty())
        assertTrue(OnThisDayMusic.parse("", 12, 20, 2026, 0L).isEmpty())
    }
}

class PersonNameTest {
    @Test fun disambiguationIsDropped() {
        assertEquals("JoJo", HistoryKinds.personName("JoJo (singer)"))
        assertEquals("Chris Robinson", HistoryKinds.personName("Chris Robinson (singer)"))
        assertEquals("Anita Ward", HistoryKinds.personName("Anita Ward"))
    }
}

class OnThisDayLabelTest {
    @Test fun stageOpeningsAreDropped() {
        val html = "<ul><li class=\"event\"><a href=\"/music/events/date/1981\" class=\"date\">1981</a> Harry Krieger and Tom Eyen's musical &quot;Dreamgirls&quot; opens at the Imperial Theater, NYC; wins Tony Awards</li></ul>"
        assertTrue(OnThisDayMusic.parse(html, 12, 20, 2026, 0L).isEmpty())
    }

    @Test fun concertsAndReleasesAreKept() {
        val html = "<ul>" +
            "<li class=\"event\"><a href=\"/music/events/date/1991\" class=\"date\">1991</a> Nirvana performs a live concert in Seattle</li>" +
            "<li class=\"event\"><a href=\"/music/events/date/1973\" class=\"date\">1973</a> Pink Floyd releases album &quot;The Dark Side of the Moon&quot;</li>" +
            "</ul>"
        val parsed = OnThisDayMusic.parse(html, 12, 20, 2026, 0L)
        assertEquals(2, parsed.size)
        assertEquals("Concert", HistoryKinds.typeLabel(parsed[0].sourceLabel))
        assertEquals("Anniversary", HistoryKinds.typeLabel(parsed[1].sourceLabel))
    }

    @Test fun trailingPunctuationIsTrimmedFromTitles() {
        val html = "<ul><li class=\"event\"><a href=\"/music/events/date/1978\" class=\"date\">1978</a> Rhino Records releases their first album &quot;Wildmania,&quot; in Los Angeles</li></ul>"
        val parsed = OnThisDayMusic.parse(html, 1, 2, 2027, 0L)
        assertEquals(1, parsed.size)
        assertEquals("Wildmania", parsed[0].title)
        // A label is not the artist: the title stands in and no cover is guessed.
        assertEquals("Wildmania", parsed[0].artist)
        assertEquals("", parsed[0].album)
        assertEquals("", HistoryKinds.coverArtist(parsed[0].toPick()))
    }

    @Test fun releasedByExtractsRealArtistForCoverLookup() {
        val html = "<ul><li class=\"event\"><a href=\"/music/events/date/1989\" class=\"date\">1989</a> &quot;Superwoman&quot; single released by Karyn White</li></ul>"
        val ev = OnThisDayMusic.parse(html, 1, 2, 2027, 0L).single()
        assertEquals("Superwoman", ev.title)
        assertEquals("Karyn White", ev.artist)
        assertEquals("Superwoman", ev.album)
        assertEquals("Karyn White", HistoryKinds.coverArtist(ev.toPick()))
    }

    @Test fun byAfterQuotedTitlePrefersArtistOverLabel() {
        val html = "<ul><li class=\"event\"><a href=\"/music/events/date/1978\" class=\"date\">1978</a> Rhino Records releases their first album, &quot;Wildmania,&quot; by Larry &quot;Wild Man&quot; Fischer</li></ul>"
        val ev = OnThisDayMusic.parse(html, 1, 2, 2027, 0L).single()
        assertEquals("Wildmania", ev.title)
        assertEquals("Larry \"Wild Man\" Fischer", ev.artist)
        assertEquals("Wildmania", ev.album)
        assertEquals("Larry \"Wild Man\" Fischer", HistoryKinds.coverArtist(ev.toPick()))
    }
}

class CoverArtistTest {
    private fun pick(kind: String, img: String = "") = DiscoveryPick("Internationale", "Internationale", "", "Today History", "r", entityType = "history", imageUrl = img, kind = kind)
    @Test fun eventsWithoutAnImageDoNotGuessACover() {
        assertEquals("", HistoryKinds.coverArtist(pick("Event")))
        assertEquals("Internationale", HistoryKinds.coverArtist(pick("Event", "https://img/x.jpg")))
        assertEquals("Internationale", HistoryKinds.coverArtist(pick("Birthday")))
    }
}
