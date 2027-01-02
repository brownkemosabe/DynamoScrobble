package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** When a play counts: late timers, pauses after the record point, a wrong clock, and what the app says about itself. */
class CaptureFixesTest {
    private var now = 1_000_000L
    private val reqs = MetadataRequirements()
    private fun machine() = ScrobbleStateMachine(clockMs = { now }, epochSec = { 1_700_000_000L + now / 1000L })
    private fun song(title: String = "Paper Lantern", lengthMs: Long = 240_000L, unknownMs: Long = 0L) =
        TrackInfo("LOCAL_PLAYER://x/$title", "The Example Band", title, "", lengthMs, unknownLengthMs = unknownMs)
    private fun List<EngineAction>.plays() = filterIsInstance<EngineAction.SubmitScrobble>().map { it.payload.trackName }
    private fun src(n: String) = listOf("src/main/java/io/github/brownkemosabe/dynamoscrobble/$n", "app/src/main/java/io/github/brownkemosabe/dynamoscrobble/$n").map(::File).first { it.exists() }.readText()

    // ---- A timer that came late ----

    @Test fun anEarnedPlayIsKeptWhenTheSongChangesBeforeTheTimer() {
        val sm = machine()
        sm.onTrackChanged(song("One"), 0, true, reqs)
        now += 239_000L
        val acts = sm.onTrackChanged(song("Two"), 0, true, reqs)
        assertEquals(listOf("One"), acts.plays())
        assertTrue("recorded before the new timer is set", acts.indexOfFirst { it is EngineAction.SubmitScrobble } < acts.indexOfFirst { it is EngineAction.ScheduleScrobble })
        assertEquals("dated when it began", 1_700_001_000L, acts.filterIsInstance<EngineAction.SubmitScrobble>().single().payload.listenedAt)
        now += 5_000L
        assertTrue("the new song starts from nothing", sm.onStateChanged(PlaybackState.PAUSED).plays().isEmpty())
    }

    @Test fun anEarnedPlayIsKeptOnPauseAndStopAndCountedOnce() {
        for (end in listOf(PlaybackState.PAUSED, PlaybackState.STOPPED)) {
            val sm = machine()
            sm.onTrackChanged(song(), 0, true, reqs)
            now += 150_000L
            assertEquals(1, sm.onStateChanged(end).plays().size)
            assertTrue(sm.onStateChanged(PlaybackState.PLAYING).none { it is EngineAction.ScheduleScrobble })
            now += 80_000L
            assertTrue(sm.onScrobbleCheckTick().isEmpty())
            assertTrue(sm.onTrackChanged(song("Next"), 0, true, reqs).plays().isEmpty())
        }
    }

    @Test fun tooShortAListenIsStillNotAPlay() {
        val sm = machine()
        sm.onTrackChanged(song(), 0, true, reqs)
        now += 119_000L
        assertTrue(sm.onStateChanged(PlaybackState.PAUSED).plays().isEmpty())
        assertTrue(sm.onTrackChanged(song("Next"), 0, true, reqs).plays().isEmpty())
    }

    @Test fun aMissedPauseDoesNotMakeAPlay() {
        val sm = machine()
        sm.onTrackChanged(song("One"), 0, true, reqs)
        now += 3_600_000L // an hour inside a four-minute song
        assertTrue(sm.onTrackChanged(song("Two"), 0, true, reqs).plays().isEmpty())
        // The same without a length to compare with.
        sm.onTrackChanged(song("Three", 0L, unknownMs = 240_000L), 0, true, reqs)
        now += 3_600_000L
        assertTrue(sm.onStateChanged(PlaybackState.PAUSED).plays().isEmpty())
        // That hour is not credited after the pause either.
        assertEquals(240_000L, sm.onStateChanged(PlaybackState.PLAYING).filterIsInstance<EngineAction.ScheduleScrobble>().single().delayMs)
    }

    // ---- Paused after it was recorded ----

    private fun pausedAfterRecord(): RecordedPause {
        val sm = machine()
        sm.onTrackChanged(song(), 0, true, reqs)
        now += 120_000L
        assertEquals(1, sm.onScrobbleCheckTick().plays().size)
        now += 10_000L
        sm.onStateChanged(PlaybackState.PAUSED)
        now += 500_000L
        assertEquals("a pause does not move the position", 130_000L, sm.snapshot().positionMs)
        return RecordedPause("k", 240_000L, sm.snapshot().positionMs, 1_700_000_000L)
    }

