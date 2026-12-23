package io.github.brownkemosabe.dynamoscrobble

import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/** Tag Agent A can put on a Settings container so the no-argument render call can find it. */
internal const val LB_STATS_HOST_TAG = "lb_stats_card_host"

/** Pure text for the stats card. Kept separate so the wording is unit-tested without a view. */
internal object LbCardText {
    fun plays(count: Long): String = when {
        count == 1L -> "1 play"
        count > 1L -> java.lang.String.format(Locale.US, "%,d plays", count)
        else -> "No plays yet"
    }

    fun online(result: LbStatsResult): String = when {
        result.listens != null -> java.lang.String.format(Locale.US, "%,d listens", result.listens)
        result.error != null -> result.error
        else -> "Not available"
    }

    fun topArtists(artists: List<LbTopArtist>): String =
        artists.filter { TrendsQa.realName(it.name) }.take(3).joinToString(" · ") { it.name }

    fun age(seconds: Long): String = when {
        seconds < 60L -> "just now"
        seconds < 3_600L -> "${seconds / 60L} min ago"
        seconds < 86_400L -> "${seconds / 3_600L} h ago"
        else -> "${seconds / 86_400L} d ago"
    }

    /** Freshness line: where the online number came from and how old it is. Never a provider name. */
    fun freshness(nowSec: Long, fetchedAtSec: Long, error: String?, fromCache: Boolean): String = when {
        fetchedAtSec <= 0L -> error ?: "Not available"
        else -> {
            val prefix = if (fromCache) "Cached" else "Updated"
            "$prefix ${age((nowSec - fetchedAtSec).coerceAtLeast(0L))}"
        }
    }
}

/**
 * Draws the Listening card: this phone's play count beside the online account's listen count.
 *
 * Self-contained and generic-labelled ("This phone" / "Online account"), no provider name. Agent A supplies the
 * container (or tags one in the layout with [LB_STATS_HOST_TAG]) and calls this; nothing here needs a string resource.
 */
internal fun SettingsActivity.renderListenBrainzStatsCard(container: ViewGroup? = null) {
    val host = container
        ?: window?.decorView?.findViewWithTag<ViewGroup>(LB_STATS_HOST_TAG)
        ?: return
    lbCardDrawnAt = System.currentTimeMillis()
    ListenBrainzStats.init(this)
    host.removeAllViews()

    val density = resources.displayMetrics
    fun dp(value: Int): Int = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), density).toInt()
    val secondary = ContextCompat.getColor(this, R.color.app_text_secondary)

    val card = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(14))
        background = GradientDrawable().apply {
            cornerRadius = dp(16).toFloat()
            setColor(withAlpha(secondary, 0x14))
            setStroke(dp(1), withAlpha(secondary, 0x33))
        }
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    fun text(sizeSp: Float, color: Int? = null, bold: Boolean = false): TextView = TextView(this).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        if (color != null) setTextColor(color)
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        setLineSpacing(0f, 1.1f)
    }

    fun row(label: String): Pair<LinearLayout, TextView> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
        }
        val name = text(14f, secondary).apply {
            text = label
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val value = text(15f, bold = true).apply {
            gravity = Gravity.END
            text = "…"
        }
        row.addView(name)
        row.addView(value)
        return row to value
    }

    val title = text(15f, bold = true).apply { text = "Listening" }
    val freshness = text(12f, secondary).apply { text = "Loading…" }
    val (phoneRow, phoneValue) = row("This phone")
    lbPhonePlays = phoneValue
    val (onlineRow, onlineValue) = row("Online account")
    val topArtists = text(12f, secondary).apply {
        visibility = View.GONE
        setPadding(0, dp(4), 0, 0)
    }

    card.addView(title)
    card.addView(freshness)
    card.addView(phoneRow)
    card.addView(onlineRow)
    card.addView(topArtists)
    host.addView(card)
    addLbCharts(host, PreferenceManager.getDefaultSharedPreferences(this).getString("verified_username", "").orEmpty())

    val db = DynamoDbHelper.get(this)
    val username = PreferenceManager.getDefaultSharedPreferences(this)
        .getString("verified_username", "").orEmpty()

    lifecycleScope.launch {
        val localPlays = withContext(Dispatchers.IO) { db.historyCount() }
        if (isFinishing || isDestroyed || card.parent == null) return@launch
        phoneValue.text = LbCardText.plays(localPlays.toLong())

        onlineValue.text = "Loading…"
        val result = withContext(Dispatchers.IO) { ListenBrainzStats.fetchCard(username) }
        if (isFinishing || isDestroyed || card.parent == null) return@launch
        onlineValue.text = LbCardText.online(result)
        val artists = LbCardText.topArtists(result.topArtists)
        if (artists.isNotBlank()) {
            topArtists.text = artists
            topArtists.visibility = View.VISIBLE
        } else {
            topArtists.visibility = View.GONE
        }
        freshness.text = LbCardText.freshness(
            nowSec = System.currentTimeMillis() / 1000L,
            fetchedAtSec = result.fetchedAt,
            error = result.error,
            fromCache = result.fromCache,
        )
    }
}

private fun withAlpha(color: Int, alpha: Int): Int =
    (color and 0x00FFFFFF) or ((alpha and 0xFF) shl 24)
