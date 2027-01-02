package io.github.brownkemosabe.dynamoscrobble

import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.view.View
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import io.github.brownkemosabe.dynamoscrobble.OnboardingLogic.PasteAction
import io.github.brownkemosabe.dynamoscrobble.OnboardingLogic.Service
import io.github.brownkemosabe.dynamoscrobble.OnboardingLogic.VerifyKind
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

private const val LB_HOME_URL = "https://listenbrainz.org/"
private const val LB_TOKEN_URL = "https://listenbrainz.org/settings/"
private const val DISCOGS_DEV_URL = "https://www.discogs.com/settings/developers"
private const val VERIFY_TIMEOUT_MS = 15_000L

/** ListenBrainz connect flow: 3 numbered steps in one bottom sheet. [startStep] 3 skips straight to paste. */
/** True once ListenBrainz has refused the saved token. Being offline or a busy server does not count. */
internal fun lbTokenRejected(status: String): Boolean =
    status.contains("invalid", ignoreCase = true) || status.contains("401") || status.contains("HTTP 403")

/**
 * The account button. A saved token means the listener is connected, so it opens their own ListenBrainz page. Setup appears
 * only without a token, or when ListenBrainz has refused it.
 */
internal fun SettingsActivity.openListenBrainzAccount() {
    val token = getEffectiveLbToken()
    if (token.isBlank() || lbTokenRejected(ServiceStatusStore.state.value.tokenStatus)) { showConnectTokenSheet(); return }
    val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(this)
    fun open(user: String) { if (SheetGate.pass()) openWebLink("https://listenbrainz.org/user/" + android.net.Uri.encode(user) + "/") }
    val known = prefs.getString("verified_username", "").orEmpty().trim()
    if (known.isNotBlank()) { open(known); return }
    // A token without a stored name (restored backup, first check made offline): ask ListenBrainz whose it is.
    lifecycleScope.launch {
        val res = withContext(Dispatchers.IO) { ListenBrainzClient(java.io.File(filesDir, "love_unused")).validateToken(token) }
        if (isFinishing || isDestroyed) return@launch
        val name = res.username.orEmpty()
        if (name.isNotBlank()) { prefs.edit().putString("verified_username", name).apply(); open(name) } else openWebLink("https://listenbrainz.org/")
    }
}

/** Settings row: a connected account can be opened or changed; otherwise setup starts. */
internal fun SettingsActivity.showListenBrainzAccount() {
    if (getEffectiveLbToken().isBlank() || lbTokenRejected(ServiceStatusStore.state.value.tokenStatus)) { showConnectTokenSheet(); return }
    accountChoice("ListenBrainz", getString(R.string.account_open_lb), { openListenBrainzAccount() }, { showConnectTokenSheet(startStep = 3) })
}

internal fun SettingsActivity.showDiscogsAccount() {
    val user = androidx.preference.PreferenceManager.getDefaultSharedPreferences(this).getString("discogs_username", "").orEmpty().trim()
    if (user.isBlank() || SecurePrefs.getSecret(this, "discogs_token").isBlank()) { showConnectDiscogsSheet(); return }
    accountChoice("Discogs", getString(R.string.account_open_discogs), { openWebLink("https://www.discogs.com/user/" + android.net.Uri.encode(user)) }, { showConnectDiscogsSheet() })
}

private fun SettingsActivity.accountChoice(title: String, openLabel: String, open: () -> Unit, change: () -> Unit) {
    com.google.android.material.dialog.MaterialAlertDialogBuilder(this).setTitle(title)
        .setItems(arrayOf(openLabel, getString(R.string.account_change_token))) { _, which -> pillAccount.post { if (which == 0) open() else change() } }
        .setNegativeButton(android.R.string.cancel, null).show()
}

internal fun SettingsActivity.showConnectTokenSheet(startStep: Int = 1, autoOpen: Boolean = false, onClosed: () -> Unit = {}) {
    OnboardingSheet(this, Service.LISTENBRAINZ, startStep, autoOpen, onClosed).show()
}

/** Discogs connect flow (optional): same 3-step sheet. */
internal fun SettingsActivity.showConnectDiscogsSheet(startStep: Int = 1, autoOpen: Boolean = false, onClosed: () -> Unit = {}) {
    OnboardingSheet(this, Service.DISCOGS, startStep, autoOpen, onClosed).show()
}

