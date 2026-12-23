package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TextFixTest {
    @Test fun fixesUtf8ReadAsLatin1() {
        assertEquals("Café del Mar", TextFix.clean("CafÃ© del Mar"))
        assertEquals("Beyoncé", TextFix.clean("BeyoncÃ©"))
    }
    @Test fun fixesSmartQuotesAndDashes() {
        assertEquals("Don’t Stop – Live", TextFix.clean("Donâ€™t Stop â€“ Live"))
    }
    @Test fun leavesCleanTextAlone() {
        assertEquals("Café del Mar", TextFix.clean("Café del Mar"))
        assertEquals("Mötley Crüe", TextFix.clean("Mötley Crüe"))
    }
    @Test fun decodesEntitiesAndStripsTags() {
        assertEquals("Rock & Roll's <3", TextFix.clean("Rock &amp; Roll&#39;s &lt;3"))
        assertEquals("Bold text", TextFix.clean("<b>Bold</b> text"))
    }
    @Test fun dropsReplacementChar() {
        assertEquals("Test", TextFix.clean("Te�st"))
    }
    @Test fun shortenCutsAtWordBoundary() {
        val out = TextFix.shorten("Shaw became one of the biggest names in swing music", 30)
        assertTrue(out.endsWith("…"))
        assertTrue(!out.contains("nam"))
    }
    @Test fun keepsAngleBracketTitles() {
        assertEquals("<Untitled> Take 2", TextFix.clean("<Untitled> Take 2"))
    }
    @Test fun orphanFilterKeepsQuotedTitleLists() {
        val s = "He recorded \"Blue Train\", \"Moment's Notice\" and more."
        assertEquals(s, TextFix.dropOrphanSentences(s))
    }
    @Test fun orphanFilterDropsNamelessSentence() {
        val out = TextFix.dropOrphanSentences("American big band led by in the swing era. Shaw was born in 1910.")
        assertEquals("Shaw was born in 1910.", out)
    }
    @Test fun upperCaseEntityStaysUpper() {
        assertEquals("\u00C9cole", TextFix.clean("&Eacute;cole"))
    }
    @Test fun diveResolverTitleMatching() {
        assertTrue(DiveDeeperResolver.titleMatches("Miles Davis (trumpeter)", "Miles Davis"))
        assertTrue(!DiveDeeperResolver.titleMatches("Miles Davis Jr.", "Miles Davis"))
    }
    @Test fun diveResolverRejectsNonMusicalAndDisambiguation() {
        assertTrue(DiveDeeperResolver.looksMusical("standard", "American jazz trumpeter", ""))
        assertTrue(!DiveDeeperResolver.looksMusical("standard", "American politician", "He served in the senate."))
        assertTrue(!DiveDeeperResolver.looksMusical("disambiguation", "may refer to", "band or singer"))
    }
}
