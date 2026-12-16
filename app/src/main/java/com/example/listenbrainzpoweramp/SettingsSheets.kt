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
import com.example.listenbrainzpoweramp.SettingsActivity.SettingsFragment

// Extension functions of SettingsActivity (split out of the original 2.4k-line class).
// Overflow menu, accent picker, connect sheets (ListenBrainz token, Last.fm, Discogs), How to Use, activity log, battery prompt.
// Members they use are `internal` in SettingsActivity.kt.

internal fun SettingsActivity.accentDisplayName(key: String): String = when (key) {
    "emerald" -> "Vinyl Emerald"
    "cyan" -> "Electric Cyan"
    "crimson" -> "Studio Crimson"
    "violet" -> "Midnight Violet"
    else -> "Dynamo Amber"
}

internal fun SettingsActivity.showAccentThemeSheet() {
    val options = listOf(
        "amber" to "Dynamo Amber (#F0834B)",
        "emerald" to "Vinyl Emerald (#1DB954)",
        "cyan" to "Electric Cyan (#38BDF8)",
        "crimson" to "Studio Crimson (#FB7185)",
        "violet" to "Midnight Violet (#A78BFA)",
    )
    val current = PreferenceManager.getDefaultSharedPreferences(this).getString("accent_theme", "amber").orEmpty()
    val labels = options.map { (k, label) -> if (k == current) "$label ✓" else label }.toTypedArray()
    AlertDialog.Builder(this)
        .setTitle(getString(R.string.ui_amoled_accent_theme))
        .setItems(labels) { _, idx ->
            val chosen = options[idx].first
            PreferenceManager.getDefaultSharedPreferences(this).edit().putString("accent_theme", chosen).apply()
            recreate()
        }
        .show()
}

internal fun SettingsActivity.navBarStyleLabel(key: String): String = when (key) {
    "glass_pill" -> "Liquid Glass Pill"
    "classic" -> "Classic Docked"
    else -> "Detached Pill (AMOLED)"
}

internal fun SettingsActivity.glassFrostLabel(key: String): String = when (key) {
    "subtle" -> "Subtle"
    "frosted" -> "Frosted"
    else -> "Balanced"
}

internal fun SettingsActivity.showNavBarStyleSheet() {
    val options = listOf(
        "solid_pill" to "Detached Pill (Compact AMOLED)",
        "glass_pill" to "Liquid Glass Pill (Translucent)",
        "classic" to "Classic Docked (Full-width)",
    )
    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    val current = prefs.getString("nav_bar_style", "solid_pill").orEmpty()
    val labels = options.map { (k, label) -> if (k == current) "$label ✓" else label }.toTypedArray()
    AlertDialog.Builder(this)
        .setTitle("Navigation bar style")
        .setItems(labels) { _, idx ->
            prefs.edit().putString("nav_bar_style", options[idx].first).apply()
            applyNavigationBarStyle()
            (supportFragmentManager.findFragmentById(R.id.settings) as? SettingsFragment)?.refreshDynamicSummaries()
        }
        .show()
}

internal fun SettingsActivity.showGlassFrostSheet() {
    val options = listOf(
        "subtle" to "Subtle (More transparent)",
        "balanced" to "Balanced (Recommended)",
        "frosted" to "Frosted (Higher contrast sheen)",
    )
    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    val current = prefs.getString("nav_glass_frost", "balanced").orEmpty()
    val labels = options.map { (k, label) -> if (k == current) "$label ✓" else label }.toTypedArray()
    AlertDialog.Builder(this)
        .setTitle("Glass frost intensity")
        .setItems(labels) { _, idx ->
            prefs.edit().putString("nav_glass_frost", options[idx].first).apply()
            applyNavigationBarStyle()
            (supportFragmentManager.findFragmentById(R.id.settings) as? SettingsFragment)?.refreshDynamicSummaries()
        }
        .show()
}

