package io.github.brownkemosabe.dynamoscrobble

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** ListenBrainz is played by a stand-in: nothing here reaches a real account. */
class DeletePlayTest {
    private fun row(artist: String, title: String, at: Long, id: Long = 1L) = HistoryListenRow(id, "Spotify", artist, title, "", TrackNormalizer.normalizeArtist(artist), TrackNormalizer.normalizeTitle(title), 0L, at, "", "", "", emptyList(), "", "", false)

    private fun listen(at: Long, artist: String, title: String, msid: String) = """{"listened_at":$at,"recording_msid":"$msid","track_metadata":{"artist_name":"$artist","track_name":"$title"}}"""

    private class Stand(val listens: String, val readCode: Int = 200, val deleteCode: Int = 200) {
        val deleted = ArrayList<String>(); var asked = ""
        val client: OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.request()
            val post = r.method == "POST"
            if (post) { val b = okio.Buffer(); r.body!!.writeTo(b); deleted.add(b.readUtf8()) } else asked = r.url.toString()
            assertEquals("Token t", r.header("Authorization"))
            val code = if (post) deleteCode else readCode
            val body = if (post) "{}" else """{"payload":{"listens":[$listens]}}"""
            Response.Builder().request(r).protocol(Protocol.HTTP_1_1).code(code).message("x").body(body.toResponseBody()).build()
        }.build()
        val account = DeletePlay.Account("t", "some one", client)
    }

    private fun remote(at: Long, artist: String = "Yes", title: String = "Roundabout", msid: String = "m$at") = DeletePlay.Remote(at, msid, artist, title)

    @Test fun onlyWhatWasShownIsDeletedAndThePhoneFollows() {
        val s = Stand(listOf(listen(1000, "Yes", "Roundabout", "a"), listen(1002, "Yes", "Roundabout", "b"), listen(1500, "Yes", "Roundabout", "later"), listen(1001, "Yes", "Heart of the Sunrise", "other"), listen(1000, "Halden", "Roundabout", "else")).joinToString(","))
        val rows = listOf(row("Yes", "Roundabout", 1000))
        val found = DeletePlay.find(s.account, rows, emptyList())!!
        assertEquals(listOf("a", "b"), found.map { it.msid })
        assertTrue(s.asked, "/1/user/some%20one/listens?min_ts=819&max_ts=1181" in s.asked)
        assertTrue("finding deletes nothing", s.deleted.isEmpty())
        var forgotten: List<DeletePlay.Remote>? = null
        assertEquals(DeletePlay.Outcome.BOTH, DeletePlay.run(s.account, found) { forgotten = it })
        assertEquals(found, forgotten); assertEquals(2, s.deleted.size)
        assertEquals("a", org.json.JSONObject(s.deleted[0]).getString("recording_msid")); assertEquals(1000L, org.json.JSONObject(s.deleted[0]).getLong("listened_at"))
    }

    @Test fun anotherPlayThatStaysKeepsItsListen() {
        val mine = row("Yes", "Roundabout", 1000)
        assertEquals("a repeat heard by the phone", listOf(1000L), DeletePlay.copies(listOf(remote(1000), remote(1100)), listOf(mine), listOf(row("Yes", "Roundabout", 1100, 2))).map { it.listenedAt })
        assertEquals("an end-stamped copy", listOf(1000L, 1150L), DeletePlay.copies(listOf(remote(1000), remote(1150)), listOf(mine)).map { it.listenedAt })
        val both = row("Yes & Halden", "Roundabout", 1030, 3)
        assertEquals("the other credit has its own line", listOf("m1000"), DeletePlay.copies(listOf(remote(1000), remote(1030, "Yes & Halden")), listOf(mine), listOf(both)).map { it.msid })
        assertTrue("too far away", DeletePlay.copies(listOf(remote(1400)), listOf(mine)).isEmpty())
    }

    @Test fun nothingLeavesThePhoneWhenListenBrainzFails() {
        assertNull(DeletePlay.find(Stand("", readCode = 503).account, listOf(row("Yes", "Roundabout", 1000)), emptyList()))
        assertEquals(DeletePlay.Outcome.FAILED, DeletePlay.run(Stand("", deleteCode = 401).account, listOf(remote(1000))) { throw AssertionError("removed from the phone") })
        var calls = 0
        val half = OkHttpClient.Builder().addInterceptor { c -> Response.Builder().request(c.request()).protocol(Protocol.HTTP_1_1).code(if (++calls == 1) 200 else 429).message("x").body("{}".toResponseBody()).build() }.build()
        assertEquals(DeletePlay.Outcome.PARTIAL, DeletePlay.run(DeletePlay.Account("t", "u", half), listOf(remote(1000), remote(1002))) { throw AssertionError("removed from the phone") })
    }

    @Test fun noCopyAndNoAccountStillClearThePhone() {
        var n = 0
        assertEquals(DeletePlay.Outcome.NO_COPY, DeletePlay.run(Stand("").account, emptyList()) { n++ })
        assertEquals(DeletePlay.Outcome.PHONE_ONLY, DeletePlay.run(null, emptyList()) { n++ })
        assertEquals(2, n)
    }

    @Test fun aWaitingPayloadIsMatchedByTimeAndSong() {
        val r = row("Yes", "Roundabout", 1000)
        fun p(at: Long, a: String, t: String) = ListenBrainzClient(java.io.File(System.getProperty("java.io.tmpdir"), "dp-test"))
            .let { """{"listened_at":$at,"track_metadata":{"artist_name":"$a","track_name":"$t"}}""" }
        assertTrue(isThisPlay(p(1001, "Yes", "Roundabout"), r))
        assertFalse(isThisPlay(p(1100, "Yes", "Roundabout"), r))
        assertFalse(isThisPlay(p(1000, "Yes", "Long Distance"), r))
        assertFalse(isThisPlay("not json", r))
    }
}