    @Test fun aRecordedSongResumedByANewServiceIsNotCountedAgain() {
        val pause = pausedAfterRecord()
        assertTrue(pause.goesOn("k", 240_000L, 131_000L, 1_700_000_600L))
        val sm = machine()
        val acts = sm.onTrackChanged(song(), 131, true, reqs, alreadyRecorded = true)
        assertTrue("still shown as playing", acts.any { it is EngineAction.SendPlayingNow })
        assertTrue(acts.none { it is EngineAction.ScheduleScrobble } && sm.snapshot().scrobbled)
        now += 100_000L
        assertTrue(sm.onScrobbleCheckTick().isEmpty())
        // Repeat one: from the start it is a new play.
        val again = sm.onTrackChanged(song(), 0, true, reqs, alreadyRecorded = false)
        assertEquals(120_000L, again.filterIsInstance<EngineAction.ScheduleScrobble>().single().delayMs)
        now += 120_000L
        assertEquals(1, sm.onScrobbleCheckTick().plays().size)
    }

    @Test fun anotherPlayOfTheSameSongStillCounts() {
        val p = RecordedPause("k", 240_000L, 130_000L, 1_700_000_000L)
        val soon = 1_700_000_600L
        assertFalse("another song", p.goesOn("other", 240_000L, 130_000L, soon))
        assertFalse("another length", p.goesOn("k", 300_000L, 130_000L, soon))
        assertFalse("from the start", p.goesOn("k", 240_000L, 0L, soon))
        assertFalse("joined elsewhere", p.goesOn("k", 240_000L, 200_000L, soon))
        assertFalse("days later", p.goesOn("k", 240_000L, 130_000L, soon + 3 * 86_400L))
        assertFalse("noted under a wrong clock", p.goesOn("k", 240_000L, 130_000L, 1_700_000_000L - 7_200L))
        assertFalse("begun again a few seconds after an early pause", RecordedPause("k", 240_000L, 16_000L, 1_700_000_000L).goesOn("k", 240_000L, 4_000L, soon))
    }

    @Test fun aRecordedSongResumedBeforeItsHalfIsNotCountedAgain() {
        // Recorded, skipped back, paused at a minute, and picked up there after the app had slept.
        val p = RecordedPause("k", 240_000L, 60_000L, 1_700_000_000L)
        assertTrue(p.goesOn("k", 240_000L, 60_000L, 1_700_000_300L))
        val sm = machine()
        assertTrue(sm.onTrackChanged(song(), 60, true, reqs, alreadyRecorded = true).none { it is EngineAction.ScheduleScrobble })
        now += 170_000L
        assertTrue(sm.onScrobbleCheckTick().isEmpty())
        assertTrue(sm.onTrackChanged(song("Next"), 0, true, reqs).plays().isEmpty())
    }

    @Test fun aPlayerThatOnlySaysWhereTheSongBeganGoesOnSoonAfterThePause() {
        val p = RecordedPause("k", 720_000L, 250_000L, 1_700_000_000L)
        assertTrue(p.goesOnUnseen("k", 720_000L, 1_700_000_600L))
        assertFalse("another song", p.goesOnUnseen("other", 720_000L, 1_700_000_600L))
        assertFalse("the next day", p.goesOnUnseen("k", 720_000L, 1_700_080_000L))
        assertFalse("it had ended, so it is played anew", p.copy(positionMs = 715_000L).goesOnUnseen("k", 720_000L, 1_700_000_600L))
    }

    @Test fun repeatOneCountsBothPlaysWhenTheTimerIsLate() {
        val sm = machine()
        sm.onTrackChanged(song(lengthMs = 180_000L), 0, true, reqs)
        now += 180_000L
        val first = sm.onTrackChanged(song(lengthMs = 180_000L), 0, true, reqs)
        assertEquals(1, first.plays().size)
        now += 170_000L
        assertEquals(1, sm.onStateChanged(PlaybackState.PAUSED).plays().size)
    }

    @Test fun aRepeatedAnnouncementInTheMiddleIsNotANewPlay() {
        val sm = machine()
        sm.onTrackChanged(song(), 0, true, reqs)
        now += 130_000L // past the record point with a late timer, far from the end
        assertTrue(sm.onTrackChanged(song(), 0, true, reqs).plays().isEmpty())
        assertEquals(1, sm.onScrobbleCheckTick().plays().size)
    }

