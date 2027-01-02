package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Stress tests for curation alignment (genre clashes, local/history exclusion for new artists)
 * and cover sourcing (Wikipedia redirects/cycles/placeholders + Archive.org CC contingency).
 */
class CurationAndCoverStressTest {

    @Test fun reasonCheckBlocksCrossGenreClashesAndNeverMislabelsUnknowns() {
        assertEquals(
            ReasonCheck.Fit.SIMILAR,
            ReasonCheck.fit(ArtistNovelty.key("Pharoah Sanders"), ArtistNovelty.key("Ornette Coleman"), setOf(ArtistNovelty.key("Ornette Coleman")), "Jazz", "Jazz"),
        )
        assertEquals(
            ReasonCheck.Fit.CLASH,
            ReasonCheck.fit(ArtistNovelty.key("Crosby & Nash"), ArtistNovelty.key("Evanescence"), setOf(ArtistNovelty.key("Evanescence")), "Folk", "Metal"),
        )
        assertNull(ReasonCheck.radioReason(ReasonCheck.Fit.CLASH, "Crosby & Nash", "Metal"))
        assertTrue(ReasonCheck.clashes("Rock", "Folk"))
        assertTrue(ReasonCheck.clashes("Rock", "Jazz"))
        assertFalse(ReasonCheck.clashes("Jazz", "jazz"))
        assertFalse(ReasonCheck.clashes("Rock", ""))
        assertEquals(
            "From a radio built around Pharoah Sanders",
            ReasonCheck.radioReason(
                ReasonCheck.fit(ArtistNovelty.key("Pharoah Sanders"), ArtistNovelty.key("Unknown Act"), emptySet(), "Jazz", ""),
                "Pharoah Sanders",
                "",
            ),
        )
    }

    @Test fun newArtistExclusionDropsLocalDriveOnePlayDormantAndShelfArtists() {
        val now = 1_798_000_000L
        val stats = listOf(
            ArtistStat("oneplay", "One Play Band", plays = 1, plays90 = 1, plays30 = 1, durationMs = 180_000L, lastPlayed = now - 3_600L),
            ArtistStat("dormant", "Dormant Duo", plays = 10, plays90 = 0, plays30 = 0, durationMs = 900_000L, lastPlayed = now - 500L * 86_400L),
            ArtistStat("familiar", "Familiar Quartet", plays = 80, plays90 = 20, plays30 = 5, durationMs = 5_000_000L, lastPlayed = now - 86_400L),
        )
        val index = ArtistNovelty.index(stats)
        val localAndDrive = setOf("Local Folder Trio", "Drive Archive Band").map { ArtistNovelty.key(it) }.toSet()
        val shelf = setOf(ArtistNovelty.key("Shelf Artist"))
        val excluded = ArtistNovelty.familiarKeys(index, now) + localAndDrive + index.filterValues { it.plays > 0 }.keys + shelf

        val candidates = listOf(
            SimilarCandidate("One Play Band", "ListenBrainz", 0, 10),
            SimilarCandidate("Dormant Duo", "ListenBrainz", 1, 10),
            SimilarCandidate("Familiar Quartet", "ListenBrainz", 2, 10),
            SimilarCandidate("Local Folder Trio", "ListenBrainz", 3, 10),
            SimilarCandidate("Drive Archive Band", "ListenBrainz", 4, 10),
            SimilarCandidate("Shelf Artist", "ListenBrainz", 5, 10),
            SimilarCandidate("Truly Unheard Artist", "ListenBrainz", 6, 10),
        )
        val merged = SimilarArtistConsensus.merge(candidates, seed = "Seed Artist", exclude = excluded)
        assertEquals(listOf("Truly Unheard Artist"), merged.map { it.name })
    }

