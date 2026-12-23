package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtistNoveltyTest {
    private val now = 1_790_000_000L
    private val day = 86_400L
    private fun stat(name: String, plays: Int, p30: Int = 0, lastDaysAgo: Long = 0) =
        ArtistStat(TrackNormalizer.normalizeArtist(name), name, plays, p30, p30, 0L, now - lastDaysAgo * day)

    @Test fun aFavouriteOfYearsAgoIsStillKnown() {
        val idx = ArtistNovelty.index(listOf(stat("Old Love", 400, lastDaysAgo = 900), stat("Tried Once", 2), stat("Long Ago", 12, lastDaysAgo = 800), stat("Lately", 9, p30 = 9)))
        assertEquals(setOf("old love", "lately"), ArtistNovelty.familiarKeys(idx, now))
        assertEquals(ArtistNovelty.Level.BARELY, ArtistNovelty.level(idx["tried once"], now))
        assertEquals(ArtistNovelty.Level.DORMANT, ArtistNovelty.level(idx["long ago"], now))
        assertEquals(ArtistNovelty.Level.NEW, ArtistNovelty.level(null, now))
    }

    @Test fun featuredCreditsCountForTheMainArtist() {
        val idx = ArtistNovelty.index((1..3).map { stat("Main Act feat. Guest $it", 3) })
        assertEquals(9, idx["main act"]?.plays)
    }

    @Test fun seedsMixPeriodsAndTheMusicFolder() {
        val stats = (1..20).map { stat("Now $it", 50 - it, p30 = 50 - it) } + (1..20).map { stat("Past $it", 500 - it, lastDaysAgo = 700) }
        val seeds = ArtistNovelty.seeds(ArtistNovelty.index(stats), (1..20).map { "Folder $it" to it }, listOf("Followed"), java.util.Random(1))
        assertEquals(10, seeds.size)
        assertEquals("Now 1", seeds.first())
        for (p in listOf("Now", "Past", "Folder", "Followed")) assertTrue(p, seeds.any { it.startsWith(p) })
        assertTrue(seeds.count { it.startsWith("Now") } <= 4)
    }

    @Test fun theRowIsMostlyNewVariedAndNeverFamiliar() {
        val c = (1..6).flatMap { s -> (1..10).map { ArtistNovelty.Candidate("S$s A$it", "Seed $s", 1.0 - it / 16.0,
            when { it == 1 -> ArtistNovelty.Level.FAMILIAR; it <= 4 -> ArtistNovelty.Level.BARELY; else -> ArtistNovelty.Level.NEW }) } }
        val row = ArtistNovelty.arrange(c)
        assertEquals(20, row.size)
        assertFalse(row.any { it.level == ArtistNovelty.Level.FAMILIAR })
        assertTrue(row.count { it.level != ArtistNovelty.Level.NEW } <= 5)
        assertTrue(row.first().level == ArtistNovelty.Level.NEW)
        assertTrue(row.groupingBy { it.seed }.eachCount().values.all { it <= 6 })
        assertTrue(row.zipWithNext().count { (a, b) -> a.seed == b.seed } <= 2)
    }

    @Test fun agreementBetweenSeedsWinsAndRecentlyShownWaits() {
        val n = ArtistNovelty.Level.NEW
        val row = ArtistNovelty.arrange(listOf(ArtistNovelty.Candidate("Both", "A", 0.6, n), ArtistNovelty.Candidate("Both", "B", 0.7, n),
            ArtistNovelty.Candidate("One", "A", 0.9, n), ArtistNovelty.Candidate("Seen", "C", 5.0, n, shownRecently = true)), limit = 2)
        assertEquals(listOf("Both", "One"), row.map { it.name })
        assertEquals("B", row.first().seed)
    }

    @Test fun aRadioStrayNeverClaimsLikeness() {
        val f = ReasonCheck.fit("pharoah sanders", "nine inch nails", emptySet(), "Jazz", "Rock")
        assertEquals(ReasonCheck.Fit.CLASH, f)
        assertEquals(null, ReasonCheck.deepCutReason(f, "Pharoah Sanders", "Rock"))
        // Even a co-listening link does not override a genre clash, and an unknown artist gets a neutral line.
        assertEquals(ReasonCheck.Fit.CLASH, ReasonCheck.fit("pharoah sanders", "nine inch nails", setOf("nine inch nails"), "Jazz", "Rock"))
        val unknown = ReasonCheck.fit("pharoah sanders", "someone", emptySet(), "Jazz", "")
        assertEquals(ReasonCheck.NEUTRAL, ReasonCheck.deepCutReason(unknown, "Pharoah Sanders", ""))
        assertEquals("Similar to Pharoah Sanders", ReasonCheck.deepCutReason(ReasonCheck.fit("pharoah sanders", "alice coltrane", setOf("alice coltrane"), "Jazz", "Jazz"), "Pharoah Sanders", "Jazz"))
        assertEquals("", PickText.scrubSources("Deep cut in the vein of Pharoah Sanders"))
    }
}
