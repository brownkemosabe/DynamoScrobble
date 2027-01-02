package io.github.brownkemosabe.dynamoscrobble

data class TrackInfo(
    val path: String,
    val artist: String,
    val title: String,
    val album: String,
    val durationMs: Long,
    val releaseMbid: String = "",
    val artistMbids: List<String> = emptyList(),
    val recordingMbid: String = "",
    val trackNumber: String = "",
    val mediaPlayer: String = LocalPlayers.UNKNOWN_LABEL,
    val isLiveStream: Boolean = false,
    val hasLocalFile: Boolean = true,
    /** Listening time that counts as a play when the player does not say how long the track is; 0 = such a track is not counted. */
    val unknownLengthMs: Long = 0L,
    /** Record only when MusicBrainz knows the song. */
    val needsProof: Boolean = false,
)

data class MetadataRequirements(
    val requireAlbum: Boolean = false,
    val requireReleaseMbid: Boolean = false,
    val requireArtistMbids: Boolean = false,
    val requireRecordingMbid: Boolean = false,
) {
    fun missingReasons(track: TrackInfo): List<String> {
        val missing = mutableListOf<String>()
        if (track.artist.isBlank()) missing.add("Artist")
        if (track.title.isBlank()) missing.add("Title")
        if (requireAlbum && track.album.isBlank()) missing.add("Album")
        // File-level MBID strict filters need the file itself, which only Poweramp shares
        if (track.hasLocalFile) {
            if (requireReleaseMbid && track.releaseMbid.isBlank()) missing.add("Release MBID")
            if (requireArtistMbids && track.artistMbids.isEmpty()) missing.add("Artist MBIDs")
            if (requireRecordingMbid && track.recordingMbid.isBlank()) missing.add("Recording MBID")
        }
        return missing
    }

    fun isSatisfiedBy(track: TrackInfo): Boolean = missingReasons(track).isEmpty()
}

enum class PlaybackState {
    STOPPED,
    PLAYING,
    PAUSED,
}

sealed class EngineAction {
    data class SendPlayingNow(val payload: ListenPayload) : EngineAction()
    data class ScheduleScrobble(val trackGeneration: Long, val delayMs: Long) : EngineAction()
    data object CancelScheduledScrobble : EngineAction()
    data class SubmitScrobble(val payload: ListenPayload) : EngineAction()
}

data class EngineSnapshot(
    val track: TrackInfo?,
    val playbackState: PlaybackState,
    val eligible: Boolean,
    val scrobbled: Boolean,
    /** Where in the song playback is now, as far as the player's reports allow. */
    val positionMs: Long = 0L,
)

/** A song that was paused after it had been recorded. Kept on disk, because the service and its memory are gone 15 s later. */
data class RecordedPause(val key: String, val durationMs: Long, val positionMs: Long, val atSec: Long) {
    /**
     * True when a song that starts now is this same play going on: same song, same length, picked up where it stopped, within a day.
     * A song that begins elsewhere, or comes back later, is a new play and counts.
     */
    fun goesOn(key: String, durationMs: Long, positionMs: Long, nowSec: Long): Boolean =
        this.key == key && (this.durationMs == durationMs || this.durationMs <= 0L || durationMs <= 0L) &&
            this.positionMs > 0L && positionMs >= START_MS && kotlin.math.abs(positionMs - this.positionMs) <= POSITION_SLACK_MS &&
            nowSec - atSec in -RepeatGuard.CLOCK_SLACK_SEC..MAX_AGE_SEC

    /**
     * Poweramp's stored announcement of a song always says where it began, never where it is now. When that is all there is, the same
     * song soon after its pause is taken to go on from where it stopped.
     */
    fun goesOnUnseen(key: String, durationMs: Long, nowSec: Long): Boolean =
        nowSec - atSec <= UNSEEN_MAX_AGE_SEC && (durationMs <= 0L || durationMs - this.positionMs > POSITION_SLACK_MS) && // a song that had ended is played anew
            goesOn(key, durationMs, maxOf(this.positionMs, START_MS), nowSec)

    fun encode(): String = "$durationMs|$positionMs|$atSec|$key"

    companion object {
        /** Players report late and some step back a little on resume. */
        const val POSITION_SLACK_MS = 20_000L
        const val MAX_AGE_SEC = 86_400L
        private const val UNSEEN_MAX_AGE_SEC = 2L * 3_600L
        /** A song that begins here is played anew. */
        private const val START_MS = 15_000L

        fun decode(raw: String?): RecordedPause? {
            val p = raw.orEmpty().split("|", limit = 4)
            if (p.size < 4) return null
            return RecordedPause(p[3], p[0].toLongOrNull() ?: return null, p[1].toLongOrNull() ?: return null, p[2].toLongOrNull() ?: return null)
        }
    }
}

