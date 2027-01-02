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

    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = ringPaint.color
    }

    private var targetRect: RectF? = null
    private var cardRect: RectF? = null

    /** The explaining card. An arrow runs from it to the highlighted button. */
    fun pointFrom(card: View) {
        val mine = IntArray(2).also { getLocationInWindow(it) }; val its = IntArray(2).also { card.getLocationInWindow(it) }
        val l = (its[0] - mine[0]).toFloat(); val t = (its[1] - mine[1]).toFloat()
        cardRect = RectF(l, t, l + card.width, t + card.height)
        invalidate()
    }

    private fun drawArrow(canvas: Canvas, card: RectF, target: RectF) {
        val down = target.top >= card.bottom
        if (!down && target.bottom > card.top) return // side by side or overlapping: the ring alone shows the place
        val x0 = target.centerX().coerceIn(card.left + 32f * density, card.right - 32f * density).let { it + (card.centerX() - it) * 0.5f }
        val y0 = if (down) card.bottom + 6f * density else card.top - 6f * density
        val x1 = target.centerX(); val y1 = if (down) target.top - 7f * density else target.bottom + 7f * density
        if (Math.abs(y1 - y0) < 22f * density) return
        val cy = y0 + (y1 - y0) * 0.5f
        val path = android.graphics.Path().apply { moveTo(x0, y0); cubicTo(x0, cy, x1, cy, x1, y1) }
        canvas.drawPath(path, arrowPaint)
        val s = 9f * density; val back = if (down) -s else s
        canvas.drawPath(android.graphics.Path().apply { moveTo(x1 - s, y1 + back); lineTo(x1, y1); lineTo(x1 + s, y1 + back) }, arrowPaint)
    }

    fun setAccentColor(color: Int) {
        ringPaint.color = color
        arrowPaint.color = color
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
            cardRect?.let { drawArrow(canvas, it, rect) }
        }
        canvas.restoreToCount(saved)
    }
}
