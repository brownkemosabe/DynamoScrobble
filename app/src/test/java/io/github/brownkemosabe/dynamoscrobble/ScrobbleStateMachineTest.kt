package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrobbleStateMachineTest {

    private fun sampleTrack(durMs: Long = 300_000L) = TrackInfo(
        path = "primary/Music/Caspian/Moksha.mp3",
        artist = "Caspian",
        title = "Moksha",
        album = "The Four Trees",
        durationMs = durMs,
        recordingMbid = "0cdba064-9042-40f4-9862-28eee6206aa0",
    )

    @Test
    fun duplicatePlayingBroadcastsAreIdempotentAndScrobbleAtHalfway() {
        var nowMs = 1_000L
        val sm = ScrobbleStateMachine(clockMs = { nowMs }, epochSec = { 1_700_000_000L })

        val a1 = sm.onTrackChanged(sampleTrack(300_000L), initialPosSec = 0, isPlayingNow = true, MetadataRequirements())
        assertTrue(a1.any { it is EngineAction.SendPlayingNow })
        val sched = a1.filterIsInstance<EngineAction.ScheduleScrobble>().single()
        assertEquals(150_000L, sched.delayMs)

        // Duplicate PLAYING broadcast 20s later must NOT reset or extend the deadline
        nowMs += 20_000L
        val a2 = sm.onStateChanged(PlaybackState.PLAYING)
        assertTrue(a2.isEmpty())
        assertEquals(130_000L, sm.remainingScrobbleMs())

        // Pause after 50s total play
        nowMs += 30_000L
        val a3 = sm.onStateChanged(PlaybackState.PAUSED)
        assertTrue(a3.any { it is EngineAction.CancelScheduledScrobble })
        assertEquals(100_000L, sm.remainingScrobbleMs())

        // Stay paused for 10 minutes
        nowMs += 600_000L
        assertEquals(100_000L, sm.remainingScrobbleMs())

        // Resume: remaining delay must still be 100s (not 700s!)
        val a4 = sm.onStateChanged(PlaybackState.PLAYING)
        val sched2 = a4.filterIsInstance<EngineAction.ScheduleScrobble>().single()
        assertEquals(100_000L, sched2.delayMs)

        // Advance 100s and fire timer
        nowMs += 100_000L
        val a5 = sm.onScrobbleCheckTick(sched2.trackGeneration)
        val submit = a5.filterIsInstance<EngineAction.SubmitScrobble>().single()
        assertEquals(1_700_000_000L, submit.payload.listenedAt)
        assertEquals("0cdba064-9042-40f4-9862-28eee6206aa0", submit.payload.recordingMbid)
        assertTrue(sm.snapshot().scrobbled)
    }

    @Test
    fun stickyRedeliveryDoesNotCancelActiveScrobbleTimer() {
        var nowMs = 1_000L
        val sm = ScrobbleStateMachine(clockMs = { nowMs }, epochSec = { 1_700_000_000L })
        val track = sampleTrack(200_000L)
        sm.onTrackChanged(track, initialPosSec = 0, isPlayingNow = true, MetadataRequirements())
        nowMs += 30_000L
        val stickyActions = sm.onTrackChanged(track, initialPosSec = 30, isPlayingNow = true, MetadataRequirements())
        assertTrue(stickyActions.none { it is EngineAction.CancelScheduledScrobble })
        assertEquals(70_000L, sm.remainingScrobbleMs())
    }

    @Test
    fun shortOrZeroDurationNeverUnderflows() {
        assertEquals(0L, ScrobbleStateMachine.computeThresholdMs(0L))
        assertEquals(0L, ScrobbleStateMachine.computeThresholdMs(-1L))
        assertEquals(0L, ScrobbleStateMachine.computeThresholdMs(5_000L))
        assertEquals(0L, ScrobbleStateMachine.computeThresholdMs(30_000L))
        assertEquals(30_000L, ScrobbleStateMachine.computeThresholdMs(31_000L))
        assertEquals(240_000L, ScrobbleStateMachine.computeThresholdMs(900_000L))
    }

    @Test
    fun playingNowPayloadOmitsListenedAt() {
        val payload = ListenPayload(
            listenedAt = null,
            artistName = "Caspian",
            trackName = "Moksha",
            releaseName = "The Four Trees",
            durationMs = 300_000L,
        ).toJsonObject()
        assertTrue(!payload.has("listened_at"))
        assertNull(payload.opt("listened_at"))
    }

    @Test
    fun repeatOneBackToBackReplayScrobblesBothPlays() {
        var nowMs = 1_000L
        val sm = ScrobbleStateMachine(clockMs = { nowMs }, epochSec = { 1_700_000_000L })
        val track = sampleTrack(200_000L)

        sm.onTrackChanged(track, initialPosSec = 0, isPlayingNow = true, MetadataRequirements())
        nowMs += 100_000L
        val first = sm.onScrobbleCheckTick()
        assertTrue(first.any { it is EngineAction.SubmitScrobble })
        assertTrue(sm.snapshot().scrobbled)

        // Same track restarted at 0s -> must reset and scrobble a second time
        val replayActions = sm.onTrackChanged(track, initialPosSec = 0, isPlayingNow = true, MetadataRequirements())
        assertTrue(replayActions.any { it is EngineAction.SendPlayingNow })
        val sched = replayActions.filterIsInstance<EngineAction.ScheduleScrobble>().single()
        assertEquals(100_000L, sched.delayMs)

        nowMs += 100_000L
        val second = sm.onScrobbleCheckTick(sched.trackGeneration)
        assertTrue(second.any { it is EngineAction.SubmitScrobble })
    }

    @Test
    fun midTrackAttachStillScrobblesAfterThreshold() {
        var nowMs = 1_000L
        val sm = ScrobbleStateMachine(clockMs = { nowMs }, epochSec = { 1_700_000_000L })
        val track = sampleTrack(200_000L) // threshold 100s
        val actions = sm.onTrackChanged(track, initialPosSec = 150, isPlayingNow = true, MetadataRequirements())
        assertTrue(!sm.snapshot().scrobbled)
        val sched = actions.filterIsInstance<EngineAction.ScheduleScrobble>().single()
        assertEquals(10_000L, sched.delayMs)
        nowMs += 10_000L
        val scrobbleActions = sm.onScrobbleCheckTick(sched.trackGeneration)
        assertTrue(scrobbleActions.any { it is EngineAction.SubmitScrobble })
    }

    @Test
    fun trackNormalizerStripsRemastersAndKeepsLive() {
        assertEquals("everlong", TrackNormalizer.normalizeTitle("Everlong - 2011 Remaster"))
        assertEquals("everlong", TrackNormalizer.normalizeTitle("Everlong (Remastered)"))
        assertEquals("everlong live", TrackNormalizer.normalizeTitle("Everlong (Live)"))
        assertEquals("foo fighters", TrackNormalizer.normalizeArtist("The Foo Fighters feat. Dave"))
    }

    @Test
    fun scrobbleTimestampIsPlaybackStartNotThresholdTime() {
        var nowMs = 1_000L
        var epoch = 1_700_000_000L
        val sm = ScrobbleStateMachine(clockMs = { nowMs }, epochSec = { epoch })
        val a = sm.onTrackChanged(sampleTrack(300_000L), initialPosSec = 0, isPlayingNow = true, MetadataRequirements())
        val sched = a.filterIsInstance<EngineAction.ScheduleScrobble>().single()
        nowMs += 150_000L
        epoch += 150L
        val submit = sm.onScrobbleCheckTick(sched.trackGeneration).filterIsInstance<EngineAction.SubmitScrobble>().single()
        assertEquals(1_700_000_000L, submit.payload.listenedAt)
    }

    @Test
    fun thirtySecondTrackIsNotScrobbled() {
        val sm = ScrobbleStateMachine(clockMs = { 1_000L }, epochSec = { 1_700_000_000L })
        val a = sm.onTrackChanged(sampleTrack(30_000L), initialPosSec = 0, isPlayingNow = true, MetadataRequirements())
        assertTrue(a.none { it is EngineAction.ScheduleScrobble })
    }
}
