package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.*
import org.junit.Test

class SourcePolicyTest {
    @Test fun restrictedAndUnconfirmedSourcesAreOff() {
        assertFalse(SourcePolicy.allowed("Deezer"))
        assertFalse(SourcePolicy.allowed("Music Map"))
        assertFalse(SourcePolicy.allowed("Unknown Service"))
        assertTrue(SourcePolicy.allowed("ListenBrainz"))
        assertFalse(SourcePolicy.allowed("Last.fm")) // reads are off; the app only sends scrobbles to it
    }

    @Test fun mergeIgnoresDisallowedSources() {
        val c = listOf(
            SimilarCandidate("Alpha", "Deezer", 0, 3),
            SimilarCandidate("Beta", "Music Map", 0, 3),
            SimilarCandidate("Gamma", "ListenBrainz", 1, 3),
        )
        val out = SimilarArtistConsensus.merge(c, "Seed")
        assertEquals(listOf("Gamma"), out.map { it.name })
    }

    @Test fun agreementStillOutranksSingleSource() {
        val c = listOf(
            SimilarCandidate("One", "ListenBrainz", 0, 5),
            SimilarCandidate("Two", "ListenBrainz", 2, 5),
            SimilarCandidate("Two", "MusicBrainz", 2, 5),
        )
        assertEquals("Two", SimilarArtistConsensus.merge(c, "Seed").first().name)
    }
}
