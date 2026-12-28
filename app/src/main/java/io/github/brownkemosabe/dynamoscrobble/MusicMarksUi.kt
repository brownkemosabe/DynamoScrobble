package io.github.brownkemosabe.dynamoscrobble

import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Says what one tap does to the artist, and takes it back with a second. */
internal fun AppCompatActivity.bindNotMusic(button: MaterialButton, root: View, normArtist: String, name: String) {
    // A name of symbols only has no key of its own, so a mark could not tell it from others.
    if (normArtist.isBlank()) { button.visibility = View.GONE; return }
    var allOut = false
    /** Left out by the rule already, so the useful tap is the one that brings it back. */
    fun silent() = allOut && MusicMarks.of(this, normArtist) == MusicMarks.Mark.NONE
    fun draw() { button.text = getString(if (silent() || MusicMarks.of(this, normArtist) == MusicMarks.Mark.NOT_MUSIC) R.string.marks_count_again else R.string.marks_not_music) }
    draw()
    lifecycleScope.launch { allOut = withContext(Dispatchers.IO) { runCatching { DynamoDbHelper.get(this@bindNotMusic).allLeftOut(normArtist) }.getOrDefault(false) }; draw() }
    button.setOnClickListener {
        val before = MusicMarks.of(this, normArtist)
        val out = before != MusicMarks.Mark.NOT_MUSIC && !silent()
        MusicMarks.set(this, normArtist, if (out) MusicMarks.Mark.NOT_MUSIC else if (allOut) MusicMarks.Mark.MUSIC else MusicMarks.Mark.NONE)
        draw()
        Snackbar.make(root, getString(if (out) R.string.marks_left_out else R.string.marks_counts, name), Snackbar.LENGTH_LONG)
            .setAction(R.string.marks_undo) { MusicMarks.set(this, normArtist, before); draw() }.show()
    }
}

/** Channels from video sites that no play was ever matched for, most played first. One tap changes the answer; a second changes it back. */
internal fun AppCompatActivity.showIsThisMusic() {
    fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    val dialog = BottomSheetDialog(this)
    fun line(value: String, sp: Float, colour: Int) = TextView(this).apply { text = value; textSize = sp; setTextColor(getColor(colour)) }
    lifecycleScope.launch {
        val channels = withContext(Dispatchers.IO) { DynamoDbHelper.get(this@showIsThisMusic).videoChannels() }
            .filter { !it.matched || MusicMarks.of(this@showIsThisMusic, it.artist) != MusicMarks.Mark.NONE }.sortedWith(compareByDescending<MusicRule.Channel> { it.plays }.thenBy { it.name }).take(100)
        if (isFinishing || isDestroyed) return@launch
        showScrollableSheet(dialog, LinearLayout(this@showIsThisMusic).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(24))
            setBackgroundColor(getColor(R.color.app_card))
            addView(line(getString(R.string.marks_title), 24f, R.color.app_text_primary).apply { typeface = DISPLAY_FACE; isAccessibilityHeading = true })
            addView(line(getString(if (channels.isEmpty()) R.string.marks_none else R.string.marks_about), 14f, R.color.app_text_secondary).apply { setPadding(0, dp(4), 0, dp(12)) })
            for (c in channels) addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(56)
                isClickable = true
                isFocusable = true
                val state = line("", 14f, R.color.app_text_secondary)
                fun counts() = when (MusicMarks.of(context, c.artist)) { MusicMarks.Mark.MUSIC -> true; MusicMarks.Mark.NOT_MUSIC -> false; MusicMarks.Mark.NONE -> c.music }
                fun draw() {
                    val yes = counts()
                    state.text = getString(if (yes) R.string.marks_music else R.string.marks_not_music)
                    state.setTextColor(getColor(if (yes) R.color.app_text_primary else R.color.app_text_secondary))
                }
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(line(TextFix.line(c.name), 16f, R.color.app_text_primary))
                    addView(line(resources.getQuantityString(R.plurals.marks_plays, c.plays, formatPlayCount(c.plays)), 14f, R.color.app_text_secondary))
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                addView(state)
                draw()
                setOnClickListener {
                    val want = !counts()
                    // "Music" also brings back single plays the rule leaves out, so it is written down whenever there are any.
                    val rule = if (want) c.music && c.leftOutSingly == 0 else c.music
                    MusicMarks.set(context, c.artist, if (want == rule) MusicMarks.Mark.NONE else if (want) MusicMarks.Mark.MUSIC else MusicMarks.Mark.NOT_MUSIC)
                    draw()
                    announceForAccessibility(state.text)
                }
            })
        })
    }
}
