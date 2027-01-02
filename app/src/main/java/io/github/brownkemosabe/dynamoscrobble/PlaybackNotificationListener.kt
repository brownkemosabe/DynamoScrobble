package io.github.brownkemosabe.dynamoscrobble

import android.content.ComponentName
import android.app.Notification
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
 * 1) Wakes ForegroundService as soon as a local player or a supported streaming app starts playing,
 *    allowing ForegroundService to shut down completely whenever nothing is playing.
 * 2) Streams MediaSession metadata & state changes for YouTube Music and TuneIn Radio.
 * Regular YouTube (and Morphe/ReVanced builds) count only when the video is music (see YoutubeMusicGate). Ignores every other app (MX Player, TV, etc.).
 */
open class PlaybackNotificationListener : NotificationListenerService() {

    private lateinit var prefs: SharedPreferences
    private var sessionManager: MediaSessionManager? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val watchedControllers = mutableMapOf<String, Pair<MediaController, MediaController.Callback>>()
    private val latestNotifExtras = mutableMapOf<String, android.os.Bundle>()
    private val pendingDebounce = mutableMapOf<ScrobbleSource, Runnable>()
    /** The song each waiting start is for. */
    private val pendingKey = mutableMapOf<ScrobbleSource, String>()
    private val lookedAt = HashSet<String>()
    private val lastDispatchedKey = mutableMapOf<ScrobbleSource, String>()
    private val lastDispatchedGen = mutableMapOf<ScrobbleSource, Int>()
    private val lastDispatchedAt = mutableMapOf<ScrobbleSource, Long>()
    /** Sources the service was last told are playing. A stop is sent once per play, never repeated. */
    private val reportedPlaying = mutableSetOf<ScrobbleSource>()

