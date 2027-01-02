package io.github.brownkemosabe.dynamoscrobble
import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import io.github.brownkemosabe.dynamoscrobble.SettingsActivity.SettingsFragment

// Extension functions of SettingsActivity (split out of the original 2.4k-line class).
// Now tab: status card, setup checklist, recent plays feed, Sync now, permissions and service start, display helpers.
// Members they use are `internal` in SettingsActivity.kt.

internal enum class Tone { OK, WARN, IDLE }

internal fun SettingsActivity.renderStatus(s: AppStatusSnapshot) {
    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    val hasToken = getEffectiveLbToken().isNotBlank()
    val autoWakeEnabled = PlaybackNotificationListener.isEnabled(this)

    val detectionOff = ListenerLink.missing(s, autoWakeEnabled)

    val (serviceLabel, serviceTone) = when {
        !hasToken -> "Setup needed" to Tone.WARN
        detectionOff -> getString(R.string.capture_not_connected) to Tone.WARN
        s.serviceRunning && s.playbackState.contains("PLAYING", ignoreCase = true) ->
            "Scrobbling" to Tone.OK
        s.serviceRunning -> "Listening (Ready)" to Tone.OK
        autoWakeEnabled -> "Ready" to Tone.IDLE
        else -> "Idle" to Tone.IDLE
    }
    applyPillStyle(pillServiceState, serviceTone)
    pillServiceState.text = serviceLabel
    bindDetectionTap(hasToken && detectionOff)

    val tokenMsg = s.tokenStatus
    val cachedUser = prefs.getString("verified_username", "").orEmpty().trim()
    if (tokenMsg.startsWith("Connected as ", ignoreCase = true)) {
        val u = tokenMsg.removePrefix("Connected as ").trim()
        if (u.isNotEmpty() && u != cachedUser) {
            prefs.edit().putString("verified_username", u).apply()
            BackgroundJobs.scheduleLbSyncNow(this)
        }
    }
    val activeCachedUser = if (hasToken) prefs.getString("verified_username", "").orEmpty().trim() else ""
    val isAuthFailure = lbTokenRejected(tokenMsg)
    val isTransientIssue = tokenMsg.contains("Network error", ignoreCase = true) ||
        tokenMsg.contains("unavailable", ignoreCase = true)

    val (acctLabel, acctTone) = when {
        !hasToken -> "Connect account" to Tone.WARN
        tokenMsg.startsWith("Connected as ", ignoreCase = true) ->
            tokenMsg.removePrefix("Connected as ").trim() to Tone.OK
        isAuthFailure -> "Check token" to Tone.WARN
        activeCachedUser.isNotEmpty() ->
            activeCachedUser to if (isTransientIssue) Tone.IDLE else Tone.OK
        isTransientIssue -> "Offline check" to Tone.IDLE
        else -> "Token saved" to Tone.IDLE
    }
    applyAccountPillStyle(acctTone, acctLabel)

    val rawTrack = s.currentTrackSummary
    val parsedTrack = parseBracketPrefixed(rawTrack)
    val isPlaying = s.playbackState.contains("PLAYING", ignoreCase = true)
    val isPaused = s.playbackState.contains("PAUSED", ignoreCase = true)

    if (rawTrack != "None" && rawTrack.isNotBlank()) {
        val sourceName = parsedTrack.first ?: "Music Player"
        val stateWord = when {
            isPlaying -> "Playing"
            isPaused -> "Paused"
            else -> "Ready"
        }
        val parts = parsedTrack.second.split(" - ", limit = 2)
        val liveArtist = parts.getOrNull(0)?.trim().orEmpty()
        val liveTitle = parts.getOrNull(1)?.trim().orEmpty()
        // Song and artist each on a line of their own; a stream that gives only one name keeps it whole.
        tvNowPlaying.text = liveTitle.ifBlank { parsedTrack.second }
        tvNowPlayingSub.text = if (liveTitle.isBlank()) "" else liveArtist
        tvNowPlayingSub.visibility = if (tvNowPlayingSub.text.isBlank()) View.GONE else View.VISIBLE
        tvPlaybackSource.text = getString(R.string.now_playing_in, stateWord, sourceName)
        ivMusicBadge.visibility = View.VISIBLE
        ArtworkRepository.get(this).bindArtwork(
            imageView = ivMusicBadge,
            scope = lifecycleScope,
            entityType = "album",
            artist = liveArtist,
            albumOrTitle = s.currentAlbum.ifBlank { liveTitle },
            discogsToken = SecurePrefs.getSecret(this, "discogs_token"),
            hints = ArtHints(albumKnown = s.currentAlbum.isNotBlank(), track = liveTitle),
        )
    } else {
        tvPlaybackSource.text = if (autoWakeEnabled) getString(R.string.main_auto_sleep_ready) else getString(R.string.ui_waiting_for_playback)
        tvNowPlaying.text = if (hasToken) getString(R.string.main_tracking_your_plays) else getString(R.string.ui_connect_listenbrainz_to_start)
        tvNowPlayingSub.text = if (hasToken) {
            "Play a song in any enabled player."
        } else {
            "Tap Connect below to paste your ListenBrainz User Token."
        }
        tvNowPlayingSub.visibility = View.VISIBLE
        ivMusicBadge.tag = null
        ivMusicBadge.visibility = View.GONE
    }

    val persistedLast = prefs.getString("last_scrobble_summary", "").orEmpty().trim()
    val effectiveLast = if (s.lastScrobbleSummary != "None yet" && s.lastScrobbleSummary.isNotBlank()) {
        if (s.lastScrobbleSummary != persistedLast) {
            prefs.edit().putString("last_scrobble_summary", s.lastScrobbleSummary).apply()
        }
        s.lastScrobbleSummary
    } else {
        persistedLast.ifEmpty { "None yet" }
    }
    tvLastScrobble.text = formatLastScrobble(effectiveLast)
    if (s.queuedCount > 0) {
        tvQueueBadge.text = getString(R.string.ui_queued_sync, s.queuedCount)
        tvQueueBadge.visibility = View.VISIBLE
    } else {
        tvQueueBadge.visibility = View.GONE
    }

    activeLogSheetTextView?.text = if (s.recentLogs.isEmpty()) {
        "No activity yet. Press Play in any enabled player."
    } else {
        s.recentLogs.joinToString("\n")
    }

    if (awaitingTokenVerify) {
        val feedback = activeTokenSheetFeedback
        if (feedback != null) {
            feedback.visibility = View.VISIBLE
            if (tokenMsg.startsWith("Connected as ", ignoreCase = true)) {
                feedback.setTextColor(ContextCompat.getColor(this, R.color.app_ok_fg))
                feedback.text = tokenMsg
                awaitingTokenVerify = false
                lifecycleScope.launch {
                    delay(700)
                    if (!isFinishing && !isDestroyed && activeTokenSheetDialog?.isShowing == true) {
                        activeTokenSheetDialog?.dismiss()
                    }
                }
            } else if (isAuthFailure ||
                tokenMsg.contains("Network error", ignoreCase = true) ||
                tokenMsg.contains("unavailable", ignoreCase = true) ||
                tokenMsg.contains("HTTP ", ignoreCase = true)
            ) {
                feedback.setTextColor(ContextCompat.getColor(this, R.color.app_warn_fg))
                feedback.text = getString(R.string.ui_couldn_t_sign_in_check_that_yo)
                awaitingTokenVerify = false
            } else {
                feedback.setTextColor(ContextCompat.getColor(this, R.color.app_text_secondary))
                feedback.text = tokenMsg
            }
        }
    }

    refreshSetupChecklist()
    (supportFragmentManager.findFragmentById(R.id.settings) as? SettingsFragment)?.refreshDynamicSummaries()
}

