package io.github.brownkemosabe.dynamoscrobble

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * Translucent spotlight overlay that punches a rounded-rect cutout over a target View
 * using PorterDuff.Mode.CLEAR inside an offscreen layer.
 */
class SpotlightOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density

    private val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
    }

    private val dimPaint = Paint().apply {
        color = Color.argb(195, 0, 0, 0)
    }

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        color = 0xFFF0834B.toInt()
    }

    private var targetRect: RectF? = null

    fun setAccentColor(color: Int) {
        ringPaint.color = color
        invalidate()
    }

    fun highlightView(target: View?) {
        if (target == null || target.visibility != VISIBLE || target.width <= 0 || target.height <= 0) {
            targetRect = null
            invalidate()
            return
        }
        val myLoc = IntArray(2)
        val tLoc = IntArray(2)
        getLocationInWindow(myLoc)
        target.getLocationInWindow(tLoc)
        val pad = 8f * density
        val left = (tLoc[0] - myLoc[0]).toFloat() - pad
        val top = (tLoc[1] - myLoc[1]).toFloat() - pad
        targetRect = RectF(left, top, left + target.width + pad * 2f, top + target.height + pad * 2f)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val saved = canvas.saveLayer(0f, 0f, w, h, null)
        canvas.drawRect(0f, 0f, w, h, dimPaint)
        targetRect?.let { rect ->
            val radius = 14f * density
            canvas.drawRoundRect(rect, radius, radius, clearPaint)
            canvas.drawRoundRect(rect, radius, radius, ringPaint)
        }
        canvas.restoreToCount(saved)
    }
}
