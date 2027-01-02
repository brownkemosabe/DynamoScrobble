package io.github.brownkemosabe.dynamoscrobble

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.preference.PreferenceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

class ForegroundService : Service(), SharedPreferences.OnSharedPreferenceChangeListener {

    companion object {
        private const val TAG = "DynamoService"
        private const val CHANNEL_STATUS = "ForegroundServiceChannel"
        private const val CHANNEL_ERROR = "ErrorChannel"
        private const val NOTIFICATION_ID = 1
        private const val AUTH_ERROR_NOTIFICATION_ID = 2
        private const val SCROBBLE_ALARM_REQ_CODE = 1001
        private const val IDLE_SHUTDOWN_DELAY_MS = 15_000L
        private const val KEY_RECORDED_PAUSE = "recorded_pause_"
        private const val KEY_TOKEN_TAG = "lb_token_check_tag"
        private const val KEY_TOKEN_STATUS = "lb_token_check_status"
        private const val KEY_TOKEN_CHECKED = "lb_token_checked_ms"

        const val ACTION_FLUSH_AND_VALIDATE = "io.github.brownkemosabe.dynamoscrobble.ACTION_FLUSH_AND_VALIDATE"
        const val ACTION_WAKE_FROM_POWERAMP = "io.github.brownkemosabe.dynamoscrobble.ACTION_WAKE_FROM_POWERAMP"
        const val ACTION_SCROBBLE_ALARM = "io.github.brownkemosabe.dynamoscrobble.ACTION_SCROBBLE_ALARM"
        const val ACTION_EXTERNAL_MEDIA_EVENT = "io.github.brownkemosabe.dynamoscrobble.ACTION_EXTERNAL_MEDIA_EVENT"

        const val EXTRA_ALARM_GEN = "alarm_gen"
        const val EXTRA_SOURCE_NAME = "ext_source"
        const val EXTRA_EXT_PLAYER = "ext_player"
        const val EXTRA_EXT_ARTIST = "ext_artist"
        const val EXTRA_EXT_TITLE = "ext_title"
        const val EXTRA_EXT_ALBUM = "ext_album"
        const val EXTRA_EXT_DUR_MS = "ext_dur_ms"
        const val EXTRA_EXT_POS_SEC = "ext_pos_sec"
        const val EXTRA_EXT_LIVE = "ext_live"
        const val EXTRA_EXT_PROOF = "ext_proof"
        private const val UNPROVEN = "UNPROVEN"
        const val EXTRA_EXT_PLAYING = "ext_playing"
        const val EXTRA_EXT_LOCAL_PREVIEW = "ext_local_preview"

        const val ACTION_SAVE_CURRENT = "io.github.brownkemosabe.dynamoscrobble.SAVE_CURRENT"
        const val ACTION_TRACK_CHANGED = "com.maxmpz.audioplayer.TRACK_CHANGED"
        const val ACTION_STATUS_CHANGED = "com.maxmpz.audioplayer.STATUS_CHANGED"

        @Volatile
        var isRunningNow: Boolean = false
        /** Counts service starts. The listener drops a repeat dispatch only within one run, so a restarted service is told about a song already playing. */
        @Volatile var runGeneration: Int = 0
            private set
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val serialDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val serviceScope = CoroutineScope(SupervisorJob() + serialDispatcher)
    private val networkScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val engineMutex = Mutex()
    private val lastFmFlushMutex = Mutex()
    private val stateMachines = mutableMapOf<ScrobbleSource, ScrobbleStateMachine>()
    private val localPreviewSources = java.util.concurrent.ConcurrentHashMap.newKeySet<ScrobbleSource>()
    private var activeSource: ScrobbleSource = ScrobbleSource.POWERAMP

    private fun machineFor(source: ScrobbleSource): ScrobbleStateMachine =
        stateMachines.getOrPut(source) { ScrobbleStateMachine(clockMs = { SystemClock.elapsedRealtime() }) }

    private fun activeSnapshot(): EngineSnapshot =
        machineFor(activeSource).snapshot()

    private var scheduledScrobbleJob: Job? = null
    private var scheduledGeneration: Long = -1L
    private var idleShutdownJob: Job? = null
    /** The newest start Android has delivered. Stopping names it, so a start that is still on its way keeps the service. */
    @Volatile private var lastStartId = 0
    /** Player events received and not handled yet: the service does not go to sleep on them. */
    private val eventsWaiting = AtomicInteger(0)
    private val unprovenMutex = kotlinx.coroutines.sync.Mutex()

    private lateinit var lbClient: ListenBrainzClient
    private val mbidMatcher by lazy {
        val sp = applicationContext.getSharedPreferences("dynamo_mbid_stores", MODE_PRIVATE)
        MbidMatcher(
            MbidStore({ sp.getString("mbid_match_store_v1", null) }, { sp.edit().putString("mbid_match_store_v1", it).apply() }),
            ListenBrainzClient.defaultClient(),
        )
    }
    private val lastFmClient = LastFmClient()
    private lateinit var db: DynamoDbHelper
    private lateinit var prefs: SharedPreferences
    private lateinit var alarmManager: AlarmManager
    private lateinit var powerManager: PowerManager

    private var receiversRegistered = false
    @Volatile
    private var lbAuthErrorNotified = false
    @Volatile
    private var lfmAuthErrorNotified = false
    @Volatile
    private var clockNotified = false
    @Volatile
    private var powerampLastExplicitPlaying: Boolean? = null

    private val trackReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val isSticky = isInitialStickyBroadcast
            val pendingResult = goAsync()
            launchEvent {
                try {
                    handleTrackChangedIntent(intent, isSticky)
                } finally {
                    pendingResult.finish()
                }
            }
        }
    }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val isSticky = isInitialStickyBroadcast
            val pendingResult = goAsync()
            launchEvent {
                try {
                    handleStatusChangedIntent(intent, isSticky)
                } finally {
                    pendingResult.finish()
                }
            }
        }
    }

    private fun launchEvent(handle: suspend () -> Unit) {
        eventsWaiting.incrementAndGet()
        serviceScope.launch {
            try { handle() } finally { eventsWaiting.decrementAndGet() }
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunningNow = true
        runGeneration++
        prefs = PreferenceManager.getDefaultSharedPreferences(this)
        prefs.registerOnSharedPreferenceChangeListener(this)
        lbClient = ListenBrainzClient(File(filesDir, "scrobble_queue"), onTimeCorrected = { artist, title, from, to ->
            runCatching { db.correctPlayTime(artist, title, from, to) }
            ServiceStatusStore.log("The phone's clock is ahead; the time of $artist - $title was put right")
            notifyClockOnce()
        })
        networkScope.launch {
            delay(90_000L) // after start-up work, never during it
            runCatching { MbidAudit.runIfDue(prefs, db, mbidMatcher, getToken()) }
        }
        db = DynamoDbHelper.get(this)
        alarmManager = getSystemService(Context.ALARM_SERVICE) as AlarmManager
        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        ServiceStatusStore.attachLogFile(File(filesDir, "status.log"))
        createNotificationChannels()
        startAsForeground("Waiting for playback", R.drawable.baseline_close)
        registerPowerampReceivers()

        val autoWakeEnabled = PlaybackNotificationListener.isEnabled(this)
        ServiceStatusStore.update {
            it.copy(
                serviceRunning = true,
                autoSleepMode = if (autoWakeEnabled) "Auto-sleep ON (stops when players pause)" else "Always-on (enable Notification Access for auto-sleep)",
                queuedCount = lbClient.queuedCount(),
            )
        }
        ServiceStatusStore.log("Service started (autoSleep=$autoWakeEnabled)")
        // Idle shutdown used to be armed only by a pause event. A service started any other way (opening the app, a queue
        // flush, a missed pause) then ran forever with nothing playing. Arm it at start: a play event cancels it within seconds.
        scheduleIdleShutdownIfAutoWakeEnabled()

        networkScope.launch { if (db.pendingCount(UNPROVEN) > 0) settleUnproven() }
        networkScope.launch {
            val token = getToken()
            if (token.isNotBlank()) {
                // The service starts many times a day. What waits is sent at once; the token itself is checked once a day.
                if (lbClient.hasWaiting()) {
                    val flushed = lbClient.flushQueue(token)
                    if (flushed > 0) {
                        ServiceStatusStore.log("Flushed $flushed queued plays")
                    }
                    ServiceStatusStore.update { it.copy(queuedCount = totalQueuedCount()) }
                }
                if (tokenCheckDue(token)) checkToken(token)
                else ServiceStatusStore.update { it.copy(tokenStatus = prefs.getString(KEY_TOKEN_STATUS, "").orEmpty()) }
            } else {
                ServiceStatusStore.update { it.copy(tokenStatus = "No token set") }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            ACTION_FLUSH_AND_VALIDATE -> networkScope.launch {
                validateAndFlushNow()
                scheduleIdleShutdownIfAutoWakeEnabled() // done: go back to sleep unless something is playing
            }
            ACTION_SCROBBLE_ALARM -> {
                val alarmGen = intent.getLongExtra(EXTRA_ALARM_GEN, -1L)
                if (alarmGen > 0L) {
                    launchEvent {
                        val followUps = engineMutex.withLock {
                            val all = mutableListOf<EngineAction>()
                            for (sm in stateMachines.values) {
                                all.addAll(sm.onScrobbleCheckTick(alarmGen))
                            }
                            all
                        }
                        executeActions(followUps)
                        updateForegroundNotification()
                    }
                }
            }
            ACTION_SAVE_CURRENT -> launchEvent { saveCurrentTrack() }
            ACTION_WAKE_FROM_POWERAMP -> {
                ServiceStatusStore.log("Woken by Poweramp playback")
                idleShutdownJob?.cancel()
            }
            ACTION_EXTERNAL_MEDIA_EVENT -> {
                launchEvent {
                    handleExternalMediaEvent(intent)
                }
            }
        }
        return if (PlaybackNotificationListener.isEnabled(this)) START_NOT_STICKY else START_STICKY
    }

    override fun onDestroy() {
        isRunningNow = false
        super.onDestroy()
        if (receiversRegistered) {
            runCatching { unregisterReceiver(trackReceiver) }
            runCatching { unregisterReceiver(statusReceiver) }
            receiversRegistered = false
        }
        runCatching { prefs.unregisterOnSharedPreferenceChangeListener(this) }
        cancelAlarm()
        scheduledScrobbleJob?.cancel()
        idleShutdownJob?.cancel()
        serviceScope.cancel()
        networkScope.cancel()
        ServiceStatusStore.update { it.copy(serviceRunning = false) }
        ServiceStatusStore.log("Service stopped (idle/off)")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        // The ListenBrainz token lives only in SecurePrefs now, so it no longer raises default-prefs
        // changes. Token updates go through ACTION_FLUSH_AND_VALIDATE from the connect flow.
    }

    private fun tokenCheckDue(token: String): Boolean = TokenCheck.due(
        token, prefs.getInt(KEY_TOKEN_TAG, 0), prefs.getString(KEY_TOKEN_STATUS, "").orEmpty(), prefs.getLong(KEY_TOKEN_CHECKED, 0L), System.currentTimeMillis(),
    )

    private suspend fun checkToken(token: String): Boolean {
        val validation = lbClient.validateToken(token)
        ServiceStatusStore.update { it.copy(tokenStatus = validation.message) }
        ServiceStatusStore.log("Token check: ${validation.message}")
        // Only an answer is kept. No connection or a busy server says nothing about the token.
        if (validation.valid || lbTokenRejected(validation.message)) {
            prefs.edit().putInt(KEY_TOKEN_TAG, TokenCheck.tag(token)).putString(KEY_TOKEN_STATUS, validation.message)
                .putLong(KEY_TOKEN_CHECKED, System.currentTimeMillis()).apply()
        }
        return validation.valid
    }

    /** ListenBrainz refused the token while it was in use: ask once, so the account line tells the truth before the daily check. */
    private suspend fun onLbAuthError(token: String, message: String) {
        notifyLbErrorOnce("Invalid ListenBrainz token: $message")
        if (token.isNotBlank() && !tokenCheckDue(token)) checkToken(token)
    }

    private suspend fun validateAndFlushNow() {
        val token = getToken()
        if (token.isBlank()) return
        if (checkToken(token)) {
            lbAuthErrorNotified = false
            val flushed = lbClient.flushQueue(token)
            if (flushed > 0) {
                ServiceStatusStore.log("Flushed $flushed queued plays to ListenBrainz")
            }
        }
        val lfmCreds = getLastFmCreds()
        if (prefs.getBoolean("enable_lastfm", false) && lfmCreds.canWrite) {
            flushLastFmPending(lfmCreds)
        }
        ServiceStatusStore.update { it.copy(queuedCount = totalQueuedCount()) }
    }

    private fun registerPowerampReceivers() {
        if (receiversRegistered) return
        val statusFilter = IntentFilter(ACTION_STATUS_CHANGED)
        val trackFilter = IntentFilter(ACTION_TRACK_CHANGED)
        ContextCompat.registerReceiver(
            this, statusReceiver, statusFilter, ContextCompat.RECEIVER_EXPORTED
        )
        ContextCompat.registerReceiver(
            this, trackReceiver, trackFilter, ContextCompat.RECEIVER_EXPORTED
        )
        receiversRegistered = true
    }

    /** Name of the app last heard for each source, for status lines after it stops. */
    private val playerNames = java.util.concurrent.ConcurrentHashMap<ScrobbleSource, String>()

    private suspend fun handleExternalMediaEvent(intent: Intent) {
        val srcName = intent.getStringExtra(EXTRA_SOURCE_NAME) ?: return
        val source = runCatching { ScrobbleSource.valueOf(srcName) }.getOrNull() ?: return
        val isPlaying = intent.getBooleanExtra(EXTRA_EXT_PLAYING, false)

        if (!isPlaying) {
            val actions = engineMutex.withLock {
                val sm = machineFor(source)
                val wasPlaying = sm.snapshot().playbackState == PlaybackState.PLAYING
                sm.onStateChanged(PlaybackState.PAUSED).also {
                    if (wasPlaying) rememberPause(source, sm.snapshot(), intent.getIntExtra(EXTRA_EXT_POS_SEC, 0) * 1000L)
                }
            }
            val player = playerNames[source] ?: source.displayName
            val label = if (source in localPreviewSources) "$player (Live)" else player
            ServiceStatusStore.log("$label: Paused/stopped")
            if (activeSource == source) {
                ServiceStatusStore.update { it.copy(playbackState = "$label PAUSED") }
                scheduleIdleShutdownIfAutoWakeEnabled()
                executeActions(actions)
                updateForegroundNotification(activeSnapshot())
            } else {
                submitOnly(actions)
                val curPlaying = engineMutex.withLock { activeSnapshot().playbackState == PlaybackState.PLAYING }
                if (!curPlaying) scheduleIdleShutdownIfAutoWakeEnabled()
            }
            return
        }

        val localPreviewOnly = intent.getBooleanExtra(EXTRA_EXT_LOCAL_PREVIEW, false)
        if (localPreviewOnly) localPreviewSources.add(source) else localPreviewSources.remove(source)
        val player = intent.getStringExtra(EXTRA_EXT_PLAYER).orEmpty().ifBlank { source.displayName }
        playerNames[source] = player
        val effectivePlayerName = if (localPreviewOnly) "$player (Live)" else player

        val artist = TextFix.fixMojibake(intent.getStringExtra(EXTRA_EXT_ARTIST).orEmpty()).trim()
        val title = TextFix.fixMojibake(intent.getStringExtra(EXTRA_EXT_TITLE).orEmpty()).trim()
        val album = TextFix.fixMojibake(intent.getStringExtra(EXTRA_EXT_ALBUM).orEmpty()).trim()
        val durMs = intent.getLongExtra(EXTRA_EXT_DUR_MS, 0L).coerceAtLeast(0L)
        val posSec = intent.getIntExtra(EXTRA_EXT_POS_SEC, 0).coerceAtLeast(0)
        val isLive = intent.getBooleanExtra(EXTRA_EXT_LIVE, durMs <= 0L)

        if (artist.isBlank() || title.isBlank()) return

        val trackInfo = TrackInfo(
            path = "${source.name}://$artist/$title",
            artist = artist,
            title = title,
            album = album,
            durationMs = durMs,
            mediaPlayer = effectivePlayerName,
            isLiveStream = isLive,
            hasLocalFile = false,
            needsProof = intent.getBooleanExtra(EXTRA_EXT_PROOF, false),
            unknownLengthMs = if (source == ScrobbleSource.LOCAL_PLAYER) ScrobbleStateMachine.UNKNOWN_LENGTH_MS else 0L,
        )

        val reqs = MetadataRequirements(
            requireAlbum = prefs.getBoolean("album_req", false),
        )

        val goesOn = goesOnAt(source, trackInfo, posSec)
        val (actions, snap) = engineMutex.withLock {
            activeSource = source
            val sm = machineFor(source)
            val acts = sm.onTrackChanged(
                track = trackInfo,
                initialPosSec = goesOn ?: posSec,
                isPlayingNow = true,
                reqs = reqs,
                alreadyRecorded = goesOn != null,
            )
            acts to sm.snapshot()
        }

        idleShutdownJob?.cancel()
        idleShutdownJob = null

        val tagDesc = "$effectivePlayerName${if (isLive) " (live stream)" else ""} | dur=${durMs}ms"
        ServiceStatusStore.log("Track ($effectivePlayerName): $artist - $title | $tagDesc")
        ServiceStatusStore.update {
            it.copy(
                currentTrackSummary = "[$effectivePlayerName] $artist - $title",
                currentAlbum = album,
                currentMbidSummary = tagDesc,
                playbackState = "$effectivePlayerName PLAYING",
            )
        }

        executeActions(actions)
        updateForegroundNotification(snap)
    }

    private suspend fun handleStatusChangedIntent(intent: Intent, isSticky: Boolean = false) {
        val stateInt = intent.getIntExtra("state", -1)
        val hasPaused = intent.hasExtra("paused")
        val pausedExtra = intent.getBooleanExtra("paused", false)

        val newState = when (stateInt) {
            1 -> PlaybackState.PLAYING
            2 -> PlaybackState.PAUSED
            0 -> PlaybackState.STOPPED
            else -> if (hasPaused) {
                if (pausedExtra) PlaybackState.PAUSED else PlaybackState.PLAYING
            } else {
                val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                if (am.isMusicActive) PlaybackState.PLAYING else PlaybackState.PAUSED
            }
        }
        powerampLastExplicitPlaying = (newState == PlaybackState.PLAYING)

        val (otherPlaying, actions, snap) = engineMutex.withLock {
            val curActive = activeSnapshot()
            val otherActivePlaying = curActive.track != null &&
                activeSource != ScrobbleSource.POWERAMP &&
                curActive.playbackState == PlaybackState.PLAYING
            if (newState == PlaybackState.PLAYING && !(isSticky && otherActivePlaying)) {
                activeSource = ScrobbleSource.POWERAMP
            }
            val sm = machineFor(ScrobbleSource.POWERAMP)
            val wasPlaying = sm.snapshot().playbackState == PlaybackState.PLAYING
            val acts = sm.onStateChanged(newState)
            if (wasPlaying && newState != PlaybackState.PLAYING) rememberPause(ScrobbleSource.POWERAMP, sm.snapshot())
            Triple(otherActivePlaying, acts, sm.snapshot())
        }
        Log.i(TAG, "STATUS_CHANGED state=$stateInt paused=$pausedExtra -> $newState (sticky=$isSticky)")
        ServiceStatusStore.log("Status (Poweramp): $newState (state=$stateInt, paused=$pausedExtra)")

        if (activeSource == ScrobbleSource.POWERAMP) {
            ServiceStatusStore.update { it.copy(playbackState = "Poweramp ${newState.name}") }
            if (newState == PlaybackState.PLAYING) {
                idleShutdownJob?.cancel()
                idleShutdownJob = null
            } else {
                scheduleIdleShutdownIfAutoWakeEnabled()
            }
        } else if (!otherPlaying && newState != PlaybackState.PLAYING) {
            scheduleIdleShutdownIfAutoWakeEnabled()
        }

        if (activeSource == ScrobbleSource.POWERAMP || newState == PlaybackState.PLAYING) {
            executeActions(actions)
        } else {
            submitOnly(actions)
        }
        updateForegroundNotification(if (activeSource == ScrobbleSource.POWERAMP) snap else activeSnapshot())
    }

    private suspend fun handleTrackChangedIntent(intent: Intent, isSticky: Boolean = false) {
        val trackBundle: Bundle? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getBundleExtra("track")
        } else {
            @Suppress("DEPRECATION")
            intent.getBundleExtra("track")
        }

        val rawPath = trackBundle?.getString("path")
            ?: intent.getStringExtra("path")
            ?: ""

        val bundleArtist = trackBundle?.getString("artist") ?: intent.getStringExtra("artist").orEmpty()
        val bundleTitle = trackBundle?.getString("title") ?: intent.getStringExtra("title").orEmpty()
        val bundleAlbum = trackBundle?.getString("album") ?: intent.getStringExtra("album").orEmpty()

        val durMs = readIntOrLongExtra(trackBundle, intent, "durMs")
        val durSec = readIntOrLongExtra(trackBundle, intent, "dur")
        val durationMs = when {
            durMs > 0L -> durMs
            durSec > 0L -> durSec * 1000L
            else -> 0L
        }

        val posSec = intent.getIntExtra("pos", 0)
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val (otherSourcePlaying, powerampStatePlaying) = engineMutex.withLock {
            val snap = activeSnapshot()
            val otherPlaying = snap.track != null &&
                activeSource != ScrobbleSource.POWERAMP &&
                snap.playbackState == PlaybackState.PLAYING
            val pwrPlaying = machineFor(ScrobbleSource.POWERAMP).snapshot().playbackState == PlaybackState.PLAYING
            otherPlaying to pwrPlaying
        }
        val isPlayingNow: Boolean? = when {
            intent.hasExtra("paused") -> !intent.getBooleanExtra("paused", false)
            intent.hasExtra("state") -> intent.getIntExtra("state", -1) == 1
            isSticky -> powerampStatePlaying || (powerampLastExplicitPlaying == true)
            otherSourcePlaying -> powerampStatePlaying || (powerampLastExplicitPlaying == true)
            powerampLastExplicitPlaying == false -> false
            am.isMusicActive -> true
            else -> null
        }

        // Ignore stale Poweramp sticky TRACK_CHANGED unless Poweramp itself is actively playing
        if ((isSticky || otherSourcePlaying) && isPlayingNow != true) {
            return
        }

        val fileTags = PowerampPathResolver.readTags(applicationContext, rawPath)

        val mergedArtist = fileTags?.artist?.takeIf { it.isNotBlank() } ?: bundleArtist
        val mergedTitle = fileTags?.title?.takeIf { it.isNotBlank() } ?: bundleTitle
        val mergedAlbum = fileTags?.album?.takeIf { it.isNotBlank() } ?: bundleAlbum

        val trackInfo = TrackInfo(
            path = rawPath,
            artist = TextFix.fixMojibake(mergedArtist),
            title = TextFix.fixMojibake(mergedTitle),
            album = TextFix.fixMojibake(mergedAlbum),
            durationMs = durationMs,
            releaseMbid = fileTags?.releaseMbid.orEmpty(),
            artistMbids = fileTags?.artistMbids.orEmpty(),
            recordingMbid = fileTags?.recordingMbid.orEmpty(),
            trackNumber = fileTags?.trackNumber.orEmpty(),
            mediaPlayer = ScrobbleSource.POWERAMP.displayName,
            isLiveStream = false,
            hasLocalFile = true,
        )

        val reqs = MetadataRequirements(
            requireAlbum = prefs.getBoolean("album_req", false),
            requireReleaseMbid = prefs.getBoolean("release_mbid_req", false),
            requireArtistMbids = prefs.getBoolean("artist_mbid_req", false),
            requireRecordingMbid = prefs.getBoolean("recording_mbid_req", false),
        )

        val missing = reqs.missingReasons(trackInfo)
        val mbidSummary = buildString {
            append(if (fileTags != null) "File tags read" else "Bundle fallback (no file read)")
            append(" | RecMBID: ")
            append(if (trackInfo.recordingMbid.isNotEmpty()) trackInfo.recordingMbid.take(8) else "none")
            append(" | RelMBID: ")
            append(if (trackInfo.releaseMbid.isNotEmpty()) trackInfo.releaseMbid.take(8) else "none")
            append(" | ArtMBIDs: ")
            append(trackInfo.artistMbids.size)
            if (missing.isNotEmpty()) {
                append(" | SKIPPED missing: ")
                append(missing.joinToString(", "))
            }
        }

        ServiceStatusStore.log(
            "Track (Poweramp): ${trackInfo.artist} - ${trackInfo.title} | dur=${durationMs}ms pos=${posSec}s | $mbidSummary"
        )

        val goesOn = goesOnAt(ScrobbleSource.POWERAMP, trackInfo, posSec, positionKnown = !isSticky || posSec > 0)
        val (actions, snap) = engineMutex.withLock {
            activeSource = ScrobbleSource.POWERAMP
            val sm = machineFor(ScrobbleSource.POWERAMP)
            val acts = sm.onTrackChanged(
                track = trackInfo,
                initialPosSec = goesOn ?: posSec,
                isPlayingNow = isPlayingNow,
                reqs = reqs,
                alreadyRecorded = goesOn != null,
            )
            acts to sm.snapshot()
        }

        if (snap.playbackState == PlaybackState.PLAYING) {
            idleShutdownJob?.cancel()
            idleShutdownJob = null
        } else {
            scheduleIdleShutdownIfAutoWakeEnabled()
        }

        ServiceStatusStore.update {
            it.copy(
                currentTrackSummary = if (mergedTitle.isNotBlank()) "[Poweramp] $mergedArtist - $mergedTitle" else "Unknown",
                currentAlbum = mergedAlbum,
                currentMbidSummary = mbidSummary,
                playbackState = "Poweramp ${snap.playbackState.name}",
            )
        }

        executeActions(actions)
        updateForegroundNotification(snap)
    }

    private fun readIntOrLongExtra(bundle: Bundle?, intent: Intent, key: String): Long {
        if (bundle != null && bundle.containsKey(key)) {
            @Suppress("DEPRECATION")
            val v = bundle.get(key)
            if (v is Number) return v.toLong()
        }
        if (intent.hasExtra(key)) {
            val intVal = intent.getIntExtra(key, -1)
            if (intVal >= 0) return intVal.toLong()
            val longVal = intent.getLongExtra(key, -1L)
            if (longVal >= 0L) return longVal
        }
        return -1L
    }

    /**
     * A genuine replay can only be scrobbled after the track has played again in full, so two scrobbles of the same
     * track closer together than its duration mean the service restarted mid-track and re-attached. The last-scrobbled
     * key lives in SharedPreferences so it survives auto-sleep / process death.
     */
    private fun isRecentDuplicateScrobble(p: ListenPayload): Boolean {
        val key = playKey(p.mediaPlayer, p.artistName, p.trackName)
        val nowSec = System.currentTimeMillis() / 1000L
        // When it was played, not when it is recorded: plays that waited for an answer are settled together.
        val at = p.listenedAt ?: nowSec
        val verdict = RepeatGuard.check(prefs.getString("last_scrobble_key", "").orEmpty(), prefs.getLong("last_scrobble_wall_sec", 0L), key, at, p.durationMs, nowSec)
        if (verdict.remember) prefs.edit().putString("last_scrobble_key", key).putLong("last_scrobble_wall_sec", at).apply()
        return verdict.repeat
    }

    private fun playKey(player: String, artist: String, title: String) =
        "$player|${TrackNormalizer.normalizeArtist(artist)}|${TrackNormalizer.normalizeTitle(title)}"

    /** A recorded song was paused. The service sleeps soon and forgets; this note lets the same play go on without being counted twice. */
    private fun rememberPause(source: ScrobbleSource, snap: EngineSnapshot, reportedMs: Long = 0L) {
        val t = snap.track ?: return
        if (!snap.scrobbled) return
        val pause = RecordedPause(playKey(t.mediaPlayer, t.artist, t.title), t.durationMs, if (reportedMs > 0L) reportedMs else snap.positionMs, System.currentTimeMillis() / 1000L)
        prefs.edit().putString(KEY_RECORDED_PAUSE + source.name, pause.encode()).apply()
    }

    /** Where the recorded play of before the pause goes on, in seconds, or null when this is a new play. The same song played anew drops the note. */
    private fun goesOnAt(source: ScrobbleSource, t: TrackInfo, posSec: Int, positionKnown: Boolean = true): Int? {
        val pause = RecordedPause.decode(prefs.getString(KEY_RECORDED_PAUSE + source.name, null)) ?: return null
        val key = playKey(t.mediaPlayer, t.artist, t.title)
        val nowSec = System.currentTimeMillis() / 1000L
        // Poweramp does not say where a song is. Once another one has played, the old one starts from the beginning.
        if (source == ScrobbleSource.POWERAMP && pause.key != key) prefs.edit().remove(KEY_RECORDED_PAUSE + source.name).apply()
        if (!positionKnown) return if (pause.goesOnUnseen(key, t.durationMs, nowSec)) (pause.positionMs / 1000L).toInt() else null
        if (pause.goesOn(key, t.durationMs, posSec * 1000L, nowSec)) return posSec
        if (pause.key == key) prefs.edit().remove(KEY_RECORDED_PAUSE + source.name).apply()
        return null
    }

    /** Songs seen in videos: recorded once MusicBrainz knows them, dropped when it does not, kept for later when nobody answers. */
    private suspend fun settleUnproven() = unprovenMutex.withLock {
        withContext(NonCancellable) {
            withShortWakeLock("dynamo:check_music") {
                var silent = 0
                for (row in db.getPendingBatch(UNPROVEN, 200)) {
                    val p = payloadOf(row)
                    val known = if (p == null) false else runCatching { mbidMatcher.isKnownSong(getToken(), p.artistName, p.trackName) }.getOrNull()
                    if (known == null) {
                        ServiceStatusStore.log("Song check waiting for an answer")
                        if (row.listenedAt > System.currentTimeMillis() / 1000L - 7 * 86_400L) {
                            // One song nobody answers for must not hold up the others; three in a row means there is no connection.
                            if (++silent >= 3) break else continue
                        }
                    }
                    if (known != null) silent = 0
                    if (known == true && p != null) recordScrobble(p)
                    db.deletePendingIds(listOf(row.id))
                    if (known == null) ServiceStatusStore.log("Not recorded, no answer about this song in seven days")
                    else if (known == false && p != null) ServiceStatusStore.log("Not recorded, no such song in MusicBrainz: ${p.artistName} - ${p.trackName}")
                }
            }
        }
    }

    private fun payloadOf(row: QueuedScrobbleRow): ListenPayload? = runCatching {
        val meta = org.json.JSONObject(row.payloadJson).getJSONObject("track_metadata")
        val info = meta.optJSONObject("additional_info")
        ListenPayload(
            listenedAt = row.listenedAt,
            artistName = meta.getString("artist_name"),
            trackName = meta.getString("track_name"),
            releaseName = meta.optString("release_name", ""),
            durationMs = info?.optLong("duration_ms", 0L) ?: 0L,
            recordingMbid = info?.optString("recording_mbid", "").orEmpty(),
            mediaPlayer = info?.optString("media_player", "").orEmpty().ifBlank { LocalPlayers.UNKNOWN_LABEL },
        )
    }.getOrNull()

    private suspend fun recordScrobble(p: ListenPayload) {
        if (isRecentDuplicateScrobble(p)) {
            ServiceStatusStore.log("Skipped a repeat of ${p.artistName} - ${p.trackName} (already counted)")
            return
        }
        val ts = p.listenedAt ?: (System.currentTimeMillis() / 1000L)
        // Persist locally immediately before async network calls so stopSelf() cannot drop it
        runCatching {
            db.insertHistoryBatch(
                listOf(
                    HistoryListenRow(
                        id = 0L,
                        source = p.mediaPlayer,
                        artist = p.artistName,
                        title = p.trackName,
                        album = p.releaseName,
                        normArtist = TrackNormalizer.normalizeArtist(p.artistName),
                        normTitle = TrackNormalizer.normalizeTitle(p.trackName),
                        durationMs = p.durationMs,
                        listenedAt = ts,
                        recordingMbid = p.recordingMbid,
                        releaseMbid = p.releaseMbid,
                        spotifyUri = "",
                        genres = emptyList(),
                        pillar = "",
                        theme = "",
                        loved = false,
                    )
                ),
                // Every full listen counts, so a short song on repeat is kept each time. Just inside the repeat guard above, which has
                // already turned away the same play.
                dedupWindowSec = if (p.durationMs > 0L) minOf(120L, (p.durationMs / 1000L * 9L / 10L - 1L).coerceAtLeast(5L)) else 120L,
            )
        }
        val isLocalPreview = p.mediaPlayer.endsWith(" (Live)")
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val trackLabel = "[${p.mediaPlayer}] ${p.artistName} - ${p.trackName}"
        if (isLocalPreview) {
            ServiceStatusStore.log("LIVE CAPTURED (${p.mediaPlayer}): $trackLabel (LB direct sync active - not double-sending)")
            ServiceStatusStore.update {
                it.copy(
                    lastScrobbleSummary = "$trackLabel @ $stamp (Local live • no LB dup)",
                    queuedCount = totalQueuedCount(),
                )
            }
        } else {
            // On disk first: the ID lookup and the requests can take seconds, and Android may stop the app meanwhile.
            val held = if (prefs.getBoolean("enable_listenbrainz", true)) lbClient.hold(p.copy(listenedAt = ts)) else null
            if (prefs.getBoolean("enable_lastfm", false) && getLastFmCreds().canWrite) db.enqueuePending("LASTFM", p.toJsonObject().toString(), ts)
            networkScope.launch {
                withContext(NonCancellable) {
                    withShortWakeLock("dynamo:submit_scrobble") {
                        var summarySuffix = "OK"
                        if (prefs.getBoolean("enable_listenbrainz", true)) {
                            val token = getToken()
                            val sendPayload = if (p.recordingMbid.isBlank()) {
                                val m = runCatching { mbidMatcher.resolve(token, p.artistName, p.trackName) }.getOrNull()
                                ServiceStatusStore.log("ID match (" + (if (m?.found == true) (if (m.partial) "partial" else "found") else "none") + "): $trackLabel")
                                if (m != null && m.found && !m.partial) runCatching { db.writeBackMbids(p.artistName, p.trackName, m.recordingMbid, "") }
                                if (m != null && m.found) p.copy(
                                    recordingMbid = m.recordingMbid,
                                    releaseMbid = p.releaseMbid.ifBlank {
                                        if (m.partial) return@ifBlank ""
                                        // Take the release only when it is the album being played, not a compilation or single.
                                        if (p.releaseName.isNotBlank() && TrackNormalizer.normalizeTitle(m.releaseName) == TrackNormalizer.normalizeTitle(p.releaseName)) m.releaseMbid else ""
                                    },
                                    // A partial match is another credit's recording: it supplies the recording id only, never artist or release ids.
                                    artistMbids = if (m.partial) p.artistMbids else p.artistMbids.ifEmpty { m.artistMbids },
                                ) else p
                            } else p
                            when (val res = lbClient.submitSingleAndFlushQueue(token, sendPayload.copy(listenedAt = ts), held)) {
                                is SubmitResult.Success -> ServiceStatusStore.log("SCROBBLED OK (LB): $trackLabel")
                                is SubmitResult.AuthError -> {
                                    summarySuffix = "LB Auth error - queued"
                                    ServiceStatusStore.log("LB queued (Auth ${res.code}): $trackLabel")
                                    onLbAuthError(token, res.message)
                                }
                                is SubmitResult.ClientRejected -> {
                                    summarySuffix = "LB Rejected ${res.code}"
                                    ServiceStatusStore.log("LB rejected (${res.code}): ${res.message}")
                                }
                                is SubmitResult.RetryableError -> {
                                    summarySuffix = "Queued offline"
                                    ServiceStatusStore.log("LB queued offline (${res.message}): $trackLabel")
                                    if (res.clockAheadSec != null) notifyClockOnce()
                                }
                            }
                        }

                        val lfmCreds = getLastFmCreds()
                        if (prefs.getBoolean("enable_lastfm", false) && lfmCreds.canWrite) {
                            flushLastFmPending(lfmCreds)
                            val waiting = db.getPendingBatch("LASTFM", 50).any { it.listenedAt == ts }
                            ServiceStatusStore.log((if (waiting) "Last.fm queued: " else "Last.fm sent: ") + trackLabel)
                        }

                        ServiceStatusStore.update {
                            it.copy(
                                lastScrobbleSummary = "$trackLabel @ $stamp ($summarySuffix)",
                                queuedCount = totalQueuedCount(),
                            )
                        }
                    }
                }
            }
        }
    }

    private suspend fun executeActions(actions: List<EngineAction>) {
        for (action in actions) {
            when (action) {
                is EngineAction.CancelScheduledScrobble -> {
                    scheduledGeneration = -1L
                    scheduledScrobbleJob?.cancel()
                    scheduledScrobbleJob = null
                    cancelAlarm()
                }
                is EngineAction.ScheduleScrobble -> {
                    scheduledGeneration = action.trackGeneration
                    scheduledScrobbleJob?.cancel()
                    scheduleAlarm(action.trackGeneration, action.delayMs)
                    scheduledScrobbleJob = serviceScope.launch {
                        delay(action.delayMs)
                        val followUps = engineMutex.withLock {
                            val all = mutableListOf<EngineAction>()
                            for (sm in stateMachines.values) {
                                all.addAll(sm.onScrobbleCheckTick(action.trackGeneration))
                            }
                            all
                        }
                        executeActions(followUps)
                        updateForegroundNotification()
                    }
                    ServiceStatusStore.log("Scrobble timer set for ${action.delayMs / 1000}s")
                }
                is EngineAction.SendPlayingNow -> {
                    if (action.payload.needsProof) continue // a video that may not be music is not announced
                    val isLocalPreview = action.payload.mediaPlayer.endsWith(" (Live)")
                    if (isLocalPreview) {
                        ServiceStatusStore.log(
                            "Live preview (${action.payload.mediaPlayer}): ${action.payload.artistName} - ${action.payload.trackName} [LB direct sync active]",
                        )
                    } else {
                        networkScope.launch {
                            withShortWakeLock("dynamo:playing_now") {
                                if (prefs.getBoolean("enable_listenbrainz", true)) {
                                    val token = getToken()
                                    when (val res = lbClient.submitPlayingNow(token, action.payload)) {
                                        is SubmitResult.Success ->
                                            ServiceStatusStore.log("playing_now OK (LB / ${action.payload.mediaPlayer}): ${action.payload.artistName} - ${action.payload.trackName}")
                                        is SubmitResult.AuthError -> {
                                            ServiceStatusStore.log("playing_now LB AUTH ERROR (${res.code}): ${res.message}")
                                            onLbAuthError(token, res.message)
                                        }
                                        is SubmitResult.ClientRejected ->
                                            ServiceStatusStore.log("playing_now LB rejected (${res.code}): ${res.message}")
                                        is SubmitResult.RetryableError ->
                                            ServiceStatusStore.log("playing_now LB offline/error: ${res.message}")
                                    }
                                }
                                val lfmCreds = getLastFmCreds()
                                if (prefs.getBoolean("enable_lastfm", false) && lfmCreds.canWrite) {
                                    when (val res = lastFmClient.updateNowPlaying(lfmCreds, action.payload)) {
                                        is SubmitResult.Success ->
                                            ServiceStatusStore.log("playing_now OK (Last.fm / ${action.payload.mediaPlayer})")
                                        is SubmitResult.AuthError -> {
                                            ServiceStatusStore.log("playing_now Last.fm AUTH ERROR: ${res.message}")
                                            notifyLfmErrorOnce("Last.fm auth error: ${res.message}")
                                        }
                                        else -> Unit
                                    }
                                }
                            }
                        }
                    }
                }
                is EngineAction.SubmitScrobble -> {
                    cancelAlarm()
                    submitPlay(action.payload)
                }
            }
        }
    }

    private suspend fun submitPlay(p: ListenPayload) {
        if (p.needsProof) {
            // Kept on disk until the question is answered, so neither a silent server nor a stopped app loses a song.
            db.enqueuePending(UNPROVEN, p.toJsonObject().toString(), p.listenedAt ?: (System.currentTimeMillis() / 1000L))
            networkScope.launch { settleUnproven() }
        } else recordScrobble(p)
    }

    /** A source that stopped while another one plays: its earned play is recorded, and the timer of the one playing is left alone. */
    private suspend fun submitOnly(actions: List<EngineAction>) {
        for (action in actions) if (action is EngineAction.SubmitScrobble) submitPlay(action.payload)
    }

    private fun scheduleIdleShutdownIfAutoWakeEnabled(graceRetries: Int = 0) {
        if (!PlaybackNotificationListener.isEnabled(this)) return
        idleShutdownJob?.cancel()
        idleShutdownJob = serviceScope.launch {
            delay(IDLE_SHUTDOWN_DELAY_MS)
            val startId = lastStartId // read before the checks: an event that arrives after this line has a newer one
            val anyPlaying = engineMutex.withLock {
                stateMachines.values.any { it.snapshot().playbackState == PlaybackState.PLAYING }
            }
            // Started while a song was already playing: its track event may still be on its way. Wait up to two more
            // rounds (30 s) before sleeping. A non-music video that never produces a track event ends the same way.
            val audioBusy = (getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager).isMusicActive
            if (!anyPlaying && audioBusy && graceRetries < 2) {
                scheduleIdleShutdownIfAutoWakeEnabled(graceRetries + 1)
            } else if (!anyPlaying) {
                // Still foreground until Android destroys it, which also removes the notification. Refused when something new came in.
                if (eventsWaiting.get() == 0 && stopSelfResult(startId)) ServiceStatusStore.log("Players idle 15s -> going silent/off")
                else scheduleIdleShutdownIfAutoWakeEnabled()
            }
        }
    }

    private fun scheduleAlarm(gen: Long, delayMs: Long) {
        val pi = alarmPendingIntent(gen)
        val triggerAt = SystemClock.elapsedRealtime() + delayMs + 500L
        runCatching {
            alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
        }
    }

    private fun cancelAlarm() {
        val intent = Intent(this, ForegroundService::class.java).apply { action = ACTION_SCROBBLE_ALARM }
        val existing = PendingIntent.getService(
            this,
            SCROBBLE_ALARM_REQ_CODE,
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        )
        if (existing != null) alarmManager.cancel(existing)
    }

    private fun alarmPendingIntent(gen: Long): PendingIntent {
        val intent = Intent(this, ForegroundService::class.java).apply {
            action = ACTION_SCROBBLE_ALARM
            putExtra(EXTRA_ALARM_GEN, gen)
        }
        return PendingIntent.getService(
            this,
            SCROBBLE_ALARM_REQ_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private inline fun withShortWakeLock(tag: String, block: () -> Unit) {
        val wl = runCatching {
            powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag).apply {
                setReferenceCounted(false)
                acquire(40_000L) // covers ID matching (6 s) plus the send
            }
        }.getOrNull()
        try {
            block()
        } finally {
            runCatching { if (wl != null && wl.isHeld) wl.release() }
        }
    }

    /** The song whose Save button in the notification was tapped; its button then reads "Saved". */
    @Volatile private var savedFromNotification = ""

    private suspend fun saveCurrentTrack() {
        val track = engineMutex.withLock { activeSnapshot() }.track ?: return
        val db = DynamoDbHelper.get(this)
        if (!db.isInListeningList(track.artist, track.title)) {
            db.addToListeningList(track.artist, track.title, track.album, "Saved while playing", track.recordingMbid, notes = Marks.TRACK)
        }
        savedFromNotification = TrackNormalizer.buildKey(track.artist, track.title)
        updateForegroundNotification()
    }

    private suspend fun updateForegroundNotification() {
        val snap = engineMutex.withLock { activeSnapshot() }
        updateForegroundNotification(snap)
    }

    private fun updateForegroundNotification(snap: EngineSnapshot) {
        val track = snap.track
        val state = snap.playbackState
        val prefix = track?.mediaPlayer?.let { "[$it] " } ?: ""
        val (text, icon) = when {
            track == null || state == PlaybackState.STOPPED ->
                "Waiting for playback" to R.drawable.baseline_close
            !snap.eligible ->
                "Skipped (filter): $prefix${track.artist} - ${track.title}" to R.drawable.baseline_block
            snap.scrobbled ->
                "Scrobbled: $prefix${track.artist} - ${track.title}" to R.drawable.baseline_book
            state == PlaybackState.PAUSED ->
                "Paused (sleeping soon): $prefix${track.artist} - ${track.title}" to R.drawable.baseline_close
            else ->
                "Scrobbling: $prefix${track.artist} - ${track.title}" to R.drawable.baseline_book
        }
        startAsForeground(text, icon, track?.takeIf { snap.eligible && state != PlaybackState.STOPPED }?.let { TrackNormalizer.buildKey(it.artist, it.title) })
    }

    private fun startAsForeground(text: String, iconRes: Int, songKey: String? = null) {
        val notificationIntent = Intent(this, SettingsActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            notificationIntent,
            PendingIntent.FLAG_IMMUTABLE,
        )
        val listeningIntent = Intent(this, LocalPlayerChooserActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val listeningPendingIntent = PendingIntent.getActivity(
            this,
            101,
            listeningIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_STATUS)
            .setContentTitle("DynamoScrobble")
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setSmallIcon(iconRes)
            .setContentIntent(pendingIntent)
            .addAction(R.drawable.baseline_book, "Listening", listeningPendingIntent)
            .apply {
                if (songKey == null) return@apply
                val save = PendingIntent.getService(this@ForegroundService, 102, Intent(this@ForegroundService, ForegroundService::class.java).setAction(ACTION_SAVE_CURRENT),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                addAction(R.drawable.baseline_book, getString(if (songKey == savedFromNotification) R.string.ui_saved_2 else R.string.song_save), save)
            }
            .build()

        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else {
            0
        }
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
        } catch (e: Exception) {
            // Android can refuse a background foreground-service start; stop cleanly instead of crashing.
            android.util.Log.w("ForegroundService", "startForeground refused: ${e.javaClass.simpleName}")
            stopSelf()
        }
    }

    private fun notifyLbErrorOnce(message: String) {
        if (lbAuthErrorNotified) return
        lbAuthErrorNotified = true
        notifyErrorNotification(AUTH_ERROR_NOTIFICATION_ID, "DynamoScrobble (ListenBrainz)", message)
    }

    private fun notifyClockOnce() {
        if (clockNotified) return
        clockNotified = true
        notifyErrorNotification(AUTH_ERROR_NOTIFICATION_ID + 2, getString(R.string.capture_clock_title), getString(R.string.capture_clock_body))
    }

    private fun notifyLfmErrorOnce(message: String) {
        if (lfmAuthErrorNotified) return
        lfmAuthErrorNotified = true
        notifyErrorNotification(AUTH_ERROR_NOTIFICATION_ID + 1, "DynamoScrobble (Last.fm)", message)
    }

    private fun notifyErrorNotification(notifId: Int, title: String, message: String) {
        prefs.edit().putString("error", message).apply()
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!manager.areNotificationsEnabled()) return
        val notificationIntent = Intent(this, SettingsActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, notifId, notificationIntent, PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ERROR)
            .setContentTitle(title)
            .setContentText(message)
            .setSmallIcon(R.drawable.baseline_bug)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()
        manager.notify(notifId, notification)
    }

    private fun createNotificationChannels() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val statusChannel = NotificationChannel(
            CHANNEL_STATUS,
            "Scrobbler Status",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setShowBadge(false)
            description = "Silent foreground status shown only while music is playing"
        }
        val errorChannel = NotificationChannel(
            CHANNEL_ERROR,
            "Scrobbler Errors",
            NotificationManager.IMPORTANCE_DEFAULT,
        )
        manager.createNotificationChannel(statusChannel)
        manager.createNotificationChannel(errorChannel)
    }

    private fun getToken(): String {
        if (!StartupGate.requireReady()) return ""
        return SecurePrefs.getSecret(this, "lb_token").trim()
    }

    private fun getLastFmCreds(): LastFmCredentials = LastFmCredentials(
        apiKey = SecurePrefs.getSecret(this, "lfm_api_key"),
        apiSecret = SecurePrefs.getSecret(this, "lfm_api_secret"),
        sessionKey = SecurePrefs.getSecret(this, "lfm_session_key"),
        username = prefs.getString("lfm_username", "").orEmpty(),
    )

    private fun totalQueuedCount(): Int =
        lbClient.queuedCount() + db.pendingCount("LASTFM")

    private suspend fun flushLastFmPending(creds: LastFmCredentials) = lastFmFlushMutex.withLock {
        while (true) {
            val batch = db.getPendingBatch("LASTFM", 50)
            if (batch.isEmpty()) break
            val payloads = batch.mapNotNull { payloadOf(it) }
            if (payloads.isEmpty()) {
                db.deletePendingIds(batch.map { it.id })
                continue
            }
            when (val batchResult = lastFmClient.scrobbleBatch(creds, payloads)) {
                is SubmitResult.Success -> {
                    db.deletePendingIds(batch.map { it.id })
                    lfmAuthErrorNotified = false
                }
                is SubmitResult.ClientRejected -> {
                    // One bad row must not discard the whole batch: resubmit individually.
                    if (payloads.size <= 1) {
                        db.deletePendingIds(batch.map { it.id })
                    } else {
                        var stop = false
                        for (row in batch) {
                            val single = payloads.firstOrNull { it.listenedAt == row.listenedAt } ?: run {
                                db.deletePendingIds(listOf(row.id)); null
                            } ?: continue
                            when (lastFmClient.scrobbleBatch(creds, listOf(single))) {
                                is SubmitResult.Success, is SubmitResult.ClientRejected ->
                                    db.deletePendingIds(listOf(row.id))
                                is SubmitResult.AuthError -> {
                                    notifyLfmErrorOnce("Last.fm session expired - reconnect in settings")
                                    stop = true
                                }
                                is SubmitResult.RetryableError -> {
                                    db.incrementPendingRetry(listOf(row.id))
                                    stop = true
                                }
                            }
                            if (stop) break
                        }
                        if (stop) break
                    }
                }
                is SubmitResult.AuthError -> {
                    notifyLfmErrorOnce("Last.fm session expired - reconnect in settings")
                    break
                }
                is SubmitResult.RetryableError -> {
                    db.incrementPendingRetry(batch.map { it.id })
                    break
                }
            }
        }
    }
}