    @Test fun archiveOrgCcCoverParserEnforcesLicenseMatchAndSafeIdentifiers() {
        val okJson = """
            {"response":{"docs":[
              {"identifier":"ghost-ep-2019","title":"Ghost EP","creator":"Filmy Ghost","licenseurl":"https://creativecommons.org/licenses/by-nc-nd/4.0/"}
            ]}}
        """.trimIndent()
        val hit = ArtworkRepository.parseArchiveCcCoverJson(okJson, "Filmy Ghost", "Ghost EP")
        assertNotNull(hit)
        assertEquals("https://archive.org/services/img/ghost-ep-2019", hit!!.imageUrl)

        val arrayCreator = """
            {"response":{"docs":[
              {"identifier":"duo_rec_01","title":"Night Sessions","creator":["Alice Tone","Bob Reed"],"licenseurl":"http://creativecommons.org/licenses/by/4.0/"}
            ]}}
        """.trimIndent()
        assertEquals(
            "https://archive.org/services/img/duo_rec_01",
            ArtworkRepository.parseArchiveCcCoverJson(arrayCreator, "Alice Tone", "Night Sessions")?.imageUrl,
        )

        // Missing or non-CC license must be rejected.
        val noCc = """{"response":{"docs":[{"identifier":"bootleg-1","title":"Ghost EP","creator":"Filmy Ghost","licenseurl":"https://example.com/all-rights"}]}}"""
        assertNull(ArtworkRepository.parseArchiveCcCoverJson(noCc, "Filmy Ghost", "Ghost EP"))

        // Mismatched creator/title must be rejected.
        val mismatch = """{"response":{"docs":[{"identifier":"radio-show","title":"Easy Rider Show","creator":"Mae West","licenseurl":"https://creativecommons.org/publicdomain/"}]}}"""
        assertNull(ArtworkRepository.parseArchiveCcCoverJson(mismatch, "Various", "Easy Rider"))

        // Unsafe identifiers must be rejected.
        for (badId in listOf("../secret", "id?x=1", "a", "bad id with spaces")) {
            val bad = """{"response":{"docs":[{"identifier":"$badId","title":"Ghost EP","creator":"Filmy Ghost","licenseurl":"https://creativecommons.org/licenses/by/4.0/"}]}}"""
            assertNull("should reject $badId", ArtworkRepository.parseArchiveCcCoverJson(bad, "Filmy Ghost", "Ghost EP"))
        }

        // Malformed JSON returns null cleanly.
        assertNull(ArtworkRepository.parseArchiveCcCoverJson("not json", "A", "B"))
        assertNull(ArtworkRepository.parseArchiveCcCoverJson("", "A", "B"))
    }

    @Test fun wikipediaRedirectCyclesAndNonMusicalDescriptionsFailSafely() {
        val cycleJson = """
            {"query":{
              "redirects":[{"from":"Alias A","to":"Alias B"},{"from":"Alias B","to":"Alias A"}],
              "pages":[{"title":"Alias A","description":"American jazz trumpeter","thumbnail":{"source":"https://thumb.wikimedia.org/trumpeter.jpg"}}]
            }}
        """.trimIndent()
        val parsed = FastCovers.parsePages(cycleJson)!!
        assertEquals("https://thumb.wikimedia.org/trumpeter.jpg", FastCovers.pickPage(parsed, FastCovers.Page("Alias B", "")))

        val nonMusical = listOf(
            "Lakota war leader (c. 1840–1877)",
            "Radio frequency band",
            "Working group within a committee",
            "Blood group classification",
            "Metal container",
            "Topics referred to by the same term",
            "1979 studio album by Prince",
            "1998 studio album by South Korean boy band Example",
            "Boys' school and girls' school group",
        )
        nonMusical.forEach { desc ->
            assertFalse("must reject: $desc", FastCovers.isMusicianDescription(desc))
        }
        val musical = listOf(
            "American rock band",
            "British singer and songwriter (born 1959)",
            "American jazz saxophonist (1936–2021)",
            "American rapper and producer (born 1977)",
            "South Korean boy band",
            "English girl group",
            "Irish boy band",
            "American girl group",
            "British and American supergroup",
        )
        musical.forEach { desc ->
            assertTrue("must accept: $desc", FastCovers.isMusicianDescription(desc))
        }

        val badThumbs = """
            {"query":{"pages":[
              {"title":"A","description":"Rock band","thumbnail":{"source":"https://thumb.wikimedia.org/No_image_available.svg.png"}},
              {"title":"B","description":"Rock band","thumbnail":{"source":"https://thumb.wikimedia.org/Ambox_important.png"}},
              {"title":"C","description":"Rock band","thumbnail":{"source":"https://thumb.wikimedia.org/Question_book-new.svg.png"}},
              {"title":"D","description":"Rock band","thumbnail":{"source":"https://thumb.wikimedia.org/Wiki_letter_w.png"}}
            ]}}
        """.trimIndent()
        assertTrue(FastCovers.parsePages(badThumbs)!!.isEmpty())
    }

    @Test fun artistThumbnailFallbackGuardsNonArtistAndVariousEntries() {
        assertTrue(ArtworkRepository.shouldTryArtistFallback("album", "Nusrat Fateh Ali Khan"))
        assertTrue(ArtworkRepository.shouldTryArtistFallback("track", "Pink Floyd"))
        assertTrue(ArtworkRepository.shouldTryArtistFallback("history", "Karyn White"))
        assertFalse(ArtworkRepository.shouldTryArtistFallback("artist", "Pink Floyd"))
        assertFalse(ArtworkRepository.shouldTryArtistFallback("album", ""))
        assertFalse(ArtworkRepository.shouldTryArtistFallback("album", "   "))
        assertFalse(ArtworkRepository.shouldTryArtistFallback("album", "Various"))
        assertFalse(ArtworkRepository.shouldTryArtistFallback("album", "Various Artists"))
    }
}
