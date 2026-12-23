package io.github.brownkemosabe.dynamoscrobble

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryAndGenreTest {
    // ---- B1: genre inference ----

    @Test fun genreFromDescription() {
        assertEquals("Jazz", GenreVocab.infer("American jazz flautist"))
        assertEquals("Jazz", GenreVocab.infer("English jazz-rock fusion guitarist"))
        assertEquals("Blues", GenreVocab.infer("American blues singer and guitarist"))
        assertEquals("Rock", GenreVocab.infer("American rock and roll singer"))
        assertEquals("Hip-hop", GenreVocab.infer("American rapper and record producer"))
        assertEquals("Country", GenreVocab.infer("American country music singer"))
        assertEquals("Metal", GenreVocab.infer("English heavy metal vocalist"))
        assertEquals("Reggae", GenreVocab.infer("Jamaican reggae singer"))
        assertEquals("Classical", GenreVocab.infer("Austrian composer", year = 1797))
        assertEquals("Classical", GenreVocab.infer("Symphony by Franz Schubert"))
        assertEquals("Film & Stage", GenreVocab.infer("Indian film composer"))
        assertEquals("Soul & R&B", GenreVocab.infer("American soul singer"))
        assertEquals("Pop", GenreVocab.infer("Swedish pop group"))
    }

    @Test fun nonMusicalOrVagueDescriptionsStayBlank() {
        assertEquals("", GenreVocab.infer("English rock climber"))
        assertEquals("", GenreVocab.infer("American rock climber and mountaineer"))
        assertEquals("", GenreVocab.infer("American singer-songwriter"))
        assertEquals("", GenreVocab.infer("English bandleader"))
        assertEquals("", GenreVocab.infer("American actor and singer"))
        assertEquals("", GenreVocab.infer("American composer and record producer", year = 1950))
        assertEquals("", GenreVocab.infer("American composer", year = 1950))
        assertEquals("", GenreVocab.infer(""))
        assertEquals("", GenreVocab.infer("Pop-up shop owner"))
    }

    @Test fun tagsMapToUniversalGenres() {
        assertEquals("Hip-hop", GenreVocab.fromTag("Hip-Hop"))
        assertEquals("Soul & R&B", GenreVocab.fromTag("Soul"))
        assertEquals("Jazz", GenreVocab.fromTag("hard bop"))
        assertEquals("Jazz", GenreVocab.fromTag("Spiritual Jazz"))
        assertEquals("World", GenreVocab.fromTag("Indian"))
        assertEquals("", GenreVocab.fromTag("seen live"))
        assertEquals("Rock", GenreVocab.fromTags(listOf("seen live", "alternative", "jazz")))
        assertTrue(GenreVocab.ADJACENT.keys.containsAll(GenreVocab.UNIVERSAL))
        GenreVocab.ADJACENT.values.flatten().forEach { assertTrue(it in GenreVocab.UNIVERSAL) }
    }

    // ---- B2: mix caps ----

    private data class E(val bucket: String, val id: Int)

    @Test fun peopleAreCappedAtThreeWhenOtherKindsExist() {
        val ranked = (1..6).map { E("births", it) } + (1..4).map { E("deaths", it) } + listOf(E("events", 1), E("selected", 1))
        val out = HistoryMix.select(ranked, { it.bucket == "births" || it.bucket == "deaths" }, { it.bucket }, limit = 8, maxPeople = 3)
        assertEquals(3, out.count { it.bucket == "births" || it.bucket == "deaths" })
        assertEquals(2, out.count { it.bucket == "events" || it.bucket == "selected" })
        assertEquals(5, out.size) // shorter rather than padded with more birthdays
    }

    @Test fun peopleCapIsLiftedWhenNothingElseExists() {
        val ranked = (1..6).map { E("births", it) } + (1..4).map { E("deaths", it) }
        val out = HistoryMix.select(ranked, { true }, { it.bucket }, limit = 8, maxPeople = 3, maxPerBucket = 4)
        assertEquals(8, out.size)
    }

    @Test fun rankOrderIsKeptAndLimitHolds() {
        val ranked = listOf(E("personal", 1), E("events", 1), E("events", 2), E("events", 3), E("events", 4), E("births", 1))
        val out = HistoryMix.select(ranked, { it.bucket == "births" }, { it.bucket }, limit = 8, maxPeople = 3, maxPerBucket = 3)
        assertEquals(listOf(E("personal", 1), E("events", 1), E("events", 2), E("events", 3), E("births", 1)), out)
    }

    @Test fun actorSingersDropOutButMusiciansWhoActStay() {
        assertTrue(MusicRelevance.isLowSignalPerson("American actor and singer"))
        assertTrue(MusicRelevance.isLowSignalPerson("English television presenter and singer"))
        assertTrue(MusicRelevance.isLowSignalPerson("American YouTuber and rapper"))
        assertFalse(MusicRelevance.isLowSignalPerson("American jazz saxophonist and actor"))
        assertFalse(MusicRelevance.isLowSignalPerson("English singer and actress"))
        assertFalse(MusicRelevance.isLowSignalPerson("American jazz pianist"))
    }

    @Test fun dateFeedRespectsMixCapGenresAndLowSignal() {
        val births = (1..6).joinToString(",") { i ->
            """{"year":19$i$i,"text":"Person $i, American jazz musician","pages":[{"normalizedtitle":"Person $i","description":"American jazz musician","thumbnail":{"source":"https://img/$i.jpg"}}]}"""
        }
        val json = """{"births":[$births,
            {"year":1950,"text":"Pat Actor, American actor and singer","pages":[{"normalizedtitle":"Pat Actor","description":"American actor and singer"}]}],
            "deaths":[{"year":1999,"text":"Old Bluesman, American blues singer","pages":[{"normalizedtitle":"Old Bluesman","description":"American blues singer"}]}],
            "events":[{"year":1822,"text":"First concert performance of Schubert's Unfinished symphony","pages":[{"normalizedtitle":"Symphony No. 8","description":"Symphony by Franz Schubert"}]},
                      {"year":1971,"text":"The band releases the album Hunky","pages":[{"normalizedtitle":"Hunky Dory","description":"1971 album by David Bowie"}]}]}"""
        val out = DiscoveryEngine.filterWikipediaOnThisDayMusicJson(json, "12-17", emptySet(), emptySet(), 0L, limit = 8, curYear = 2026)
        val people = out.filter { HistoryKinds.isPerson(it.cacheKey) }
        assertTrue("people ${people.size}", people.size <= 3)
        assertTrue(out.none { it.title == "Pat Actor" })
        assertEquals(2, out.count { !HistoryKinds.isPerson(it.cacheKey) })
        assertEquals("Classical", out.first { it.title.startsWith("Symphony") }.genre)
        assertEquals("Jazz", people.first { it.title.startsWith("Person") }.genre)
        assertTrue(out.all { it.cacheKey.startsWith(HistoryKinds.CURRENT_PREFIX) })
        // events and performances rank above births and deaths
        val firstPerson = out.indexOfFirst { HistoryKinds.isPerson(it.cacheKey) }
        assertTrue(out.take(firstPerson).none { HistoryKinds.isPerson(it.cacheKey) } && firstPerson >= 2)
    }

    // ---- personal releases ----

    @Test fun releasedOnThisDayMatchesOwnAlbumsMostPlayedFirst() {
        val keyOf = { a: String, b: String -> "$a|$b".lowercase() }
        val played = listOf(
            Triple("David Bowie", "Hunky Dory", 40),
            Triple("Other Band", "Other Album", 90),
            Triple("Third", "Third LP", 5),
            Triple("Future", "Later", 5),
        )
        val releases = mapOf(
            keyOf("David Bowie", "Hunky Dory") to ("1971-12-17" to "Rock"),
            keyOf("Other Band", "Other Album") to ("1999-12-17" to "Electronic"),
            keyOf("Third", "Third LP") to ("1980-12" to "Pop"),          // incomplete date: ignored
            keyOf("Future", "Later") to ("2026-12-17" to "Pop"),          // this year: not an anniversary
        )
        val hits = PersonalReleases.match(played, releases, keyOf, curYear = 2026)
        assertEquals(listOf("Other Album", "Hunky Dory"), hits.map { it.album })
        val ev = PersonalReleases.toEvent(hits[1], "12-17", 0L)
        assertEquals("Rock", ev.genre)
        assertEquals(1971, ev.year)
        assertTrue(ev.subtitle.contains("Released 55 years ago"))
        assertEquals("17 December 1971", PickText.historySubtitle(ev.subtitle, "1971", 12, 17))
        assertFalse(PickText.mentionsService(ev.subtitle))
        assertTrue(PersonalReleases.isPersonal(ev))
        assertTrue(PersonalReleases.match(played, emptyMap(), keyOf, 2026).isEmpty())
    }

    @Test fun personalReleasesComeFirstInTheMix() {
        val personal = PersonalReleases.toEvent(PersonalReleases.Hit("A", "B", "1971-12-17", "Rock", 55, 3), "12-17", 0L)
        val birth = MusicHistoryEvent("12-17", "wiki9_births_1903|X", "X", "1903 • Birthday: X, bandleader", "history", "X", year = 1903)
        val mixed = mixTodayHistory(listOf(personal, birth))
        assertEquals(personal, mixed.first())
    }

    // ---- card text ----

    @Test fun historyCardMetaAndBlurb() {
        val reason = "1903 • Birthday: Ray Noble, English bandleader and composer (1903–1978)"
        assertEquals("Jazz • Born 1903", PickText.historyCardMeta(reason, "1903", "Jazz"))
        assertEquals("Born 1903", PickText.historyCardMeta(reason, "1903", ""))
        assertEquals("Died 1999", PickText.historyCardMeta("1999 • Memorial: Someone, singer", "1999", ""))
        assertEquals("Classical • Live Concert", PickText.historyCardMeta("1822 • Live Concert: First performance", "1822", "Classical"))
        assertEquals("English bandleader and composer", PickText.historyBlurb(reason, "Ray Noble"))
        assertEquals("First performance", PickText.historyBlurb("1822 • Live Concert: First performance", "Symphony"))
    }

    // ---- B5: pacing ----

    @Test fun rateGateSpacesConcurrentCallers() = runBlocking {
        val gate = RateGate(60L, clock = { System.nanoTime() / 1_000_000L })
        val stamps = java.util.Collections.synchronizedList(mutableListOf<Long>())
        val jobs = (1..5).map { async(kotlinx.coroutines.Dispatchers.Default) { gate.await(); stamps.add(System.currentTimeMillis()) } }
        jobs.awaitAll()
        val sorted = stamps.sorted()
        for (i in 1 until sorted.size) assertTrue("gap ${sorted[i] - sorted[i - 1]}", sorted[i] - sorted[i - 1] >= 50L)
    }

    // ---- new strings never name a service ----

    @Test fun newSourceFilesNeverNameServicesInLiterals() {
        val names = Regex("ListenBrainz|Music ?Map|Deezer|Last\\.fm|Discogs|MusicBrainz|iTunes|Wikipedia", RegexOption.IGNORE_CASE)
        val literal = Regex("\"((?:[^\"\\\\]|\\\\.)*)\"")
        val offenders = mutableListOf<String>()
        for (f in listOf("DailyPicks.kt", "HistoryPicks.kt", "DailyEnrichment.kt", "MusicRelevance.kt", "RateGate.kt")) {
            val file = listOf(java.io.File("src/main/java/io/github/brownkemosabe/dynamoscrobble/$f"), java.io.File("app/src/main/java/io/github/brownkemosabe/dynamoscrobble/$f")).first { it.exists() }
            file.readLines().forEachIndexed { i, raw ->
                val line = raw.trim()
                if (line.startsWith("//") || line.startsWith("*") || line.startsWith("/*")) return@forEachIndexed
                // Web addresses are links, not text a reader sees, so they may contain a host name.
                for (m in literal.findAll(line)) if (!m.groupValues[1].startsWith("http") && names.containsMatchIn(m.groupValues[1])) offenders += "$f:${i + 1}: ${m.groupValues[1]}"
            }
        }
        assertTrue("service names in literals: $offenders", offenders.isEmpty())
    }
}
