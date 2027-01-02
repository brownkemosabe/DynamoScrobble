package io.github.brownkemosabe.dynamoscrobble

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.doOnNextLayout
import androidx.preference.PreferenceManager
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView

private data class WalkthroughStep(
    val title: String,
    val body: String,
    val targetProvider: () -> View?,
    val beforeShow: (() -> Unit)? = null,
    val primaryActionLabel: String? = null,
    val primaryAction: (() -> Unit)? = null,
    val secondaryActionLabel: String? = null,
    val secondaryAction: (() -> Unit)? = null,
    /** Secondary button simply moves to the next step ("Skip for now"). */
    val secondaryAdvances: Boolean = false,
    /** Already done: the button says so instead of asking again. */
    val done: () -> Boolean = { false },
    val doneLabel: String = "",
)

internal fun SettingsActivity.launchGuidedWalkthroughIfFirstRun() {
    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    if (prefs.getBoolean("walkthrough_done_v1", false) && prefs.getBoolean("privacy_accepted_v1", false)) return
    findViewById<View>(R.id.root_container)?.post {
        if (!isFinishing && !isDestroyed) {
            launchGuidedWalkthrough(fromSandbox = false)
        }
    }
}

internal fun SettingsActivity.launchGuidedWalkthrough(fromSandbox: Boolean = false) {
    val decor = window.decorView as? ViewGroup ?: return
    decor.findViewWithTag<View>("dynamo_walkthrough_host")?.let { decor.removeView(it) }

    if (isSettingsOpen) closeSettingsPane()
    bottomNav.selectedItemId = R.id.nav_now

    val accent = currentAccentColor()
    val host = FrameLayout(this).apply {
        tag = "dynamo_walkthrough_host"
        layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        )
        isClickable = true
        isFocusable = true
    }
    androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(host) { v, insets ->
        val bars = insets.getInsets(
            androidx.core.view.WindowInsetsCompat.Type.systemBars() or androidx.core.view.WindowInsetsCompat.Type.displayCutout()
        )
        v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
        insets
    }

    val spotlight = SpotlightOverlayView(this).apply {
        setAccentColor(accent)
        layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        )
    }
    host.addView(spotlight)

    val card = MaterialCardView(this).apply {
        setCardBackgroundColor(getColor(R.color.app_card))
        strokeColor = accent
        strokeWidth = dp(1)
        radius = dp(16).toFloat()
        cardElevation = dp(12).toFloat()
        layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER,
        ).apply {
            marginStart = dp(20)
            marginEnd = dp(20)
        }
    }

    val col = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(16), dp(18), dp(16))
    }
    val stepBadge = TextView(this).apply {
        setTextColor(accent)
        textSize = 12f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
    }
    val titleTv = TextView(this).apply {
        setTextColor(getColor(R.color.app_text_primary))
        textSize = 20f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        setPadding(0, dp(4), 0, dp(6))
    }
    val bodyTv = TextView(this).apply {
        setTextColor(getColor(R.color.app_text_secondary))
        textSize = 13.5f
        setLineSpacing(dp(2).toFloat(), 1f)
        setPadding(0, 0, 0, dp(12))
    }
    val actionBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
        minHeight = dp(48); minimumHeight = dp(48)
        visibility = View.GONE
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        }
    }
    val secondaryBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
        minHeight = dp(48); minimumHeight = dp(48)
        visibility = View.GONE
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        }
    }
    val privacyCheck = android.widget.CheckBox(this).apply {
        text = getString(R.string.walkthrough_privacy_agree)
        setTextColor(getColor(R.color.app_text_primary))
        textSize = 12.5f
        visibility = View.GONE
        setPadding(dp(4), dp(4), dp(4), dp(10))
    }
    val navRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.END
    }
    val skipBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
        text = getString(R.string.walkthrough_skip)
        minHeight = dp(48); minimumHeight = dp(48)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(8)
        }
    }
    val nextBtn = MaterialButton(this).apply {
        text = getString(R.string.walkthrough_next)
        minHeight = dp(48); minimumHeight = dp(48)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
    }
    navRow.addView(skipBtn)
    navRow.addView(nextBtn)

    // The words scroll when the text is set large; Skip and Next always stay in reach below them.
    val words = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    for (v in listOf(stepBadge, titleTv, bodyTv, actionBtn, secondaryBtn, privacyCheck)) words.addView(v)
    val scroll = androidx.core.widget.NestedScrollView(this).apply { addView(words) }
    col.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
    col.addView(navRow)
    card.addView(col)
    host.addView(card)
    decor.addView(host)

    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    var privacyAccepted = prefs.getBoolean("privacy_accepted_v1", false)

    var redraw: () -> Unit = {}
    var resumeWatch: androidx.lifecycle.DefaultLifecycleObserver? = null
    fun dismissTour() {
        prefs.edit().putBoolean("walkthrough_done_v1", true).apply()
        // A fresh install seeds the update-notes marker here, so the version just installed never
        // pops up. A replay never writes it.
        if (UpdateNotesPolicy.shouldSeedOnOnboardingDismiss(fromSandbox, prefs.getString(UpdateNotesPolicy.KEY_LAST_SEEN_VERSION, null))) {
            prefs.edit().putString(UpdateNotesPolicy.KEY_LAST_SEEN_VERSION, AppMeta.VERSION_NAME).apply()
        }
        resumeWatch?.let { lifecycle.removeObserver(it) }
        decor.removeView(host)
    }

    val steps = listOfNotNull(
        WalkthroughStep(
            title = getString(R.string.walkthrough_welcome_title),
            body = getString(R.string.walkthrough_welcome_body),
            targetProvider = { null },
            beforeShow = { bottomNav.selectedItemId = R.id.nav_now },
            primaryActionLabel = getString(R.string.walkthrough_read_privacy),
            primaryAction = { showPrivacyPolicySheet() },
        ),
        WalkthroughStep(
            title = getString(R.string.walkthrough_hear_title),
            body = getString(R.string.walkthrough_hear_body),
            targetProvider = { if (cardSetup.visibility == View.VISIBLE) btnSetupListener else null },
            beforeShow = { bottomNav.selectedItemId = R.id.nav_now },
            primaryActionLabel = getString(R.string.walkthrough_hear_primary),
            primaryAction = { openNotificationAccessWithDisclosure() },
            done = { PlaybackNotificationListener.isEnabled(this) },
            doneLabel = getString(R.string.walkthrough_hear_done),
        ),
        WalkthroughStep(
            title = getString(R.string.walkthrough_player_title),
            body = getString(R.string.walkthrough_player_body),
            targetProvider = { null },
            beforeShow = { bottomNav.selectedItemId = R.id.nav_now },
            primaryActionLabel = getString(R.string.walkthrough_player_choose),
            primaryAction = { pickPlayer { redraw() } },
        ),
        WalkthroughStep(
            title = getString(R.string.ob_wt_lb_title),
            body = getString(R.string.ob_wt_lb_body),
            targetProvider = { if (cardSetup.visibility == View.VISIBLE) btnSetupToken else pillAccount },
            beforeShow = { bottomNav.selectedItemId = R.id.nav_now },
            primaryActionLabel = getString(R.string.ob_wt_lb_primary),
            primaryAction = { showConnectTokenSheet(startStep = 1, autoOpen = true) { redraw() } },
            secondaryActionLabel = getString(R.string.ob_have_token),
            secondaryAction = { showConnectTokenSheet(startStep = 3) { redraw() } },
            done = { getEffectiveLbToken().isNotBlank() },
            doneLabel = getString(R.string.ob_connected),
        ),
        WalkthroughStep(
            title = getString(R.string.ob_wt_dc_title),
            body = getString(R.string.ob_wt_dc_body),
            targetProvider = { btnOpenSettings },
            beforeShow = { bottomNav.selectedItemId = R.id.nav_now },
            primaryActionLabel = getString(R.string.ob_wt_dc_primary),
            primaryAction = { showConnectDiscogsSheet(startStep = 2, autoOpen = true) { redraw() } },
            secondaryActionLabel = getString(R.string.ob_wt_dc_secondary),
            secondaryAdvances = true,
            done = { SecurePrefs.getSecret(this, "discogs_token").isNotBlank() },
            doneLabel = getString(R.string.ob_connected),
        ),
        WalkthroughStep(
            title = getString(R.string.walkthrough_trends_title),
            body = getString(R.string.walkthrough_trends_body),
            targetProvider = { bottomNav.findViewById(R.id.nav_trends) },
            beforeShow = { bottomNav.selectedItemId = R.id.nav_trends },
        ),
        WalkthroughStep(
            title = getString(R.string.walkthrough_discover_title),
            body = getString(R.string.walkthrough_discover_body),
            targetProvider = { bottomNav.findViewById(R.id.nav_discover) },
            beforeShow = { bottomNav.selectedItemId = R.id.nav_discover },
        ),
        WalkthroughStep(
            title = getString(R.string.walkthrough_settings_title),
            body = getString(R.string.walkthrough_settings_body),
            targetProvider = { btnOpenSettings },
            beforeShow = { bottomNav.selectedItemId = R.id.nav_now },
        ),
    )

    var idx = 0
    fun renderStep() {
        val s = steps[idx]
        s.beforeShow?.invoke()
        val modeTag = if (fromSandbox) getString(R.string.walkthrough_replay_prefix) else ""
        stepBadge.text = getString(R.string.walkthrough_step_of, modeTag, idx + 1, steps.size)
        titleTv.text = s.title
        bodyTv.text = s.body
        if (s.primaryActionLabel != null && s.primaryAction != null) {
            val done = s.done()
            actionBtn.visibility = View.VISIBLE
            actionBtn.isEnabled = !done
            actionBtn.text = if (done) s.doneLabel
                else if (s.title == getString(R.string.walkthrough_player_title) && LocalPlayers.addedApps().isNotEmpty()) getString(R.string.walkthrough_player_chosen, musicPlayersSummary())
                else s.primaryActionLabel
            actionBtn.setOnClickListener { s.primaryAction.invoke() }
        } else {
            actionBtn.visibility = View.GONE
        }
        if (s.secondaryActionLabel != null && !s.done() && (s.secondaryAction != null || s.secondaryAdvances)) {
            secondaryBtn.visibility = View.VISIBLE
            secondaryBtn.text = s.secondaryActionLabel
            secondaryBtn.setOnClickListener {
                if (s.secondaryAdvances) nextBtn.performClick() else s.secondaryAction?.invoke()
            }
        } else {
            secondaryBtn.visibility = View.GONE
        }
        nextBtn.text = if (idx == steps.lastIndex) getString(R.string.walkthrough_finish) else getString(R.string.walkthrough_next)

        if (idx == 0 && !fromSandbox) {
            privacyCheck.visibility = View.VISIBLE
            privacyCheck.isChecked = privacyAccepted
            nextBtn.isEnabled = privacyAccepted
            skipBtn.visibility = if (privacyAccepted) View.VISIBLE else View.GONE
            privacyCheck.setOnCheckedChangeListener { _, checked ->
                privacyAccepted = checked
                prefs.edit().putBoolean("privacy_accepted_v1", checked).apply()
                nextBtn.isEnabled = checked
                skipBtn.visibility = if (checked) View.VISIBLE else View.GONE
            }
        } else {
            privacyCheck.visibility = View.GONE
            nextBtn.isEnabled = true
            skipBtn.visibility = View.VISIBLE
        }

        host.post {
            if (isFinishing || isDestroyed || !host.isAttachedToWindow) return@post
            val target = s.targetProvider()
            spotlight.highlightView(target)
            val lp = card.layoutParams as FrameLayout.LayoutParams
            lp.topMargin = 0
            lp.bottomMargin = 0
            if (target == null || !target.isAttachedToWindow || target.height <= 0) {
                lp.gravity = Gravity.CENTER
            } else {
                // Put the card on the opposite half from the highlighted target, in dp steps.
                val hostLoc = IntArray(2).also { host.getLocationInWindow(it) }
                val tLoc = IntArray(2).also { target.getLocationInWindow(it) }
                val targetCenter = tLoc[1] + target.height / 2 - hostLoc[1]
                if (targetCenter > host.height / 2) {
                    lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    lp.topMargin = dp(72)
                } else {
                    lp.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                    lp.bottomMargin = dp(96)
                }
            }
            card.layoutParams = lp
            card.doOnNextLayout { spotlight.pointFrom(card) }
        }
    }
    redraw = { if (host.isAttachedToWindow) renderStep() }
    // Back from Android's own screens the step shows at once that it is done.
    resumeWatch = object : androidx.lifecycle.DefaultLifecycleObserver {
        override fun onResume(owner: androidx.lifecycle.LifecycleOwner) { if (host.isAttachedToWindow) host.postDelayed({ if (host.isAttachedToWindow) renderStep() }, 300L) }
    }.also { lifecycle.addObserver(it) }

    skipBtn.setOnClickListener { dismissTour() }
    nextBtn.setOnClickListener {
        if (idx < steps.lastIndex) {
            idx++
            scroll.scrollTo(0, 0)
            renderStep()
        } else {
            dismissTour()
        }
    }
    renderStep()
}
