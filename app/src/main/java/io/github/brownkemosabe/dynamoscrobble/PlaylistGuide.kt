package io.github.brownkemosabe.dynamoscrobble

import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import androidx.preference.PreferenceManager
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup

/** Where a playlist can go next. [viaListenBrainz]: ListenBrainz itself can export a playlist there (its own menu says so). */
internal enum class GuideTarget(val label: String, val viaListenBrainz: Boolean) {
    SPOTIFY("Spotify", true), APPLE("Apple Music", true), SOUNDCLOUD("SoundCloud", true), YOUTUBE("YouTube Music", false), TIDAL("Tidal", false), OTHER("", false);

    /** ListenBrainz needs the playlist to be there first; without it, or for other services, the CSV file is the way. */
    fun useListenBrainz(lbId: String) = viaListenBrainz && lbId.isNotBlank()
}

private const val SKIP_GUIDE = "playlist_guide_skip"

/** After a playlist left the app: how to get it into a streaming service. [asked] is true when the listener opened it from the menu. */
internal fun SettingsActivity.showPlaylistGuide(lbId: String, asked: Boolean = false) {
    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    if ((!asked && prefs.getBoolean(SKIP_GUIDE, false)) || isFinishing || isDestroyed) return
    val dialog = BottomSheetDialog(this)
    val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(20), dp(20), dp(24)); setBackgroundColor(getColor(R.color.app_card)) }
    root.addView(label(getString(R.string.guide_title), 20f, primary = true, medium = true))
    root.addView(label(getString(R.string.guide_where), 14f, primary = false).apply { setPadding(0, dp(4), 0, dp(8)) })
    val steps = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    fun link(textRes: Int, url: String) = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
        setText(textRes); textSize = 13f
        minHeight = dp(48); insetTop = dp(6); insetBottom = dp(6)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) }
        setOnClickListener { openWebLink(url) }
    }
    fun show(t: GuideTarget) {
        steps.removeAllViews()
        val name = t.label.ifBlank { getString(R.string.guide_your_service) }
        fun step(n: Int, s: String) = steps.addView(LinearLayout(this).apply {
            gravity = Gravity.TOP
            setPadding(0, dp(8), 0, 0)
            addView(label("$n", 15f, primary = true, medium = true).apply { minWidth = dp(28) })
            addView(label(s, 15f, primary = true), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        })
        val texts = if (t.useListenBrainz(lbId)) listOf(R.string.guide_lb_1, R.string.guide_lb_2, R.string.guide_lb_3) else listOf(R.string.guide_file_1, R.string.guide_file_2, R.string.guide_file_3, R.string.guide_file_4)
        texts.forEachIndexed { i, s -> step(i + 1, getString(s, name)) }
        steps.addView(LinearLayout(this).apply {
            setPadding(0, dp(8), 0, 0)
            if (t.useListenBrainz(lbId)) {
                addView(link(R.string.guide_open_playlist, "https://listenbrainz.org/playlist/$lbId/"))
                addView(link(R.string.guide_open_link, "https://listenbrainz.org/settings/music-services/details/"))
            } else {
                addView(link(R.string.guide_open_tmm, "https://www.tunemymusic.com/transfer"))
                addView(link(R.string.guide_open_soundiiz, "https://soundiiz.com/"))
            }
        })
        steps.addView(label(getString(if (t.useListenBrainz(lbId)) R.string.guide_lb_note else R.string.guide_file_note), 13f, primary = false).apply { setPadding(0, dp(8), 0, 0) })
    }
    root.addView(ChipGroup(this).apply {
        isSingleSelection = true
        isSelectionRequired = true
        for (t in GuideTarget.entries) addView(Chip(context, null, com.google.android.material.R.attr.chipStyle).apply {
            id = View.generateViewId()
            text = t.label.ifBlank { getString(R.string.guide_other) }
            isCheckable = true
            isCheckedIconVisible = true
            setOnClickListener { dialog.reveal { show(t) } }
            if (t == GuideTarget.SPOTIFY) isChecked = true
        })
    })
    root.addView(steps)
    show(GuideTarget.SPOTIFY)
    root.addView(LinearLayout(this).apply {
        gravity = Gravity.END
        setPadding(0, dp(12), 0, 0)
        if (!asked) addView(MaterialButton(context, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            setText(R.string.guide_skip)
            setOnClickListener { prefs.edit().putBoolean(SKIP_GUIDE, true).apply(); dialog.dismiss() }
        })
        addView(MaterialButton(context, null, com.google.android.material.R.attr.borderlessButtonStyle).apply { setText(R.string.pl_done); setOnClickListener { dialog.dismiss() } })
    })
    showScrollableSheet(dialog, root)
}
