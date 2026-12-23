package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.TimeZone

class PickTextTest {
    // ---- TextFix.completeSentences ----

    @Test fun completeSentencesCutsAtLastWholeSentence() {
        val t = "Ray Noble was an English bandleader. He moved to the United States in 1934. He later worked as an actor and as well as"
        assertEquals(
            "Ray Noble was an English bandleader. He moved to the United States in 1934.",
            TextFix.completeSentences(t, 110),
        )
    }

    @Test fun completeSentencesNeverEndsWithEllipsisOrFragment() {
        val t = "Pharoah Sanders was a saxophonist. He played with John Coltrane, as well as..."
        val out = TextFix.completeSentences(t, 200)
        assertEquals("Pharoah Sanders was a saxophonist.", out)
        assertFalse(out.contains("..."))
    }

    @Test fun completeSentencesIgnoresAbbreviationsAndInitials() {
        assertEquals(
            "He worked with Dr. Dre and Sammy Davis Jr. on the soundtrack.",
            TextFix.completeSentences("He worked with Dr. Dre and Sammy Davis Jr. on the soundtrack. Then he left for", 80),
        )
        assertEquals("J. J. Johnson was a trombonist.", TextFix.completeSentences("J. J. Johnson was a trombonist. He recorded for", 60))
        assertEquals("It peaked at No. 1 in 1971.", TextFix.completeSentences("It peaked at No. 1 in 1971. A follow-up", 40))
        assertEquals("Live vs. studio is a long debate.", TextFix.completeSentences("Live vs. studio is a long debate. Many", 50))
        assertEquals("St. Louis was home.", TextFix.completeSentences("St. Louis was home. He moved", 30))
    }

    @Test fun completeSentencesHandlesQuestionAndExclamationAndQuotes() {
        assertEquals("Who was he? A genius!", TextFix.completeSentences("Who was he? A genius! Nobody knew", 25))
        assertEquals("He called it \"the end.\"", TextFix.completeSentences("He called it \"the end.\" Then he", 30))
    }

    @Test fun completeSentencesKeepsShortUnpunctuatedTextWithFullStop() {
        assertEquals("American jazz saxophonist.", TextFix.completeSentences("American jazz saxophonist", 100))
    }

    @Test fun completeSentencesReturnsEmptyRatherThanHalfASentence() {
        val long = "This opening sentence just keeps going and going without ever reaching a proper end because it never stops for breath at all really truly"
        assertEquals("", TextFix.completeSentences(long, 40))
        assertEquals("", TextFix.completeSentences("", 40))
        assertEquals("", TextFix.completeSentences("anything", 0))
    }

    @Test fun completeSentencesKeepsFirstSentenceWhenSlightlyOverLimit() {
        val t = "Ray Noble was an English bandleader, composer and actor. He moved."
        // first sentence is 56 chars; limit 40 -> within 1.5x, so kept whole
        assertEquals("Ray Noble was an English bandleader, composer and actor.", TextFix.completeSentences(t, 40))
    }

    // ---- detail parsing ----

    @Test fun parseDetailSplitsFactsFromProse() {
        val p = PickText.parseDetail("A Soul release on Stax.\nPersonnel: Booker T (organ), Steve Cropper (guitar).\nNotes: Recorded at Stax in 1971.\nRating 4.5 / 5 (568)")
        assertEquals("A Soul release on Stax. Recorded at Stax in 1971.", p.about)
        assertEquals(listOf("Personnel: Booker T (organ), Steve Cropper (guitar)", "Rating 4.5 / 5 (568)"), p.facts)
    }

    @Test fun parseDetailUnderstandsLegacyLines() {
        val p = PickText.parseDetail("Liner notes: Recorded in 1959.\nDiscogs rating: 4.6 from 900 ratings.")
        assertEquals("Recorded in 1959.", p.about)
        assertFalse(p.facts.joinToString().contains("Discogs"))
    }

    // ---- history subtitles ----

    @Test fun historySubtitleBornDiedAndEvent() {
        assertEquals("Born 17 December 1903", PickText.historySubtitle("1903 • Birthday: Ray Noble, English bandleader", "1903", 12, 17))
        assertEquals("Died 17 December 1999", PickText.historySubtitle("1999 • Memorial: Someone, singer", "1999", 12, 17))
        assertEquals("17 December 1955", PickText.historySubtitle("1955 • Live Concert: A show", "1955", 12, 17))
        assertEquals("17 December", PickText.historySubtitle("Live Concert: A show", "", 12, 17))
    }

