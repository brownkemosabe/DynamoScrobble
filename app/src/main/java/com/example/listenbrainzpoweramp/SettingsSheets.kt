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

internal fun SettingsActivity.showMoreMenu(anchor: View) {
    val popup = android.widget.PopupMenu(this, anchor)
    val menu = popup.menu
    menu.add(0, 1, 0, "Import Spotify History")
    menu.add(0, 2, 1, "Import Apple Music History")
    menu.add(0, 3, 2, "Sync Full Listening History")
    menu.add(0, 4, 3, "Appearance & Accent Color")
    menu.add(0, 5, 4, "Playback & Sync Activity")
    menu.add(0, 6, 5, "Default music app: ${defaultStreamerLabel()}")
    menu.add(0, 7, 6, "How to Use")
    popup.setOnMenuItemClickListener { item ->
        when (item.itemId) {
            1 -> launchSpotifyZipPicker()
            2 -> appleMusicPicker.launch(arrayOf("text/csv", "text/comma-separated-values", "application/zip", "*/*"))
            3 -> runFullBackfillSync()
            4 -> showAccentThemeSheet()
            5 -> showActivityLogSheet()
            6 -> showDefaultStreamerPicker()
            7 -> showHowToUseSheet()
        }
        true
    }
    popup.show()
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
    view.findViewById<MaterialButton>(R.id.btn_close_guide).setOnClickListener { dialog.dismiss() }
    dialog.setContentView(view)
    dialog.show()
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
