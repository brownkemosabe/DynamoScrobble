package io.github.brownkemosabe.dynamoscrobble

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtistGenresTest {
    private val a = "aaaaaaaa-0000-4000-8000-000000000001"
    private val b = "aaaaaaaa-0000-4000-8000-000000000002"
    private fun tag(t: String, n: Int, who: String = a, genre: Boolean = true) = JSONObject().put("tag", t).put("count", n).put("artist_mbid", who).apply { if (genre) put("genre_mbid", "g") }
    private fun rec(credit: String, people: List<Pair<String, String>>, vararg tags: JSONObject) = JSONObject()
        .put("artist", JSONObject().put("name", credit).put("artists", JSONArray(people.map { JSONObject().put("name", it.first).put("artist_mbid", it.second) })))
        .put("tag", JSONObject().put("artist", JSONArray(tags.toList())))

    @Test fun aBandIsFoundHoweverItsNameIsSpelled() {
        val f = ArtistFiles.fromRecording(rec("Ada Moss and the Hill\u2010Kings", listOf("Ada Moss and the Hill\u2010Kings" to a), tag("soul", 2), tag("funk", 1)), "Ada Moss & The Hill-Kings")
        assertEquals(a, f?.mbid); assertEquals(listOf("soul", "funk"), f?.genres)
    }

    @Test fun aPlayMatchedToTheWrongRecordingTeachesNothing() {
        assertNull(ArtistFiles.fromRecording(rec("Other Band", listOf("Other Band" to b), tag("metal", 9, b)), "Ada Moss"))
        assertNull(ArtistFiles.fromRecording(null, "Ada Moss"))
        assertNull(ArtistFiles.fromRecording(JSONObject("{\"artist\":{}}"), "Ada Moss"))
    }

    @Test fun aGuestsGenresAreNotTheArtists() {
        val f = ArtistFiles.fromRecording(rec("Ada Moss feat. Bo Lind", listOf("Ada Moss" to a, "Bo Lind" to b), tag("folk", 3), tag("house", 8, b)), "Ada Moss")
        assertEquals(listOf("folk"), f?.genres)
    }

    @Test fun aPairCreditedAsTwoPeopleHasNoIdOfItsOwn() {
        val f = ArtistFiles.fromRecording(rec("Moss & Lind", listOf("Ada Moss" to a, "Bo Lind" to b), tag("folk", 3), tag("rock", 5, b)), "Moss & Lind")
        assertEquals("", f?.mbid); assertEquals(listOf("rock", "folk"), f?.genres)
    }

    @Test fun onlyRealGenresWithEnoughVotesCount() {
        val g = ArtistFiles.genres(JSONArray(listOf(tag("german", 14, genre = false), tag("opera", 4), tag("polka", 1), tag("", 9), tag("waltz", -2))))
        assertEquals(listOf("opera"), g)
        assertTrue(ArtistFiles.genres(null).isEmpty())
    }

    @Test fun equalVotesGoToTheKindMostOfThemPointTo() {
        assertEquals("soul", ArtistFiles.genres(JSONArray(listOf(tag("smooth jazz", 1), tag("soul", 1), tag("smooth soul", 1)))).first())
        assertEquals("jazz", ArtistFiles.genres(JSONArray(listOf(tag("soul", 2), tag("jazz", 5), tag("smooth soul", 4)))).first())
    }

    @Test fun brokenAnswersAreHarmless() {
        for (bad in listOf("", "null", "{}", "[1,null,{}]", "<html>", "[{\"artist_mbid\":\"x\"}]")) assertTrue(bad, ArtistFiles.artists(bad).isEmpty())
        assertNull(SimilarHits.parse("<html>busy</html>", listOf(a)))
        assertEquals(emptyList<SimilarHit>(), SimilarHits.parse("[]", listOf(a))?.get(a))
    }

    @Test fun similarArtistsAreSplitBySeedOnceEachAndTheLongTailIsDropped() {
        fun hit(n: String, s: Int, seed: String) = JSONObject().put("name", n).put("artist_mbid", b).put("score", s).put("reference_mbid", seed)
        val m = SimilarHits.parse(JSONArray(listOf(hit("Near", 100, a), hit("The Near", 100, a), hit("Mid", 40, a), hit("Chance", 2, a), hit("Else", 7, b), hit("Nobody", 5, "other"))).toString(), listOf(a, b))!!
        assertEquals(listOf("Near", "Mid"), m[a]!!.map { it.name }); assertEquals(1.0, m[b]!!.single().closeness, 0.0)
    }

    @Test fun genresThatShareAnAudienceAreNotACase() {
        assertFalse(ReasonCheck.unrelated(listOf("rock", "classic rock"), listOf("folk")))
        assertFalse(ReasonCheck.unrelated(listOf("jazz"), emptyList()))
        assertFalse(ReasonCheck.unrelated(listOf("metal", "hard rock", "rock music"), listOf("hard rock", "heavy metal")))
        assertTrue(ReasonCheck.unrelated(listOf("rock", "folk rock"), listOf("gothic metal", "heavy metal")))
        assertTrue(ReasonCheck.unrelated(listOf("soul", "jazz"), listOf("house", "electronic")))
    }

    @Test fun manyIdsAreWrittenOnceAndKept() {
        var writes = 0; var saved: String? = null
        val s = MbidStore({ saved }, { saved = it; writes++ }, { 1_000L })
        s.putAll(mapOf("ada moss" to a, "" to b)); s.putAll(emptyMap())
        assertEquals(1, writes)
        assertEquals(MbidStore.Hit.Found(a), MbidStore({ saved }, {}, { 2_000L }).get("ada moss"))
    }
}
