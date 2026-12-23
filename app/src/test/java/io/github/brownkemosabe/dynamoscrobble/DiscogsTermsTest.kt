package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscogsTermsTest {
    private val fromDiscogs = DiscoveryPick(
        artist = "Eric Dolphy", title = "Out To Lunch!", album = "Out To Lunch!", lane = "Deep Cuts", reason = "x",
        imageUrl = "https://img.example/a.jpg", year = "1964", genres = listOf("Jazz"), styles = listOf("Post-Bop"),
        formatInfo = "Vinyl, LP", discogsMasterId = 42L,
    )
    private val other = fromDiscogs.copy(discogsMasterId = 0L)

    @Test fun freshDiscogsPickKeepsEverything() =
        assertEquals(fromDiscogs, DiscogsTerms.applyFreshness(fromDiscogs, DiscogsTerms.MAX_AGE_MS - 1))

    @Test fun olderThanSixHoursLosesRestrictedFieldsButKeepsNamesYearAndId() {
        val p = DiscogsTerms.applyFreshness(fromDiscogs, DiscogsTerms.MAX_AGE_MS + 1)
        assertTrue(p.genres.isEmpty() && p.styles.isEmpty() && p.imageUrl.isEmpty() && p.formatInfo.isEmpty())
        assertEquals("Eric Dolphy", p.artist); assertEquals("Out To Lunch!", p.album); assertEquals("1964", p.year); assertEquals(42L, p.discogsMasterId)
    }

    @Test fun picksNotFromDiscogsAreNeverTouched() =
        assertEquals(other, DiscogsTerms.applyFreshness(other, 10 * DiscogsTerms.MAX_AGE_MS))

    @Test fun creditLinksToADiscogsPage() {
        assertEquals("https://www.discogs.com/master/42", DiscogsTerms.pageUrl(42L, "x"))
        assertTrue(DiscogsTerms.pageUrl(0L, "Eric Dolphy").startsWith("https://www.discogs.com/search/?q=Eric+Dolphy"))
        assertEquals("Data provided by Discogs", DiscogsTerms.CREDIT)
    }

    @Test fun creditsSheetCarriesTheRequiredNoticeAndNoLastFmDataClaim() {
        val t = CreditsData.allText()
        assertTrue(t.contains("not affiliated with, sponsored or endorsed by Discogs"))
        assertTrue(t.contains("Data provided by Discogs"))
        assertTrue(t.contains("No Last.fm data is read or stored"))
    }

    @Test fun lastFmReadsAreOffAndDiscogsReadsAreCredited() {
        org.junit.Assert.assertFalse(SourcePolicy.allowed("Last.fm"))
        assertTrue(SourcePolicy.allowed("Discogs"))
    }
}