/** The status line opens Android's notification access page while detection is not connected, and is plain text otherwise. */
private fun SettingsActivity.bindDetectionTap(on: Boolean) {
    if (on == pillServiceState.hasOnClickListeners()) return
    pillServiceState.minHeight = if (on) dp(48) else 0
    pillServiceState.gravity = android.view.Gravity.CENTER_VERTICAL
    pillServiceState.setOnClickListener(if (!on) null else View.OnClickListener {
        PlaybackNotificationListener.askToReconnect(this)
        runCatching { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }.onFailure {
            Toast.makeText(this, getString(R.string.ui_open_notification_access_in_an), Toast.LENGTH_SHORT).show()
        }
    })
    pillServiceState.isClickable = on
    pillServiceState.isFocusable = on
    if (on) ViewCompat.replaceAccessibilityAction(pillServiceState,
        androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK, getString(R.string.capture_open_access), null)
}

/** One wait at a time; it ends with the screen that started it. */
private var listenerWait: kotlinx.coroutines.Job? = null

/** With access granted, gives Android ten seconds to connect the listener, asking once on the way, before the status line says anything. */
private fun SettingsActivity.waitForListener(accessGranted: Boolean) {
    val s = ServiceStatusStore.state.value
    // Access taken away: once it is granted again, the wait starts anew.
    if (!accessGranted && s.listenerWaitedOut) ServiceStatusStore.update { it.copy(listenerWaitedOut = false) }
    if (!accessGranted || s.listenerConnected || s.listenerWaitedOut || listenerWait?.isActive == true) return
    listenerWait = lifecycleScope.launch {
        delay(ListenerLink.WAIT_MS / 2)
        if (!ServiceStatusStore.state.value.listenerConnected) PlaybackNotificationListener.askToReconnect(applicationContext)
        delay(ListenerLink.WAIT_MS / 2)
        ListenerLink.waitedOut()
    }
}

