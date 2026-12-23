package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** v0.439: Today in Music History showed Boeing 707 and 757 because "single" matched "single-aisle airliner". */
class HistoryRelevanceTest {
    @Test fun airlinersAreNotMusic() {
        assertFalse(MusicRelevance.isMusicEvent("The initial production version of the Boeing 707 makes its first flight.", "Four-engined single-aisle airliner family"))
        assertFalse(MusicRelevance.isMusicEvent("American Airlines Flight 965, a Boeing 757, crashes into a mountain.", "Large single-aisle airliner family"))
        assertFalse(MusicRelevance.isMusicEvent("A single-engine aircraft sets a record.", "Aircraft"))
    }

    @Test fun realMusicEventsStillPass() {
        assertTrue(MusicRelevance.isMusicEvent("The Beatles release their debut single \"Love Me Do\".", "English rock band"))
        assertTrue(MusicRelevance.isMusicEvent("Live Aid raises funds with a concert in London.", "1985 benefit concert"))
        assertTrue(MusicRelevance.isMusicEvent("Miles Davis records the album Kind of Blue.", "1959 jazz album"))
        assertTrue(MusicRelevance.isMusicEvent("The band performs for the first time.", "American rock band"))
    }

    @Test fun nonMusicSubjectsAreRefusedUnlessTheTextNamesMusic() {
        assertFalse(MusicRelevance.isMusicEvent("A treaty is signed ending the war.", "Peace treaty, composer attended"))
        assertTrue(MusicRelevance.isMusicEvent("A concert is held to mark the end of the war.", "War"))
    }

    @Test fun planeCrashesAreSensitive() {
        assertTrue(MusicRelevance.isSensitiveEvent("A plane crash kills a famous band."))
        assertTrue(MusicRelevance.isSensitiveEvent("An airliner crashes into a mountain, killing 159."))
    }

    /** Optional stress test: set OTD_CORPUS_DIR to a folder of MM-dd.json Wikipedia feeds and OTD_OUT to a result file. */
    @Test fun corpusStress() {
        val dir = System.getenv("OTD_CORPUS_DIR")
        assumeTrue(!dir.isNullOrBlank() && File(dir).isDirectory)
        val out = StringBuilder()
        var days = 0; var kept = 0
        File(dir!!).listFiles { f -> f.name.endsWith(".json") }!!.sortedBy { it.name }.forEach { f ->
            val mmDd = f.name.removeSuffix(".json")
            val events = DiscoveryEngine.filterWikipediaOnThisDayMusicJson(f.readText(), mmDd, emptySet(), emptySet(), 0L, limit = 8, curYear = 2026)
            days++; kept += events.size
            events.forEach { e -> out.append("$mmDd|${e.year}|${e.sourceLabel}|${e.title}|${e.genre}|${e.subtitle.take(110)}\n") }
        }
        System.getenv("OTD_OUT")?.let { File(it).writeText("days=$days kept=$kept\n$out") }
    }
}

/** Real entries that the v0.438 filter let through, found by running all 366 Wikipedia On This Day feeds through it (v0.439). */
class HistoryCorpusRegressionTest {
    @Test fun warPoliticsAndDisastersAreRefused() {
        assertFalse(MusicRelevance.isMusicEvent("The German Luftwaffe launches Operation Bodenplatte in a single blow.", "Global conflict from 1939 to 1945", "World War II"))
        assertFalse(MusicRelevance.isMusicEvent("The worst single killing of US police officers in the 20th century.", "1932 gun battle in Missouri, US", "Young Brothers massacre"))
        assertFalse(MusicRelevance.isMusicEvent("A band of warriors led by Niels Ebbesen killed Count Gerhard III.", "Danish nobleman", "Niels Ebbesen"))
        assertFalse(MusicRelevance.isMusicEvent("Six English towns amalgamated to form a single county borough.", "County borough", "Stoke-on-Trent"))
        assertFalse(MusicRelevance.isMusicEvent("The Arab Revolt is declared by Hussein bin Ali.", "Imperial dynasty in China", "Hussein bin Ali"))
        assertFalse(MusicRelevance.isMusicEvent("About 30 million people watched a wedding on the television show General Hospital in American soap opera history.", "American television soap opera (since 1963)", "General Hospital"))
        assertFalse(MusicRelevance.isMusicEvent("Gough Whitlam hands over land after the Wave Hill walk-off, a landmark song.", "Prime Minister of Australia from 1972 to 1975", "Gough Whitlam"))
        assertFalse(MusicRelevance.isMusicEvent("Hannah Montana, starring Miley Cyrus as an actress, premiered.", "American singer and actress (born 1992)", "Miley Cyrus"))
        assertFalse(MusicRelevance.isMusicEvent("Mae West is sentenced to ten days in jail for her play Sex.", "American actress and singer (1893-1980)", "Mae West"))
    }

