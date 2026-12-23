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
)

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

    fun snapshot(): EngineSnapshot = EngineSnapshot(
        track = currentTrack,
        playbackState = playbackState,
        eligible = currentEligible,
        scrobbled = scrobbled,
    )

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
        val isIntentionalReplay = sameTrack && scrobbled && initialPosSec in 0..14

        // Redundant sticky/notification re-delivery for the same active track: preserve play progress & timer
        if (sameTrack && !isIntentionalReplay && (accumulatedPlayMs > 0L || activeSegmentStartMs != null || scrobbled)) {
            val actions = mutableListOf<EngineAction>()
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

        val actions = mutableListOf<EngineAction>(EngineAction.CancelScheduledScrobble)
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

        if (isPlayingNow != null) {
            playbackState = if (isPlayingNow) PlaybackState.PLAYING else PlaybackState.PAUSED
        }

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
                if (activeSegmentStartMs != null) {
                    accumulatedPlayMs += (now - activeSegmentStartMs!!).coerceAtLeast(0L)
                    activeSegmentStartMs = null
                }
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
