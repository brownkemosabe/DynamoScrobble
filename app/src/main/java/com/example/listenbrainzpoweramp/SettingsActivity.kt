package com.example.listenbrainzpoweramp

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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class SettingsActivity : AppCompatActivity() {

    private lateinit var permissionLauncher: ActivityResultLauncher<Array<String>>

    private lateinit var pillServiceState: TextView
    private lateinit var pillAccount: LinearLayout
    private lateinit var ivAccountIcon: ImageView
    private lateinit var tvAccountPill: TextView
    private lateinit var tvPlaybackSource: TextView
    private lateinit var tvNowPlaying: TextView
    private lateinit var tvNowPlayingSub: TextView
    private lateinit var tvLastScrobble: TextView
    private lateinit var tvQueueBadge: TextView

    private lateinit var cardSetup: MaterialCardView
    private lateinit var tvSetupSubtitle: TextView
    private lateinit var ivSetupToken: ImageView
    private lateinit var tvSetupTokenDesc: TextView
    private lateinit var btnSetupToken: MaterialButton
    private lateinit var ivSetupListener: ImageView
    private lateinit var tvSetupListenerDesc: TextView
    private lateinit var btnSetupListener: MaterialButton
    private lateinit var ivSetupPermissions: ImageView
    private lateinit var tvSetupPermissionsDesc: TextView
    private lateinit var btnSetupPermissions: MaterialButton

    private var activeLogSheetTextView: TextView? = null
    private var activeTokenSheetFeedback: TextView? = null
    private var activeTokenSheetDialog: BottomSheetDialog? = null
    private var awaitingTokenVerify: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.settings_activity)

        val root = findViewById<View>(R.id.root_container)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        bindViews()

        if (savedInstanceState == null) {
            supportFragmentManager
                .beginTransaction()
                .replace(R.id.settings, SettingsFragment())
                .commit()
        }

        permissionLauncher =
            registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
                refreshSetupChecklist()
                startScrobblerServiceIfNeeded()
            }

        requestNeededPermissions()
        startScrobblerServiceIfNeeded()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                ServiceStatusStore.state.collect { s ->
                    renderStatus(s)
                }
            }
        }
    }

    private fun bindViews() {
        pillServiceState = findViewById(R.id.pill_service_state)
        pillAccount = findViewById(R.id.pill_account)
        ivAccountIcon = findViewById(R.id.iv_account_icon)
        tvAccountPill = findViewById(R.id.tv_account_pill)
        tvPlaybackSource = findViewById(R.id.tv_playback_source)
        tvNowPlaying = findViewById(R.id.tv_now_playing)
        tvNowPlayingSub = findViewById(R.id.tv_now_playing_sub)
        tvLastScrobble = findViewById(R.id.tv_last_scrobble)
        tvQueueBadge = findViewById(R.id.tv_queue_badge)

        cardSetup = findViewById(R.id.card_setup)
        tvSetupSubtitle = findViewById(R.id.tv_setup_subtitle)
        ivSetupToken = findViewById(R.id.iv_setup_token)
        tvSetupTokenDesc = findViewById(R.id.tv_setup_token_desc)
        btnSetupToken = findViewById(R.id.btn_setup_token)
        ivSetupListener = findViewById(R.id.iv_setup_listener)
        tvSetupListenerDesc = findViewById(R.id.tv_setup_listener_desc)
        btnSetupListener = findViewById(R.id.btn_setup_listener)
        ivSetupPermissions = findViewById(R.id.iv_setup_permissions)
        tvSetupPermissionsDesc = findViewById(R.id.tv_setup_permissions_desc)
        btnSetupPermissions = findViewById(R.id.btn_setup_permissions)

        findViewById<ImageButton>(R.id.btn_how_to_use).setOnClickListener {
            showHowToUseSheet()
        }
        findViewById<ImageButton>(R.id.btn_activity_log).setOnClickListener {
            showActivityLogSheet()
        }
        pillAccount.setOnClickListener { showConnectTokenSheet() }
        tvQueueBadge.setOnClickListener {
            if (ServiceStatusStore.state.value.queuedCount > 0) {
                triggerVerifyAndFlush()
                Toast.makeText(this, "Syncing queued listens...", Toast.LENGTH_SHORT).show()
            }
        }

        btnSetupToken.setOnClickListener { showConnectTokenSheet() }
        btnSetupListener.setOnClickListener {
            runCatching { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
        }
        btnSetupPermissions.setOnClickListener {
            if (!hasAudioAndNotificationPermissions()) {
                requestNeededPermissions()
            } else {
                requestIgnoreBatteryOptimization()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val autoWakeEnabled = PowerampNotificationListener.isEnabled(this)
        ServiceStatusStore.update {
            it.copy(
                autoSleepMode = if (autoWakeEnabled) {
                    "Auto-sleep ON (stops when players pause)"
                } else {
                    "Always-on (enable Auto-Wake below)"
                }
            )
        }
        refreshSetupChecklist()
        (supportFragmentManager.findFragmentById(R.id.settings) as? SettingsFragment)?.refreshDynamicSummaries()
    }

    private fun renderStatus(s: AppStatusSnapshot) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val hasToken = !prefs.getString("token", "").isNullOrBlank()
        val autoWakeEnabled = PowerampNotificationListener.isEnabled(this)

        // 1. Service state pill
        val (serviceLabel, serviceTone) = when {
            !hasToken -> "Setup needed" to Tone.WARN
            s.serviceRunning && s.playbackState.contains("PLAYING", ignoreCase = true) ->
                "Active" to Tone.OK
            s.serviceRunning -> "Standby" to Tone.OK
            autoWakeEnabled -> "Auto-sleep" to Tone.IDLE
            else -> "Idle" to Tone.IDLE
        }
        applyPillStyle(pillServiceState, serviceTone)
        pillServiceState.text = serviceLabel

        // 2. Account pill (gracefully preserve last verified username during transient network hiccups)
        val tokenMsg = s.tokenStatus
        val cachedUser = prefs.getString("verified_username", "").orEmpty().trim()
        if (tokenMsg.startsWith("Connected as ", ignoreCase = true)) {
            val u = tokenMsg.removePrefix("Connected as ").trim()
            if (u.isNotEmpty() && u != cachedUser) {
                prefs.edit().putString("verified_username", u).apply()
            }
        }
        val activeCachedUser = if (hasToken) prefs.getString("verified_username", "").orEmpty().trim() else ""
        val isAuthFailure = tokenMsg.contains("Invalid", ignoreCase = true) ||
            tokenMsg.contains("401") ||
            tokenMsg.contains("HTTP 403")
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

        // 3. Playback hero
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
            val metaFriendly = simplifyMetadataSummary(s.currentMbidSummary, sourceName)
            if (metaFriendly.isNotBlank()) {
                tvNowPlayingSub.text = metaFriendly
                tvNowPlayingSub.visibility = View.VISIBLE
            } else {
                tvNowPlayingSub.visibility = View.GONE
            }
        } else {
            tvPlaybackSource.text = if (autoWakeEnabled) {
                "Auto-sleep ready"
            } else {
                "Waiting for playback"
            }
            tvNowPlaying.text = if (hasToken) "Ready to scrobble" else "Connect ListenBrainz to start"
            tvNowPlayingSub.text = if (hasToken) {
                "Play a track in Poweramp, YouTube Music, or TuneIn Radio."
            } else {
                "Tap Connect below to paste your ListenBrainz User Token."
            }
            tvNowPlayingSub.visibility = View.VISIBLE
        }

        // 4. Last scrobble + Queue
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
            tvQueueBadge.text = "${s.queuedCount} queued • Sync"
            applyPillStyle(tvQueueBadge, Tone.WARN)
        } else {
            tvQueueBadge.text = "All synced"
            applyPillStyle(tvQueueBadge, Tone.IDLE)
        }

        // 5. Live updates into open bottom sheets (if open)
        activeLogSheetTextView?.text = if (s.recentLogs.isEmpty()) {
            "No activity yet. Press Play in Poweramp, YouTube Music, or TuneIn Radio."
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
                        activeTokenSheetDialog?.dismiss()
                    }
                } else if (isAuthFailure ||
                    tokenMsg.contains("Network error", ignoreCase = true) ||
                    tokenMsg.contains("unavailable", ignoreCase = true) ||
                    tokenMsg.contains("HTTP ", ignoreCase = true)
                ) {
                    feedback.setTextColor(ContextCompat.getColor(this, R.color.app_warn_fg))
                    feedback.text = "$tokenMsg - check your User Token on listenbrainz.org/settings."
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

    private fun refreshSetupChecklist() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val hasToken = !prefs.getString("token", "").isNullOrBlank()
        val hasListener = PowerampNotificationListener.isEnabled(this)
        val hasPerms = hasAudioAndNotificationPermissions() && isIgnoringBatteryOptimizations()

        if (hasToken && hasListener && hasPerms) {
            cardSetup.visibility = View.GONE
            return
        }

        cardSetup.visibility = View.VISIBLE
        val remaining = listOf(hasToken, hasListener, hasPerms).count { !it }
        tvSetupSubtitle.text = if (remaining == 1) {
            "1 step left to finish setup."
        } else {
            "$remaining steps left - takes less than a minute."
        }

        updateSetupStep(
            done = hasToken,
            icon = ivSetupToken,
            desc = tvSetupTokenDesc,
            btn = btnSetupToken,
            pendingDesc = "Sign in with your User Token",
            doneDesc = "Token saved",
            pendingBtn = "Connect",
        )
        updateSetupStep(
            done = hasListener,
            icon = ivSetupListener,
            desc = tvSetupListenerDesc,
            btn = btnSetupListener,
            pendingDesc = "Needed for auto-sleep, YT Music & TuneIn",
            doneDesc = "Auto-sleep & player access enabled",
            pendingBtn = "Enable",
        )
        val missingRuntimePerms = !hasAudioAndNotificationPermissions()
        updateSetupStep(
            done = hasPerms,
            icon = ivSetupPermissions,
            desc = tvSetupPermissionsDesc,
            btn = btnSetupPermissions,
            pendingDesc = if (missingRuntimePerms) {
                "Allow notifications & audio tag reading"
            } else {
                "Set battery usage to Unrestricted"
            },
            doneDesc = "Permissions & battery configured",
            pendingBtn = "Allow",
        )
    }

    private fun updateSetupStep(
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
            btn.text = "Done"
            btn.isEnabled = false
        } else {
            icon.setImageResource(R.drawable.ic_warning)
            icon.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.app_warn_fg))
            desc.text = pendingDesc
            btn.text = pendingBtn
            btn.isEnabled = true
        }
    }

    fun showConnectTokenSheet() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val dialog = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.sheet_connect_token, null)
        dialog.setContentView(view)

        val etToken = view.findViewById<TextInputEditText>(R.id.et_token)
        val tvFeedback = view.findViewById<TextView>(R.id.tv_token_sheet_status)
        val btnOpenSite = view.findViewById<MaterialButton>(R.id.btn_open_lb_settings)
        val btnPaste = view.findViewById<MaterialButton>(R.id.btn_paste_token)
        val btnSave = view.findViewById<MaterialButton>(R.id.btn_save_token)

        etToken.setText(prefs.getString("token", "").orEmpty())
        activeTokenSheetFeedback = tvFeedback
        activeTokenSheetDialog = dialog
        awaitingTokenVerify = false

        btnOpenSite.setOnClickListener {
            runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(getString(R.string.listenbrainz_settings_url))))
            }.onFailure {
                Toast.makeText(this, "Open listenbrainz.org/settings in your browser", Toast.LENGTH_LONG).show()
            }
        }

        btnPaste.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
            if (clipText.isNotEmpty()) {
                etToken.setText(clipText)
            } else {
                Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
            }
        }

        btnSave.setOnClickListener {
            val entered = etToken.text?.toString()?.trim().orEmpty()
            if (entered.isEmpty()) {
                tvFeedback.visibility = View.VISIBLE
                tvFeedback.setTextColor(ContextCompat.getColor(this, R.color.app_warn_fg))
                tvFeedback.text = "Paste your User Token from listenbrainz.org/settings first."
                return@setOnClickListener
            }
            val current = prefs.getString("token", "").orEmpty().trim()
            val edit = prefs.edit().putString("token", entered)
            if (current != entered) {
                edit.remove("verified_username")
            }
            edit.apply()
            awaitingTokenVerify = true
            tvFeedback.visibility = View.VISIBLE
            tvFeedback.setTextColor(ContextCompat.getColor(this, R.color.app_text_secondary))
            tvFeedback.text = "Verifying token with ListenBrainz..."
            if (current == entered) {
                triggerVerifyAndFlush()
            } else {
                // Start service if sleeping so validation runs immediately
                startScrobblerServiceIfNeeded()
                triggerVerifyAndFlush()
            }
            refreshSetupChecklist()
            (supportFragmentManager.findFragmentById(R.id.settings) as? SettingsFragment)?.refreshDynamicSummaries()
        }

        dialog.setOnDismissListener {
            activeTokenSheetFeedback = null
            activeTokenSheetDialog = null
            awaitingTokenVerify = false
        }
        dialog.show()
    }

    fun showHowToUseSheet() {
        val dialog = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.sheet_how_to_use, null)
        view.findViewById<MaterialButton>(R.id.btn_close_guide).setOnClickListener {
            dialog.dismiss()
        }
        dialog.setContentView(view)
        dialog.show()
    }

    fun showActivityLogSheet() {
        val dialog = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.sheet_activity_log, null)
        val tvLogs = view.findViewById<TextView>(R.id.tv_sheet_logs)
        val btnCopy = view.findViewById<MaterialButton>(R.id.btn_copy_logs)

        activeLogSheetTextView = tvLogs
        val logs = ServiceStatusStore.state.value.recentLogs
        tvLogs.text = if (logs.isEmpty()) {
            "No activity yet. Press Play in Poweramp, YouTube Music, or TuneIn Radio."
        } else {
            logs.joinToString("\n")
        }

        btnCopy.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("ListenBrainz Logs", tvLogs.text))
            Toast.makeText(this, "Activity logs copied", Toast.LENGTH_SHORT).show()
        }

        dialog.setOnDismissListener { activeLogSheetTextView = null }
        dialog.setContentView(view)
        dialog.show()
    }

    fun triggerVerifyAndFlush() {
        val intent = Intent(this, ForegroundService::class.java).apply {
            action = ForegroundService.ACTION_FLUSH_AND_VALIDATE
        }
        runCatching { ContextCompat.startForegroundService(this, intent) }
    }

    private fun hasAudioAndNotificationPermissions(): Boolean {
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

    private fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun requestIgnoreBatteryOptimization() {
        if (isIgnoringBatteryOptimizations()) {
            AlertDialog.Builder(this)
                .setTitle("Battery optimization")
                .setMessage("Background battery usage is already unrestricted for ListenBrainz PowerAmp.")
                .setPositiveButton("OK", null)
                .show()
        } else {
            runCatching {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            }
        }
    }

    private fun requestNeededPermissions() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.READ_MEDIA_AUDIO)
            }
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }

        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun startScrobblerServiceIfNeeded() {
        val autoWakeEnabled = PowerampNotificationListener.isEnabled(this)
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        if (!autoWakeEnabled || am.isMusicActive || !ForegroundService.isRunningNow) {
            val serviceIntent = Intent(applicationContext, ForegroundService::class.java)
            runCatching {
                ContextCompat.startForegroundService(applicationContext, serviceIntent)
            }
        }
    }

    private enum class Tone { OK, WARN, IDLE }

    private fun applyPillStyle(view: TextView, tone: Tone) {
        val (bgRes, fgRes) = when (tone) {
            Tone.OK -> R.color.app_ok_bg to R.color.app_ok_fg
            Tone.WARN -> R.color.app_warn_bg to R.color.app_warn_fg
            Tone.IDLE -> R.color.app_idle_bg to R.color.app_idle_fg
        }
        view.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, bgRes))
        view.setTextColor(ContextCompat.getColor(this, fgRes))
    }

    private fun applyAccountPillStyle(tone: Tone, label: String) {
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

    private fun parseBracketPrefixed(raw: String): Pair<String?, String> {
        val trimmed = raw.trim()
        if (trimmed.startsWith("[")) {
            val end = trimmed.indexOf(']')
            if (end > 1) {
                val prefix = trimmed.substring(1, end).trim()
                val rest = trimmed.substring(end + 1).trim()
                return prefix to rest
            }
        }
        return null to trimmed
    }

    private fun simplifyMetadataSummary(raw: String, sourceName: String): String {
        if (raw == "-" || raw.isBlank()) return ""
        return when {
            raw.contains("File tags read", ignoreCase = true) -> {
                val hasMbid = Regex("ArtMBIDs:\\s*[1-9]").containsMatchIn(raw) ||
                    (raw.contains("RecMBID:") && !raw.contains("RecMBID: none")) ||
                    (raw.contains("RelMBID:") && !raw.contains("RelMBID: none"))
                if (hasMbid) "Local audio tags & MusicBrainz IDs ready" else "Local audio tags read"
            }
            raw.contains("live stream", ignoreCase = true) -> "Live radio stream (scrobbles after 30s)"
            sourceName.contains("YouTube", ignoreCase = true) -> "Media playback stream"
            else -> ""
        }
    }

    private fun formatLastScrobble(raw: String): String {
        if (raw.isBlank() || raw == "None yet") return "None yet"
        val (_, body) = parseBracketPrefixed(raw)
        val atIdx = body.lastIndexOf(" @ ")
        if (atIdx > 0) {
            val track = body.substring(0, atIdx).trim()
            val tail = body.substring(atIdx + 3).trim()
            val timeShort = tail.take(5)
            return when {
                tail.contains("(OK)") -> "$track • $timeShort"
                tail.contains("Queued") -> "$track • queued offline"
                else -> "$track • $tail"
            }
        }
        return body
    }

    class SettingsFragment : PreferenceFragmentCompat() {
        private lateinit var documentTreeOpener: ActivityResultLauncher<Uri?>

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            setPreferencesFromResource(R.xml.root_preferences, rootKey)

            documentTreeOpener =
                registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
                    uri?.let { root ->
                        runCatching {
                            requireContext().contentResolver.takePersistableUriPermission(
                                root, Intent.FLAG_GRANT_READ_URI_PERMISSION
                            )
                            Log.v("SettingsFragment", "Granted tree URI: $root")
                            ServiceStatusStore.log("Granted music folder: $root")
                            Toast.makeText(requireContext(), "Music folder added", Toast.LENGTH_SHORT).show()
                        }.onFailure {
                            ServiceStatusStore.log("Folder permission could not persist: ${it.message}")
                        }
                    }
                }

            findPreference<Preference>("connect_token_row")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.showConnectTokenSheet()
                true
            }

            findPreference<Preference>("verify_flush")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.triggerVerifyAndFlush()
                Toast.makeText(requireContext(), "Checking connection & syncing queue...", Toast.LENGTH_SHORT).show()
                true
            }

            findPreference<Preference>("auto_wake")?.setOnPreferenceClickListener {
                runCatching {
                    startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                }
                true
            }

            findPreference<Preference>("battery_opt")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.requestIgnoreBatteryOptimization()
                true
            }

            findPreference<Preference>("dirperm")?.setOnPreferenceClickListener {
                runCatching { documentTreeOpener.launch(null) }
                true
            }

            findPreference<Preference>("how_to_use_row")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.showHowToUseSheet()
                true
            }

            findPreference<Preference>("activity_log_row")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.showActivityLogSheet()
                true
            }

            findPreference<Preference>("last_error_row")?.setOnPreferenceClickListener {
                val prefs = PreferenceManager.getDefaultSharedPreferences(requireContext())
                val err = prefs.getString("error", "").orEmpty().trim()
                if (err.isNotEmpty()) {
                    AlertDialog.Builder(requireContext())
                        .setTitle("Last recorded issue")
                        .setMessage(err)
                        .setPositiveButton("OK", null)
                        .setNeutralButton("Clear") { _, _ ->
                            prefs.edit().remove("error").apply()
                            refreshDynamicSummaries()
                        }
                        .show()
                }
                true
            }

            refreshDynamicSummaries()
        }

        override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
            super.onViewCreated(view, savedInstanceState)
            listView?.apply {
                isNestedScrollingEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
            }
        }

        override fun onResume() {
            super.onResume()
            refreshDynamicSummaries()
        }

        fun refreshDynamicSummaries() {
            val ctx = context ?: return
            val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
            val token = prefs.getString("token", "").orEmpty().trim()
            val tokenStatus = ServiceStatusStore.state.value.tokenStatus
            val cachedUser = prefs.getString("verified_username", "").orEmpty().trim()

            findPreference<Preference>("connect_token_row")?.summary = when {
                token.isEmpty() -> "Not connected - tap to paste your ListenBrainz User Token"
                tokenStatus.startsWith("Connected as ", ignoreCase = true) ->
                    "$tokenStatus (tap to update)"
                cachedUser.isNotEmpty() ->
                    "Connected as $cachedUser (tap to update)"
                else -> "Token saved (${token.take(6)}...) - tap to edit"
            }

            val listenerEnabled = PowerampNotificationListener.isEnabled(ctx)
            findPreference<Preference>("auto_wake")?.summary = if (listenerEnabled) {
                "Enabled - sleeps when idle and wakes for Poweramp, YT Music & TuneIn"
            } else {
                "Not enabled - tap to grant Notification Access"
            }

            val pm = ctx.getSystemService(POWER_SERVICE) as PowerManager
            findPreference<Preference>("battery_opt")?.summary =
                if (pm.isIgnoringBatteryOptimizations(ctx.packageName)) {
                    "Unrestricted - background scrobbling allowed"
                } else {
                    "Tap to allow unrestricted background usage"
                }

            val err = prefs.getString("error", "").orEmpty().trim()
            findPreference<Preference>("last_error_row")?.summary =
                if (err.isEmpty()) "None" else err
        }
    }
}
