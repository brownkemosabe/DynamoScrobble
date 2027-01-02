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
import android.view.inputmethod.EditorInfo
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
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import io.github.brownkemosabe.dynamoscrobble.SettingsActivity.SettingsFragment

// Extension functions of SettingsActivity (split out of the original 2.4k-line class).
// Overflow menu, accent picker, connect sheets (ListenBrainz token, Last.fm, Discogs), How to Use, activity log, battery prompt.
// Members they use are `internal` in SettingsActivity.kt.

internal fun SettingsActivity.accentDisplayName(key: String): String = Accents.of(key).label

internal fun SettingsActivity.showAccentThemeSheet() {
    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    val current = Accents.all.indexOf(Accents.of(prefs.getString("accent_theme", "amber")))
    showChoice(getString(R.string.ui_amoled_accent_theme), Accents.all.map { swatch(it) }, current) { idx ->
        prefs.edit().putString("accent_theme", Accents.all[idx].key).apply()
        recreate()
    }
}

/** Both tones as dots before the name. They are pictures, so a screen reader says only the name. */
private fun SettingsActivity.swatch(a: Accent): CharSequence {
    val size = dp(16)
    val dots = android.graphics.drawable.LayerDrawable(arrayOf(a.main, a.fresh).map { c ->
        android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(c); setSize(size, size) }
    }.toTypedArray()).apply { setLayerInset(0, 0, 0, dp(20), 0); setLayerInset(1, dp(20), 0, 0, 0); setBounds(0, 0, dp(36), size) }
    return android.text.SpannableString("  " + a.label).apply {
        setSpan(android.text.style.ImageSpan(dots, android.text.style.ImageSpan.ALIGN_CENTER), 0, 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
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
        "glass_pill" to "Liquid Glass Pill (Soft sheen)",
        "classic" to "Classic Docked (Full-width)",
    )
    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    val current = options.indexOfFirst { it.first == prefs.getString("nav_bar_style", "classic") }
    showChoice("Navigation bar style", options.map { it.second }, current) { idx ->
        prefs.edit().putString("nav_bar_style", options[idx].first).apply()
        applyNavigationBarStyle()
        (supportFragmentManager.findFragmentById(R.id.settings) as? SettingsFragment)?.refreshDynamicSummaries()
    }
}

internal fun SettingsActivity.showGlassFrostSheet() {
    val options = listOf(
        "subtle" to "Subtle (Darker)",
        "balanced" to "Balanced (Recommended)",
        "frosted" to "Frosted (Higher contrast sheen)",
    )
    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    val current = options.indexOfFirst { it.first == prefs.getString("nav_glass_frost", "balanced") }
    showChoice("Glass frost intensity", options.map { it.second }, current) { idx ->
        prefs.edit().putString("nav_glass_frost", options[idx].first).apply()
        applyNavigationBarStyle()
        (supportFragmentManager.findFragmentById(R.id.settings) as? SettingsFragment)?.refreshDynamicSummaries()
    }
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

    dialog.showExpanded()
}

