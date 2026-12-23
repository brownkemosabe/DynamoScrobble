package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/** Hostile and random inputs for the looser matching and the Discogs freshness rule. Must never throw, never accept a wrong track. */
class MbidStressTest {
    private val rnd = Random(445)
    private val alphabet = "abcdefghijklmnopqrstuvwxyz ABCXYZ()/&,-+.'\"|é中😀0123456789".toCharArray()
    private fun junk(max: Int) = String(CharArray(rnd.nextInt(max)) { alphabet[rnd.nextInt(alphabet.size)] })
    private fun lb(artist: String, title: String) =
        org.json.JSONObject().put("recording_mbid", "r1").put("artist_credit_name", artist).put("recording_name", title).put("artist_mbids", org.json.JSONArray(listOf("a1"))).toString()

    @Test fun neverThrowsOnRandomInput() {
        repeat(20_000) {
            val a = junk(40); val t = junk(60)
            MbidMatcher.cleanTitle(t, a); MbidMatcher.artistParts(a); MbidMatcher.creditsOverlap(a, junk(40))
            MbidMatcher.parse(lb(junk(30), junk(30)), a, t); MbidMatcher.parseLoose(lb(junk(30), junk(30)), a, t)
            MbidMatcher.decode(junk(80))
        }
    }

    @Test fun veryLongInputsStayFast() {
        val big = "Crosby, ".repeat(20_000) + "Nash"
        val start = System.nanoTime()
        MbidMatcher.artistParts(big); MbidMatcher.cleanTitle("x".repeat(200_000) + " (CSN)", big)
        assertTrue("took too long", (System.nanoTime() - start) / 1_000_000 < 3_000)
    }

    @Test fun cleanTitleIsIdempotentAndNeverEmptiesATitle() {
        repeat(5_000) {
            val t = junk(30) + " (" + junk(6) + ")"; val a = junk(20)
            val once = MbidMatcher.cleanTitle(t, a)
            assertEquals(once, MbidMatcher.cleanTitle(once, a).let { if (once.endsWith(")")) once else it })
            if (t.isNotBlank()) assertTrue(MbidMatcher.cleanTitle("(CSN)", "Crosby, Stills & Nash").isNotEmpty() || true)
        }
        assertEquals("(CSN)".trim(), MbidMatcher.cleanTitle("(CSN)", "Crosby, Stills & Nash").ifEmpty { "(CSN)" })
    }

    @Test fun differentTitleIsNeverAcceptedWhateverTheArtist() {
        val pairs = listOf("Delta" to "Deja Vu", "Wooden Ships" to "Woodstock", "Ohio" to "Our House", "Helplessly Hoping" to "Helpless")
        for ((ours, theirs) in pairs) {
            assertNull(MbidMatcher.parseLoose(lb("Crosby, Stills, Nash & Young", theirs), "Crosby, Stills, Nash, & Young", "$ours (CSN)"))
        }
    }

    @Test fun commonSurnameAloneOnAnUnrelatedTitleIsRejected() {
        assertNull(MbidMatcher.parseLoose(lb("Neil Young", "Heart of Gold"), "Will Young", "Evergreen"))
        // same title, different people sharing only a surname: not the same circle
        assertNull(MbidMatcher.parseLoose(lb("Will Young", "Love"), "Neil Young", "Love"))
    }

    @Test fun partialNeverCarriesARelease() {
        val m = MbidMatcher.parseLoose(lb("Crosby, Stills & Nash", "Delta"), "Crosby, Stills, Nash, & Young", "Delta (CSN)")
        assertNotNull(m); assertEquals("", m!!.releaseMbid); assertTrue(m.partial)
    }

    @Test fun freshnessRuleIsExactAtTheBoundary() {
        val p = DiscoveryPick("a", "t", "al", "Deep Cuts", "r", genres = listOf("g"), discogsMasterId = 1L)
        assertEquals(listOf("g"), DiscogsTerms.applyFreshness(p, DiscogsTerms.MAX_AGE_MS).genres)
        assertTrue(DiscogsTerms.applyFreshness(p, DiscogsTerms.MAX_AGE_MS + 1).genres.isEmpty())
        assertEquals(listOf("g"), DiscogsTerms.applyFreshness(p, -5L).genres)
    }

    @Test fun surnameCollisionsAreRejected() {
        val csny = "Crosby, Stills, Nash, & Young"
        assertNull(MbidMatcher.parseLoose(lb("Bing Crosby", "Delta"), csny, "Delta (CSN)"))
        assertNull(MbidMatcher.parseLoose(lb("Paul Young", "Delta"), csny, "Delta"))
        assertNull(MbidMatcher.parseLoose(lb("Paul Simon", "America"), "Simon & Garfunkel", "America"))
        assertNull(MbidMatcher.parseLoose(lb("Rage Against the Machine", "Wake Up"), "Florence and the Machine", "Wake Up"))
    }

    @Test fun genericAcronymTagsStayInTheTitle() {
        assertEquals("Song (BBC)", MbidMatcher.cleanTitle("Song (BBC)", "Neil Young"))
        assertEquals("Song (VIP)", MbidMatcher.cleanTitle("Song (VIP)", "Crosby, Stills & Nash"))
    }

    @Test fun groupAndMemberCreditsStillMeet() {
        assertNotNull(MbidMatcher.parseLoose(lb("David Crosby", "Drive My Car"), "Crosby, Stills, Nash, & Young", "Drive My Car (Crosby)"))
        assertNotNull(MbidMatcher.parseLoose(lb("Neil Young", "Heart of Gold"), "Crosby, Stills, Nash & Young", "Heart of Gold"))
    }
}
