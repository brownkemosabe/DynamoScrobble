package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BandcampRecsTest {
    @Test fun buildsSafeGenreDiscoverAndSearchUrls() {
        assertEquals("post-rock", BandcampRecs.tagSlug("Post Rock"))
        assertEquals("r-b-soul", BandcampRecs.tagSlug("R&B"))
        assertEquals("r-b-soul", BandcampRecs.tagSlug("Soul & R&B"))
        assertEquals("soundtrack", BandcampRecs.tagSlug("Film & Stage"))
        assertEquals("https://bandcamp.com/discover/modal-jazz", BandcampRecs.discoverGenreUrl("Modal Jazz"))
        assertEquals("https://bandcamp.com/discover/r-b-soul", BandcampRecs.discoverGenreUrl("Soul & R&B"))
        assertEquals("https://bandcamp.com/discover/soundtrack", BandcampRecs.discoverGenreUrl("Film & Stage"))
        assertNull(BandcampRecs.discoverGenreUrl("   "))
        assertNull(BandcampRecs.discoverGenreUrl("!!!"))
        assertNull(BandcampRecs.discoverGenreUrl("a".repeat(61)))
        assertEquals("https://bandcamp.com/search?q=Kiasmos+Blurred", BandcampRecs.searchUrl("Kiasmos Blurred"))
    }
}
