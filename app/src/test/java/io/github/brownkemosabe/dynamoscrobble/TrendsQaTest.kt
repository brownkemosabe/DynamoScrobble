package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrendsQaTest {
    @Test fun placeholdersNeverShow() {
        for (n in listOf("", "  ", "Unknown Artist", "<unknown>", "Various Artists", "---")) assertFalse(n, TrendsQa.realName(n))
        for (n in listOf("Ne-Yo", "!!!a", "2Pac", "坂本龍一", "Spotify Jazz Band")) assertTrue(n, TrendsQa.realName(n))
    }

    @Test fun decadesNeedRealDatesAndEnoughPlays() {
        assertEquals(listOf(1990 to 12L), TrendsQa.decades(listOf(1990 to 12L, 2090 to 50L), 2026))
        assertEquals(emptyList<Pair<Int, Long>>(), TrendsQa.decades(listOf(1990 to 4L), 2026))
    }

    @Test fun aTrendNeedsTwoStepsAndRealArtists() {
        val one = listOf(LbArtistTrend("A", 5, listOf(5L, 0L)))
        assertTrue(TrendsQa.evolution(listOf("Monday", "Tuesday"), one).second.isEmpty())
        val two = one + LbArtistTrend("B", 3, listOf(0L, 3L)) + LbArtistTrend("Unknown Artist", 9, listOf(9L, 0L))
        assertEquals(listOf("A", "B"), TrendsQa.evolution(listOf("Monday", "Tuesday"), two).second.map { it.artist })
    }

    @Test fun oneVoteTagsDropWhenBetterOnesExist() {
        val body = """{"artists":[{"name":"Ne-Yo","score":100,"tags":[{"name":"r&b","count":9},{"name":"electro house","count":1}]}]}"""
        assertEquals(listOf("r&b"), TagEnrichmentEngine.parseArtistTags(body, "Ne-Yo"))
    }

    private val groups = listOf(
        "Rock" to "rock,classic rock,blues rock", "Alternative" to "alternative,alternative rock,indie rock,indie",
        "Soul" to "soul,r&b", "Funk" to "funk,disco", "Pop" to "pop,dream pop", "Electronic" to "electronic,house",
        "Hip-Hop" to "hip hop,rap", "Reggae" to "reggae",
    ).mapIndexed { i, (name, kw) -> UserPillar(i.toLong(), name, kw.split(","), i) }

    private fun group(vararg tags: String) = TagEnrichmentEngine.derivePillar(tags.toList(), emptyList(), null, groups, "spotify.com")

    @Test fun theTopVotedTagPicksTheGroup() {
        assertEquals("Hip-Hop", group("hip hop", "pop", "alternative r&b"))
        assertEquals("Electronic", group("electronic", "house", "disco"))
        assertEquals("Reggae", group("reggae", "soul"))
        assertEquals("Soul", group("alternative r&b"))
        assertEquals("Alternative", group("alternative rock"))
        assertEquals("Rock", group("blues rock"))
        assertEquals("Unclassified", group("trapeze"))
    }

    @Test fun quietDaysStayInTheTimeline() {
        val points = listOf(LbArtistPoint("A", "Monday", 4), LbArtistPoint("A", "Thursday", 4))
        assertEquals(listOf("Monday", "Tuesday", "Wednesday", "Thursday"), LbCharts.artistTrends(points).first)
    }

    @Test fun labelsThatAreNotGenresAreDropped() {
        assertEquals(listOf("soul"), TagEnrichmentEngine.cleanFolksonomyTags(listOf("soul", "2008 universal fire victim", "1970s")))
    }

    @Test fun tinyNonZeroSharesReadLessThanOnePercent() {
        assertEquals("0%", TrendsCalculator.formatShare(0, 1000))
        assertEquals("<1%", TrendsCalculator.formatShare(1, 151517))
        assertEquals("<1%", TrendsCalculator.formatShare(123, 151517))
        assertEquals("1%", TrendsCalculator.formatShare(1829, 151517))
        assertEquals("34%", TrendsCalculator.formatShare(86, 252))
    }
}