    @Test fun musicHistoryStillPasses() {
        assertTrue(MusicRelevance.isMusicEvent("Supergroup USA for Africa records the hit single We Are the World.", "", "We Are the World"))
        assertTrue(MusicRelevance.isMusicEvent("J. S. Bach leads the first performance of his cantata.", "", "Johann Sebastian Bach"))
        assertTrue(MusicRelevance.isMusicEvent("The Doors released their eponymous debut album.", "American rock band", "The Doors"))
        assertTrue(MusicRelevance.isMusicEvent("Katharine Lee Bates writes America the Beautiful, a song.", "American patriotic song", "America the Beautiful"))
    }

    @Test fun peopleKnownMainlyForSomethingElseAreRefused() {
        assertTrue(MusicRelevance.isLowSignalPerson("American professional wrestler, singer and model"))
        assertTrue(MusicRelevance.isLowSignalPerson("American painter and sculptor and musician"))
        assertFalse(MusicRelevance.isLowSignalPerson("American singer and actress"))
    }
}

class HistoryWeakPathTest {
    @Test fun ordinaryWordsDoNotHideRealMusic() {
        assertTrue(MusicRelevance.isMusicEvent("Edwin Starr's anti-war song War reaches number one.", "", "War (song)"))
        assertTrue(MusicRelevance.isMusicEvent("Queen perform their song Bohemian Rhapsody on stage.", "", "Queen (band)"))
        assertFalse(MusicRelevance.isMusicEvent("He completes the first single-handed circumnavigation.", "", "Sailing"))
    }
    @Test fun moreVoicesAreMusicPeople() {
        assertTrue(MusicRelevance.isMusicPerson("Italian tenor", ""))
        assertTrue(MusicRelevance.isMusicPerson("American keyboardist", ""))
    }
}

class HistoryTypeLabelTest {
    @Test fun everyEntryHasAPlainTypeLabel() {
        assertTrue(HistoryKinds.typeLabel("1956 \u2022 Birthday") == "Birthday")
        assertTrue(HistoryKinds.typeLabel("1984 \u2022 Memorial") == "Death")
        assertTrue(HistoryKinds.typeLabel("1967 \u2022 Released 59 years ago") == "Anniversary")
        assertTrue(HistoryKinds.typeLabel("1800 \u2022 Premiere") == "Premiere")
        assertTrue(HistoryKinds.typeLabel("1969 \u2022 Live Concert") == "Concert")
        assertTrue(HistoryKinds.typeLabel("1990 \u2022 Critical Recognition") == "Event") // awards are no longer a category
        assertTrue(HistoryKinds.typeLabel("1773 \u2022 Event") == "Event")
        assertTrue(HistoryKinds.typeLabel("") == "Event")
    }

    @Test fun kindSurvivesTheConversionToAPick() {
        val ev = MusicHistoryEvent("12-20", "wiki5_births_1956|Anita Ward", "Anita Ward", "1956 \u2022 Birthday: Anita Ward", "history", "Anita Ward", year = 1956, sourceLabel = "1956 \u2022 Birthday")
        assertTrue(ev.toPick().kind == "Birthday")
    }
}
