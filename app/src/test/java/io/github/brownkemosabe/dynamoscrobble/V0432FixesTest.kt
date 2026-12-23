package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class V0432FixesTest {
    private fun src(name: String) = File("src/main/java/io/github/brownkemosabe/dynamoscrobble/$name").readText()

    // ---- Reasons never repeat themselves ----

    @Test fun becauseYouLoveNamesTheGenreOnceWhenTagEqualsGroup() {
        assertEquals("Because you play a lot of Jazz", PickText.becauseYouLove("Jazz", "jazz"))
        assertEquals("Because you play a lot of Rock", PickText.becauseYouLove("Rock", "rock"))
    }

    @Test fun becauseYouLoveNamesTheFinerTagOnlyWhenItAddsSomething() {
        assertEquals("From the hindustani side of your Indian listening", PickText.becauseYouLove("Indian", "hindustani"))
        assertEquals("From the progressive metal side of your Metal listening", PickText.becauseYouLove("Metal", "progressive metal"))
        assertEquals("Because you play a lot of Alternative", PickText.becauseYouLove("Alternative", "alternative"))
        assertEquals("Because you play a lot of Soul", PickText.becauseYouLove(null, "soul"))
    }

    @Test fun dedupeReasonCleansOldSavedPicks() {
        assertEquals("Because you love Jazz", PickText.dedupeReason("Because you love Jazz: jazz"))
        assertEquals("Similar to Bill Evans (jazz)", PickText.dedupeReason("Similar to Bill Evans (jazz, Jazz)"))
        // Real information is kept.
        assertEquals("Because you love Alternative: alternative rock", PickText.dedupeReason("Because you love Alternative: alternative rock"))
        assertEquals("Era (1970s) • Soul", PickText.dedupeReason("Era (1970s) • Soul"))
        assertEquals("Sits between Hammock and Bill Evans (post-rock)", PickText.dedupeReason("Sits between Hammock and Bill Evans (post-rock)"))
    }

    @Test fun everyPickReasonPassesThroughTheDedupeNet() {
        val p = DiscoveryPick(artist = "A", title = "T", album = "", lane = "Builds On", reason = "Because you love Jazz: jazz")
        assertEquals("Because you love Jazz", p.sanitized().reason)
    }

    @Test fun noReasonTemplateRepeatsTheGroupAndTag() {
        assertFalse(src("DiscoveryEngine.kt").contains("Because you love \${topTheme.name}: \$themeTag"))
    }

    // ---- Discover cards: equal height per carousel ----

    @Test fun cardLinesCapsAndIgnoresBlank() {
        assertEquals(0, CardLines.measure("", 3) { _, _ -> 2 })
        assertEquals(3, CardLines.measure("x", 3) { _, _ -> 7 })
        assertEquals(1, CardLines.measure("x", 2) { _, _ -> 0 })
        assertEquals(2, CardLines.measure("x", 2) { _, _ -> 2 })
    }

    @Test fun carouselReservesLinesInsteadOfGrowingAfterLayout() {
        val s = src("SettingsDiscover.kt")
        assertTrue("one reserved block height per carousel, no per-line gaps", s.contains("holder.textBlock.minimumHeight = spec.blockPx"))
        assertFalse("fixed-size carousels cannot grow for a taller card", s.contains("rv.setHasFixedSize(true)"))
        assertFalse(s.contains("equalizeHeights"))
    }

    // ---- Sheet text describes the entity on the card ----

    @Test fun onlyArtistSheetsUseTheArtistBiography() {
        assertTrue(ReleaseAbout.wantsArtistBio("artist"))
        assertFalse(ReleaseAbout.wantsArtistBio("album"))
        assertFalse(ReleaseAbout.wantsArtistBio("track"))
        assertFalse(ReleaseAbout.wantsArtistBio("history"))
    }

    @Test fun factsLineForNewReleasesUsesTheReleaseDate() {
        assertEquals(
            "New release by Stan Getz, out 4 December 2026.",
            ReleaseAbout.factsLine("album", "Stan Getz", "2026", "Released 4 December 2026", "Fresh"),
        )
        assertEquals("A 1961 album by Abbey Lincoln.", ReleaseAbout.factsLine("album", "Abbey Lincoln", "1961", "x", "Albums Worth Hearing"))
        assertEquals("", ReleaseAbout.factsLine("track", "X", "", "Similar to Y", "Builds On"))
    }

    @Test fun songPageMustMatchTitleArtistAndBeASong() {
        val ok = PageSummary("standard", "Desafinado (song)", "1959 song", "Desafinado is a bossa nova song recorded by Stan Getz and Charlie Byrd.")
        assertTrue(ReleaseAbout.acceptsSong("Stan Getz", "Desafinado", ok))
        val person = PageSummary("standard", "Stan Getz", "American saxophonist", "Stan Getz was an American jazz saxophonist.")
        assertFalse(ReleaseAbout.acceptsSong("Stan Getz", "Desafinado", person))
        val otherArtist = ok.copy(extract = "Desafinado is a song by someone else entirely.")
        assertFalse(ReleaseAbout.acceptsSong("Stan Getz", "Desafinado", otherArtist))
    }

    @Test fun sheetNoLongerFallsBackToArtistBioForAlbums() {
        val s = src("SettingsDiscover.kt")
        assertTrue(s.contains("ReleaseAbout.resolve(pick, discogsClient, dgToken)"))
        assertFalse(s.contains("(pick.entityType != \"album\" || savedAbout.isBlank())"))
    }

    // ---- Find Similar never depends on one source ----

    @Test fun deepDiveOrderPutsNewArtistsFirstButKeepsKnownOnes() {
        val list = listOf(
            ConsensusArtist("Chet Baker", listOf("Deezer"), 3.0),
            ConsensusArtist("Antonio Carlos Jobim", listOf("ListenBrainz"), 2.5),
            ConsensusArtist("Paul Desmond", listOf("Deezer"), 2.0),
        )
        val known = setOf(TrackNormalizer.normalizeArtist("Chet Baker"))
        assertEquals(listOf("Antonio Carlos Jobim", "Paul Desmond", "Chet Baker"), DeepDiveOrder.newFirst(list, known).map { it.name })
    }

    @Test fun findSimilarUsesConsensusAndTriesEveryRadioMode() {
        val s = src("DiscoveryEngine.kt")
        val fn = s.substring(s.indexOf("suspend fun generateArtistDeepDivePicks"), s.indexOf("suspend fun generateIndependentGenrePicks"))
        assertTrue(fn.contains("consensusSimilarArtists"))
        assertTrue(fn.contains("listOf(\"easy\", \"medium\", \"hard\")"))
        assertFalse("no account should be needed for similar artists", src("SettingsDiscover.kt").contains("R.string.ui_connect_listenbrainz_to_dive_d"))
    }

    // ---- ListenBrainz reconcile ----

    @Test fun reconcileStartsWhenListenBrainzHoldsMoreThanNewListensExplain() {
        assertTrue(LbReconcilePolicy.needsWalk(remoteCount = 183_029, expected = 0, cursor = 0))
        assertTrue(LbReconcilePolicy.needsWalk(remoteCount = 1_000, expected = 900, cursor = 0))
        assertFalse(LbReconcilePolicy.needsWalk(remoteCount = 903, expected = 900, cursor = 0))
        assertFalse("unknown remote count never triggers a walk", LbReconcilePolicy.needsWalk(-1, 0, 0))
        assertTrue("an unfinished walk always continues", LbReconcilePolicy.needsWalk(-1, 0, 1_700_000_000))
    }

    @Test fun incrementalPullsMoveTheExpectationOnlyAfterAFirstWalk() {
        assertEquals(0L, LbReconcilePolicy.afterIncremental(0L, 50))
        assertEquals(1_050L, LbReconcilePolicy.afterIncremental(1_000L, 50))
        assertEquals(800L, LbReconcilePolicy.followDeletions(800L, 1_000L))
        assertEquals(1_000L, LbReconcilePolicy.followDeletions(-1L, 1_000L))
    }

    @Test fun refreshAndSyncCatchBackdatedListens() {
        assertTrue(src("SettingsDiscover.kt").contains("syncManager.syncRecentWindow("))
        assertTrue(src("SettingsActivity.kt").contains("syncManager.reconcileStep("))
        assertTrue(src("SettingsTrends.kt").contains("forceWalk = true"))
    }

    // ---- No silent row caps on whole-history views ----

    @Test fun streamedTrendsMatchListTrends() {
        val rows = (0 until 40).map { i ->
            HistoryListenRow(
                id = i.toLong(), source = if (i % 2 == 0) "Poweramp" else "Spotify", artist = "Artist ${i % 5}", title = "T${i % 7}",
                album = "", normArtist = "artist ${i % 5}", normTitle = "t${i % 7}", durationMs = 200_000L,
                listenedAt = 1_700_000_000L + i * 3_600L, recordingMbid = "", releaseMbid = "", spotifyUri = "",
                genres = emptyList(), pillar = "", theme = "", loved = false,
            )
        }
        val a = TrendsCalculator.compute(rows, emptyMap(), emptyList())
        val b = TrendsCalculator.computeStream(rows.asSequence(), emptyMap(), emptyList())
        assertEquals(a, b)
        assertEquals(0, TrendsCalculator.computeStream(emptySequence(), emptyMap(), emptyList()).totalListens)
    }

    @Test fun wholeHistoryViewsHaveNoRowCap() {
        assertFalse(src("SettingsTrends.kt").contains("queryHistorySince(since, limit = 50_000)"))
        val engine = src("DiscoveryEngine.kt")
        assertFalse(engine.contains("val allPlayedKeys = allHistory.map"))
        assertTrue(engine.contains("db.playedKeys()"))
        assertTrue(engine.contains("db.queryThrowbacks("))
    }

    // ---- Daily update check ----

    @Test fun otaNotifiesOncePerNewerVersion() {
        assertTrue(OtaNotifyPolicy.shouldNotify("v0.433", "0.432", ""))
        assertFalse(OtaNotifyPolicy.shouldNotify("v0.432", "0.432", ""))
        assertFalse(OtaNotifyPolicy.shouldNotify("v0.431", "0.432", ""))
        assertFalse(OtaNotifyPolicy.shouldNotify("v0.433", "0.432", "v0.433"))
        assertFalse(OtaNotifyPolicy.shouldNotify("", "0.432", ""))
    }

    @Test fun dailyUpdateJobIsScheduledAndDeclared() {
        val jobs = src("BackgroundJobs.kt")
        assertTrue(jobs.contains("setPeriodic(24L * 3_600_000L"))
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android:name=\".BackgroundJobs\""))
        assertTrue(manifest.contains("android.permission.BIND_JOB_SERVICE"))
        assertTrue(src("AutoStartReceiver.kt").contains("BackgroundJobs.ensureScheduled"))
        assertTrue(src("SettingsActivity.kt").contains("BackgroundJobs.ensureScheduled(this)"))
    }

    // ---- Housekeeping ----

    @Test fun metadataJoinDropsDanglingSeparators() {
        assertEquals("Sharon Jones & The Dap-Kings • Played 56x", TextFix.joinMeta("Sharon Jones & The Dap-Kings -", "Played 56x"))
        assertEquals("A • C", TextFix.joinMeta("A", " ", "C"))
        assertEquals("Hip-Hop", TextFix.trimSeparators("Hip-Hop"))
    }

    @Test fun noDeveloperFooterOnDiscover() {
        assertFalse(src("SettingsDiscover.kt").contains("Drive artists"))
    }

    @Test fun nonLatinReasonsAreNotCollapsed() {
        assertEquals("Similar to X (\u6771\u4eac, \u5927\u962a)", PickText.dedupeReason("Similar to X (\u6771\u4eac, \u5927\u962a)"))
        assertEquals("Because you love Jazz", PickText.dedupeReason("Because you love Jazz: jazz"))
    }

    @Test fun permanentSyncErrorsAreNotRetriedEveryMinute() {
        val s = src("HistorySyncManager.kt")
        assertTrue(s.contains("val retryable"))
        assertTrue(s.contains("stopRetrying"))
        assertTrue(src("BackgroundJobs.kt").contains("jobFinished(params, more)"))
        assertFalse(src("BackgroundJobs.kt").contains("scheduleLbSyncNow(applicationContext, delayMs = 60_000L)"))
    }

    @Test fun staleSavedBiographyNeverShowsOnAlbumSheets() {
        val s = src("SettingsDiscover.kt")
        assertTrue(s.contains("val trustSaved = ReleaseAbout.wantsArtistBio(pick.entityType)"))
    }
}
