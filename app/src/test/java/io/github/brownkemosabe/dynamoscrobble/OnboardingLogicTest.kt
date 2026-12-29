package io.github.brownkemosabe.dynamoscrobble

import io.github.brownkemosabe.dynamoscrobble.OnboardingLogic.PasteAction
import io.github.brownkemosabe.dynamoscrobble.OnboardingLogic.Service
import io.github.brownkemosabe.dynamoscrobble.OnboardingLogic.VerifyKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingLogicTest {
    private val lb = "1a2b3c4d-1234-5678-9abc-def012345678"
    private val dc = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789abcd"

    @Test fun listenBrainzTokenShape() {
        assertTrue(OnboardingLogic.looksLikeToken(Service.LISTENBRAINZ, lb))
        assertTrue(OnboardingLogic.looksLikeToken(Service.LISTENBRAINZ, "  $lb\n"))
        assertTrue(OnboardingLogic.looksLikeToken(Service.LISTENBRAINZ, "Token $lb"))
        assertFalse(OnboardingLogic.looksLikeToken(Service.LISTENBRAINZ, "hello world"))
        assertFalse(OnboardingLogic.looksLikeToken(Service.LISTENBRAINZ, lb.dropLast(1)))
        assertFalse(OnboardingLogic.looksLikeToken(Service.LISTENBRAINZ, dc))
    }

    @Test fun discogsTokenShape() {
        assertEquals(40, dc.length)
        assertTrue(OnboardingLogic.looksLikeToken(Service.DISCOGS, dc))
        assertFalse(OnboardingLogic.looksLikeToken(Service.DISCOGS, dc.dropLast(1)))
        assertFalse(OnboardingLogic.looksLikeToken(Service.DISCOGS, lb))
    }

    @Test fun cleaningRemovesWhitespaceQuotesAndInvisibles() {
        assertEquals(lb, OnboardingLogic.cleanToken("  \"$lb\"  "))
        assertEquals(lb, OnboardingLogic.cleanToken("1a2b3c4d-1234-5678-9abc-\ndef012345678 "))
        assertEquals(lb, OnboardingLogic.cleanToken("​$lb﻿"))
        assertEquals(lb, OnboardingLogic.cleanToken("Token: $lb"))
        assertEquals("", OnboardingLogic.cleanToken("   \n"))
    }

    @Test fun maskNeverShowsWholeToken() {
        val m = OnboardingLogic.maskToken(lb)
        assertTrue(m.startsWith("1a2b"))
        assertTrue(m.endsWith("5678"))
        assertTrue(m.length < lb.length)
        assertFalse(OnboardingLogic.maskToken("short").contains("short"))
    }

    @Test fun pasteActionPicksTheRightButton() {
        assertEquals(PasteAction.VERIFY_FIELD, OnboardingLogic.pasteAction(Service.LISTENBRAINZ, lb, ""))
        assertEquals(PasteAction.VERIFY_FIELD, OnboardingLogic.pasteAction(Service.LISTENBRAINZ, "typed junk", lb))
        assertEquals(PasteAction.USE_CLIPBOARD, OnboardingLogic.pasteAction(Service.LISTENBRAINZ, "  ", " $lb "))
        assertEquals(PasteAction.READ_CLIPBOARD, OnboardingLogic.pasteAction(Service.LISTENBRAINZ, "", "not a token"))
        assertEquals(PasteAction.READ_CLIPBOARD, OnboardingLogic.pasteAction(Service.DISCOGS, "", lb))
        assertEquals(PasteAction.USE_CLIPBOARD, OnboardingLogic.pasteAction(Service.DISCOGS, "", dc))
    }

    @Test fun listenBrainzResultsAreClassified() {
        assertEquals(VerifyKind.OK, OnboardingLogic.classifyListenBrainz(true, "Connected as x"))
        assertEquals(VerifyKind.REJECTED, OnboardingLogic.classifyListenBrainz(false, "Invalid token"))
        assertEquals(VerifyKind.REJECTED, OnboardingLogic.classifyListenBrainz(false, "HTTP 401: bad"))
        assertEquals(VerifyKind.NETWORK, OnboardingLogic.classifyListenBrainz(false, "Network error: timeout"))
        assertEquals(VerifyKind.NETWORK, OnboardingLogic.classifyListenBrainz(false, "HTTP 503: down"))
        assertEquals(VerifyKind.NETWORK, OnboardingLogic.classifyListenBrainz(false, "Server temporarily unavailable (non-JSON response)"))
    }

    @Test fun discogsResultsAreClassified() {
        assertEquals(VerifyKind.OK, OnboardingLogic.classifyDiscogs(true, "Connected as x"))
        assertEquals(VerifyKind.REJECTED, OnboardingLogic.classifyDiscogs(false, "HTTP 401"))
        assertEquals(VerifyKind.REJECTED, OnboardingLogic.classifyDiscogs(false, "Invalid Discogs token"))
        assertEquals(VerifyKind.NETWORK, OnboardingLogic.classifyDiscogs(false, "Unable to resolve host"))
        assertEquals(VerifyKind.NETWORK, OnboardingLogic.classifyDiscogs(false, "HTTP 503"))
    }

    @Test fun bannerNeverBeforeListenBrainzOrAfterDiscogsOrDismissal() {
        val t = 1_000_000_000_000L
        assertFalse(OnboardingLogic.shouldShowDiscogsBanner(false, false, false, 0, t))
        assertFalse(OnboardingLogic.shouldShowDiscogsBanner(true, true, false, 0, t))
        assertFalse(OnboardingLogic.shouldShowDiscogsBanner(true, false, true, 0, t))
        assertFalse(OnboardingLogic.shouldShowDiscogsBanner(true, false, true, 0, t, visibleNow = true))
        assertTrue(OnboardingLogic.shouldShowDiscogsBanner(true, false, false, 0, t))
    }

    @Test fun bannerAtMostOncePerWeek() {
        val t = 1_000_000_000_000L
        val day = 24L * 60 * 60 * 1000
        assertFalse(OnboardingLogic.shouldShowDiscogsBanner(true, false, false, t - 2 * day, t))
        assertFalse(OnboardingLogic.shouldShowDiscogsBanner(true, false, false, t - 6 * day, t))
        assertTrue(OnboardingLogic.shouldShowDiscogsBanner(true, false, false, t - 7 * day, t))
        // an already visible banner stays for the session
        assertTrue(OnboardingLogic.shouldShowDiscogsBanner(true, false, false, t - 1000, t, visibleNow = true))
        // clock moved backwards: do not lock the banner out for years
        assertTrue(OnboardingLogic.shouldShowDiscogsBanner(true, false, false, t + 30 * day, t))
    }

    @Test fun flowMovesThroughThreeStepsAndRemembersOpened() {
        val f = OnboardingFlow()
        assertEquals(1, f.step)
        assertTrue(f.isFirst)
        assertFalse(f.back())
        assertFalse(f.hasOpened())
        f.markOpened()
        assertTrue(f.hasOpened())
        assertTrue(f.next())
        assertFalse(f.hasOpened())
        assertTrue(f.next())
        assertTrue(f.isLast)
        assertFalse(f.next())
        assertTrue(f.back())
        f.goTo(1)
        assertTrue(f.hasOpened())
        f.goTo(99)
        assertEquals(3, f.step)
        assertEquals(3, OnboardingFlow(3, 0).total)
        assertEquals(1, OnboardingFlow(3, 0).step)
        assertEquals(3, OnboardingFlow(3, 3).step)
    }

    @Test fun listenBrainzOnboardingNeverUses404LoginUrlAndMatchesMetaBrainzFlow() {
        val root = java.io.File(".").canonicalFile.let { if (it.name == "app") it.parentFile else it }
        val shipped = listOf("README.md", "PRIVACY.md").map { java.io.File(root, it) } +
            java.io.File(root, "app/src/main").walk().filter { it.isFile && (it.extension == "kt" || it.extension == "xml") }
        val badHits = shipped.filter { it.readText().contains("listenbrainz.org/login", ignoreCase = true) }.map { it.path }
        assertTrue("found broken listenbrainz.org/login URL in: $badHits", badHits.isEmpty())

        val onboardingXml = java.io.File(root, "app/src/main/res/values/strings_onboarding.xml").readText()
        assertTrue(onboardingXml.contains("listenbrainz.org"))
        assertTrue(onboardingXml.contains("MetaBrainz"))
        assertTrue(onboardingXml.contains("Settings > User Settings"))
        assertTrue(onboardingXml.contains("User Token"))
        assertTrue(onboardingXml.contains("scrobble"))
        assertTrue(onboardingXml.contains("Trends"))
        assertTrue(onboardingXml.contains("recommend new music"))

        val mainXml = java.io.File(root, "app/src/main/res/values/strings.xml").readText()
        assertTrue(mainXml.contains("MetaBrainz"))
        assertTrue(mainXml.contains("Settings > User Settings"))
        assertTrue(mainXml.contains("scrobble"))
        assertTrue(mainXml.contains("Trends"))
        assertTrue(mainXml.contains("recommend new music"))
    }
}