internal fun SettingsActivity.refreshSetupChecklist() {
    val hasToken = getEffectiveLbToken().isNotBlank()
    val hasListener = PlaybackNotificationListener.isEnabled(this)
    waitForListener(hasListener)
    val hasPerms = hasAudioAndNotificationPermissions()

    if (hasToken && hasListener && hasPerms) {
        cardSetup.visibility = View.GONE
        return
    }

    cardSetup.visibility = View.VISIBLE
    val remaining = listOf(hasToken, hasListener, hasPerms).count { !it }
    tvSetupSubtitle.text = if (remaining == 1) getString(R.string.ui_1_step_left_to_finish_setup) else getString(R.string.ui_steps_left_takes_less_than_a_m, remaining)

    updateSetupStep(hasToken, ivSetupToken, tvSetupTokenDesc, btnSetupToken, getString(R.string.ob_setup_token_desc), "Token saved", "Connect")
    updateSetupStep(hasListener, ivSetupListener, tvSetupListenerDesc, btnSetupListener, getString(R.string.main_needed_for_auto_sleep_streaming_pl), getString(R.string.walkthrough_hear_done), getString(R.string.main_enable))
    updateSetupStep(
        hasPerms, ivSetupPermissions, tvSetupPermissionsDesc, btnSetupPermissions,
        "Allow notifications & audio tag reading",
        "Permissions configured", "Allow"
    )
}

internal fun SettingsActivity.updateSetupStep(
    done: Boolean,
    icon: ImageView,
    desc: TextView,
    btn: MaterialButton,
    pendingDesc: String,
    doneDesc: String,
    pendingBtn: String,
) {
    if (done) {
        icon.setImageResource(R.drawable.ic_check_circle)
        icon.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.app_ok_fg))
        desc.text = doneDesc
        btn.text = getString(R.string.ui_done)
        btn.isEnabled = false
    } else {
        icon.setImageResource(R.drawable.ic_warning)
        icon.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.app_warn_fg))
        desc.text = pendingDesc
        btn.text = pendingBtn
        btn.isEnabled = true
    }
}

internal fun SettingsActivity.syncNowLive(showToast: Boolean) {
    if (liveHistorySyncJob?.isActive == true) return
    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    val lbUser = prefs.getString("verified_username", "").orEmpty().trim()
    val lbToken = getEffectiveLbToken()
    if (lbUser.isBlank()) {
        renderNowLiveHistory()
        refreshTrendsIfStale()
        return
    }
    liveHistorySyncJob = lifecycleScope.launch {
        val (snap, total) = withContext(Dispatchers.IO) {
            val s = syncManager.syncLiveRecent(lbUser, lbToken)
            // Everything in the short pull was new, so older plays (Spotify linked to ListenBrainz, another device) may be missing too.
            if (s.insertedCount >= HistorySyncManager.LIVE_COUNT) BackgroundJobs.scheduleLbSyncNow(applicationContext)
            s to db.historyCount()
        }
        if (isFinishing || isDestroyed) return@launch
        val localPb = ServiceStatusStore.state.value.playbackState
        val localIsPlaying = localPb.endsWith("PLAYING", ignoreCase = true)
        val lbEchoesInactiveLocal = snap.nowPlayingSource.isNotBlank() &&
            LocalPlayers.isPhonePlayer(snap.nowPlayingSource) &&
            (!localIsPlaying || !localPb.startsWith(snap.nowPlayingSource, ignoreCase = true))
        tvNowLbLive.text = when {
            !lbEchoesInactiveLocal && snap.nowPlayingArtist.isNotBlank() && snap.nowPlayingTrack.isNotBlank() ->
                "Live (${snap.nowPlayingSource}): ${snap.nowPlayingArtist} - ${snap.nowPlayingTrack}"
            snap.insertedCount > 0 ->
                "Synced +${snap.insertedCount} from ListenBrainz • ${formatPlayCount(total)} plays"
            else -> ""
        }
        tvNowLbLive.visibility = if (tvNowLbLive.text.isBlank()) View.GONE else View.VISIBLE
        renderNowLiveHistory()
        refreshTrendsIfStale()
        if (showToast) {
            Toast.makeText(
                this@syncNowLive,
                if (snap.insertedCount > 0) "Added ${snap.insertedCount} new play${if (snap.insertedCount == 1) "" else "s"}" else "Up to date",
                Toast.LENGTH_SHORT,
            ).show()
        }
    }
}

