package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class MbidMatcherTest {
    private val good = """{"recording_mbid":"r1","release_mbid":"l1","artist_mbids":["a1","a2"],"recording_name":"Kind Woman","artist_credit_name":"Buffalo Springfield"}"""

    @Test fun exactMatchIsAccepted() {
        val m = MbidMatcher.parse(good, "Buffalo Springfield", "Kind Woman")
        assertNotNull(m); assertEquals("r1", m!!.recordingMbid); assertEquals(listOf("a1", "a2"), m.artistMbids)
    }
    @Test fun differentTitleIsRejected() = assertNull(MbidMatcher.parse(good, "Buffalo Springfield", "Mr. Soul"))
    @Test fun differentArtistIsRejected() = assertNull(MbidMatcher.parse(good, "Neil Young", "Kind Woman"))
    @Test fun emptyOrBrokenAnswerIsNoMatch() {
        assertNull(MbidMatcher.parse("{}", "a", "b")); assertNull(MbidMatcher.parse("nope", "a", "b"))
    }
    @Test fun releaseNameIsKeptAndSurvivesEncoding() {
        val j = """{"recording_mbid":"r1","release_mbid":"l1","release_name":"Greatest | Hits","recording_name":"Kind Woman","artist_credit_name":"Buffalo Springfield"}"""
        val m = MbidMatcher.parse(j, "Buffalo Springfield", "Kind Woman")!!
        assertEquals("Greatest | Hits", m.releaseName)
        assertEquals("l1", MbidMatcher.decode(MbidMatcher.encode(m))!!.releaseMbid)
    }
    @Test fun encodeRoundTrips() {
        val m = MbidMatch("r", "l", listOf("a", "b"), "Album")
        assertEquals(m, MbidMatcher.decode(MbidMatcher.encode(m)))
    }
}

class MbidPartialMatchTest {
    private fun lb(artist: String, title: String) = """{"recording_mbid":"r9","release_mbid":"lX","artist_mbids":["a1"],"recording_name":"$title","artist_credit_name":"$artist"}"""
    @Test fun trailingGroupTagIsStripped() {
        assertEquals("Find The Cost Of Freedom", MbidMatcher.cleanTitle("Find The Cost Of Freedom (CSN)", "Crosby, Stills, Nash, & Young"))
        assertEquals("50/50", MbidMatcher.cleanTitle("50/50 (Stills)", "Crosby, Stills, Nash, & Young"))
        assertEquals("Drive My Car", MbidMatcher.cleanTitle("Drive My Car (Crosby)", "Crosby, Stills, Nash, & Young"))
    }
    @Test fun realQualifiersStay() {
        assertEquals("Woodstock (Live)", MbidMatcher.cleanTitle("Woodstock (Live)", "Crosby, Stills, Nash & Young"))
        assertEquals("Song (Demo)", MbidMatcher.cleanTitle("Song (Demo)", "Neil Young"))
    }
    @Test fun artistCreditsSplit() {
        assertEquals(listOf("crosby", "stills", "nash", "young"), MbidMatcher.artistParts("Crosby, Stills, Nash, & Young"))
        assertEquals(listOf("crosby", "nash"), MbidMatcher.artistParts("Crosby / Nash"))
    }
    @Test fun csnTrackUnderCsnyCreditIsFoundButPartial() {
        val m = MbidMatcher.parseLoose(lb("Crosby, Stills & Nash", "Delta"), "Crosby, Stills, Nash, & Young", "Delta (CSN)")!!
        org.junit.Assert.assertTrue(m.partial); assertEquals("", m.releaseMbid); assertEquals("r9", m.recordingMbid)
    }
    @Test fun memberCreditMatchesGroupCredit() {
        assertNotNull(MbidMatcher.parseLoose(lb("Stephen Stills", "Treetop Flyer"), "Stills-Young Band / Stills", "Treetop Flyer"))
        assertNotNull(MbidMatcher.parseLoose(lb("Buffalo Springfield", "Kind Woman"), "Stills, Young", "Kind Woman"))
    }
    @Test fun differentTitleOrUnrelatedArtistStaysRejected() {
        assertNull(MbidMatcher.parseLoose(lb("Crosby, Stills & Nash", "After the Dolphin"), "Crosby, Stills, Nash, & Young", "Haven't We Lost Enough (CSN)"))
        assertNull(MbidMatcher.parseLoose(lb("Taylor Swift", "Delta"), "Crosby, Stills, Nash, & Young", "Delta (CSN)"))
    }
    @Test fun partialFlagSurvivesCache() {
        val m = MbidMatch("r", "", listOf("a"), "", partial = true)
        assertEquals(m, MbidMatcher.decode(MbidMatcher.encode(m)))
        assertEquals(false, MbidMatcher.decode("r|l|a|Album")!!.partial)
    }
    @Test fun auditSampleIsSpreadAcrossArtists() {
        val pairs = (1..30).map { "CSNY" to "t$it" } + listOf("Other" to "x", "Another" to "y")
        val s = MbidAudit.spread(pairs, perArtist = 3, limit = 40)
        assertEquals(5, s.size)
    }
}

class MbidAuditTest {
    @org.junit.Test fun dueOnlyAfterAWeek() {
        val week = MbidAudit.INTERVAL_MS
        org.junit.Assert.assertTrue(MbidAudit.due(0L, week))
        org.junit.Assert.assertFalse(MbidAudit.due(1_000L, week))
        org.junit.Assert.assertTrue(MbidAudit.due(1_000L, week + 1_000L))
    }
}