internal fun SettingsActivity.showHowToUseSheet() {
    val dialog = BottomSheetDialog(this)
    val view = layoutInflater.inflate(R.layout.sheet_how_to_use, null)
    view.findViewById<MaterialButton>(R.id.btn_howto_lb_token)?.setOnClickListener {
        dialog.dismiss(); pillAccount.post { showListenBrainzAccount() }
    }
    view.findViewById<MaterialButton>(R.id.btn_howto_access)?.setOnClickListener { openNotificationAccessWithDisclosure() }
    view.findViewById<MaterialButton>(R.id.btn_howto_players)?.setOnClickListener { dialog.dismiss(); pillAccount.postDelayed({ showMusicPlayers() }, 360L) }
    view.findViewById<MaterialButton>(R.id.btn_howto_tour)?.setOnClickListener { dialog.dismiss(); launchGuidedWalkthrough(fromSandbox = true) }
    view.findViewById<MaterialButton>(R.id.btn_howto_lb_services)?.setOnClickListener {
        openWebLink("https://listenbrainz.org/settings/music-services/details/")
    }
    view.findViewById<MaterialButton>(R.id.btn_close_guide).setOnClickListener { dialog.dismiss() }
    dialog.setContentView(view)
    dialog.showExpanded()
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
    val headTv = TextView(this).apply {
        text = getString(
            R.string.update_available_line,
            GitHubOtaUpdater.currentVersionName(this@showUpdateAvailableDialog),
            rel.tagName,
            sizeMb,
        )
        setTextColor(getColor(R.color.app_text_secondary))
        textSize = 14f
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
    wrap.addView(headTv)
    wrap.addView(buildUpdateNotesView(parseUpdateNotes(rel.notes)))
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

// ---- What's New / Bug Fixes ---------------------------------------------------------------

internal data class UpdateNotes(val whatsNew: List<String>, val bugFixes: List<String>)

/** Release notes for the version that is installed now. Kept in step with AppMeta.VERSION_NAME. */
internal object BundledUpdateNotes {
    val whatsNew = listOf(
        "Recommended Artists fills up with artists you have never heard, however long your history is.",
        "Genre Drift and the radios follow where genres really come from. Each card says why, such as \"Nu Jazz draws on Jazz and Soul\".",
        "More radios: what you play now and what is next door, in two rows, and Bandcamp pages for your own top genres.",
        "Covers and artist photos are found by ID, so far fewer are missing or wrong.",
        "Genres are learned for your whole history, not only for your top artists.",
        "Add a player from Android's own list. Renamed and modified players are recognised by name.",
        "A clearer start: a tour with arrows, a step for notification access, help when Android greys it out, and a new How to Use.",
        "Now says when detection is not connected, and plays made offline are sent without opening the app.",
    )
    val bugFixes = listOf(
        "A song paused for a while after it was recorded is no longer counted twice.",
        "Songs under two minutes on repeat count every time, as on other scrobblers.",
        "Plays are kept when the phone's clock is wrong or a server gives an odd answer.",
        "Only the player controls of your music apps are read. Android 12 and later never hands over messages.",
        "A slow service no longer removes a row from Discover, and the page stays where you scrolled.",
        "Top songs show the record you usually play them from.",
        "Hidden picks stay hidden in radios and Find Similar.",
        "Streaming and radio apps are together in Settings, and the tabs are evenly spaced.",
    )
}

/**
 * Reads a GitHub release body into two sections. Accepts markdown headings, bold labels and
 * plain lines; anything before the first section becomes What's New (the old one-paragraph notes).
 */
internal fun parseUpdateNotes(body: String): UpdateNotes {
    val whatsNew = mutableListOf<String>()
    val bugFixes = mutableListOf<String>()
    var section = 0
    for (raw in body.lineSequence()) {
        val line = raw.trim()
        if (line.isEmpty()) continue
        val isBullet = line.startsWith("- ") || line.startsWith("* ") || line.startsWith("• ")
        if (!isBullet) {
            val head = line.trim('#', '*', ' ', ':').lowercase(Locale.US)
            when {
                head.startsWith("what") && head.contains("new") -> { section = 1; continue }
                head.startsWith("bug") || head == "fixes" || head.startsWith("fix") -> { section = 2; continue }
                // Any other markdown heading is a release title, not a note.
                line.startsWith("#") -> continue
            }
        }
        val text = line.removePrefix("- ").removePrefix("* ").removePrefix("• ").trim()
        if (text.isEmpty()) continue
        when (section) {
            1 -> whatsNew.add(text)
            2 -> bugFixes.add(text)
            else -> whatsNew.add(text)
        }
    }
    return UpdateNotes(whatsNew, bugFixes)
}

/** Scrollable, readable notes instead of one truncated paragraph. */
internal fun SettingsActivity.buildUpdateNotesView(notes: UpdateNotes): View {
    val col = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(10), 0, dp(4))
    }
    fun section(title: String, lines: List<String>) {
        if (lines.isEmpty()) return
        col.addView(TextView(this).apply {
            text = title
            setTextColor(currentAccentColor())
            textSize = 14f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(8), 0, dp(4))
        })
        lines.forEach { line ->
            col.addView(TextView(this).apply {
                text = android.text.SpannableString(line).apply {
                    setSpan(android.text.style.BulletSpan(dp(10), currentAccentColor()), 0, length, android.text.Spanned.SPAN_INCLUSIVE_EXCLUSIVE)
                }
                setTextColor(getColor(R.color.app_text_primary))
                textSize = 14f
                setLineSpacing(dp(2).toFloat(), 1f)
                setPadding(0, dp(4), 0, dp(4))
            })
        }
    }
    section(getString(R.string.notes_whats_new), notes.whatsNew)
    section(getString(R.string.notes_bug_fixes), notes.bugFixes)
    if (notes.whatsNew.isEmpty() && notes.bugFixes.isEmpty()) {
        col.addView(TextView(this).apply {
            text = getString(R.string.notes_none)
            setTextColor(getColor(R.color.app_text_secondary))
            textSize = 14f
        })
    }
    val rows = notes.whatsNew.size + notes.bugFixes.size
    return NestedScrollView(this).apply {
        isFillViewport = false
        addView(col)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            if (rows > 8) dp(300) else LinearLayout.LayoutParams.WRAP_CONTENT,
        )
    }
}