private class OnboardingSheet(
    private val act: SettingsActivity,
    private val service: Service,
    startStep: Int,
    private val autoOpen: Boolean,
    private val onClosed: () -> Unit,
) {
    private enum class Tone { NONE, INFO, OK, WARN }

    private val isLb = service == Service.LISTENBRAINZ
    private val prefs = PreferenceManager.getDefaultSharedPreferences(act)
    private val flow = OnboardingFlow(3, startStep)
    private val dialog = BottomSheetDialog(act)
    private val view: View = act.layoutInflater.inflate(R.layout.sheet_onboarding_steps, null)

    private val tvStep = view.findViewById<TextView>(R.id.tv_ob_step)
    private val progress = view.findViewById<LinearProgressIndicator>(R.id.progress_ob)
    private val tvTitle = view.findViewById<TextView>(R.id.tv_ob_title)
    private val tvBody = view.findViewById<TextView>(R.id.tv_ob_body)
    private val tvBenefits = view.findViewById<TextView>(R.id.tv_ob_benefits)
    private val tvClip = view.findViewById<TextView>(R.id.tv_ob_clip_hint)
    private val til = view.findViewById<TextInputLayout>(R.id.til_ob_token)
    private val et = view.findViewById<TextInputEditText>(R.id.et_ob_token)
    private val tvStatus = view.findViewById<TextView>(R.id.tv_ob_status)
    private val btnPrimary = view.findViewById<MaterialButton>(R.id.btn_ob_primary)
    private val btnBack = view.findViewById<MaterialButton>(R.id.btn_ob_back)
    private val btnSecondary = view.findViewById<MaterialButton>(R.id.btn_ob_secondary)

    private var busy = false
    private var connected = false
    private var failure: VerifyKind? = null
    private var verifyJob: Job? = null
    private var clipToken: String? = null
    private var lifecycleObserver: DefaultLifecycleObserver? = null

    private fun str(@StringRes id: Int, vararg a: Any) = act.getString(id, *a)

    private fun urlForStep(step: Int): String? = when {
        isLb && step == 1 -> LB_HOME_URL
        isLb && step == 2 -> LB_TOKEN_URL
        !isLb && step == 2 -> DISCOGS_DEV_URL
        else -> null
    }

    fun show() {
        til.hint = str(R.string.ob_token_hint)
        et.doAfterTextChanged { if (!busy && !connected) { renderButtons() } }
        btnBack.setOnClickListener { if (!busy && flow.back()) { clearStatus(); failure = null; render() } }
        btnPrimary.setOnClickListener { onPrimary() }
        btnSecondary.setOnClickListener { onSecondary() }

        dialog.setOnDismissListener {
            verifyJob?.cancel()
            lifecycleObserver?.let { act.lifecycle.removeObserver(it) }
            onClosed()
        }
        val obs = object : DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) {
                // Clipboard reads only work once the window has focus again.
                view.postDelayed({ onReturnedToApp() }, 400)
            }
        }
        lifecycleObserver = obs
        act.lifecycle.addObserver(obs)

        render()
        act.showScrollableSheet(dialog, view)
        if (autoOpen && urlForStep(flow.step) != null) openStepPage()
        view.postDelayed({ refreshClipboardHint() }, 250)
    }

    // ---- rendering -------------------------------------------------------------------------

    private fun render() {
        val s = flow.step
        tvStep.text = str(R.string.ob_step_of, s, flow.total)
        progress.setProgressCompat(s, true)
        tvTitle.setText(
            when (s) {
                1 -> if (isLb) R.string.ob_lb_title_1 else R.string.ob_dc_title_1
                2 -> if (isLb) R.string.ob_lb_title_2 else R.string.ob_dc_title_2
                else -> if (isLb) R.string.ob_lb_title_3 else R.string.ob_dc_title_3
            }
        )
        tvBody.setText(
            when (s) {
                1 -> if (isLb) R.string.ob_lb_body_1 else R.string.ob_dc_body_1
                2 -> if (isLb) R.string.ob_lb_body_2 else R.string.ob_dc_body_2
                else -> if (isLb) R.string.ob_lb_body_3 else R.string.ob_dc_body_3
            }
        )
        tvBenefits.visibility = if (!isLb && s == 1) View.VISIBLE else View.GONE
        if (!isLb && s == 1) tvBenefits.setText(R.string.ob_dc_benefits)
        til.visibility = if (s == 3 && !connected) View.VISIBLE else View.GONE
        if (s != 3) tvClip.visibility = View.GONE
        renderButtons()
        if (s == 3) refreshClipboardHint()
    }

    private fun renderButtons() {
        val s = flow.step
        val opened = flow.hasOpened()
        et.isEnabled = !busy && !connected
        btnPrimary.isEnabled = !busy
        btnBack.visibility = if (s > 1 && !busy && !connected) View.VISIBLE else View.INVISIBLE
        var secondary: Int? = null
        val primary: Int = when {
            connected -> R.string.ob_done
            s == 3 -> when {
                failure != null -> R.string.ob_try_again
                busy -> R.string.ob_checking
                else -> when (OnboardingLogic.pasteAction(service, et.text?.toString().orEmpty(), clipToken.orEmpty())) {
                    PasteAction.VERIFY_FIELD -> R.string.ob_check_token
                    PasteAction.USE_CLIPBOARD -> R.string.ob_use_copied
                    PasteAction.READ_CLIPBOARD -> R.string.ob_paste_token
                }
            }
            isLb && s == 1 -> {
                secondary = if (opened) R.string.ob_lb_open_site_again else R.string.ob_have_token
                if (opened) R.string.ob_lb_next_copy else R.string.ob_lb_open_site
            }
            isLb && s == 2 -> {
                secondary = if (opened) R.string.ob_lb_open_token_again else R.string.ob_have_token
                if (opened) R.string.ob_next_paste else R.string.ob_lb_open_token
            }
            !isLb && s == 1 -> {
                secondary = R.string.ob_not_now
                R.string.ob_dc_next_get
            }
            else -> {
                secondary = if (opened) R.string.ob_dc_open_again else R.string.ob_have_token
                if (opened) R.string.ob_next_paste else R.string.ob_dc_open
            }
        }
        if (s == 3 && !connected && failure == VerifyKind.NETWORK && isLb && !busy) {
            secondary = R.string.ob_lb_save_unchecked
        }
        btnPrimary.setText(primary)
        if (secondary != null && !busy) {
            btnSecondary.visibility = View.VISIBLE
            btnSecondary.setText(secondary)
        } else {
            btnSecondary.visibility = View.INVISIBLE
        }
    }

    private fun setStatus(tone: Tone, text: String) {
        if (tone == Tone.NONE) { clearStatus(); return }
        tvStatus.visibility = View.VISIBLE
        tvStatus.text = text
        val (color, icon) = when (tone) {
            Tone.OK -> R.color.app_ok_fg to R.drawable.ic_check_circle
            Tone.WARN -> R.color.app_warn_fg to R.drawable.ic_warning
            else -> R.color.app_text_secondary to 0
        }
        val c = ContextCompat.getColor(act, color)
        tvStatus.setTextColor(c)
        tvStatus.setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0)
        tvStatus.compoundDrawableTintList = ColorStateList.valueOf(c)
    }

    private fun clearStatus() {
        tvStatus.visibility = View.GONE
        tvStatus.text = ""
    }

    // ---- clipboard -------------------------------------------------------------------------

    private fun readClipboard(): String = runCatching {
        val cm = act.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.primaryClip?.getItemAt(0)?.coerceToText(act)?.toString().orEmpty()
    }.getOrDefault("")

    /** On step 3 with an empty field, a token-shaped clipboard becomes a one-tap "Use copied token". */
    private fun refreshClipboardHint() {
        if (flow.step != 3 || busy || connected || failure != null) return
        if (et.text?.toString().orEmpty().isNotBlank()) { tvClip.visibility = View.GONE; return }
        val clip = readClipboard()
        if (OnboardingLogic.looksLikeToken(service, clip)) {
            clipToken = OnboardingLogic.cleanToken(clip)
            tvClip.visibility = View.VISIBLE
            tvClip.text = str(R.string.ob_clip_found, OnboardingLogic.maskToken(clipToken!!))
        } else {
            clipToken = null
            tvClip.visibility = View.GONE
        }
        renderButtons()
    }

    /** Back from the browser: a copied token jumps straight to step 3. */
    private fun onReturnedToApp() {
        if (!dialog.isShowing || busy || connected) return
        val s = flow.step
        if (s == 3) { refreshClipboardHint(); return }
        if (s == 1 && !isLb) return
        if (!flow.hasOpened() && s != 2) return
        val clip = readClipboard()
        if (OnboardingLogic.looksLikeToken(service, clip)) {
            clearStatus()
            flow.goTo(3)
            render()
        }
    }

    // ---- actions ---------------------------------------------------------------------------

    private fun openStepPage() {
        val url = urlForStep(flow.step) ?: return
        if (act.openWebLink(url)) {
            flow.markOpened()
            clearStatus()
        } else {
            setStatus(Tone.WARN, str(R.string.ob_no_browser))
        }
        renderButtons()
    }

    private fun onPrimary() {
        val s = flow.step
        when {
            connected -> dialog.dismiss()
            s == 3 -> onPastePrimary()
            urlForStep(s) != null && !flow.hasOpened() -> openStepPage()
            else -> { flow.next(); clearStatus(); render() }
        }
    }

    private fun onSecondary() {
        val s = flow.step
        when {
            s == 3 && failure == VerifyKind.NETWORK && isLb -> saveWithoutChecking()
            !isLb && s == 1 -> {
                prefs.edit().putBoolean(DISCOGS_BANNER_DISMISSED, true).apply()
                act.maybeShowDiscogsBanner()
                dialog.dismiss()
            }
            s <= 2 && flow.hasOpened() -> openStepPage()
            s <= 2 -> { flow.goTo(3); clearStatus(); render() }
        }
    }

    private fun onPastePrimary() {
        if (failure != null) {
            if (failure == VerifyKind.NETWORK) {
                failure = null
                verify(OnboardingLogic.cleanToken(et.text?.toString().orEmpty()))
            } else {
                failure = null
                et.setText("")
                clearStatus()
                renderButtons()
                refreshClipboardHint()
            }
            return
        }
        val typed = et.text?.toString().orEmpty()
        val clip = readClipboard()
        when (OnboardingLogic.pasteAction(service, typed, clip)) {
            PasteAction.VERIFY_FIELD -> verify(OnboardingLogic.cleanToken(typed))
            PasteAction.USE_CLIPBOARD -> {
                val t = OnboardingLogic.cleanToken(clip)
                et.setText(t)
                verify(t)
            }
            PasteAction.READ_CLIPBOARD -> when {
                clip.isBlank() -> setStatus(Tone.WARN, str(R.string.ob_clip_empty))
                else -> setStatus(Tone.WARN, str(if (isLb) R.string.ob_lb_not_token else R.string.ob_dc_not_token))
            }
        }
    }

    private fun verify(token: String) {
        busy = true
        failure = null
        tvClip.visibility = View.GONE
        setStatus(Tone.INFO, str(R.string.ob_checking))
        renderButtons()
        verifyJob?.cancel()
        verifyJob = act.lifecycleScope.launch {
            val outcome = withTimeoutOrNull(VERIFY_TIMEOUT_MS) { withContext(Dispatchers.IO) { check(token) } }
            busy = false
            if (!dialog.isShowing) return@launch
            when {
                outcome == null -> fail(VerifyKind.NETWORK, str(R.string.ob_timeout))
                outcome.kind == VerifyKind.OK -> succeed(token, outcome.user)
                outcome.kind == VerifyKind.NETWORK -> fail(VerifyKind.NETWORK, str(R.string.ob_offline))
                else -> fail(VerifyKind.REJECTED, str(if (isLb) R.string.ob_lb_rejected else R.string.ob_dc_rejected))
            }
        }
    }

    private class Outcome(val kind: VerifyKind, val user: String)

    private suspend fun check(token: String): Outcome =
        if (isLb) {
            val r = ListenBrainzClient(File(act.filesDir, "scrobble_queue")).validateToken(token)
            Outcome(OnboardingLogic.classifyListenBrainz(r.valid, r.message), r.username.orEmpty())
        } else {
            val (ok, msg) = act.discogsClient.verifyToken(token)
            Outcome(OnboardingLogic.classifyDiscogs(ok, msg), msg.removePrefix("Connected as ").trim())
        }

    private fun fail(kind: VerifyKind, text: String) {
        failure = kind
        setStatus(Tone.WARN, text)
        renderButtons()
    }

    private fun succeed(token: String, user: String) {
        if (!persist(token, user)) {
            fail(VerifyKind.REJECTED, str(R.string.ob_save_failed))
            failure = VerifyKind.NETWORK // keep "Try again" on the same token
            renderButtons()
            return
        }
        connected = true
        failure = null
        tvClip.visibility = View.GONE
        val name = user.ifBlank { null }
        val msg = if (name != null) str(R.string.ob_connected_as, name) else str(R.string.ob_connected)
        setStatus(Tone.OK, if (isLb) msg + "\n\n" + str(R.string.ob_lb_after) else msg)
        progress.setProgressCompat(flow.total, true)
        til.visibility = View.GONE
        renderButtons()
        act.maybeShowDiscogsBanner()
    }

    /** Stores the verified token and refreshes the rest of the app. Returns false if secure storage failed. */
    private fun persist(token: String, user: String): Boolean {
        if (!StartupGate.requireReady()) return false
        if (isLb) {
            val previous = SecurePrefs.getSecret(act, "lb_token")
            if (!SecurePrefs.putSecret(act, "lb_token", token)) return false
            if (previous.isNotBlank() && previous != token) {
                // Different account: cached responses keyed to the old one must not survive.
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                    runCatching { SourceCache.get(act).clearAll() }
                }
            }
            val e = prefs.edit()
            if (user.isNotBlank()) e.putString("verified_username", user) else e.remove("verified_username")
            e.apply()
            // First sync of a new account starts now, not at the next 6-hourly run.
            if (user.isNotBlank()) BackgroundJobs.scheduleLbSyncNow(act)
            ServiceStatusStore.update { it.copy(tokenStatus = if (user.isNotBlank()) "Connected as $user" else "Token saved") }
            act.startScrobblerServiceIfNeeded()
            act.triggerVerifyAndFlush()
            act.refreshSetupChecklist()
        } else {
            if (!SecurePrefs.putSecret(act, "discogs_token", token)) return false
            prefs.edit().putString("discogs_username", user).apply()
        }
        (act.supportFragmentManager.findFragmentById(R.id.settings) as? SettingsActivity.SettingsFragment)?.refreshDynamicSummaries()
        return true
    }

    private fun saveWithoutChecking() {
        val token = OnboardingLogic.cleanToken(et.text?.toString().orEmpty())
        if (token.isEmpty() || !StartupGate.requireReady() || !SecurePrefs.putSecret(act, "lb_token", token)) {
            setStatus(Tone.WARN, str(R.string.ob_save_failed))
            return
        }
        prefs.edit().remove("verified_username").apply()
        act.startScrobblerServiceIfNeeded()
        act.refreshSetupChecklist()
        (act.supportFragmentManager.findFragmentById(R.id.settings) as? SettingsActivity.SettingsFragment)?.refreshDynamicSummaries()
        android.widget.Toast.makeText(act, str(R.string.ob_lb_saved_unchecked), android.widget.Toast.LENGTH_LONG).show()
        dialog.dismiss()
    }
}

