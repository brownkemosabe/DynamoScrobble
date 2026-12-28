package io.github.brownkemosabe.dynamoscrobble

import android.animation.ObjectAnimator
import android.content.Context
import android.graphics.Color
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils

/** Small, shared motion and loading helpers. Everything respects Android's "Remove animations" setting. */
object DesignMotion {
    /** Hue (0..359) for a cover placeholder. Stable per key, so a card keeps its colour across redraws. */
    fun placeholderHue(key: String): Int = Math.floorMod(key.lowercase().hashCode(), 360)

    /** A muted tint of the card colour. Quiet enough to sit behind a cover that is still loading. */
    fun placeholderColor(base: Int, key: String): Int {
        val tint = Color.HSVToColor(floatArrayOf(placeholderHue(key).toFloat(), 0.35f, 0.55f))
        return ColorUtils.blendARGB(base, tint, 0.22f)
    }

    /** A light tick for tab changes and saves. Android drops it when touch feedback is off in system settings. */
    fun tick(view: View) { view.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK) }

    fun animationsEnabled(context: Context): Boolean {
        val cr = context.contentResolver
        val a = Settings.Global.getFloat(cr, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        val t = Settings.Global.getFloat(cr, Settings.Global.TRANSITION_ANIMATION_SCALE, 1f)
        return minOf(a, t) > 0f
    }

    /** Press feedback: the view settles to [scale] on touch and returns on release. Never consumes the touch. */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    fun pressFeedback(view: View, scale: Float = 0.98f) {
        val wait = android.view.ViewConfiguration.getTapTimeout().toLong()
        view.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                // A scroll starts with a touch too. The view settles only once the finger has stayed; a quick tap gets a quick dip.
                // The setting is read once per gesture, not on every MOVE of a fling.
                MotionEvent.ACTION_DOWN -> if (animationsEnabled(v.context)) v.animate().scaleX(scale).scaleY(scale).setStartDelay(wait).setDuration(100L).start()
                MotionEvent.ACTION_UP -> if (animationsEnabled(v.context) && v.scaleX == 1f && e.eventTime - e.downTime < wait) {
                    v.animate().scaleX(scale).scaleY(scale).setStartDelay(0L).setDuration(60L).withEndAction { v.animate().scaleX(1f).scaleY(1f).setStartDelay(0L).setDuration(120L).start() }.start()
                } else v.animate().scaleX(1f).scaleY(1f).setStartDelay(0L).setDuration(140L).start()
                MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setStartDelay(0L).setDuration(if (v.scaleX == 1f) 0L else 140L).start()
            }
            false
        }
    }

    /** Call when a recycled view is rebound, so an interrupted press can never leave it shrunk. */
    fun resetPress(view: View) { view.animate().cancel(); view.scaleX = 1f; view.scaleY = 1f }

    /** Placeholder rows shown while Discover has nothing to draw yet: same card size as the real carousel, slow pulse. */
    const val SKELETON_TAG = "discover_skeleton"

    fun skeleton(context: Context, rows: Int = 2): View {
        val d = context.resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        val fill = ColorUtils.blendARGB(
            ContextCompat.getColor(context, R.color.app_card_alt), ContextCompat.getColor(context, R.color.app_text_secondary), 0.14f)
        val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        repeat(rows) {
            root.addView(bar(context, fill, px(140), px(16)).also { (it.layoutParams as LinearLayout.LayoutParams).setMargins(px(4), px(12), 0, px(8)) })
            val strip = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            repeat(3) {
                val card = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
                card.addView(bar(context, fill, px(96), px(96), 0))
                card.addView(bar(context, fill, px(84), px(12)).also { (it.layoutParams as LinearLayout.LayoutParams).topMargin = px(8) })
                card.addView(bar(context, fill, px(56), px(10)).also { (it.layoutParams as LinearLayout.LayoutParams).topMargin = px(6) })
                strip.addView(card, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = px(12) })
            }
            root.addView(strip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = px(4) })
        }
        return PulseFrame(context).apply { tag = SKELETON_TAG; addView(root) }
    }

    private fun bar(context: Context, color: Int, w: Int, h: Int, radius: Int = 6): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(w, h)
        background = android.graphics.drawable.GradientDrawable().apply {
            setColor(color); cornerRadius = radius * context.resources.displayMetrics.density
        }
    }

    /** Pulses while attached. Stops on detach, and does not pulse at all when animations are removed. */
    private class PulseFrame(context: Context) : FrameLayout(context) {
        private var anim: ObjectAnimator? = null
        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            if (!animationsEnabled(context)) return
            anim = ObjectAnimator.ofFloat(this, ALPHA, 1f, 0.45f).apply {
                duration = 1100L; repeatMode = ObjectAnimator.REVERSE; repeatCount = ObjectAnimator.INFINITE
                interpolator = LinearInterpolator(); start()
            }
        }
        override fun onDetachedFromWindow() {
            anim?.cancel(); anim = null; alpha = 1f
            super.onDetachedFromWindow()
        }
    }
}
