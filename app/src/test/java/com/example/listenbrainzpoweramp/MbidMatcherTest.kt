package com.example.listenbrainzpoweramp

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

class MbidAuditTest {
    @org.junit.Test fun dueOnlyAfterAWeek() {
        val week = MbidAudit.INTERVAL_MS
        org.junit.Assert.assertTrue(MbidAudit.due(0L, week))
        org.junit.Assert.assertFalse(MbidAudit.due(1_000L, week))
        org.junit.Assert.assertTrue(MbidAudit.due(1_000L, week + 1_000L))
    }
}
