package io.github.brownkemosabe.dynamoscrobble

import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Adds the decade and artist charts under the online-account card. Silent when there is no data. */
internal fun SettingsActivity.addLbCharts(host: ViewGroup, username: String) {
    if (username.isBlank()) { host.minimumHeight = 0; return }
    val area = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }
    host.addView(area)
    if (TrendsRange.isCustom(selectedTrendsRangeDays)) {
        host.minimumHeight = 0
        area.addView(TextView(this).apply {
            text = getString(R.string.trends_custom_no_online)
            setTextColor(ContextCompat.getColor(this@addLbCharts, R.color.app_text_secondary))
            textSize = 12f
        })
        return
    }
    val range = LbCharts.rangeName(selectedTrendsRangeDays)
    val loading = lifecycleScope.launch {
        val stored = withContext(Dispatchers.IO) { ListenBrainzStats.storedCharts(username, range) }
        if (isFinishing || isDestroyed || area.parent == null) return@launch
        stored?.let { drawLbCharts(area, it) }
        val fresh = withContext(Dispatchers.IO) { ListenBrainzStats.fetchCharts(username, range) }
        if (isFinishing || isDestroyed || area.parent == null || fresh == stored) return@launch
        // A failed refresh never blanks what is already on screen.
        if (stored != null && fresh.decades.isEmpty() && fresh.artistPoints.isEmpty()) return@launch
        drawLbCharts(area, fresh)
        if (area.childCount == 0) area.addView(TextView(this@addLbCharts).apply {
            text = "No online charts for this range yet. ListenBrainz works them out on its own schedule."
            setTextColor(ContextCompat.getColor(this@addLbCharts, R.color.app_text_secondary))
            textSize = 12f
        })
    }
    // The held height belongs to the newest card: one that was replaced must not let go of it.
    loading.invokeOnCompletion { if (area.parent === host) host.minimumHeight = 0 }
}

private fun SettingsActivity.drawLbCharts(area: LinearLayout, charts: ListenBrainzStats.Charts) {
        area.removeAllViews()
        val secondary = ContextCompat.getColor(this@drawLbCharts, R.color.app_text_secondary)
        val accent = currentAccentColor()
        fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
        fun text(value: String, sp: Float, muted: Boolean = false) = TextView(this@drawLbCharts).apply {
            text = value
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
            if (muted) setTextColor(secondary)
        }
        fun card(title: String): LinearLayout = LinearLayout(this@drawLbCharts).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = resources.getDimensionPixelSize(R.dimen.gap_section) }
            addView(text(title, 20f).apply { typeface = DISPLAY_FACE; setTextColor(ContextCompat.getColor(context, R.color.app_text_primary)); isAccessibilityHeading = true; setPadding(0, 0, 0, dp(12)) })
            area.addView(this)
        }
        /** A row of thin columns scaled to [max]; used for decades and for each artist's trend. */
        fun columns(values: List<Long>, max: Long, height: Int, colour: Int) = LinearLayout(this@drawLbCharts).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            for (v in values) addView(View(this@drawLbCharts).apply {
                setBackgroundColor(colour)
                alpha = if (v > 0L) 1f else 0.2f
                val h = if (v <= 0L || max <= 0L) dp(2) else maxOf(dp(2), (dp(height) * v / max).toInt())
                layoutParams = LinearLayout.LayoutParams(0, h, 1f).apply { marginEnd = dp(2) }
            })
        }

        val decades = TrendsQa.decades(charts.decades, java.util.Calendar.getInstance().get(java.util.Calendar.YEAR))
        if (decades.isNotEmpty()) {
            val c = card("Music by decade")
            val shown = decades.takeLast(8)
            val max = shown.maxOf { it.second }
            c.addView(columns(shown.map { it.second }, max, 64, accent),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(64)))
            c.addView(LinearLayout(this@drawLbCharts).apply {
                for ((decade, _) in shown) addView(text("’%02ds".format(decade % 100), 12f, true).apply { gravity = Gravity.CENTER },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            })
        }

        val (units, trends) = LbCharts.artistTrends(charts.artistPoints)
        if (units.size > 1 && trends.isNotEmpty()) {
            val c = card("Artist evolution")
            val max = trends.maxOf { it.perUnit.takeLast(31).max() }
            val shortUnit = { u: String -> if (u.toIntOrNull() != null) u else u.take(3) }
            c.addView(text("${shortUnit(units.first())} to ${shortUnit(units.last())}", 12f, true))
            trends.forEach { t ->
                c.addView(LinearLayout(this@drawLbCharts).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(6), 0, 0)
                    addView(text(t.artist, 12f).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END },
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f))
                    addView(columns(t.perUnit.takeLast(31), max, 24, accent),
                        LinearLayout.LayoutParams(0, dp(24), 3f))
                })
            }
        }

        // The server's "month" or "year" is the last full or current calendar one, not the last 30 or 365 days: say which.
        // Added last, so it never sits alone above no chart.
        val period = charts.period
        if (period != null && area.childCount > 0) {
            val fmt = java.text.SimpleDateFormat("d MMM yyyy", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
            area.addView(text("Online account, ${fmt.format(java.util.Date(period.first * 1000L))} to ${fmt.format(java.util.Date((period.second - 1L) * 1000L))}", 12f, true)
                .apply { setPadding(dp(4), dp(10), 0, 0) }, 0)
        }
    }