internal fun SettingsActivity.collapseCrossSourceDuplicates(rawRecent: List<HistoryListenRow>, maxItems: Int): List<HistoryListenRow> {
    val recent = mutableListOf<HistoryListenRow>()
    for (r in rawRecent) {
        val dup = recent.any { ListenDedup.isDuplicate(it, r) }
        if (!dup) recent.add(r)
        if (recent.size >= maxItems) break
    }
    return recent
}

internal fun SettingsActivity.renderNowLiveHistory() {
    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    val destinations = mutableListOf<String>()
    if (prefs.getBoolean("enable_listenbrainz", true) && getEffectiveLbToken().isNotBlank()) destinations.add("ListenBrainz")
    if (prefs.getBoolean("enable_lastfm", false) && SecurePrefs.getSecret(this, "lfm_session_key").isNotBlank()) destinations.add("Last.fm")
    val players = mutableListOf<String>()
    players.add("Local Player")
    if (prefs.getBoolean("scrobble_yt_music", true)) players.add("YT Music")
    if (prefs.getBoolean("scrobble_tunein", true)) players.add("TuneIn")
    if (prefs.getBoolean("scrobble_tidal", true)) players.add("Tidal")
    if (prefs.getBoolean("scrobble_bandcamp", true)) players.add("Bandcamp")
    if (prefs.getBoolean("scrobble_spotify", false)) players.add("Spotify")
    if (prefs.getBoolean("scrobble_apple_music", false)) players.add("Apple Music")
    tvNowActiveTargets.text = if (destinations.isEmpty()) {
        getString(R.string.now_targets_none)
    } else {
        val playerSuffix = if (players.isNotEmpty()) " • Watching ${players.joinToString(", ")}" else ""
        getString(R.string.now_targets_line, destinations.joinToString(" + ")) + playerSuffix
    }

    nowHistoryJob?.cancel()
    nowHistoryJob = lifecycleScope.launch {
        val (todayCount, recent, dgToken) = withContext(Dispatchers.IO) {
            val cal = java.util.Calendar.getInstance().apply {
                set(java.util.Calendar.HOUR_OF_DAY, 0)
                set(java.util.Calendar.MINUTE, 0)
                set(java.util.Calendar.SECOND, 0)
                set(java.util.Calendar.MILLISECOND, 0)
            }
            val startOfDaySec = cal.timeInMillis / 1000L
            // The key is unlocked once here, off the main thread, not once per row while drawing.
            val raw = db.queryHistorySince(0L, limit = RECENT_ROWS)
            Triple(db.musicCountSince(startOfDaySec), PlayRun.group(collapseCrossSourceDuplicates(db.copyIds().let { copies -> raw.filter { it.id !in copies } }, maxItems = RECENT_ROWS), max = 8, more = raw.size == RECENT_ROWS), SecurePrefs.getSecret(this@renderNowLiveHistory, "discogs_token"))
        }
        if (isFinishing || isDestroyed) return@launch
        tvNowTodayCount.text = if (todayCount == 1) {
            getString(R.string.now_today_scrobble_one)
        } else {
            getString(R.string.now_today_scrobbles, formatPlayCount(todayCount))
        }
        val nowSec = System.currentTimeMillis() / 1000L
        // Same plays as last time: refresh the times (and any missing cover) in place instead of rebuilding the list.
        val heartsNow = Marks.all(this@renderNowLiveHistory, Marks.HEARTS).hashCode()
        if (recent.isNotEmpty() && recent == nowShownRuns && heartsNow == nowShownHearts && nowLiveHistoryContainer.childCount == recent.size) {
            recent.forEachIndexed { i, run ->
                val row = nowLiveHistoryContainer.getChildAt(i)
                row.findViewWithTag<TextView>(TIME_TAG)?.let { tv -> agoText(nowSec, run.latest.listenedAt).let { if (tv.text.toString() != it) tv.text = it } }
                row.findViewById<ImageView>(R.id.iv_run_art)?.let {
                    // A search still running is left to finish; restarting it on every tick would mean it never does.
                    if (ArtworkRepository.get(this@renderNowLiveHistory).let { art -> art.isMissingCover(it) && !art.isLoading(it) }) bindNowArt(it, run.latest, dgToken)
                }
            }
            return@launch
        }
        nowShownRuns = recent
        nowShownHearts = heartsNow
        nowLiveHistoryContainer.removeAllViews()
        if (recent.isEmpty()) {
            nowLiveHistoryContainer.addView(
                TextView(this@renderNowLiveHistory).apply {
                    text = getString(R.string.ui_no_recent_scrobbles_yet_play_a)
                    setTextColor(getColor(R.color.app_text_secondary))
                    textSize = 14f
                }
            )
            return@launch
        }
        for (run in recent) nowLiveHistoryContainer.addView(buildRunRow(run, nowSec, dgToken))
    }
}

