package com.example.listenbrainzpoweramp

import org.junit.Assert.assertEquals
import org.junit.Test

class HueSoundTest {
    @Test fun colourReleasesBecomeAlbumPicksWithDirectCovers() {
        val body = """{"payload":{"releases":[
            {"artist_name":"A","release_name":"B","release_mbid":"m1","caa_id":7},
            {"artist_name":"A","release_name":"B","release_mbid":"m2","caa_id":8},
            {"artist_name":"","release_name":"C"}]}}"""
        val picks = DiscoveryEngine.parseColourReleases(body)
        assertEquals(1, picks.size)
        assertEquals("https://coverartarchive.org/release/m1/7-250.jpg", picks[0].imageUrl)
        assertEquals("album", picks[0].entityType)
        assertEquals(0, DiscoveryEngine.parseColourReleases("oops").size)
    }
}