/** One-time What's New after an upgrade, or the reopen row. Only a launch dialog writes the marker. */
internal fun SettingsActivity.showUpdateNotesDialog(writeMarkerOnDismiss: Boolean) {
    if (updateNotesShowing) return
    updateNotesShowing = true
    val dlg = AlertDialog.Builder(this)
        .setTitle(getString(R.string.whats_new_title, AppMeta.VERSION_NAME))
        .setView(buildUpdateNotesView(UpdateNotes(BundledUpdateNotes.whatsNew, BundledUpdateNotes.bugFixes)).apply { setPadding(dp(24), 0, dp(24), 0) })
        .setPositiveButton(getString(R.string.ui_ok), null)
        .create()
    dlg.setOnDismissListener {
        updateNotesShowing = false
        if (writeMarkerOnDismiss) {
            PreferenceManager.getDefaultSharedPreferences(this)
                .edit().putString(UpdateNotesPolicy.KEY_LAST_SEEN_VERSION, AppMeta.VERSION_NAME).apply()
        }
    }
    dlg.window?.setBackgroundDrawable(android.graphics.drawable.InsetDrawable(android.graphics.drawable.GradientDrawable().apply {
        setColor(getColor(R.color.app_card)); cornerRadius = dp(20).toFloat()
    }, dp(20)))
    dlg.show()
}

internal enum class UpdateNotesAction { SHOW, NONE }

/**
 * Explicit states: a known marker equal to this version means nothing to show; a known older
 * marker, a missing marker or a corrupt one all mean an upgrade.
 */
internal object UpdateNotesPolicy {
    const val KEY_LAST_SEEN_VERSION = "last_seen_version"
    private val VERSION = Regex("^\\d+\\.\\d+(\\.\\d+)?$")

    fun isKnown(marker: String?): Boolean = marker != null && VERSION.matches(marker.trim())

    fun decide(marker: String?, current: String): UpdateNotesAction = when {
        isKnown(marker) && marker!!.trim() == current -> UpdateNotesAction.NONE
        else -> UpdateNotesAction.SHOW
    }

    /** A fresh install seeds the marker when onboarding is dismissed; a replay never does. */
    fun shouldSeedOnOnboardingDismiss(fromReplay: Boolean, marker: String?): Boolean =
        !fromReplay && !isKnown(marker)
}

// ---- JSPF export confirmation --------------------------------------------------------------

internal fun SettingsActivity.showJspfExportConfirmation(export: JspfExport, onConfirm: () -> Unit) {
    val body = if (export.omitted > 0) {
        getString(R.string.jspf_confirm_partial, export.included, export.included + export.omitted, export.omitted)
    } else {
        getString(R.string.jspf_confirm_all, export.included)
    }
    AlertDialog.Builder(this)
        .setTitle(getString(R.string.jspf_confirm_title))
        .setMessage(body)
        .setPositiveButton(getString(R.string.jspf_confirm_action)) { _, _ -> onConfirm() }
        .setNegativeButton(getString(R.string.ui_cancel), null)
        .show()
}

// ---- Backup and restore passphrase sheets -------------------------------------------------

private fun SettingsActivity.passphraseField(hint: String): Pair<TextInputLayout, TextInputEditText> {
    val layout = TextInputLayout(this).apply {
        this.hint = hint
        boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
        setPadding(0, dp(10), 0, 0)
    }
    val field = TextInputEditText(this).apply {
        inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        setSingleLine(true)
    }
    layout.addView(field)
    return layout to field
}

