package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Test

class PlayCopiesTest {
    private var id = 0L
    private fun p(at: Long, title: String, source: String, seconds: Long = 0L, artist: String = "a") = PlayCopies.Play(++id, at, seconds, artist, title, source)
    private fun left(vararg l: PlayCopies.Play) = PlayCopies.find(l.sortedWith(compareBy({ it.at }, { it.id }))).size

    @Test fun anAlbumHeldTwiceCountsOnce() {
        val songs = listOf("one" to 300L, "two" to 214L, "three" to 600L, "four" to 90L)
        var t = 10_000L
        val all = songs.flatMap { (s, d) -> val start = t; t += d; listOf(p(start, s, "ListenBrainz"), p(t, s, "spotify.com", d)) }
        val out = PlayCopies.find(all.sortedWith(compareBy({ it.at }, { it.id })))
        assertEquals(all.filter { it.source == "ListenBrainz" }.map { it.id }.toSet(), out)
    }

    @Test fun aSongPlayedTwiceStaysTwo() = assertEquals(2, left(
        p(0, "x", "ListenBrainz"), p(200, "x", "spotify.com", 200), p(200, "x", "ListenBrainz"), p(400, "x", "spotify.com", 200)))

    @Test fun aSecondPlayOnlyOneServiceSawIsKept() = assertEquals(1, left(
        p(0, "x", "ListenBrainz"), p(200, "x", "spotify.com", 200), p(200, "x", "ListenBrainz")))

    @Test fun aPausedSongIsOnePlayButNotWhenSomethingElseCameBetween() {
        assertEquals(1, left(p(0, "x", "ListenBrainz"), p(1_800, "x", "spotify.com", 200)))
        assertEquals(0, left(p(0, "x", "ListenBrainz"), p(900, "y", "spotify.com", 200, "b"), p(1_800, "x", "spotify.com", 200)))
    }

    @Test fun differentSpellingsOfOnePlayMatchByTheirTimes() {
        assertEquals(1, left(p(0, "on the other side of town", "ListenBrainz"), p(214, "other side of town", "spotify.com", 214)))
        assertEquals(0, left(p(0, "on the other side of town", "ListenBrainz"), p(300, "other side of town", "spotify.com", 214)))
    }

    @Test fun oneAppNeverCopiesItselfAndOtherArtistsNeverMatch() {
        assertEquals(0, left(p(0, "x", "Poweramp", 60), p(60, "x", "Poweramp", 60)))
        assertEquals(0, left(p(0, "x", "ListenBrainz"), p(100, "x", "ListenBrainz")))
        assertEquals(0, left(p(0, "x", "ListenBrainz"), p(200, "x", "spotify.com", 200, "b")))
    }

    @Test fun twoNamedServicesOverOnePlay() {
        assertEquals(1, left(p(0, "x", "Spotify (Live)", 200), p(200, "x", "spotify.com", 200)))
        assertEquals(0, left(p(0, "x", "Poweramp", 200), p(900, "x", "spotify.com", 200)))
    }

    @Test fun aRepeatMuchLaterIsASecondPlay() = assertEquals(0, left(p(0, "x", "ListenBrainz"), p(3_000, "x", "spotify.com", 200)))

    @Test fun eachCopyNamesThePlayItBelongsTo() {
        val a = p(0, "x", "ListenBrainz"); val b = p(1_500, "x", "spotify.com", 200)
        assertEquals(mapOf(a.id to b.id), PlayCopies.pairs(listOf(a, b)))
    }
}
