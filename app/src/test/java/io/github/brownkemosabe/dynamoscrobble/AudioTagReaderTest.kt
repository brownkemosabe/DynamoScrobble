package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AudioTagReaderTest {

    /** Optional local fixtures: set DYNAMO_TEST_SAMPLES to a folder holding the sample files; tests are skipped otherwise. */
    private fun sample(name: String): File {
        val dir = System.getenv("DYNAMO_TEST_SAMPLES").orEmpty()
        val f = File(dir, name)
        org.junit.Assume.assumeTrue("Set DYNAMO_TEST_SAMPLES to run this fixture test", dir.isNotBlank() && f.exists())
        return f
    }

    @Test
    fun parsesSampleMp3WithMbids() {
        val mp3 = sample("01 - Moksha.mp3")
        val tags = AudioTagReader.readFromFile(mp3)
        assertNotNull(tags)
        tags!!
        assertEquals("Caspian", tags.artist)
        assertEquals("Moksha", tags.title)
        assertEquals("The Four Trees", tags.album)
        assertEquals("2117afca-c69d-3225-bd8c-ac469ef043cd", tags.releaseMbid)
        assertEquals(listOf("f8a5d80c-a6b7-414c-9482-c5d710171622"), tags.artistMbids)
        assertEquals("0cdba064-9042-40f4-9862-28eee6206aa0", tags.recordingMbid)
        assertEquals("8ca8dcc0-83fa-3b04-9498-e1dae903600f", tags.releaseTrackMbid)
        assertTrue(tags.hasAnyMbids)
    }

    @Test
    fun parsesSampleM4aWithMbids() {
        val m4a = sample("01 - The Dead Flag Blues.m4a")
        val tags = AudioTagReader.readFromFile(m4a)
        assertNotNull(tags)
        tags!!
        assertEquals("Godspeed You! Black Emperor", tags.artist)
        assertEquals("The Dead Flag Blues", tags.title)
        assertEquals("F♯ A♯ ∞", tags.album)
        assertEquals("771ae005-6f8b-4831-9350-c3a7fdcb2442", tags.releaseMbid)
        assertEquals(listOf("3648db01-b29d-4ab9-835c-83f6a5068fe4"), tags.artistMbids)
        assertEquals("96396ccc-239e-42cd-8f3e-b40b0818d4cb", tags.recordingMbid)
        assertEquals("b1817f1a-6c89-362e-ad3b-ba812f4c095c", tags.releaseTrackMbid)
        assertTrue(tags.hasAnyMbids)
    }

    @Test
    fun pathResolverNormalizesAllPowerampFormats() {
        val c1 = PowerampPathResolver.directFileCandidates("primary/Music/Rock/Song.mp3")
        assertTrue(c1.any { it.path == "/storage/emulated/0/Music/Rock/Song.mp3" })

        val c2 = PowerampPathResolver.directFileCandidates("/storage/emulated/0/Music/Rock/Song.mp3")
        assertEquals("/storage/emulated/0/Music/Rock/Song.mp3", c2.first().path)

        val saf1 = PowerampPathResolver.safDocumentIdCandidates("primary/Music/Rock/Song.mp3")
        assertEquals(listOf("primary:Music/Rock/Song.mp3"), saf1)

        val saf2 = PowerampPathResolver.safDocumentIdCandidates("/storage/emulated/0/Music/Rock/Song.mp3")
        assertEquals(listOf("primary:Music/Rock/Song.mp3"), saf2)
    }
}