    @Test fun historyTextDropsYearLabelAndServiceNote() {
        assertEquals("Ray Noble, English bandleader", PickText.historyText("1903 • Birthday: Ray Noble, English bandleader"))
        assertEquals("Artist released an album", PickText.historyText("25-year milestone: Artist released an album (in your history)"))
    }

    @Test fun sheetSubtitleHasOneLineWithoutRepeatedName() {
        assertEquals(
            "Born 17 December 1903 • Jazz",
            PickText.sheetSubtitle("Ray Noble", "Ray Noble", "history", "1903 • Birthday: Ray Noble", "1903", "Jazz", 12, 17),
        )
        assertEquals(
            "Bill Evans • 1961 • Jazz",
            PickText.sheetSubtitle("Waltz for Debby", "Bill Evans", "album", "Fans of X", "1961", "Jazz", 12, 17),
        )
        assertEquals("", PickText.sheetSubtitle("Bill Evans", "Bill Evans", "artist", "Fans of X", "", "", 12, 17))
    }

    // ---- refresh rules ----

    @Test fun autoRefreshOnlyWhenOlderThanSixHoursOrEarlierDay() {
        val utc = TimeZone.getTimeZone("UTC")
        val noon = 1_765_972_800_000L // 17 Dec 2025 12:00 UTC
        assertFalse(PickText.needsAutoRefresh(noon - 1 * 3_600_000L, noon, utc))
        assertTrue(PickText.needsAutoRefresh(noon - 3 * 3_600_000L, noon, utc))
        assertTrue(PickText.needsAutoRefresh(noon - 13 * 3_600_000L, noon, utc))
        assertTrue(PickText.needsAutoRefresh(0L, noon, utc))
    }

    @Test fun earlierCalendarDayForcesRefreshEvenIfRecent() {
        val utc = TimeZone.getTimeZone("UTC")
        val justAfterMidnight = 1_765_929_600_000L + 10 * 60_000L // 17 Dec 00:10 UTC
        val lateYesterday = justAfterMidnight - 30 * 60_000L // 16 Dec 23:40 UTC, only 40 min old
        assertTrue(PickText.needsAutoRefresh(lateYesterday, justAfterMidnight, utc))
        assertFalse(PickText.sameDay(lateYesterday, justAfterMidnight, utc))
        assertTrue(PickText.sameDay(justAfterMidnight, justAfterMidnight + 60_000L, utc))
    }

    @Test fun updatedStatusWording() {
        assertEquals("Updated just now • 86 picks", PickText.updatedStatus(10_000L, 86))
        assertEquals("Updated 5 min ago • 86 picks", PickText.updatedStatus(5 * 60_000L + 1L, 86))
        assertEquals("Updated 3 h ago • 12 picks", PickText.updatedStatus(3 * 3_600_000L, 12))
    }

    // ---- no service names on cards or sheets ----

    @Test fun scrubSourcesRemovesServiceTails() {
        assertEquals("Fans of Pharoah Sanders", PickText.scrubSources("Fans of Pharoah Sanders • Deezer, ListenBrainz, Music Map"))
        assertEquals("Similar to Bill Evans", PickText.scrubSources("Similar to Bill Evans • Music Map"))
        assertEquals("Similar to Bill Evans", PickText.scrubSources("Similar to Bill Evans"))
        assertEquals("Jazz • Similar to X", PickText.scrubSources("Jazz • Similar to X • Deezer and Last.fm"))
    }

    @Test fun pickReasonHelpersAreSourceFree() {
        assertFalse(PickText.mentionsService(PickText.fansOf("Pharoah Sanders")))
        assertFalse(PickText.mentionsService(PickText.similarTo("Bill Evans")))
        assertTrue(PickText.mentionsService("via Music Map"))
        assertTrue(PickText.mentionsService("on Discogs"))
    }