internal fun SettingsActivity.showConnectTokenSheet() {
    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    val dialog = BottomSheetDialog(this)
    val view = layoutInflater.inflate(R.layout.sheet_connect_token, null)
    dialog.setContentView(view)

    val etToken = view.findViewById<TextInputEditText>(R.id.et_token)
    val tvFeedback = view.findViewById<TextView>(R.id.tv_token_sheet_status)
    val btnOpenSite = view.findViewById<MaterialButton>(R.id.btn_open_lb_settings)
    val btnPaste = view.findViewById<MaterialButton>(R.id.btn_paste_token)
    val btnSave = view.findViewById<MaterialButton>(R.id.btn_save_token)

    etToken.setText(getEffectiveLbToken())
    activeTokenSheetFeedback = tvFeedback
    activeTokenSheetDialog = dialog
    awaitingTokenVerify = false

    btnOpenSite.setOnClickListener {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(getString(R.string.listenbrainz_settings_url)))) }
    }
    btnPaste.setOnClickListener {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clipText = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
        if (clipText.isNotEmpty()) etToken.setText(clipText)
        else Toast.makeText(this, getString(R.string.ui_clipboard_is_empty), Toast.LENGTH_SHORT).show()
    }
    btnSave.setOnClickListener {
        val entered = etToken.text?.toString()?.trim().orEmpty()
        if (entered.isEmpty()) {
            tvFeedback.visibility = View.VISIBLE
            tvFeedback.setTextColor(ContextCompat.getColor(this, R.color.app_warn_fg))
            tvFeedback.text = getString(R.string.ui_paste_your_user_token_from_lis)
            return@setOnClickListener
        }
        val current = getEffectiveLbToken()
        if (!SecurePrefs.putSecret(this, "lb_token", entered)) {
            tvFeedback.visibility = View.VISIBLE
            tvFeedback.setTextColor(ContextCompat.getColor(this, R.color.app_warn_fg))
            tvFeedback.text = getString(R.string.ui_couldn_t_save_your_token_secur)
            return@setOnClickListener
        }
        val edit = prefs.edit().putString("token", entered)
        if (current != entered) edit.remove("verified_username")
        edit.apply()
        awaitingTokenVerify = true
        tvFeedback.visibility = View.VISIBLE
        tvFeedback.setTextColor(ContextCompat.getColor(this, R.color.app_text_secondary))
        tvFeedback.text = getString(R.string.ui_verifying_token_with_listenbra)
        startScrobblerServiceIfNeeded()
        triggerVerifyAndFlush()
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

internal fun SettingsActivity.showConnectLastFmSheet() {
    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    val dialog = BottomSheetDialog(this)
    val view = layoutInflater.inflate(R.layout.sheet_connect_lastfm, null)
    dialog.setContentView(view)

    val etKey = view.findViewById<TextInputEditText>(R.id.et_lfm_key)
    val etSecret = view.findViewById<TextInputEditText>(R.id.et_lfm_secret)
    val tvStatus = view.findViewById<TextView>(R.id.tv_lfm_status)
    val btnCreate = view.findViewById<MaterialButton>(R.id.btn_open_lfm_api_create)
    val btnAuth = view.findViewById<MaterialButton>(R.id.btn_lfm_authorize)
    val btnFinish = view.findViewById<MaterialButton>(R.id.btn_lfm_finish)

    etKey.setText(SecurePrefs.getSecret(this, "lfm_api_key"))
    etSecret.setText(SecurePrefs.getSecret(this, "lfm_api_secret"))

    btnCreate.setOnClickListener {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(getString(R.string.lastfm_api_create_url)))) }
    }

    btnAuth.setOnClickListener {
        val k = etKey.text?.toString()?.trim().orEmpty()
        val s = etSecret.text?.toString()?.trim().orEmpty()
        if (k.isBlank() || s.isBlank()) {
            tvStatus.visibility = View.VISIBLE
            tvStatus.text = getString(R.string.ui_enter_api_key_and_shared_secre)
            return@setOnClickListener
        }
        SecurePrefs.putSecret(this, "lfm_api_key", k)
        SecurePrefs.putSecret(this, "lfm_api_secret", s)
        tvStatus.visibility = View.VISIBLE
        tvStatus.text = getString(R.string.ui_requesting_auth_token)
        lifecycleScope.launch {
            val (token, msg) = withContext(Dispatchers.IO) { lastFmClient.getAuthToken(k, s) }
            if (token != null) {
                pendingLastFmAuthToken = token
                tvStatus.text = getString(R.string.ui_approve_in_browser_then_return)
                val authUrl = "https://www.last.fm/api/auth/?api_key=$k&token=$token"
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(authUrl))) }
            } else {
                tvStatus.text = msg
            }
        }
    }

    btnFinish.setOnClickListener {
        val k = etKey.text?.toString()?.trim().orEmpty()
        val s = etSecret.text?.toString()?.trim().orEmpty()
        if (pendingLastFmAuthToken.isBlank()) {
            tvStatus.visibility = View.VISIBLE
            tvStatus.text = getString(R.string.ui_tap_1_authorize_first)
            return@setOnClickListener
        }
        tvStatus.visibility = View.VISIBLE
        tvStatus.text = getString(R.string.ui_completing_last_fm_session)
        lifecycleScope.launch {
            val (creds, msg) = withContext(Dispatchers.IO) { lastFmClient.getSession(k, s, pendingLastFmAuthToken) }
            if (creds != null) {
                SecurePrefs.putSecret(this@showConnectLastFmSheet, "lfm_session_key", creds.sessionKey)
                prefs.edit()
                    .putString("lfm_username", creds.username)
                    .putBoolean("enable_lastfm", true)
                    .apply()
                tvStatus.setTextColor(ContextCompat.getColor(this@showConnectLastFmSheet, R.color.app_ok_fg))
                tvStatus.text = msg
                (supportFragmentManager.findFragmentById(R.id.settings) as? SettingsFragment)?.refreshDynamicSummaries()
                delay(700)
                if (!isFinishing && !isDestroyed && dialog.isShowing) dialog.dismiss()
            } else {
                tvStatus.setTextColor(ContextCompat.getColor(this@showConnectLastFmSheet, R.color.app_warn_fg))
                tvStatus.text = msg
            }
        }
    }

    dialog.show()
}