private const val TIME_TAG = "run_time"
private const val RECENT_ROWS = 120

private fun agoText(nowSec: Long, listenedAt: Long): String {
    val agoSec = (nowSec - listenedAt).coerceAtLeast(0L)
    return when {
        agoSec < 60L -> "Just now"
        agoSec < 3600L -> "${agoSec / 60L}m ago"
        agoSec < 86_400L -> "${agoSec / 3600L}h ago"
        else -> "${agoSec / 86_400L}d ago"
    }
}

private fun SettingsActivity.bindNowArt(art: ImageView, r: HistoryListenRow, dgToken: String) = ArtworkRepository.get(this).bindArtwork(
    imageView = art,
    scope = lifecycleScope,
    entityType = "album",
    artist = r.artist,
    albumOrTitle = r.album.ifBlank { r.title },
    discogsToken = dgToken,
    hints = ArtHints(r.spotifyUri, r.recordingMbid, r.releaseMbid, albumKnown = r.album.isNotBlank(), track = r.title),
)

/** One play, or one sitting with an album that opens to its songs. */
private fun SettingsActivity.buildRunRow(run: PlayRun, nowSec: Long, dgToken: String): View {
    val hearts = Marks.all(this, Marks.HEARTS).mapTo(HashSet()) { it.key }
    val r = run.latest
    val single = run.plays.size == 1
    fun line(value: String, sp: Float, colour: Int) = TextView(this).apply {
        text = value
        textSize = sp
        setTextColor(getColor(colour))
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    }
    fun open(p: HistoryListenRow) = showSongSheet(SongRef(p)) { launchTrackWithPreference(p.artist, p.title, p.album, p.spotifyUri) }
    val songs = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        setPadding(dp(68), 0, 0, dp(8))
    }
    val art = ImageView(this).apply { id = R.id.iv_run_art }
    val head = LinearLayout(this).apply {
        gravity = android.view.Gravity.CENTER_VERTICAL
        minimumHeight = dp(72)
        isClickable = true
        isFocusable = true
        DesignMotion.pressFeedback(this)
        addView(art, LinearLayout.LayoutParams(dp(56), dp(56)).apply { marginEnd = dp(12) })
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(line(TextFix.line(if (single) r.title else r.album), 16f, R.color.app_text_primary))
            addView(line(if (single) TextFix.joinMeta(TextFix.line(r.artist), TrendsCalculator.formatPlayerDisplay(r.source, r.spotifyUri))
                else TextFix.joinMeta(resources.getQuantityString(R.plurals.now_run, run.plays.size, formatPlayCount(run.plays.size) + if (run.goesOn) "+" else ""), TextFix.line(r.artist)), 14f, R.color.app_text_secondary))
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        addView(line(agoText(nowSec, r.listenedAt), 14f, R.color.app_text_secondary).apply { tag = TIME_TAG; fontFeatureSettings = "tnum"; setPadding(dp(8), 0, 0, 0) })
        // A single play has its heart here; an album run has one on each song inside.
        if (single) addView(songHeart(r, hearts))
    }
    bindNowArt(art, r, dgToken)
    fun say(label: Int) = androidx.core.view.ViewCompat.replaceAccessibilityAction(head,
        androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK, getString(label), null)
    fun show(visible: Boolean) {
        if (visible && songs.childCount == 0) for (p in run.plays) songs.addView(LinearLayout(this@buildRunRow).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(line(TextFix.line(p.title), 16f, R.color.app_text_primary).apply {
                gravity = android.view.Gravity.CENTER_VERTICAL
                minHeight = dp(48)
                isClickable = true
                isFocusable = true
                setOnClickListener { open(p) }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(songHeart(p, hearts))
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        songs.visibility = if (visible) View.VISIBLE else View.GONE
        say(if (visible) R.string.a11y_hide_songs else R.string.a11y_show_songs)
    }
    // An opened run stays open when a new play redraws the list.
    if (!single) { val wasOpen = run.keys.any { it in nowOpenRuns }; if (wasOpen) nowOpenRuns.addAll(run.keys); show(wasOpen) }
    head.setOnClickListener {
        if (single) { open(r); return@setOnClickListener }
        val opening = songs.visibility != View.VISIBLE
        if (opening) nowOpenRuns.addAll(run.keys) else nowOpenRuns.removeAll(run.keys.toSet())
        show(opening)
    }
    return LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(head); addView(songs) }
}

internal fun SettingsActivity.showAllHistorySheet() {
    startActivity(Intent(this, HistoryActivity::class.java))
}

/** Plain words. Only something the listener should act on takes a colour. */
private fun SettingsActivity.toneColour(tone: Tone) = getColor(if (tone == Tone.WARN) R.color.app_warn_fg else R.color.app_text_secondary)

internal fun SettingsActivity.applyPillStyle(view: TextView, tone: Tone) = view.setTextColor(toneColour(tone))

internal fun SettingsActivity.applyAccountPillStyle(tone: Tone, label: String) {
    tvAccountPill.setTextColor(toneColour(tone))
    tvAccountPill.text = label
    ivAccountIcon.imageTintList = ColorStateList.valueOf(toneColour(tone))
}

internal fun SettingsActivity.parseBracketPrefixed(raw: String): Pair<String?, String> {
    val trimmed = raw.trim()
    if (trimmed.startsWith("[")) {
        val end = trimmed.indexOf(']')
        if (end > 1) return trimmed.substring(1, end).trim() to trimmed.substring(end + 1).trim()
    }
    return null to trimmed
}

internal fun SettingsActivity.formatLastScrobble(raw: String): String = formatLastScrobbleLine(raw)

/** Pure formatter, shared with the unit tests. */
internal fun formatLastScrobbleLine(raw: String): String {
    if (raw.isBlank() || raw == "None yet") return "None yet"
    val body = raw.trim().let { t ->
        if (t.startsWith("[")) {
            val end = t.indexOf(']')
            if (end > 1) t.substring(end + 1).trim() else t
        } else t
    }
    val atIdx = body.lastIndexOf(" @ ")
    if (atIdx > 0) {
        val track = body.substring(0, atIdx).trim()
        val tail = body.substring(atIdx + 3).trim()
        val timeShort = tail.take(5)
        return when {
            tail.contains("(OK)") -> "$track • $timeShort"
            // Queue state belongs to the badge; the last line only names the play.
            tail.contains("Queued", ignoreCase = true) -> track
            else -> "$track • $tail"
        }
    }
    return body
}

internal fun SettingsActivity.requestNeededPermissions() {
    val needed = mutableListOf<String>()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.READ_MEDIA_AUDIO)
        }
    } else if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
        needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
    }
    if (needed.isNotEmpty()) permissionLauncher.launch(needed.toTypedArray())
}

internal fun SettingsActivity.startScrobblerServiceIfNeeded() {
    val autoWakeEnabled = PlaybackNotificationListener.isEnabled(this)
    val am = getSystemService(android.content.Context.AUDIO_SERVICE) as AudioManager
    if (!autoWakeEnabled || am.isMusicActive || !ForegroundService.isRunningNow) {
        runCatching {
            ContextCompat.startForegroundService(applicationContext, Intent(applicationContext, ForegroundService::class.java))
        }
    }
}

internal fun SettingsActivity.hasAudioAndNotificationPermissions(): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    } else {
        ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
    }
}

internal fun SettingsActivity.isIgnoringBatteryOptimizations(): Boolean =
    (getSystemService(android.content.Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)
