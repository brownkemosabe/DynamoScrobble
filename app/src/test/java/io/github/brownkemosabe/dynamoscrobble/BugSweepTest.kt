package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Test

class BugSweepTest {
    private fun body(name: String, score: Int) =
        """{"artists":[{"name":"$name","score":$score,"tags":[{"name":"rock","count":3},{"name":"folk","count":5}]}]}"""

    @Test fun tagsComeOnlyFromTheArtistAsked() {
        assertEquals(listOf("folk", "rock"), TagEnrichmentEngine.parseArtistTags(body("Neil Young", 100), "Neil Young"))
        assertEquals(emptyList<String>(), TagEnrichmentEngine.parseArtistTags(body("Paul Young", 100), "Neil Young"))
        assertEquals(emptyList<String>(), TagEnrichmentEngine.parseArtistTags(body("Neil Young", 60), "Neil Young"))
    }

    @Test(expected = Exception::class) fun aBadBodyIsAFailureNotEmptyTags() {
        TagEnrichmentEngine.parseArtistTags("Service Unavailable", "Neil Young")
    }
}