internal fun SettingsActivity.showConnectDiscogsSheet() {
    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    val dialog = BottomSheetDialog(this)
    val view = layoutInflater.inflate(R.layout.sheet_connect_discogs, null)
    dialog.setContentView(view)

    val etToken = view.findViewById<TextInputEditText>(R.id.et_discogs_token)
    val tvStatus = view.findViewById<TextView>(R.id.tv_discogs_status)
    val btnOpen = view.findViewById<MaterialButton>(R.id.btn_open_discogs_dev)
    val btnPaste = view.findViewById<MaterialButton>(R.id.btn_paste_discogs)
    val btnSave = view.findViewById<MaterialButton>(R.id.btn_save_discogs)

    etToken.setText(SecurePrefs.getSecret(this, "discogs_token"))
    btnOpen.setOnClickListener {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.discogs.com/settings/developers"))) }
    }
    btnPaste.setOnClickListener {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clipText = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
        if (clipText.isNotEmpty()) etToken.setText(clipText)
        else Toast.makeText(this, getString(R.string.ui_clipboard_is_empty), Toast.LENGTH_SHORT).show()
    }
    btnSave.setOnClickListener {
        val entered = etToken.text?.toString()?.trim().orEmpty()
        if (entered.isBlank()) {
            tvStatus.visibility = View.VISIBLE
            tvStatus.text = getString(R.string.ui_paste_your_discogs_personal_ac)
            return@setOnClickListener
        }
        SecurePrefs.putSecret(this, "discogs_token", entered)
        tvStatus.visibility = View.VISIBLE
        tvStatus.setTextColor(ContextCompat.getColor(this, R.color.app_text_secondary))
        tvStatus.text = getString(R.string.ui_verifying_discogs_token)
        lifecycleScope.launch {
            val (ok, msg) = withContext(Dispatchers.IO) { discogsClient.verifyToken(entered) }
            if (ok) {
                prefs.edit().putString("discogs_username", msg.removePrefix("Connected as ").trim()).apply()
                tvStatus.setTextColor(ContextCompat.getColor(this@showConnectDiscogsSheet, R.color.app_ok_fg))
                tvStatus.text = msg
                (supportFragmentManager.findFragmentById(R.id.settings) as? SettingsFragment)?.refreshDynamicSummaries()
                delay(700)
                if (!isFinishing && !isDestroyed && dialog.isShowing) dialog.dismiss()
            } else {
                tvStatus.setTextColor(ContextCompat.getColor(this@showConnectDiscogsSheet, R.color.app_warn_fg))
                tvStatus.text = msg
            }
        }
    }
    dialog.show()
}

internal fun SettingsActivity.showHowToUseSheet() {
    val dialog = BottomSheetDialog(this)
    val view = layoutInflater.inflate(R.layout.sheet_how_to_use, null)
    view.findViewById<MaterialButton>(R.id.btn_howto_lb_token)?.setOnClickListener {
        openWebLink(getString(R.string.listenbrainz_settings_url))
    }
    view.findViewById<MaterialButton>(R.id.btn_howto_lb_services)?.setOnClickListener {
        openWebLink("https://listenbrainz.org/settings/music-services/details/")
    }
    view.findViewById<MaterialButton>(R.id.btn_close_guide).setOnClickListener { dialog.dismiss() }
    dialog.setContentView(view)
    dialog.show()
}