/** The last play recorded, against the one about to be: is it the same one again, and should it become the last one? */
object RepeatGuard {
    /** A stored time further ahead of the clock than this was written while the clock was wrong. */
    const val CLOCK_SLACK_SEC = 300L

    data class Verdict(val repeat: Boolean, val remember: Boolean)

    fun check(lastKey: String, lastAt: Long, key: String, at: Long, durationMs: Long, nowSec: Long): Verdict {
        if (lastAt > nowSec + CLOCK_SLACK_SEC) return Verdict(repeat = false, remember = true)
        // Without a length, ten minutes: long enough that pausing and resuming one song is not a second play.
        val minGapSec = if (durationMs > 0L) durationMs / 1000L * 9L / 10L else 600L
        // Either way round: two watchers of one player can report the same play a few seconds apart, the earlier one last.
        val repeat = key == lastKey && kotlin.math.abs(at - lastAt) < minGapSec
        // Plays that waited for an answer are settled late and must not replace a newer one.
        return Verdict(repeat, remember = !repeat && at >= lastAt)
    }
}

class ScrobbleStateMachine(
    private val clockMs: () -> Long,
    private val epochSec: () -> Long = { System.currentTimeMillis() / 1000L },
) {
    private var generation: Long = 0L
    private var currentTrack: TrackInfo? = null
    private var currentEligible: Boolean = false
    private var playbackState: PlaybackState = PlaybackState.STOPPED

    private var thresholdMs: Long = 0L
    private var accumulatedPlayMs: Long = 0L
    private var activeSegmentStartMs: Long? = null
    private var playingNowSent: Boolean = false
    private var scrobbled: Boolean = false
    private var startedAtEpochSec: Long = 0L
    private var positionMs: Long = 0L
    private var positionSinceMs: Long? = null

    fun snapshot(): EngineSnapshot = EngineSnapshot(
        track = currentTrack,
        playbackState = playbackState,
        eligible = currentEligible,
        scrobbled = scrobbled,
        positionMs = positionNow(),
    )

    private fun positionNow(): Long {
        val at = positionMs + (positionSinceMs?.let { (clockMs() - it).coerceAtLeast(0L) } ?: 0L)
        val length = currentTrack?.durationMs ?: 0L
        return if (length > 0L) at.coerceAtMost(length) else at
    }

    fun remainingScrobbleMs(): Long? {
        currentTrack ?: return null
        if (!currentEligible || scrobbled || thresholdMs <= 0L) return null
        val elapsed = accumulatedPlayMs + (activeSegmentStartMs?.let { (clockMs() - it).coerceAtLeast(0L) } ?: 0L)
        return (thresholdMs - elapsed).coerceAtLeast(0L)
    }

    fun onTrackChanged(
        track: TrackInfo,
        initialPosSec: Int,
        isPlayingNow: Boolean?,
        reqs: MetadataRequirements,
        alreadyRecorded: Boolean = false,
    ): List<EngineAction> {
        val now = clockMs()

        val sameTrack = currentTrack?.let {
            it.path == track.path &&
                it.title.equals(track.title, ignoreCase = true) &&
                it.artist.equals(track.artist, ignoreCase = true) &&
                it.mediaPlayer == track.mediaPlayer &&
                (it.durationMs == track.durationMs || it.durationMs == 0L || track.durationMs == 0L)
        } == true

        // Intentional back-to-back replay (repeat-1): reset cycle when position restarts near 0s after scrobbling
        val heardMs = accumulatedPlayMs + (activeSegmentStartMs?.let { (now - it).coerceAtLeast(0L) } ?: 0L)
        // The timer may be late: a song that was heard through and starts again earned its play too, which closing the stretch records.
        val heardThrough = sameTrack && !scrobbled && (currentTrack?.durationMs ?: 0L) > 0L && heardMs >= maxOf(thresholdMs, currentTrack!!.durationMs - 15_000L)
        val isIntentionalReplay = sameTrack && (scrobbled || heardThrough) && initialPosSec in 0..14

        // Redundant sticky/notification re-delivery for the same active track: preserve play progress & timer
        if (sameTrack && !isIntentionalReplay && (accumulatedPlayMs > 0L || activeSegmentStartMs != null || scrobbled)) {
            val actions = mutableListOf<EngineAction>()
            if (initialPosSec > 0) {
                positionMs = initialPosSec * 1000L
                positionSinceMs = if (playbackState == PlaybackState.PLAYING) now else null
            }
            currentTrack = if (track.durationMs == 0L && (currentTrack?.durationMs ?: 0L) > 0L) {
                track.copy(durationMs = currentTrack!!.durationMs)
            } else {
                track
            }
            thresholdMs = thresholdOf(currentTrack!!)
            val wasEligible = currentEligible
            currentEligible = reqs.isSatisfiedBy(currentTrack!!) && thresholdMs > 0L
            if (!currentEligible) {
                activeSegmentStartMs = null
                actions.add(EngineAction.CancelScheduledScrobble)
                return actions
            }
            if (isPlayingNow != null) {
                actions.addAll(onStateChanged(if (isPlayingNow) PlaybackState.PLAYING else PlaybackState.PAUSED))
            }
            if (!wasEligible && currentEligible && playbackState == PlaybackState.PLAYING) {
                if (!playingNowSent) {
                    playingNowSent = true
                    actions.add(EngineAction.SendPlayingNow(toPayload(currentTrack!!, null)))
                }
                if (!scrobbled) {
                    if (activeSegmentStartMs == null) activeSegmentStartMs = now
                    markStarted()
                    val remaining = (thresholdMs - accumulatedPlayMs).coerceAtLeast(1L)
                    actions.add(EngineAction.ScheduleScrobble(generation, remaining))
                }
            }
            return actions
        }

        // The timer may be late (the phone slept through it): a song that already earned its play is recorded before it is replaced.
        val actions = closeSegment(now).toMutableList()
        actions.add(EngineAction.CancelScheduledScrobble)
        generation = NEXT_GENERATION.incrementAndGet()
        currentTrack = track
        thresholdMs = thresholdOf(track)
        currentEligible = reqs.isSatisfiedBy(track) && thresholdMs > 0L
        playingNowSent = false
        scrobbled = false
        startedAtEpochSec = 0L

        val initialPosMs = initialPosSec.coerceAtLeast(0).toLong() * 1000L
        // If attached mid-track past threshold, require at least 10s of active listening before scrobbling
        accumulatedPlayMs = when {
            initialPosMs in 1 until thresholdMs -> initialPosMs
            thresholdMs > 0L && initialPosMs >= thresholdMs && (track.durationMs <= 0L || initialPosMs < track.durationMs) ->
                (thresholdMs - 10_000L).coerceAtLeast(0L)
            else -> 0L
        }
        activeSegmentStartMs = null
        // The same play going on after a pause is shown as recorded and not counted again. Where it goes on says nothing: a play is
        // earned by time listened, and a listener who skipped back may well be before the half.
        scrobbled = alreadyRecorded && thresholdMs > 0L

        if (isPlayingNow != null) {
            playbackState = if (isPlayingNow) PlaybackState.PLAYING else PlaybackState.PAUSED
        }
        positionMs = initialPosMs
        positionSinceMs = if (playbackState == PlaybackState.PLAYING) now else null

        if (currentEligible && playbackState == PlaybackState.PLAYING) {
            if (!playingNowSent) {
                playingNowSent = true
                actions.add(EngineAction.SendPlayingNow(toPayload(track, null)))
            }
            if (!scrobbled) {
                activeSegmentStartMs = now
                markStarted()
                val remaining = (thresholdMs - accumulatedPlayMs).coerceAtLeast(1L)
                actions.add(EngineAction.ScheduleScrobble(generation, remaining))
            }
        }

        return actions
    }

    fun onStateChanged(newState: PlaybackState): List<EngineAction> {
        val now = clockMs()
        val actions = mutableListOf<EngineAction>()

        if (newState == playbackState) {
            return actions
        }

        when (newState) {
            PlaybackState.PLAYING -> {
                playbackState = PlaybackState.PLAYING
                positionSinceMs = now
                val track = currentTrack
                if (track != null && currentEligible) {
                    if (!playingNowSent) {
                        playingNowSent = true
                        actions.add(EngineAction.SendPlayingNow(toPayload(track, null)))
                    }
                    if (!scrobbled) {
                        if (activeSegmentStartMs == null) {
                            activeSegmentStartMs = now
                        }
                        markStarted()
                        val remaining = (thresholdMs - accumulatedPlayMs).coerceAtLeast(1L)
                        actions.add(EngineAction.ScheduleScrobble(generation, remaining))
                    }
                }
            }
            PlaybackState.PAUSED, PlaybackState.STOPPED -> {
                actions.addAll(closeSegment(now))
                positionMs = positionNow()
                positionSinceMs = null
                playbackState = newState
                actions.add(EngineAction.CancelScheduledScrobble)
            }
        }

        return actions
    }

    fun onScrobbleCheckTick(expectedGeneration: Long? = null): List<EngineAction> {
        if (expectedGeneration != null && expectedGeneration != generation) return emptyList()
        val track = currentTrack ?: return emptyList()
        if (!currentEligible || scrobbled || playbackState != PlaybackState.PLAYING) return emptyList()

        val now = clockMs()
        if (activeSegmentStartMs != null) {
            accumulatedPlayMs += (now - activeSegmentStartMs!!).coerceAtLeast(0L)
            activeSegmentStartMs = null
        }

        if (accumulatedPlayMs + 500L < thresholdMs) {
            activeSegmentStartMs = now
            val remaining = (thresholdMs - accumulatedPlayMs).coerceAtLeast(1L)
            return listOf(EngineAction.ScheduleScrobble(generation, remaining))
        }

        return submit(track)
    }

    /**
     * Ends the running stretch of listening and records the song when it has earned its play. A stretch much longer than what was
     * left of the song means a pause was missed: that time was not listened to, so it is not credited.
     */
    private fun closeSegment(now: Long): List<EngineAction> {
        val start = activeSegmentStartMs ?: return emptyList()
        activeSegmentStartMs = null
        val track = currentTrack ?: return emptyList()
        val played = (now - start).coerceAtLeast(0L)
        val left = if (track.durationMs > 0L) (track.durationMs - accumulatedPlayMs).coerceAtLeast(0L) else UNKNOWN_LENGTH_MAX_MS
        if (played > left + MISSED_PAUSE_SLACK_MS) return emptyList()
        accumulatedPlayMs += played
        if (!currentEligible || scrobbled || accumulatedPlayMs < thresholdMs) return emptyList()
        return submit(track)
    }

    private fun submit(track: TrackInfo): List<EngineAction> {
        // ListenBrainz / Last.fm expect the time playback STARTED, not the time the threshold was reached.
        val payload = toPayload(track, if (startedAtEpochSec > 0L) startedAtEpochSec else epochSec())
        val (qaOk, _) = DynamoQaGate.verifyScrobble(payload)
        if (!qaOk) {
            scrobbled = true // Do not keep re-firing on filtered/invalid metadata
            return emptyList()
        }
        scrobbled = true
        return listOf(EngineAction.SubmitScrobble(payload))
    }

    private fun markStarted() {
        if (startedAtEpochSec == 0L) startedAtEpochSec = epochSec() - (accumulatedPlayMs / 1000L)
    }

    private fun toPayload(track: TrackInfo, listenedAt: Long?): ListenPayload = ListenPayload(
        listenedAt = listenedAt,
        artistName = track.artist,
        trackName = track.title,
        releaseName = track.album,
        durationMs = track.durationMs,
        releaseMbid = track.releaseMbid,
        artistMbids = track.artistMbids,
        recordingMbid = track.recordingMbid,
        trackNumber = track.trackNumber,
        mediaPlayer = track.mediaPlayer,
        needsProof = track.needsProof,
    )

    companion object {
        const val LIVE_STREAM_THRESHOLD_MS = 30_000L
        private val NEXT_GENERATION = java.util.concurrent.atomic.AtomicLong(0L)

        /** Longest wait the scrobble rule ever asks for: right for any track when its length is unknown. */
        const val UNKNOWN_LENGTH_MS = 240_000L

        private const val MISSED_PAUSE_SLACK_MS = 30_000L
        /** No length to compare with: one stretch longer than this is not taken for one song. */
        private const val UNKNOWN_LENGTH_MAX_MS = 600_000L

        private fun thresholdOf(t: TrackInfo): Long =
            computeThresholdMs(t.durationMs, t.isLiveStream).let { if (it == 0L && t.durationMs <= 0L) t.unknownLengthMs else it }

        fun computeThresholdMs(durationMs: Long, isLiveStream: Boolean = false): Long {
            if (isLiveStream && durationMs <= 0L) return LIVE_STREAM_THRESHOLD_MS
            // Scrobble rule: the track must be longer than 30 seconds.
            if (durationMs <= 30_000L) return 0L
            return if (durationMs <= 40_000L) {
                (durationMs - 1_000L).coerceAtLeast(1_000L)
            } else {
                minOf(240_000L, durationMs / 2L)
            }
        }
    }
}
