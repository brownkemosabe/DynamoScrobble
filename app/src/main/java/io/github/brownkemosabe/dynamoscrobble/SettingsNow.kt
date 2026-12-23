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

    val (serviceLabel, serviceTone) = when {
        !hasToken -> "Setup needed" to Tone.WARN
        s.serviceRunning && s.playbackState.contains("PLAYING", ignoreCase = true) ->
            "Scrobbling" to Tone.OK
        s.serviceRunning -> "Listening (Ready)" to Tone.OK
        autoWakeEnabled -> "Ready" to Tone.IDLE
        else -> "Idle" to Tone.IDLE
    }
    applyPillStyle(pillServiceState, serviceTone)
    pillServiceState.text = serviceLabel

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
        tvPlaybackSource.text = "$sourceName • $stateWord"
        tvNowPlaying.text = parsedTrack.second
        val parts = parsedTrack.second.split(" - ", limit = 2)
        val liveArtist = parts.getOrNull(0)?.trim().orEmpty()
        val liveTitle = parts.getOrNull(1)?.trim().orEmpty()
        ArtworkRepository.get(this).bindArtwork(
            imageView = ivMusicBadge,
            scope = lifecycleScope,
            entityType = "album",
            artist = liveArtist,
            albumOrTitle = s.currentAlbum.ifBlank { liveTitle },
            discogsToken = SecurePrefs.getSecret(this, "discogs_token"),
            cornerRadiusDp = 10,
        )
        val metaFriendly = simplifyMetadataSummary(s.currentMbidSummary, sourceName)
        if (metaFriendly.isNotBlank()) {
            tvNowPlayingSub.text = metaFriendly
            tvNowPlayingSub.visibility = View.VISIBLE
        } else {
            tvNowPlayingSub.visibility = View.GONE
        }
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
        ivMusicBadge.setImageResource(R.drawable.ic_music_note)
        ivMusicBadge.scaleType = ImageView.ScaleType.CENTER_INSIDE
        ivMusicBadge.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.app_on_accent_container))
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
        applyPillStyle(tvQueueBadge, Tone.WARN)
    } else {
        tvQueueBadge.text = getString(R.string.main_all_synced)
        applyPillStyle(tvQueueBadge, Tone.IDLE)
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

internal fun SettingsActivity.refreshSetupChecklist() {
    val hasToken = getEffectiveLbToken().isNotBlank()
    val hasListener = PlaybackNotificationListener.isEnabled(this)
    val hasPerms = hasAudioAndNotificationPermissions()

    if (hasToken && hasListener && hasPerms) {
        cardSetup.visibility = View.GONE
        return
    }

    cardSetup.visibility = View.VISIBLE
    val remaining = listOf(hasToken, hasListener, hasPerms).count { !it }
    tvSetupSubtitle.text = if (remaining == 1) getString(R.string.ui_1_step_left_to_finish_setup) else getString(R.string.ui_steps_left_takes_less_than_a_m, remaining)

    updateSetupStep(hasToken, ivSetupToken, tvSetupTokenDesc, btnSetupToken, getString(R.string.ob_setup_token_desc), "Token saved", "Connect")
    updateSetupStep(hasListener, ivSetupListener, tvSetupListenerDesc, btnSetupListener, "Needed for auto-sleep & streaming players", "Auto-sleep & player access enabled", "Enable")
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
            else ->
                "Real-time ListenBrainz sync active • ${formatPlayCount(total)} plays"
        }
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
        val (todayCount, rawRecent, dgToken) = withContext(Dispatchers.IO) {
            val cal = java.util.Calendar.getInstance().apply {
                set(java.util.Calendar.HOUR_OF_DAY, 0)
                set(java.util.Calendar.MINUTE, 0)
                set(java.util.Calendar.SECOND, 0)
                set(java.util.Calendar.MILLISECOND, 0)
            }
            val startOfDaySec = cal.timeInMillis / 1000L
            // The key is unlocked once here, off the main thread, not once per row while drawing.
            Triple(db.historyCountSince(startOfDaySec), db.queryHistorySince(0L, limit = 24), SecurePrefs.getSecret(this@renderNowLiveHistory, "discogs_token"))
        }
        if (isFinishing || isDestroyed) return@launch
        tvNowTodayCount.text = if (todayCount == 1) {
            getString(R.string.now_today_scrobble_one)
        } else {
            getString(R.string.now_today_scrobbles, formatPlayCount(todayCount))
        }
        val recent = collapseCrossSourceDuplicates(rawRecent, maxItems = 8)
        val nowSec = System.currentTimeMillis() / 1000L
        // Same plays as last time: refresh the times (and any missing cover) in place instead of rebuilding the list.
        if (recent.isNotEmpty() && recent == nowShownRows && nowLiveHistoryContainer.childCount == recent.size) {
            recent.forEachIndexed { i, r ->
                val row = nowLiveHistoryContainer.getChildAt(i) as? LinearLayout ?: return@forEachIndexed
                (row.getChildAt(3) as? TextView)?.let { tv -> agoText(nowSec, r.listenedAt).let { if (tv.text.toString() != it) tv.text = it } }
                (row.getChildAt(0) as? ImageView)?.let {
                    // A search still running is left to finish; restarting it on every tick would mean it never does.
                    if (it.imageTintList != null && !ArtworkRepository.get(this@renderNowLiveHistory).isLoading(it)) bindNowArt(it, r, dgToken)
                }
            }
            return@launch
        }
        nowShownRows = recent
        nowLiveHistoryContainer.removeAllViews()
        if (recent.isEmpty()) {
            nowLiveHistoryContainer.addView(
                TextView(this@renderNowLiveHistory).apply {
                    text = getString(R.string.ui_no_recent_scrobbles_yet_play_a)
                    setTextColor(getColor(R.color.app_text_secondary))
                    textSize = 12f
                }
            )
            return@launch
        }
        for (row in recent) {
            nowLiveHistoryContainer.addView(buildHistoryFeedRow(row, nowSec, dgToken))
        }
    }
}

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
    cornerRadiusDp = 8,
    hints = ArtHints(r.spotifyUri, r.recordingMbid, r.releaseMbid, albumKnown = r.album.isNotBlank(), track = r.title),
)

