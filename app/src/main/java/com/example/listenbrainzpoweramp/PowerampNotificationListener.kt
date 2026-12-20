package com.example.listenbrainzpoweramp

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState as AndroidPlaybackState
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.preference.PreferenceManager

/**
 * Lightweight OS-bound listener that:
 * 1) Wakes ForegroundService as soon as Poweramp, YouTube Music, or TuneIn Radio starts playing,
 *    allowing ForegroundService to shut down completely whenever nothing is playing.
 * 2) Streams MediaSession metadata & state changes for YouTube Music and TuneIn Radio.
 * Regular YouTube (and Morphe/ReVanced builds) count only when the video is music (see YoutubeMusicGate). Ignores every other app (MX Player, TV, etc.).
 */
class PowerampNotificationListener : NotificationListenerService() {

    private lateinit var prefs: SharedPreferences
    private var sessionManager: MediaSessionManager? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val watchedControllers = mutableMapOf<String, Pair<MediaController, MediaController.Callback>>()
    private val latestNotifExtras = mutableMapOf<String, android.os.Bundle>()
    private val pendingDebounce = mutableMapOf<ScrobbleSource, Runnable>()
    private val lastDispatchedKey = mutableMapOf<ScrobbleSource, String>()
    private val lastDispatchedGen = mutableMapOf<ScrobbleSource, Int>()
    /** Sources the service was last told are playing. A stop is sent once per play, never repeated. */
    private val reportedPlaying = mutableSetOf<ScrobbleSource>()