// ---- Discover banner ---------------------------------------------------------------------

internal const val DISCOGS_BANNER_DISMISSED = "discogs_banner_dismissed"
internal const val DISCOGS_BANNER_LAST_SHOWN = "discogs_banner_last_shown"

/** Shows or hides the one-time "Add Discogs for richer picks" card at the top of Discover. */
internal fun SettingsActivity.maybeShowDiscogsBanner() {
    val card = findViewById<MaterialCardView>(R.id.card_discogs_banner) ?: return
    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    val now = System.currentTimeMillis()
    val show = OnboardingLogic.shouldShowDiscogsBanner(
        lbConnected = getEffectiveLbToken().isNotBlank(),
        discogsConnected = SecurePrefs.getSecret(this, "discogs_token").isNotBlank(),
        dismissed = prefs.getBoolean(DISCOGS_BANNER_DISMISSED, false),
        lastShownAt = prefs.getLong(DISCOGS_BANNER_LAST_SHOWN, 0L),
        now = now,
        visibleNow = discogsBannerActive,
    )
    if (show && !discogsBannerActive) prefs.edit().putLong(DISCOGS_BANNER_LAST_SHOWN, now).apply()
    discogsBannerActive = show
    card.visibility = if (show) View.VISIBLE else View.GONE
    if (show) {
        findViewById<View>(R.id.btn_discogs_banner_cta)?.setOnClickListener { showConnectDiscogsSheet(startStep = 1) }
        findViewById<View>(R.id.btn_discogs_banner_dismiss)?.setOnClickListener {
            prefs.edit().putBoolean(DISCOGS_BANNER_DISMISSED, true).apply()
            maybeShowDiscogsBanner()
        }
    }
}
