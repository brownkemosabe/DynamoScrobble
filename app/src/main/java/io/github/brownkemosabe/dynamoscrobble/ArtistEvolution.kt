package io.github.brownkemosabe.dynamoscrobble

import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** How the plays of the top artists are spread over the chosen range. Counted on the phone, so it moves with every play. */
data class ArtistEvolution(val first: LocalDate, val last: LocalDate, val rows: List<Row>) {
    data class Row(val artist: String, val counts: List<Int>) { val total get() = counts.sum() }

    companion object {
        const val COLUMNS = 30

        /** [plays] by artist, as shown in Top artists with its count. An artist whose plays do not add up to that count is left out. */
        fun build(top: List<Pair<String, Int>>, plays: Map<String, List<Long>>, first: LocalDate, last: LocalDate, zone: ZoneId): ArtistEvolution? {
            val days = (last.toEpochDay() - first.toEpochDay() + 1).coerceAtLeast(1)
            // Whole days, the same number in every column, or a tall column would only be a longer one. Counted back from the last day, so
            // the first column may be the short one and the newest never looks like a drop.
            val each = (days + COLUMNS - 1) / COLUMNS
            val columns = ((days + each - 1) / each).toInt()
            val ahead = columns * each - days
            val rows = top.mapNotNull { (artist, count) ->
                val at = plays[artist].orEmpty()
                if (at.size != count || count < 3) return@mapNotNull null
                val counts = IntArray(columns)
                for (t in at) {
                    val day = (Instant.ofEpochSecond(t).atZone(zone).toLocalDate().toEpochDay() - first.toEpochDay()).coerceIn(0, days - 1)
                    counts[((day + ahead) / each).toInt()]++
                }
                Row(artist, counts.toList())
            }
            return if (rows.isEmpty() || columns < 2) null else ArtistEvolution(first, last, rows)
        }
    }
}

internal fun SettingsActivity.drawArtistEvolution(host: LinearLayout, e: ArtistEvolution) {
    host.removeAllViews()
    val grey = getColor(R.color.app_text_secondary)
    host.addView(TextView(this, null, 0, R.style.Text_Dynamo_Section).apply { setText(R.string.evolution_title); isAccessibilityHeading = true })
    val f = DateTimeFormatter.ofPattern(if (e.first.year == e.last.year) "d MMM" else "d MMM yyyy", Locale.US)
    host.addView(TextView(this).apply {
        text = getString(R.string.evolution_about, e.first.format(f), e.last.format(f)); textSize = 14f; setTextColor(grey); setPadding(0, dp(2), 0, dp(8))
    })
    val max = e.rows.maxOf { it.counts.max() }.coerceAtLeast(1)
    for (r in e.rows) host.addView(LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(48)
        isClickable = true
        isFocusable = true
        contentDescription = getString(R.string.evolution_row, r.artist, formatPlayCount(r.total))
        DesignMotion.pressFeedback(this)
        setOnClickListener { diveDeeperOnArtist(r.artist) }
        addView(TextView(context).apply { text = TextFix.line(r.artist); textSize = 14f; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setTextColor(getColor(R.color.app_text_primary)) },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 2f).apply { marginEnd = dp(12) })
        addView(LinearLayout(context).apply {
            gravity = Gravity.BOTTOM
            for (n in r.counts) addView(View(context).apply {
                setBackgroundColor(if (n > 0) currentAccentColor() else getColor(R.color.app_stroke))
                layoutParams = LinearLayout.LayoutParams(0, if (n == 0) dp(2) else maxOf(dp(4), dp(28) * n / max), 1f).apply { marginEnd = dp(1) }
            })
        }, LinearLayout.LayoutParams(0, dp(28), 3f))
        addView(TextView(context).apply { text = formatPlayCount(r.total); textSize = 14f; gravity = Gravity.END; minWidth = dp(44); setTextColor(grey) })
    })
}