    private val sessionsChangedListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            syncControllers(controllers.orEmpty())
        }

    override fun onCreate() {
        super.onCreate()
        prefs = PreferenceManager.getDefaultSharedPreferences(this)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        Log.i(TAG, "Auto-Wake listener connected")
        val sm = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        sessionManager = sm
        val component = ComponentName(this, PowerampNotificationListener::class.java)
        runCatching {
            sm.addOnActiveSessionsChangedListener(sessionsChangedListener, component, mainHandler)
            syncControllers(sm.getActiveSessions(component))
        }.onFailure {
            Log.w(TAG, "Failed to attach active sessions listener: ${it.message}")
        }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        runCatching { sessionManager?.removeOnActiveSessionsChangedListener(sessionsChangedListener) }
        clearWatchedControllers()
    }

    override fun onDestroy() {
        super.onDestroy()
        pendingDebounce.values.forEach { mainHandler.removeCallbacks(it) }
        pendingDebounce.clear()
        runCatching { sessionManager?.removeOnActiveSessionsChangedListener(sessionsChangedListener) }
        clearWatchedControllers()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val source = ScrobbleSource.fromPackage(sbn.packageName) ?: return
        if (!shouldObserve(source)) return

        sbn.notification.extras?.let { extras ->
            latestNotifExtras[sbn.packageName] = extras
        }

        val sm = sessionManager
        if (sm != null) {
            val component = ComponentName(this, PowerampNotificationListener::class.java)
            runCatching { syncControllers(sm.getActiveSessions(component)) }
        }

        if (source == ScrobbleSource.POWERAMP && ScrobbleSource.isDirectPowerampPackage(sbn.packageName)) {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val playing = isControllerPlaying(sbn.packageName) ?: am.isMusicActive
            if (playing) {
                wakeScrobblerService()
            }
        } else {
            val ctrl = watchedControllers[sbn.packageName]?.first
            if (ctrl != null) {
                dispatchExternalMediaState(source, sbn.packageName, ctrl.metadata, ctrl.playbackState)
            } else {
                // Fallback if MediaSession isn't exposed yet
                val parsed = MediaMetadataParser.fromAndroidMedia(source, null, sbn.notification.extras, sbn.packageName)
                val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                if (parsed != null && am.isMusicActive) {
                    sendExternalEvent(parsed, isPlaying = true, posSec = 0)
                }
            }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val source = ScrobbleSource.fromPackage(sbn.packageName) ?: return
        latestNotifExtras.remove(sbn.packageName)
        if (source != ScrobbleSource.POWERAMP && shouldObserve(source)) {
            sendExternalPaused(source)
        } else if (source == ScrobbleSource.POWERAMP && !ScrobbleSource.isDirectPowerampPackage(sbn.packageName) && shouldObserve(source)) {
            sendExternalPaused(source)
        }
    }

    private fun syncControllers(controllers: List<MediaController>) {
        val allowedActive = controllers.filter { ctrl ->
            val src = ScrobbleSource.fromPackage(ctrl.packageName)
            src != null && shouldObserve(src)
        }
        val activePkgs = allowedActive.map { it.packageName }.toSet()

        // Unregister stale controllers
        val toRemove = watchedControllers.keys.filter { it !in activePkgs }
        for (pkg in toRemove) {
            watchedControllers.remove(pkg)?.let { (ctrl, cb) ->
                runCatching { ctrl.unregisterCallback(cb) }
            }
            val src = ScrobbleSource.fromPackage(pkg)
            if (src != null && src != ScrobbleSource.POWERAMP) {
                sendExternalPaused(src)
            }
        }

        // Register new controllers
        for (ctrl in allowedActive) {
            val pkg = ctrl.packageName
            val src = ScrobbleSource.fromPackage(pkg) ?: continue
            val existing = watchedControllers[pkg]
            if (existing?.first?.sessionToken == ctrl.sessionToken) continue

            existing?.let { (oldCtrl, oldCb) -> runCatching { oldCtrl.unregisterCallback(oldCb) } }

            val cb = object : MediaController.Callback() {
                override fun onMetadataChanged(metadata: MediaMetadata?) {
                    if (src == ScrobbleSource.POWERAMP && ScrobbleSource.isDirectPowerampPackage(pkg)) {
                        val pArt = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty()
                        val pAlb = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty()
                        ArtworkRepository.get(this@PowerampNotificationListener).captureMediaMetadataArt(pArt, pAlb, metadata)
                        return
                    }
                    dispatchExternalMediaState(src, pkg, metadata, ctrl.playbackState)
                }

                override fun onPlaybackStateChanged(state: AndroidPlaybackState?) {
                    if (src == ScrobbleSource.POWERAMP && ScrobbleSource.isDirectPowerampPackage(pkg)) {
                        if (state?.state == AndroidPlaybackState.STATE_PLAYING) {
                            val m = ctrl.metadata
                            val pArt = m?.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty()
                            val pAlb = m?.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty()
                            ArtworkRepository.get(this@PowerampNotificationListener).captureMediaMetadataArt(pArt, pAlb, m)
                            wakeScrobblerService()
                        } else if (state?.state != AndroidPlaybackState.STATE_BUFFERING && ForegroundService.isRunningNow) {
                            // Poweramp's own stop broadcast can be missed (force-stop, crash). Tell the service so it can sleep.
                            sendExternalPaused(ScrobbleSource.POWERAMP, force = true)
                        }
                        return
                    }
                    dispatchExternalMediaState(src, pkg, ctrl.metadata, state)
                }
            }
            ctrl.registerCallback(cb, mainHandler)
            watchedControllers[pkg] = ctrl to cb

            if (src == ScrobbleSource.POWERAMP && ScrobbleSource.isDirectPowerampPackage(pkg)) {
                if (ctrl.playbackState?.state == AndroidPlaybackState.STATE_PLAYING) {
                    wakeScrobblerService()
                }
            } else {
                dispatchExternalMediaState(src, pkg, ctrl.metadata, ctrl.playbackState)
            }
        }
    }

    private fun clearWatchedControllers() {
        watchedControllers.values.forEach { (ctrl, cb) ->
            runCatching { ctrl.unregisterCallback(cb) }
        }
        watchedControllers.clear()
    }

    private fun isControllerPlaying(pkg: String): Boolean? {
        val state = watchedControllers[pkg]?.first?.playbackState?.state ?: return null
        return state == AndroidPlaybackState.STATE_PLAYING || state == AndroidPlaybackState.STATE_BUFFERING
    }

    private fun dispatchExternalMediaState(
        source: ScrobbleSource,
        pkg: String,
        metadata: MediaMetadata?,
        pbState: AndroidPlaybackState?,
    ) {
        val stateCode = pbState?.state ?: AndroidPlaybackState.STATE_NONE
        val isPlaying = stateCode == AndroidPlaybackState.STATE_PLAYING ||
            stateCode == AndroidPlaybackState.STATE_BUFFERING

        if (!isPlaying) {
            // Players repeat "not playing" callbacks (metadata and state changes). Report a stop once, and only for a source
            // that was actually playing or about to be: repeats woke the service, filled the status log and cost battery.
            val hadPending = pendingDebounce.remove(source)?.also { mainHandler.removeCallbacks(it) } != null
            val wasReported = lastDispatchedKey.remove(source) != null
            if ((hadPending || wasReported) && ForegroundService.isRunningNow) {
                sendExternalPaused(source)
            }
            return
        }

        // Ignore remote Spotify Connect playback (PC / TV / speakers) only when direct Spotify scrobbling is ON;
        // when OFF (local live preview), let Connect playback show in Now Playing too.
        if (source == ScrobbleSource.SPOTIFY && isSourceEnabled(source) && prefs.getBoolean("ignore_spotify_connect", true)) {
            val pbType = watchedControllers[pkg]?.first?.playbackInfo?.playbackType
            if (pbType == MediaController.PlaybackInfo.PLAYBACK_TYPE_REMOTE) {
                return
            }
        }

        val extras = latestNotifExtras[pkg]
        val parsed = MediaMetadataParser.fromAndroidMedia(source, metadata, extras, pkg) ?: run {
            // Not music (a talk, a game video, an ad): stop whatever was counting for this source, and send nothing new.
            pendingDebounce.remove(source)?.let { mainHandler.removeCallbacks(it) }
            lastDispatchedKey.remove(source)
            if (ForegroundService.isRunningNow) sendExternalPaused(source)
            return
        }
        ArtworkRepository.get(this).captureMediaMetadataArt(parsed.artist, parsed.album, metadata)
        val posSec = ((pbState?.position ?: 0L).coerceAtLeast(0L) / 1000L).toInt()
        val localPreviewOnly = !isSourceEnabled(source)
        val dedupKey = "${parsed.artist}|${parsed.title}|${parsed.durationMs}|$localPreviewOnly"
        if (lastDispatchedKey[source] == dedupKey && lastDispatchedGen[source] == ForegroundService.runGeneration && ForegroundService.isRunningNow) {
            return
        }

        // 2.5s debounce for streaming players to let 0->duration & ads/bumpers settle
        pendingDebounce.remove(source)?.let { mainHandler.removeCallbacks(it) }
        val runnable = Runnable {
            pendingDebounce.remove(source)
            lastDispatchedKey[source] = dedupKey
            sendExternalEvent(parsed, isPlaying = true, posSec = posSec)
            lastDispatchedGen[source] = ForegroundService.runGeneration
        }
        pendingDebounce[source] = runnable
        mainHandler.postDelayed(runnable, 2_500L)
    }

    private fun sendExternalEvent(parsed: ParsedExternalMedia, isPlaying: Boolean, posSec: Int) {
        runCatching {
            val intent = Intent(this, ForegroundService::class.java).apply {
                action = ForegroundService.ACTION_EXTERNAL_MEDIA_EVENT
                putExtra(ForegroundService.EXTRA_SOURCE_NAME, parsed.source.name)
                putExtra(ForegroundService.EXTRA_EXT_ARTIST, parsed.artist)
                putExtra(ForegroundService.EXTRA_EXT_TITLE, parsed.title)
                putExtra(ForegroundService.EXTRA_EXT_ALBUM, parsed.album)
                putExtra(ForegroundService.EXTRA_EXT_DUR_MS, parsed.durationMs)
                putExtra(ForegroundService.EXTRA_EXT_POS_SEC, posSec)
                putExtra(ForegroundService.EXTRA_EXT_LIVE, parsed.isLiveStream)
                putExtra(ForegroundService.EXTRA_EXT_PLAYING, isPlaying)
                putExtra(ForegroundService.EXTRA_EXT_LOCAL_PREVIEW, !isSourceEnabled(parsed.source))
            }
            ContextCompat.startForegroundService(this, intent)
            if (isPlaying) reportedPlaying.add(parsed.source) // only after the service accepted the event
        }.onFailure {
            Log.w(TAG, "Failed to dispatch ${parsed.source.displayName} event: ${it.message}")
        }
    }

    private fun sendExternalPaused(source: ScrobbleSource, force: Boolean = false) {
        if (!ForegroundService.isRunningNow) return
        if (!reportedPlaying.remove(source) && !force) return // already reported as stopped (or never started): nothing to tell the service
        runCatching {
            val intent = Intent(this, ForegroundService::class.java).apply {
                action = ForegroundService.ACTION_EXTERNAL_MEDIA_EVENT
                putExtra(ForegroundService.EXTRA_SOURCE_NAME, source.name)
                putExtra(ForegroundService.EXTRA_EXT_PLAYING, false)
            }
            startService(intent)
        }
    }

    private fun wakeScrobblerService() {
        if (ForegroundService.isRunningNow) return
        runCatching {
            val intent = Intent(this, ForegroundService::class.java).apply {
                action = ForegroundService.ACTION_WAKE_FROM_POWERAMP
            }
            ContextCompat.startForegroundService(this, intent)
        }.onFailure {
            Log.w(TAG, "Failed to wake ForegroundService: ${it.message}")
        }
    }

    private fun shouldObserve(source: ScrobbleSource): Boolean =
        isSourceEnabled(source) || source == ScrobbleSource.SPOTIFY

    private fun isSourceEnabled(source: ScrobbleSource): Boolean = when (source) {
        ScrobbleSource.POWERAMP -> true // local players always scrobble: no setting can switch them off
        ScrobbleSource.YOUTUBE_MUSIC -> prefs.getBoolean("scrobble_yt_music", true)
        ScrobbleSource.TUNEIN_RADIO -> prefs.getBoolean("scrobble_tunein", true)
        ScrobbleSource.SPOTIFY -> prefs.getBoolean("scrobble_spotify", false)
        ScrobbleSource.APPLE_MUSIC -> prefs.getBoolean("scrobble_apple_music", false)
        ScrobbleSource.TIDAL -> prefs.getBoolean("scrobble_tidal", true)
    }

    companion object {
        private const val TAG = "LBPowerampWake"

        fun isEnabled(context: Context): Boolean {
            val flat = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners",
            ).orEmpty()
            val expected = ComponentName(context, PowerampNotificationListener::class.java)
            return flat.split(':').any { token ->
                val cn = ComponentName.unflattenFromString(token)
                cn == expected
            }
        }
    }
}
