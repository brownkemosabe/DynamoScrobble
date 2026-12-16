package com.example.listenbrainzpoweramp

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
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
        textSize = 11f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
    }
    val titleTv = TextView(this).apply {
        setTextColor(getColor(R.color.app_text_primary))
        textSize = 18f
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
        text = "I have read and agree to the Privacy Policy (all data stays on this device and the services I connect)."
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
        text = "Skip"
        minHeight = dp(48); minimumHeight = dp(48)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(8)
        }
    }
    val nextBtn = MaterialButton(this).apply {
        text = "Next"
        minHeight = dp(48); minimumHeight = dp(48)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
    }
    navRow.addView(skipBtn)
    navRow.addView(nextBtn)

    col.addView(stepBadge)
    col.addView(titleTv)
    col.addView(bodyTv)
    col.addView(actionBtn)
    col.addView(secondaryBtn)
    col.addView(privacyCheck)
    col.addView(navRow)
    card.addView(col)
    host.addView(card)
    decor.addView(host)

    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    var privacyAccepted = prefs.getBoolean("privacy_accepted_v1", false)

    fun dismissTour() {
        prefs.edit().putBoolean("walkthrough_done_v1", true).apply()
        decor.removeView(host)
    }

    val steps = listOf(
        WalkthroughStep(
            title = "Welcome to DynamoScrobble",
            body = "Built for listeners who care about what's behind the music. Track every play across your local players and streams, explore how your taste shifts, and dig through liner notes and record-store crates - with zero ads or tracking.",
            targetProvider = { null },
            beforeShow = { bottomNav.selectedItemId = R.id.nav_now },
            primaryActionLabel = "Read Privacy Policy",
            primaryAction = { showPrivacyPolicySheet() },
        ),
        WalkthroughStep(
            title = "Link ListenBrainz & Avoid Duplicates",
            body = "If you link Spotify to record listens in ListenBrainz Music Services, keep Spotify OFF in Settings > Players & Playback > Streaming Services to avoid duplicates (Apple Music links there for playback only, so turn it ON if you play Apple Music on this phone). Then copy your ListenBrainz User Token and paste it into DynamoScrobble.",
            targetProvider = { if (cardSetup.visibility == View.VISIBLE) btnSetupToken else pillAccount },
            beforeShow = { bottomNav.selectedItemId = R.id.nav_now },
            primaryActionLabel = "Get Token",
            primaryAction = { openWebLink(getString(R.string.listenbrainz_settings_url)) },
            secondaryActionLabel = "Paste Token Now",
            secondaryAction = {
                dismissTour()
                showConnectTokenSheet()
            },
        ),
        WalkthroughStep(
            title = "Add Discogs for richer picks",
            body = "Discogs is the record collectors' database. Add your free personal token and Discover shows how many collectors own or want each album, personnel and session notes, and picks from your own Discogs wantlist and collection. Settings > Accounts & Destinations > Discogs account. Optional, and your token stays encrypted on this phone.",
            targetProvider = { btnOpenSettings },
            beforeShow = { bottomNav.selectedItemId = R.id.nav_now },
            primaryActionLabel = "Get Token",
            primaryAction = { openWebLink("https://www.discogs.com/settings/developers") },
            secondaryActionLabel = "Paste Token Now",
            secondaryAction = {
                dismissTour()
                showConnectDiscogsSheet()
            },
        ),
        WalkthroughStep(
            title = "Explore Trends",
            body = "See your 24-hour listening clock, Listening Palette, genres vs. styles, and player breakdown across 7d, 30d, 1y, or all time.",
            targetProvider = { bottomNav.findViewById(R.id.nav_trends) },
            beforeShow = { bottomNav.selectedItemId = R.id.nav_trends },
        ),
        WalkthroughStep(
            title = "Crate-Dig in Discover & Listening List",
            body = "Browse Today in Music History, Recommended Artists, Albums Worth Hearing (with Discogs collector counts), and Deep Cuts. Tap + Save to build your Listening List and export to CSV or JSON.",
            targetProvider = { bottomNav.findViewById(R.id.nav_discover) },
            beforeShow = { bottomNav.selectedItemId = R.id.nav_discover },
        ),
        WalkthroughStep(
            title = "Configure Players, Cache & Walkthrough",
            body = "Tap Settings to pick players (Poweramp/local players, Tidal, YouTube Music), import Spotify or Apple Music archives, manage your cache size ceiling, or replay this tour anytime.",
            targetProvider = { btnOpenSettings },
            beforeShow = { bottomNav.selectedItemId = R.id.nav_now },
        ),
    )

    var idx = 0
    fun renderStep() {
        val s = steps[idx]
        s.beforeShow?.invoke()
        val modeTag = if (fromSandbox) "REPLAY • " else ""
        stepBadge.text = "${modeTag}STEP ${idx + 1} OF ${steps.size}"
        titleTv.text = s.title
        bodyTv.text = s.body
        if (s.primaryActionLabel != null && s.primaryAction != null) {
            actionBtn.visibility = View.VISIBLE
            actionBtn.text = s.primaryActionLabel
            actionBtn.setOnClickListener { s.primaryAction.invoke() }
        } else {
            actionBtn.visibility = View.GONE
        }
        if (s.secondaryActionLabel != null && s.secondaryAction != null) {
            secondaryBtn.visibility = View.VISIBLE
            secondaryBtn.text = s.secondaryActionLabel
            secondaryBtn.setOnClickListener { s.secondaryAction.invoke() }
        } else {
            secondaryBtn.visibility = View.GONE
        }
        nextBtn.text = if (idx == steps.lastIndex) "Finish" else "Next"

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
            lp.gravity = if (target != null && target === btnOpenSettings) Gravity.CENTER else Gravity.TOP or Gravity.CENTER_HORIZONTAL
            lp.topMargin = if (lp.gravity and Gravity.TOP == Gravity.TOP) dp(72) else 0
            card.layoutParams = lp
        }
    }

    skipBtn.setOnClickListener { dismissTour() }
    nextBtn.setOnClickListener {
        if (idx < steps.lastIndex) {
            idx++
            renderStep()
        } else {
            dismissTour()
        }
    }
    renderStep()
}