    @Test fun parsedEnginePicksCarryNoServiceNames() {
        val texts = mutableListOf<String>()
        fun add(p: DiscoveryPick) { texts += p.reason; texts += p.editorialDetail; texts += p.title; texts += p.album }
        DiscoveryEngine.parseDeezerRelatedJson("""{"data":[{"name":"Chet Baker","picture_medium":"https:\/\/cdn\/b.jpg"}]}""", "Bill Evans").forEach(::add)
        DiscoveryEngine.parseMusicBrainzArtistRelsJson("""{"relations":[{"type":"member of band","artist":{"name":"Scott LaFaro"}}]}""", "Bill Evans").forEach(::add)
        DiscoveryEngine.parseItunesRecentAlbumsJson(
            """{"results":[{"artistName":"Aaron Frazer","collectionName":"Into The Blue","releaseDate":"2024-06-28T07:00:00Z","primaryGenreName":"Soul","artworkUrl100":"https://img/100x100bb.jpg"}]}""",
            "Aaron Frazer", minYear = 2024,
        ).forEach(::add)
        DiscoveryEngine.filterWikipediaOnThisDayMusicJson(
            """{"births":[{"year":1903,"text":"Ray Noble, English bandleader","pages":[{"normalizedtitle":"Ray Noble","description":"English bandleader and composer"}]}],
                "deaths":[{"year":1999,"text":"Some Singer, American singer","pages":[{"normalizedtitle":"Some Singer","description":"American singer"}]}],
                "events":[{"year":1955,"text":"A famous concert is held","pages":[{"normalizedtitle":"Concert","description":"live music concert"}]}]}""",
            "12-17", emptySet(), emptySet(), 0L, 10, curYear = 2026,
        ).forEach { texts += it.subtitle; texts += it.sourceLabel }
        assertTrue(texts.any { it.isNotBlank() })
        texts.forEach { assertFalse("service name in: $it", PickText.mentionsService(it)) }
    }

    /** Every string literal in DiscoveryEngine.kt: no service name unless it is an internal key or a URL. */
    @Test fun discoveryEngineLiteralsNeverNameServices() {
        val file = listOf(
            File("src/main/java/io/github/brownkemosabe/dynamoscrobble/DiscoveryEngine.kt"),
            File("app/src/main/java/io/github/brownkemosabe/dynamoscrobble/DiscoveryEngine.kt"),
        ).firstOrNull { it.exists() }
        assertNotNull("DiscoveryEngine.kt not found from ${File(".").absolutePath}", file)
        val internalKeys = setOf("ListenBrainz", "Last.fm", "Music Map", "Deezer", "ListenBrainz Playlist")
        val names = Regex("ListenBrainz|Music Map|Deezer|Last\\.fm|Discogs|MusicBrainz|iTunes|Wikipedia")
        val literal = Regex("\"((?:[^\"\\\\]|\\\\.)*)\"")
        val offenders = mutableListOf<String>()
        file!!.readLines().forEachIndexed { i, raw ->
            val line = raw.trim()
            if (line.startsWith("//") || line.startsWith("*") || line.startsWith("/*")) return@forEachIndexed
            for (m in literal.findAll(line)) {
                val text = m.groupValues[1]
                if (text.contains("http") || text in internalKeys) continue
                if (names.containsMatchIn(text)) offenders += "line ${i + 1}: $text"
            }
        }
        assertTrue("service names in user-facing literals: $offenders", offenders.isEmpty())
        val body = file.readText()
        assertFalse(body.contains("source(s)"))
        assertFalse(body.contains("Start here: Tap Play"))
        assertFalse(body.contains("Sound: Close to what you already play"))
        assertFalse(Regex("\"Seed \\(").containsMatchIn(body))
    }

    @Test fun creditsHaveNoSkillProjectsAndKeepEveryService() {
        val all = CreditsData.allText()
        assertFalse(all.contains("skill", ignoreCase = true))
        assertFalse(all.contains("ceorkm", ignoreCase = true))
        listOf("ListenBrainz", "MusicBrainz", "Discogs", "Last.fm", "Spotify oEmbed", "Bandcamp", "Wikipedia", "Cover Art Archive")
            .forEach { assertTrue(it, all.contains(it)) }
        assertFalse("not used", "iTunes" in all); assertFalse(SourcePolicy.allowed("iTunes Search"))
        assertTrue(all.contains("GPL-3.0"))
        assertTrue(all.contains("Isaac Mills"))
        assertTrue("independent, free project" in all && "Originally forked" in all)
        assertFalse("the old plugin name is gone from the screens", "listenbrainz-poweramp" in all.lowercase())
        assertNull(CreditsData.SERVICES.firstOrNull { it.name.isBlank() })
    }
}