internal fun SettingsActivity.showBackupExportSheet(keyCount: Int, onConfirm: (String) -> Unit) {
    val dialog = BottomSheetDialog(this)
    val root = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(16), dp(20), dp(20))
        setBackgroundColor(getColor(R.color.app_card))
    }
    root.addView(TextView(this).apply {
        text = getString(R.string.backup_export_title)
        setTextColor(getColor(R.color.app_text_primary))
        textSize = 20f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
    })
    root.addView(TextView(this).apply {
        text = getString(R.string.backup_export_body, keyCount)
        setTextColor(getColor(R.color.app_text_secondary))
        textSize = 14f
        setPadding(0, dp(4), 0, dp(8))
    })
    val (til1, et1) = passphraseField(getString(R.string.backup_passphrase_hint))
    val (til2, et2) = passphraseField(getString(R.string.backup_passphrase_repeat_hint))
    val error = TextView(this).apply {
        setTextColor(getColor(R.color.app_warn_fg))
        textSize = 12f
        visibility = View.GONE
    }
    root.addView(til1)
    root.addView(til2)
    root.addView(error)
    root.addView(MaterialButton(this).apply {
        text = getString(R.string.backup_create_action)
        minHeight = dp(48); minimumHeight = dp(48)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) }
        setOnClickListener {
            val p1 = et1.text?.toString().orEmpty()
            val p2 = et2.text?.toString().orEmpty()
            when {
                p1.length < SettingsBackupManager.MIN_PASSPHRASE_LENGTH -> { error.text = getString(R.string.backup_passphrase_too_short); error.visibility = View.VISIBLE }
                p1 != p2 -> { error.text = getString(R.string.backup_passphrase_mismatch); error.visibility = View.VISIBLE }
                else -> {
                    et1.setText(""); et2.setText("")
                    dialog.dismiss()
                    onConfirm(p1)
                }
            }
        }
    })
    root.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
        text = getString(R.string.ui_cancel)
        minHeight = dp(48); minimumHeight = dp(48)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) }
        setOnClickListener { dialog.dismiss() }
    })
    showScrollableSheet(dialog, root)
}

internal fun SettingsActivity.showBackupImportPassphraseSheet(onConfirm: (String) -> Unit) {
    val dialog = BottomSheetDialog(this)
    val root = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(16), dp(20), dp(20))
        setBackgroundColor(getColor(R.color.app_card))
    }
    root.addView(TextView(this).apply {
        text = getString(R.string.backup_import_title)
        setTextColor(getColor(R.color.app_text_primary))
        textSize = 20f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
    })
    root.addView(TextView(this).apply {
        text = getString(R.string.backup_import_body)
        setTextColor(getColor(R.color.app_text_secondary))
        textSize = 14f
        setPadding(0, dp(4), 0, dp(8))
    })
    val (til, et) = passphraseField(getString(R.string.backup_passphrase_hint))
    root.addView(til)
    root.addView(MaterialButton(this).apply {
        text = getString(R.string.backup_unlock_action)
        minHeight = dp(48); minimumHeight = dp(48)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) }
        setOnClickListener {
            val p = et.text?.toString().orEmpty()
            if (p.isBlank()) return@setOnClickListener
            et.setText("")
            dialog.dismiss()
            onConfirm(p)
        }
    })
    root.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
        text = getString(R.string.ui_cancel)
        minHeight = dp(48); minimumHeight = dp(48)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) }
        setOnClickListener { dialog.dismiss() }
    })
    showScrollableSheet(dialog, root)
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
    dialog.showExpanded()
}