internal fun SettingsActivity.checkForGitHubUpdates(manual: Boolean) {
    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    val nowMs = System.currentTimeMillis()
    if (!manual) {
        val lastCheck = prefs.getLong("last_ota_check_ms", 0L)
        if (nowMs - lastCheck < 24L * 3600L * 1000L) return
    } else {
        Toast.makeText(this, "Checking GitHub Releases...", Toast.LENGTH_SHORT).show()
    }

    lifecycleScope.launch {
        val result = withContext(Dispatchers.IO) { GitHubOtaUpdater.fetchLatestRelease() }
        if (isFinishing || isDestroyed) return@launch
        prefs.edit().putLong("last_ota_check_ms", System.currentTimeMillis()).apply()

        result.onSuccess { rel ->
            val currentVer = GitHubOtaUpdater.currentVersionName(this@checkForGitHubUpdates)
            val newer = GitHubOtaUpdater.isNewerVersion(rel.tagName, currentVer)
            if (!newer) {
                if (manual) {
                    Toast.makeText(
                        this@checkForGitHubUpdates,
                        "You're on the latest version (v$currentVer)",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
                return@launch
            }
            showUpdateAvailableDialog(rel)
        }.onFailure { err ->
            if (manual) {
                Toast.makeText(
                    this@checkForGitHubUpdates,
                    "Update check failed: ${err.message ?: "check network"}",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }
}

internal fun SettingsActivity.showUpdateAvailableDialog(rel: GitHubReleaseInfo) {
    val sizeMb = if (rel.apkSizeBytes > 0L) {
        String.format(Locale.US, " • %.1f MB", rel.apkSizeBytes / (1024.0 * 1024.0))
    } else ""

    val wrap = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(14), dp(20), dp(8))
    }
    val msgTv = TextView(this).apply {
        text = buildString {
            append("Current: v${GitHubOtaUpdater.currentVersionName(this@showUpdateAvailableDialog)}  →  Latest: ${rel.tagName}$sizeMb\n\n")
            if (rel.notes.isNotBlank()) append(rel.notes.take(800))
        }
        setTextColor(getColor(R.color.app_text_secondary))
        textSize = 13f
    }
    val progressBar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 100
        visibility = View.GONE
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(12) }
    }
    val progressLabel = TextView(this).apply {
        visibility = View.GONE
        setTextColor(getColor(R.color.app_text_primary))
        textSize = 12f
        setPadding(0, dp(4), 0, 0)
    }
    wrap.addView(msgTv)
    wrap.addView(progressBar)
    wrap.addView(progressLabel)

    val dlg = AlertDialog.Builder(this)
        .setTitle("Update available: ${rel.title}")
        .setView(wrap)
        .setPositiveButton(if (rel.apkDownloadUrl.isNotBlank()) "Download & Install" else "Open Release", null)
        .setNeutralButton("Release Page") { _, _ -> openWebLink(rel.htmlUrl) }
        .setNegativeButton("Later", null)
        .create()

    var dlJob: kotlinx.coroutines.Job? = null
    dlg.setOnDismissListener { dlJob?.cancel() }
    dlg.setOnShowListener {
        val btn = dlg.getButton(AlertDialog.BUTTON_POSITIVE)
        btn.setOnClickListener {
            if (rel.apkDownloadUrl.isBlank()) {
                dlg.dismiss()
                openWebLink(rel.htmlUrl)
                return@setOnClickListener
            }
            if (!GitHubOtaUpdater.canInstallPackages(this)) {
                Toast.makeText(
                    this,
                    "Allow \"Install unknown apps\" for DynamoScrobble, then tap Download & Install again.",
                    Toast.LENGTH_LONG,
                ).show()
                GitHubOtaUpdater.openInstallUnknownAppsSettings(this)
                return@setOnClickListener
            }
            btn.isEnabled = false
            progressBar.visibility = View.VISIBLE
            progressLabel.visibility = View.VISIBLE
            progressLabel.text = "Downloading APK..."
            dlJob = lifecycleScope.launch {
                val dl = withContext(Dispatchers.IO) {
                    GitHubOtaUpdater.downloadApk(this@showUpdateAvailableDialog, rel.apkDownloadUrl) { pct ->
                        runOnUiThread {
                            if (dlg.isShowing && !isFinishing && !isDestroyed) {
                                progressBar.progress = pct
                                progressLabel.text = "Downloading APK... $pct%"
                            }
                        }
                    }
                }
                if (isFinishing || isDestroyed) return@launch
                dl.onSuccess { file ->
                    dlg.dismiss()
                    if (!GitHubOtaUpdater.launchApkInstaller(this@showUpdateAvailableDialog, file)) {
                        Toast.makeText(this@showUpdateAvailableDialog, "Could not launch installer", Toast.LENGTH_SHORT).show()
                    }
                }.onFailure { err ->
                    btn.isEnabled = true
                    progressLabel.text = "Download failed: ${err.message}"
                }
            }
        }
    }
    dlg.show()
}

internal fun SettingsActivity.showActivityLogSheet() {
    val dialog = BottomSheetDialog(this)
    val view = layoutInflater.inflate(R.layout.sheet_activity_log, null)
    val tvLogs = view.findViewById<TextView>(R.id.tv_sheet_logs)
    val btnCopy = view.findViewById<MaterialButton>(R.id.btn_copy_logs)

    activeLogSheetTextView = tvLogs
    val logs = ServiceStatusStore.state.value.recentLogs
    tvLogs.text = if (logs.isEmpty()) getString(R.string.ui_no_activity_yet) else logs.joinToString("\n")
    btnCopy.setOnClickListener {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("DynamoScrobble Logs", tvLogs.text))
        Toast.makeText(this, getString(R.string.ui_activity_logs_copied), Toast.LENGTH_SHORT).show()
    }
    dialog.setOnDismissListener { activeLogSheetTextView = null }
    dialog.setContentView(view)
    dialog.show()
}

