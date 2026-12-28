package io.github.brownkemosabe.dynamoscrobble

import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.NestedScrollView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** Shared behaviour of every sheet and list picker: opens once per tap, opens at full height, and grows smoothly. */
internal object SheetGate {
    private const val GAP_MS = 350L
    private var last = 0L

    /** False when another sheet opened a moment ago: a double tap must not stack two. */
    @Synchronized fun pass(now: Long = android.os.SystemClock.uptimeMillis()): Boolean {
        if (now - last in 0 until GAP_MS) return false
        last = now
        return true
    }
}

/** A sheet has finished sliding in by now. Text that arrives earlier waits, so the slide is not interrupted by a new layout. */
internal const val SHEET_SETTLE_MS = 320L

/** Shows the sheet at its full height straight away. A half-open sheet needs a second gesture and hides its buttons. */
internal fun BottomSheetDialog.showExpanded() {
    if (!SheetGate.pass()) return
    behavior.skipCollapsed = true
    behavior.state = BottomSheetBehavior.STATE_EXPANDED
    show()
}

/** Bottom sheet that scrolls, opens fully expanded and never clips buttons on small screens or large fonts. */
internal fun AppCompatActivity.showScrollableSheet(dialog: BottomSheetDialog, content: View) {
    val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
    dialog.setContentView(NestedScrollView(this).apply { addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, wrap)) })
    dialog.showExpanded()
}

/** Applies [change] to a sheet that is already open. New rows fade in while the sheet slides to its new height, instead of jumping. */
internal fun BottomSheetDialog.reveal(change: () -> Unit) {
    val scene = findViewById<ViewGroup>(com.google.android.material.R.id.coordinator)
    if (scene != null && isShowing && scene.isLaidOut && DesignMotion.animationsEnabled(context)) {
        android.transition.TransitionManager.beginDelayedTransition(scene, android.transition.AutoTransition().apply {
            ordering = android.transition.TransitionSet.ORDERING_TOGETHER
            duration = 180L
        })
    }
    change()
}

/** A list of options with the current one marked. Choosing closes it at once. */
internal fun AppCompatActivity.showChoice(title: String, labels: List<CharSequence>, current: Int, onPick: (Int) -> Unit) {
    if (!SheetGate.pass()) return
    MaterialAlertDialogBuilder(this)
        .setTitle(title)
        .setSingleChoiceItems(labels.toTypedArray(), current) { d, which ->
            (d as? androidx.appcompat.app.AlertDialog)?.listView?.let { DesignMotion.tick(it) }
            d.dismiss()
            if (which != current) onPick(which)
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
}