    @Test fun thePauseNoteSurvivesAnyNameAndRefusesRubbish() {
        val p = RecordedPause("player|a|b|| c \n\u6771\u4eac", 1L, 2L, 3L)
        assertEquals(p, RecordedPause.decode(p.encode()))
        for (bad in listOf(null, "", "|||", "1|2|3", "x|2|3|k", "1|99999999999999999999|3|k")) assertNull(bad, RecordedPause.decode(bad))
    }

    // ---- The repeat guard and the clock ----

    @Test fun aTimeFromAWrongClockDoesNotSwitchOffTheRepeatGuard() {
        val now = 1_700_000_000L
        val stuck = RepeatGuard.check("a", now + 7_200L, "b", now, 240_000L, now)
        assertEquals(RepeatGuard.Verdict(repeat = false, remember = true), stuck)
        assertTrue("and then it works again", RepeatGuard.check("b", now, "b", now + 60L, 240_000L, now + 60L).repeat)
        assertFalse("a full replay counts", RepeatGuard.check("b", now, "b", now + 240L, 240_000L, now + 240L).repeat)
        assertEquals("settled late", RepeatGuard.Verdict(false, false), RepeatGuard.check("b", now, "c", now - 900L, 240_000L, now))
        assertTrue("no length: ten minutes", RepeatGuard.check("b", now, "b", now + 599L, 0L, now + 599L).repeat)
    }

    @Test fun aTimeIsPutRightOnlyWhileTheClockIsWrong() {
        val phone = 1_700_010_000L
        assertEquals(1_700_002_500L, correctedPlayTime(phone - 300L, 7_200L, phone))
        assertNull("clock already right", correctedPlayTime(phone + 7_200L, 0L, phone))
        assertNull("clock behind", correctedPlayTime(phone, -7_200L, phone))
        assertNull("still in the future", correctedPlayTime(phone + 90_000L, 7_200L, phone))
        assertNull("no date at all", correctedPlayTime(0L, 7_200L, phone))
    }

    // ---- Token and listener ----

    @Test fun theTokenIsCheckedOnceADayUnlessSomethingChanged() {
        val t = TokenCheck.tag("tok"); val at = 1_700_000_000_000L
        fun due(token: String = "tok", status: String = "Connected as someone", now: Long = at + 60_000L) = TokenCheck.due(token, t, status, at, now)
        assertFalse(due()); assertFalse(due(token = " tok\n"))
        assertTrue("another token", due(token = "tok2"))
        assertTrue("refused before", due(status = "HTTP 401: no")); assertTrue("never checked", due(status = ""))
        assertTrue("a day later", due(now = at + TokenCheck.EVERY_MS)); assertTrue("clock moved back", due(now = at - 1L))
    }

    @Test fun detectionIsCalledNotConnectedOnlyAfterTheWait() {
        ListenerLink.disconnected()
        fun missing(access: Boolean = true) = ListenerLink.missing(ServiceStatusStore.state.value, access)
        ListenerLink.connected(); ListenerLink.disconnected()
        assertFalse("not before the wait", missing())
        ListenerLink.waitedOut()
        assertTrue(missing()); assertFalse("setup asks for access itself", missing(access = false))
        ListenerLink.connected()
        assertFalse(missing())
        ListenerLink.waitedOut()
        assertFalse("connected at the last moment", missing())
        ListenerLink.disconnected()
    }

    @Test fun theServiceStopsOnlyWhenNothingNewArrived() {
        val idle = src("ForegroundService.kt").substringAfter("private fun scheduleIdleShutdownIfAutoWakeEnabled").substringBefore("private fun scheduleAlarm")
        assertTrue("stopSelfResult(startId)" in idle && "eventsWaiting.get() == 0" in idle)
        assertFalse("stopSelf()" in idle || "stopForeground(" in idle)
        assertTrue("the id is read before the checks", idle.indexOf("val startId = lastStartId") in 0 until idle.indexOf("anyPlaying ="))
    }

    @Test fun twoWatchersOfOnePlayerCountOnePlay() {
        val now = 1_700_000_000L
        assertEquals(RepeatGuard.Verdict(repeat = true, remember = false), RepeatGuard.check("k", now, "k", now - 3L, 240_000L, now))
    }

    @Test fun aShortSongOnRepeatShowsEveryPlay() {
        fun at(t: Long) = ListenDedup.samePlay(1_000L, "Player", t, "Player", 60_000L)
        assertFalse(at(1_060L)); assertTrue(at(1_003L)); assertTrue(ListenDedup.samePlay(1_000L, "Player", 1_060L, "Player"))
    }
}