    private val sessionsChangedListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            syncControllers(controllers.orEmpty())
        }

    override fun onCreate() {
        super.onCreate()
        LocalPlayers.load(this)
        prefs = PreferenceManager.getDefaultSharedPreferences(this)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        Log.i(TAG, "Auto-Wake listener connected")
        ListenerLink.connected()
        val sm = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        sessionManager = sm
        val component = accessComponent(this)
        runCatching {
            sm.addOnActiveSessionsChangedListener(sessionsChangedListener, component, mainHandler)
            syncControllers(sm.getActiveSessions(component))
        }.onFailure {
            Log.w(TAG, "Failed to attach active sessions listener: ${it.message}")
        }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        ListenerLink.disconnected()
        runCatching { sessionManager?.removeOnActiveSessionsChangedListener(sessionsChangedListener) }
        clearWatchedControllers()
    }

    override fun onDestroy() {
        super.onDestroy()
        ListenerLink.disconnected()
        pendingDebounce.values.forEach { mainHandler.removeCallbacks(it) }
        pendingDebounce.clear()
        runCatching { sessionManager?.removeOnActiveSessionsChangedListener(sessionsChangedListener) }
        clearWatchedControllers()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val source = ScrobbleSource.fromPackage(sbn.packageName) ?: return
        if (!shouldObserve(source)) return

        // A music app also posts news, comments and offers. Only its player is read, and of that only the three lines that name the music.
        val isPlayer = sbn.notification.category == Notification.CATEGORY_TRANSPORT || sbn.notification.extras?.containsKey(Notification.EXTRA_MEDIA_SESSION) == true
        if (!isPlayer && source != ScrobbleSource.POWERAMP) return
        val lines = android.os.Bundle()
        for (k in PLAYER_LINES) sbn.notification.extras?.getCharSequence(k)?.let { lines.putCharSequence(k, it.toString()) }
        latestNotifExtras[sbn.packageName] = lines

        val sm = sessionManager
        if (sm != null) {
            val component = accessComponent(this)
            runCatching { syncControllers(sm.getActiveSessions(component)) }
        }

        if (source == ScrobbleSource.POWERAMP) {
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
                val parsed = MediaMetadataParser.fromAndroidMedia(source, null, lines, sbn.packageName)?.named(source, sbn.packageName)
                val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                if (parsed != null && am.isMusicActive) {
                    sessionOwner[source] = sbn.packageName
                    sendExternalEvent(parsed, isPlaying = true, posSec = 0)
                }
            }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val source = ScrobbleSource.fromPackage(sbn.packageName) ?: return
        latestNotifExtras.remove(sbn.packageName)
        if (source != ScrobbleSource.POWERAMP && shouldObserve(source) && ownsSession(source, sbn.packageName)) {
            // Some players drop their notification while still playing. The media session knows better.
            if (isControllerPlaying(sbn.packageName) == true) return
            forget(source)
            sendExternalPaused(source)
        }
    }

    private fun syncControllers(controllers: List<MediaController>) {
        val allowedActive = controllers.filter { ctrl ->
            val src = ScrobbleSource.fromPackage(ctrl.packageName)
            src != null && shouldObserve(src)
        }
        val activePkgs = allowedActive.map { it.packageName }.toSet()
        // An app nobody knows is looked at once: it may be a known player under another package name, installed since the start.
        val strangers = controllers.map { it.packageName }.filter { ScrobbleSource.fromPackage(it) == null && lookedAt.add(it) }
        if (strangers.isNotEmpty()) Thread {
            val before = LocalPlayers.renamedApps()
            runCatching { LocalPlayers.findRenamed(applicationContext) }
            if (LocalPlayers.renamedApps() != before) mainHandler.post { runCatching { sessionManager?.getActiveSessions(accessComponent(this))?.let(::syncControllers) } }
        }.start()

        // Unregister stale controllers
        val toRemove = watchedControllers.keys.filter { it !in activePkgs }
        for (pkg in toRemove) {
            watchedControllers.remove(pkg)?.let { (ctrl, cb) ->
                runCatching { ctrl.unregisterCallback(cb) }
            }
            val src = ScrobbleSource.fromPackage(pkg)
            if (src != null && src != ScrobbleSource.POWERAMP && ownsSession(src, pkg)) {
                forget(src)
                sendExternalPaused(src)
            }
            // Poweramp tells of its own pauses, but not when it is closed by force. Its session may only be changing hands, so look again shortly.
            if (src == ScrobbleSource.POWERAMP) mainHandler.postDelayed({
                val playing = watchedControllers.any { (p, c) -> ScrobbleSource.fromPackage(p) == ScrobbleSource.POWERAMP && c.first.playbackState?.state == AndroidPlaybackState.STATE_PLAYING }
                if (!playing) sendExternalPaused(ScrobbleSource.POWERAMP, force = true)
            }, 2_000L)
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
                    if (src == ScrobbleSource.POWERAMP) {
                        val pArt = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty()
                        val pAlb = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty()
                        ArtworkRepository.get(this@PlaybackNotificationListener).captureMediaMetadataArt(pArt, pAlb, metadata, keep = true)
                        return
                    }
                    dispatchExternalMediaState(src, pkg, metadata, ctrl.playbackState)
                }

                override fun onPlaybackStateChanged(state: AndroidPlaybackState?) {
                    if (src == ScrobbleSource.POWERAMP) {
                        if (state?.state == AndroidPlaybackState.STATE_PLAYING) {
                            val m = ctrl.metadata
                            val pArt = m?.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty()
                            val pAlb = m?.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty()
                            ArtworkRepository.get(this@PlaybackNotificationListener).captureMediaMetadataArt(pArt, pAlb, m, keep = true)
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

            if (src == ScrobbleSource.POWERAMP) {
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

    /** App that last played for each source. Two apps can share one (YouTube and YouTube Music, or two local players). */
    private val sessionOwner = java.util.concurrent.ConcurrentHashMap<ScrobbleSource, String>()

    /** Drops a start that is still waiting and the "already sent" mark, so a vanished app cannot start late and a return counts again. */
    private fun forget(source: ScrobbleSource) {
        pendingDebounce.remove(source)?.let { mainHandler.removeCallbacks(it) }
        lastDispatchedKey.remove(source)
        sessionOwner.remove(source)
    }

    /** An idle app must not stop what another app of the same kind is playing. */
    private fun ownsSession(source: ScrobbleSource, pkg: String): Boolean = sessionOwner[source].let { it == null || it == pkg }

    private fun ParsedExternalMedia.named(source: ScrobbleSource, pkg: String) =
        if (source == ScrobbleSource.LOCAL_PLAYER) copy(player = LocalPlayers.label(pkg)) else this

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
            if (!ownsSession(source, pkg)) return
            // Players repeat "not playing" callbacks (metadata and state changes). Report a stop once, and only for a source
            // that was actually playing or about to be: repeats woke the service, filled the status log and cost battery.
            val hadPending = pendingDebounce.remove(source)?.also { mainHandler.removeCallbacks(it) } != null
            val wasReported = lastDispatchedKey.remove(source) != null
            if ((hadPending || wasReported) && ForegroundService.isRunningNow) {
                sendExternalPaused(source, posSec = ((pbState?.position ?: 0L) / 1000L).toInt())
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
        val parsed = MediaMetadataParser.fromAndroidMedia(source, metadata, extras, pkg)?.named(source, pkg) ?: run {
            if (!ownsSession(source, pkg)) return
            // Not music (a talk, a game video, an ad): stop whatever was counting for this source, and send nothing new.
            pendingDebounce.remove(source)?.let { mainHandler.removeCallbacks(it) }
            lastDispatchedKey.remove(source)
            if (ForegroundService.isRunningNow) sendExternalPaused(source)
            return
        }
        ArtworkRepository.get(this).captureMediaMetadataArt(parsed.artist, parsed.album, metadata, keep = PlayerCover.mayKeep(source))
        // A player reports its position only now and then; add what has played since, so an old report is not taken for a restart.
        val nowMs = android.os.SystemClock.elapsedRealtime()
        val sinceReport = pbState?.lastPositionUpdateTime?.takeIf { it > 0L && stateCode == AndroidPlaybackState.STATE_PLAYING }?.let { ((nowMs - it).coerceAtLeast(0L) * pbState.playbackSpeed).toLong() } ?: 0L
        val posSec = (((pbState?.position ?: 0L).coerceAtLeast(0L) + sinceReport) / 1000L).toInt()
        val localPreviewOnly = !isSourceEnabled(source)
        sessionOwner[source] = pkg
        val dedupKey = "$pkg|${parsed.artist}|${parsed.title}|${parsed.durationMs}|$localPreviewOnly"
        if (lastDispatchedKey[source] == dedupKey && lastDispatchedGen[source] == ForegroundService.runGeneration && ForegroundService.isRunningNow &&
            !restarted(posSec, nowMs - (lastDispatchedAt[source] ?: nowMs), parsed.durationMs)) {
            // Skipped on and back again: the song in between must not start now.
            if (pendingKey[source] != dedupKey) pendingDebounce.remove(source)?.let { mainHandler.removeCallbacks(it) }
            return
        }

        // 2.5s debounce for streaming players to let 0->duration & ads/bumpers settle
        // The same song reported again while its start waits changes nothing. Starting the wait over would silence a player that reports often.
        if (pendingDebounce[source] != null && pendingKey[source] == dedupKey) return
        pendingDebounce.remove(source)?.let { mainHandler.removeCallbacks(it) }
        pendingKey[source] = dedupKey
        val runnable = Runnable {
            pendingDebounce.remove(source)
            lastDispatchedKey[source] = dedupKey
            lastDispatchedAt[source] = android.os.SystemClock.elapsedRealtime()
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
                putExtra(ForegroundService.EXTRA_EXT_PLAYER, parsed.player)
                putExtra(ForegroundService.EXTRA_EXT_ARTIST, parsed.artist)
                putExtra(ForegroundService.EXTRA_EXT_TITLE, parsed.title)
                putExtra(ForegroundService.EXTRA_EXT_ALBUM, parsed.album)
                putExtra(ForegroundService.EXTRA_EXT_DUR_MS, parsed.durationMs)
                putExtra(ForegroundService.EXTRA_EXT_POS_SEC, posSec)
                putExtra(ForegroundService.EXTRA_EXT_LIVE, parsed.isLiveStream)
                putExtra(ForegroundService.EXTRA_EXT_PROOF, parsed.needsProof)
                putExtra(ForegroundService.EXTRA_EXT_PLAYING, isPlaying)
                putExtra(ForegroundService.EXTRA_EXT_LOCAL_PREVIEW, !isSourceEnabled(parsed.source))
            }
            ContextCompat.startForegroundService(this, intent)
            if (isPlaying) reportedPlaying.add(parsed.source) // only after the service accepted the event
        }.onFailure {
            Log.w(TAG, "Failed to dispatch ${parsed.player} event: ${it.message}")
        }
    }

    private fun sendExternalPaused(source: ScrobbleSource, force: Boolean = false, posSec: Int = 0) {
        if (!ForegroundService.isRunningNow) return
        if (!reportedPlaying.remove(source) && !force) return // already reported as stopped (or never started): nothing to tell the service
        runCatching {
            val intent = Intent(this, ForegroundService::class.java).apply {
                action = ForegroundService.ACTION_EXTERNAL_MEDIA_EVENT
                putExtra(ForegroundService.EXTRA_SOURCE_NAME, source.name)
                putExtra(ForegroundService.EXTRA_EXT_PLAYING, false)
                putExtra(ForegroundService.EXTRA_EXT_POS_SEC, posSec) // 0 when the player does not say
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
        ScrobbleSource.POWERAMP, ScrobbleSource.LOCAL_PLAYER -> true // local players always scrobble: no setting can switch them off
        ScrobbleSource.YOUTUBE_MUSIC -> prefs.getBoolean("scrobble_yt_music", true)
        ScrobbleSource.TUNEIN_RADIO -> prefs.getBoolean("scrobble_tunein", true)
        ScrobbleSource.SPOTIFY -> prefs.getBoolean("scrobble_spotify", false)
        ScrobbleSource.APPLE_MUSIC -> prefs.getBoolean("scrobble_apple_music", false)
        ScrobbleSource.TIDAL -> prefs.getBoolean("scrobble_tidal", true)
        ScrobbleSource.BANDCAMP -> prefs.getBoolean("scrobble_bandcamp", true)
    }

    companion object {
        private val PLAYER_LINES = listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, Notification.EXTRA_SUB_TEXT)
        /** The same song began again (repeat one): back at the start after most of it has played. */
        internal fun restarted(posSec: Int, sinceStartMs: Long, durationMs: Long): Boolean =
            durationMs > 30_000L && posSec in 0..11 && sinceStartMs >= durationMs * 9 / 10

        private const val TAG = "DynamoWake"

        /** The registered listener. Its name is fixed: Android stores the user's Notification access against it. */
        fun accessComponent(context: Context) = ComponentName(context, com.example.listenbrainzpoweramp.PowerampNotificationListener::class.java)

        /** Asks Android to connect the listener again. It may not: nothing is promised. */
        fun askToReconnect(context: Context) {
            runCatching { requestRebind(accessComponent(context)) }.onFailure { Log.w(TAG, "Rebind refused: ${it.message}") }
        }

        fun isEnabled(context: Context): Boolean {
            val flat = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners",
            ).orEmpty()
            val expected = accessComponent(context)
            return flat.split(':').any { token ->
                val cn = ComponentName.unflattenFromString(token)
                cn == expected
            }
        }
    }
}