internal fun SettingsActivity.showAboutSheet() {
    val dialog = BottomSheetDialog(this)
    val accent = currentAccentColor()
    val cardAlt = getColor(R.color.app_card_alt)
    val stroke = getColor(R.color.app_stroke)
    val textPrimary = getColor(R.color.app_text_primary)
    val textSecondary = getColor(R.color.app_text_secondary)

    fun roundedCard(fill: Int, strokeColor: Int = stroke, radiusDp: Int = 14) = android.graphics.drawable.GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radiusDp).toFloat()
        if (strokeColor != 0) setStroke(dp(1), strokeColor)
    }

    val root = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(20), dp(20), dp(26))
        setBackgroundColor(getColor(R.color.app_card))
    }

    // Header: app badge, title, tagline, version pill
    val ver = GitHubOtaUpdater.currentVersionName(this)
    val header = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = android.view.Gravity.CENTER_VERTICAL
        setPadding(0, 0, 0, dp(14))
    }
    header.addView(android.widget.ImageView(this).apply {
        setImageResource(R.mipmap.ic_launcher)
        scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
        clipToOutline = true
        background = roundedCard(cardAlt, 0, 14)
        layoutParams = LinearLayout.LayoutParams(dp(52), dp(52)).apply { marginEnd = dp(14) }
    })
    val titleCol = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
    }
    titleCol.addView(TextView(this).apply {
        text = getString(R.string.about_title).removePrefix("About ").ifBlank { "DynamoScrobble" }
        setTextColor(textPrimary)
        textSize = 20f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
    })
    titleCol.addView(TextView(this).apply {
        text = "Listen Deeper, Discover Further"
        setTextColor(textSecondary)
        textSize = 13f
        setPadding(0, dp(1), 0, dp(6))
    })
    titleCol.addView(TextView(this).apply {
        text = "v$ver \u2022 Beta \u2022 GPL-3.0"
        setTextColor(accent)
        textSize = 11.5f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        background = roundedCard(cardAlt, 0, 999)
        setPadding(dp(10), dp(3), dp(10), dp(3))
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
    })
    header.addView(titleCol)
    root.addView(header)

    // Purpose card (keeps the owner's own voice intact)
    root.addView(TextView(this).apply {
        text = CreditsData.PURPOSE
        setTextColor(textPrimary)
        textSize = 14f
        setLineSpacing(dp(2).toFloat(), 1.15f)
        background = roundedCard(cardAlt, stroke, 14)
        setPadding(dp(16), dp(14), dp(16), dp(14))
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(16)
        }
    })

    // Grouped links card
    val outValue = android.util.TypedValue()
    theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
    fun insetDivider() = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
            marginStart = dp(16); marginEnd = dp(16)
        }
        setBackgroundColor(stroke)
    }
    /** One tappable row, at least 52dp tall: label on the left, subtle hint and chevron/external icon on the right. */
    fun row(label: String, hint: String, external: Boolean = false, onClick: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = android.view.Gravity.CENTER_VERTICAL
        minimumHeight = dp(52)
        isClickable = true
        isFocusable = true
        setBackgroundResource(outValue.resourceId)
        setPadding(dp(16), dp(4), dp(14), dp(4))
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        addView(TextView(context).apply {
            text = label
            setTextColor(textPrimary)
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (hint.isNotBlank()) {
            addView(TextView(context).apply {
                text = hint
                setTextColor(textSecondary)
                textSize = 12.5f
                setPadding(0, 0, dp(6), 0)
            })
        }
        if (external) {
            addView(android.widget.ImageView(context).apply {
                setImageResource(R.drawable.ic_open_in_new)
                imageTintList = android.content.res.ColorStateList.valueOf(textSecondary)
                layoutParams = LinearLayout.LayoutParams(dp(16), dp(16))
            })
        } else {
            addView(TextView(context).apply {
                text = "\u203A"
                setTextColor(textSecondary)
                textSize = 20f
                setPadding(dp(2), 0, dp(2), dp(2))
            })
        }
        setOnClickListener { onClick() }
    }
    val links = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = roundedCard(cardAlt, stroke, 14)
        clipToOutline = true
    }
    links.addView(row(getString(R.string.privacy_policy_title), "") { showPrivacyPolicySheet() })
    links.addView(insetDivider())
    links.addView(row(getString(R.string.credits_title), "") { showCreditsSheet() })
    links.addView(insetDivider())
    links.addView(row(getString(R.string.credits_open_source), "GitHub", external = true) { openWebLink(AppMeta.REPO_URL) })
    links.addView(insetDivider())
    links.addView(row("Release notes", "GitHub", external = true) { openWebLink(CreditsData.RELEASES_URL) })
    links.addView(insetDivider())
    links.addView(row("Licence", "GPL-3.0", external = true) { openWebLink(CreditsData.LICENCE_URL) })
    root.addView(links)

    root.addView(TextView(this).apply {
        text = CreditsData.MADE_BY
        setTextColor(textSecondary)
        textSize = 12f
        setLineSpacing(dp(1).toFloat(), 1.2f)
        setPadding(dp(4), dp(14), dp(4), 0)
    })
    showScrollableSheet(dialog, root)
}

internal fun SettingsActivity.showPrivacyPolicySheet() {
    val dialog = BottomSheetDialog(this)
    val root = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(20), dp(20), dp(24))
        setBackgroundColor(getColor(R.color.app_card))
    }
    root.addView(TextView(this).apply {
        text = getString(R.string.privacy_policy_title)
        setTextColor(getColor(R.color.app_text_primary))
        textSize = 20f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        setPadding(0, 0, 0, dp(4))
    })
    root.addView(TextView(this).apply {
        text = "On-device first \u2022 No ads \u2022 No tracking"
        setTextColor(currentAccentColor())
        textSize = 12.5f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        setPadding(0, 0, 0, dp(12))
    })
    root.addView(TextView(this).apply {
        text = getString(R.string.privacy_policy_body)
        setTextColor(getColor(R.color.app_text_secondary))
        textSize = 13.5f
        setLineSpacing(dp(2).toFloat(), 1.22f)
        background = android.graphics.drawable.GradientDrawable().apply {
            setColor(getColor(R.color.app_card_alt))
            cornerRadius = dp(14).toFloat()
            setStroke(dp(1), getColor(R.color.app_stroke))
        }
        setPadding(dp(16), dp(14), dp(16), dp(14))
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(16)
        }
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