internal fun SettingsActivity.buildHistoryFeedRow(r: HistoryListenRow, nowSec: Long, dgToken: String): LinearLayout {
    val row = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = android.view.Gravity.CENTER_VERTICAL
        setPadding(0, dp(6), 0, dp(6))
        isClickable = true
        isFocusable = true
        DesignMotion.pressFeedback(this)
        setOnClickListener { showSongSheet(SongRef(r)) { launchTrackWithPreference(r.artist, r.title, r.album, r.spotifyUri) } }
    }
    val art = ImageView(this).apply {
        layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)).apply { marginEnd = dp(10) }
        setBackgroundColor(getColor(R.color.app_card_alt))
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setImageResource(R.drawable.ic_music_note)
    }
    bindNowArt(art, r, dgToken)
    val badgeColor = when {
        r.source.contains("Spotify", true) -> 0xFF1DB954.toInt()
        LocalPlayers.isLocalLabel(r.source) -> 0xFFF0834B.toInt()
        r.source.contains("YouTube", true) -> 0xFFFF4B4B.toInt()
        r.source.contains("TuneIn", true) -> 0xFFA78BFA.toInt()
        else -> currentAccentColor()
    }
    val dot = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply { marginEnd = dp(8) }
        background = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL
            setColor(badgeColor)
        }
        contentDescription = getString(R.string.a11y_played_from, TrendsCalculator.formatPlayerDisplay(r.source, r.spotifyUri))
    }
    val col = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
    }
    col.addView(TextView(this).apply {
        text = TextFix.line(r.title)
        setTextColor(getColor(R.color.app_text_primary))
        textSize = 14f
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    })
    col.addView(TextView(this).apply {
        text = TextFix.joinMeta(r.artist, TrendsCalculator.formatPlayerDisplay(r.source, r.spotifyUri))
        setTextColor(getColor(R.color.app_text_secondary))
        textSize = 12f
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    })
    val timeTv = TextView(this).apply {
        text = agoText(nowSec, r.listenedAt)
        setTextColor(getColor(R.color.app_text_secondary))
        textSize = 11f
        setPadding(dp(8), 0, 0, 0)
    }
    row.addView(art)
    row.addView(dot)
    row.addView(col)
    row.addView(timeTv)
    return row
}

internal fun SettingsActivity.showAllHistorySheet() {
    startActivity(Intent(this, HistoryActivity::class.java))
}

internal fun SettingsActivity.applyPillStyle(view: TextView, tone: Tone) {
    val (bgRes, fgRes) = when (tone) {
        Tone.OK -> R.color.app_ok_bg to R.color.app_ok_fg
        Tone.WARN -> R.color.app_warn_bg to R.color.app_warn_fg
        Tone.IDLE -> R.color.app_idle_bg to R.color.app_idle_fg
    }
    view.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, bgRes))
    view.setTextColor(ContextCompat.getColor(this, fgRes))
}

internal fun SettingsActivity.applyAccountPillStyle(tone: Tone, label: String) {
    val (bgRes, fgRes) = when (tone) {
        Tone.OK -> R.color.app_ok_bg to R.color.app_ok_fg
        Tone.WARN -> R.color.app_warn_bg to R.color.app_warn_fg
        Tone.IDLE -> R.color.app_idle_bg to R.color.app_idle_fg
    }
    val fg = ContextCompat.getColor(this, fgRes)
    pillAccount.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, bgRes))
    tvAccountPill.setTextColor(fg)
    tvAccountPill.text = label
    ivAccountIcon.imageTintList = ColorStateList.valueOf(fg)
}

internal fun SettingsActivity.parseBracketPrefixed(raw: String): Pair<String?, String> {
    val trimmed = raw.trim()
    if (trimmed.startsWith("[")) {
        val end = trimmed.indexOf(']')
        if (end > 1) return trimmed.substring(1, end).trim() to trimmed.substring(end + 1).trim()
    }
    return null to trimmed
}

internal fun SettingsActivity.simplifyMetadataSummary(raw: String, sourceName: String): String {
    if (raw == "-" || raw.isBlank()) return ""
    return when {
        raw.contains("File tags read", ignoreCase = true) -> {
            val hasMbid = Regex("ArtMBIDs:\\s*[1-9]").containsMatchIn(raw) ||
                (raw.contains("RecMBID:") && !raw.contains("RecMBID: none")) ||
                (raw.contains("RelMBID:") && !raw.contains("RelMBID: none"))
            if (hasMbid) "Local audio tags & MusicBrainz IDs ready" else "Local audio tags read"
        }
        raw.contains("live stream", ignoreCase = true) -> "Live radio stream (scrobbles after 30s)"
        sourceName.contains("YouTube", ignoreCase = true) ||
            sourceName.contains("Spotify", ignoreCase = true) ||
            sourceName.contains("Apple", ignoreCase = true) -> "Media playback stream"
        else -> ""
    }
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
