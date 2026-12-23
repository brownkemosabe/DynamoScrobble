package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V0433UiTest {

    // ---- One count formatter, one noun ----

    @Test fun playCountsUseCommas() {
        assertEquals("0", formatPlayCount(0))
        assertEquals("999", formatPlayCount(999))
        assertEquals("151,325", formatPlayCount(151_325))
        assertEquals("151,325", formatPlayCount(151_325L))
    }

    @Test fun legacyCountTailsAreStripped() {
        assertEquals("Synced 0 new plays", stripLegacyCountSuffix("Synced 0 new listen(s) • 24060 plays cached"))
        assertEquals("Synced (+12 new).", stripLegacyCountSuffix("Synced (+12 new). Local cache: 151,325 listens."))
        assertEquals("Full backfill: +0 added.", stripLegacyCountSuffix("Full backfill: +0 added. Total cache: 43340 listens."))
        assertEquals("Up to date with ListenBrainz", stripLegacyCountSuffix("Up to date with ListenBrainz"))
    }

    @Test fun liveCountIsAppendedOnce() {
        assertEquals(
            "Synced 3 new plays • 151,325 plays",
            summaryWithLiveCount("Synced 3 new plays • 24060 plays cached", 151_325),
        )
        assertEquals("151,325 plays", summaryWithLiveCount("", 151_325))
        assertEquals("Up to date with ListenBrainz • 12 plays", summaryWithLiveCount("Up to date with ListenBrainz", 12))
    }

    // ---- Last scrobble line agrees with the queue badge ----

    @Test fun queuedOfflineTailIsDropped() {
        assertEquals("Bill Evans - Waltz for Debby", formatLastScrobbleLine("[Poweramp] Bill Evans - Waltz for Debby @ Queued (offline)"))
    }

    @Test fun okTailKeepsTheTime() {
        assertEquals("Bill Evans - Waltz for Debby • 21:04", formatLastScrobbleLine("[Poweramp] Bill Evans - Waltz for Debby @ 21:04 (OK)"))
    }

    @Test fun emptyLastScrobble() {
        assertEquals("None yet", formatLastScrobbleLine(""))
        assertEquals("None yet", formatLastScrobbleLine("None yet"))
    }

    // ---- Update notes state machine ----

    @Test fun knownMarkerForThisVersionShowsNothing() {
        assertEquals(UpdateNotesAction.NONE, UpdateNotesPolicy.decide("0.433", "0.433"))
    }

    @Test fun olderMarkerShowsAnUpgrade() {
        assertEquals(UpdateNotesAction.SHOW, UpdateNotesPolicy.decide("0.432", "0.433"))
    }

    @Test fun missingOrCorruptMarkerCountsAsUpgrade() {
        assertEquals(UpdateNotesAction.SHOW, UpdateNotesPolicy.decide(null, "0.433"))
        assertEquals(UpdateNotesAction.SHOW, UpdateNotesPolicy.decide("", "0.433"))
        assertEquals(UpdateNotesAction.SHOW, UpdateNotesPolicy.decide("not-a-version", "0.433"))
    }

    @Test fun freshInstallSeedsTheMarkerOnlyOnce() {
        assertTrue(UpdateNotesPolicy.shouldSeedOnOnboardingDismiss(fromReplay = false, marker = null))
        assertTrue(UpdateNotesPolicy.shouldSeedOnOnboardingDismiss(fromReplay = false, marker = "corrupt"))
        assertFalse(UpdateNotesPolicy.shouldSeedOnOnboardingDismiss(fromReplay = false, marker = "0.433"))
        assertFalse(UpdateNotesPolicy.shouldSeedOnOnboardingDismiss(fromReplay = true, marker = null))
    }

    // ---- Release notes parser ----

    @Test fun sectionsAreSplitFromMarkdownHeadings() {
        val notes = parseUpdateNotes(
            """
            Some intro line.

            ### What's New
            - JSPF export
            - Encrypted backup

            ### Bug Fixes
            - Discover crash
            """.trimIndent()
        )
        assertEquals(listOf("Some intro line.", "JSPF export", "Encrypted backup"), notes.whatsNew)
        assertEquals(listOf("Discover crash"), notes.bugFixes)
    }

    @Test fun boldCurlyHeadingsAndOldParagraphsStillParse() {
        val notes = parseUpdateNotes("**What’s New**\n• Faster Trends\n\n**Bug Fixes**\n• No more zeros")
        assertEquals(listOf("Faster Trends"), notes.whatsNew)
        assertEquals(listOf("No more zeros"), notes.bugFixes)

        val old = parseUpdateNotes("v0.432: trends follow your real listening.")
        assertEquals(listOf("v0.432: trends follow your real listening."), old.whatsNew)
        assertTrue(old.bugFixes.isEmpty())
    }

    @Test fun bundledNotesHaveBothSections() {
        assertFalse(BundledUpdateNotes.whatsNew.isEmpty())
        assertFalse(BundledUpdateNotes.bugFixes.isEmpty())
    }
}