internal fun SettingsActivity.showAboutSheet() {
    val dialog = BottomSheetDialog(this)
    val root = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(18), dp(20), dp(24))
        setBackgroundColor(getColor(R.color.app_card))
    }
    val ver = GitHubOtaUpdater.currentVersionName(this)
    root.addView(TextView(this).apply {
        text = getString(R.string.about_title)
        setTextColor(getColor(R.color.app_text_primary))
        textSize = 20f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
    })
    root.addView(TextView(this).apply {
        text = "v$ver • Listen deeper, discover further."
        setTextColor(currentAccentColor())
        textSize = 13f
        setPadding(0, dp(2), 0, dp(10))
    })
    root.addView(TextView(this).apply {
        text = getString(R.string.credits_b_app)
        setTextColor(getColor(R.color.app_text_secondary))
        textSize = 13f
        setLineSpacing(dp(2).toFloat(), 1f)
        setPadding(0, 0, 0, dp(14))
    })
    root.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
        text = getString(R.string.privacy_policy_title)
        minHeight = dp(48); minimumHeight = dp(48)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        }
        setOnClickListener { showPrivacyPolicySheet() }
    })
    root.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
        text = getString(R.string.credits_title)
        minHeight = dp(48); minimumHeight = dp(48)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        }
        setOnClickListener { showCreditsSheet() }
    })
    root.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
        text = getString(R.string.credits_open_source)
        minHeight = dp(48); minimumHeight = dp(48)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        setOnClickListener { openWebLink(AppMeta.REPO_URL) }
    })
    showScrollableSheet(dialog, root)
}

internal fun SettingsActivity.showPrivacyPolicySheet() {
    val dialog = BottomSheetDialog(this)
    val root = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(18), dp(20), dp(24))
        setBackgroundColor(getColor(R.color.app_card))
    }
    root.addView(TextView(this).apply {
        text = getString(R.string.privacy_policy_title)
        setTextColor(getColor(R.color.app_text_primary))
        textSize = 20f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        setPadding(0, 0, 0, dp(10))
    })
    root.addView(TextView(this).apply {
        text = getString(R.string.privacy_policy_body)
        setTextColor(getColor(R.color.app_text_secondary))
        textSize = 13.5f
        setLineSpacing(dp(2).toFloat(), 1f)
        setPadding(0, 0, 0, dp(14))
    })
    root.addView(MaterialButton(this).apply {
        text = getString(R.string.ui_ok)
        minHeight = dp(48); minimumHeight = dp(48)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        setOnClickListener { dialog.dismiss() }
    })
    showScrollableSheet(dialog, root)
}

internal fun SettingsActivity.requestIgnoreBatteryOptimization() {
    if (isIgnoringBatteryOptimizations()) {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.ui_battery_optimization))
            .setMessage(getString(R.string.ui_background_battery_usage_is_al))
            .setPositiveButton(getString(R.string.ui_ok), null)
            .show()
    } else {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
            )
        }
    }
}
