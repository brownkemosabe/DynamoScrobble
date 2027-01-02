package io.github.brownkemosabe.dynamoscrobble

import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The Last 7 days and All time cards on Trends, worked out on the phone. The last saved figures are drawn at once; when a play
 * has been added since, the card says it is updating until the new ones are in. Each card arrives on its own.
 */
internal fun SettingsActivity.renderProfileCard() {
    val host = findViewById<LinearLayout>(R.id.trends_profile_container) ?: return
    if (host.childCount == 0) repeat(2) { host.addView(LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }) }
    val weekSlot = host.getChildAt(0) as LinearLayout
    val profileSlot = host.getChildAt(1) as LinearLayout
    profileCheckJob?.cancel()
    profileCheckJob = lifecycleScope.launch {
        val now = System.currentTimeMillis() / 1000L
        val zone = java.time.ZoneId.systemDefault()
        // A new hour, day or play changes the figures; anything else can reuse the cards on screen.
        val stamp = withContext(Dispatchers.IO) { runCatching { FiguresStamp.of(db.historyStamp(), now, zone) }.getOrNull() } ?: return@launch
        if (stamp == profileStamp) return@launch
        profileStamp = stamp
        profileJob?.cancel()
        profileJob = lifecycleScope.launch {
            launch { figuresPart(stamp, weekSlot) { loadWeek(weekSlot, stamp, now, zone) } }
            launch { figuresPart(stamp, profileSlot) { loadProfile(profileSlot, stamp, now, zone) } }
        }
    }
}

/** Saving is a convenience for next time: failing to save must not lose figures that were worked out correctly. */
private fun SettingsActivity.keep(key: String, value: String) {
    runCatching { db.putAppState(key, value) }.onFailure { android.util.Log.w("Trends", "figures not saved: ${it.javaClass.simpleName}") }
}

/** A count that failed leaves the last figures up with their age, never as if they were current, and is tried again shortly. */
private suspend fun SettingsActivity.figuresPart(stamp: FiguresStamp, slot: LinearLayout, block: suspend () -> Unit) {
    try {
        block()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        android.util.Log.w("Trends", "figures failed: ${e.javaClass.simpleName}")
        slot.minimumHeight = 0
        val title = slot.findViewWithTag<TextView>(FIGURES_TITLE_TAG)
        val at = slot.getTag(R.id.figures_at) as? Long
        if (title != null && at != null) title.text = getString(R.string.figures_from, title.getTag(R.id.figures_name) as? String ?: "", ago(at)) else { slot.removeAllViews(); slot.tag = null }
        if (profileStamp == stamp) profileStamp = null
        profileRetry?.cancel()
        profileRetry = lifecycleScope.launch { kotlinx.coroutines.delay(20_000L); if (tabTrends.visibility == View.VISIBLE) renderProfileCard() }
    }
}

private fun ago(atSec: Long) = LbCardText.age((System.currentTimeMillis() / 1000L - atSec).coerceAtLeast(0L))

private suspend fun SettingsActivity.loadWeek(slot: LinearLayout, stamp: FiguresStamp, now: Long, zone: java.time.ZoneId) {
    val saved = withContext(Dispatchers.IO) { SavedFigures.week(db.getAppState(SavedFigures.WEEK_KEY)) }
    val match = saved?.first?.match(stamp)
    // Yesterday's seven days are not these seven days, so an older copy is not shown.
    if (saved != null && match != FiguresStamp.Match.OLDER) showWeek(slot, saved.second, saved.first.hour * 3600L, updating = match != FiguresStamp.Match.SAME)
    else holdPlace(slot, 185)
    if (match == FiguresStamp.Match.SAME) return
    val started = android.os.SystemClock.elapsedRealtime()
    val week = withContext(Dispatchers.IO) {
        val weekStart = java.time.Instant.ofEpochSecond(now).atZone(zone).toLocalDate().minusDays(6).atStartOfDay(zone).toEpochSecond()
        db.weekRecap(weekStart, now).also { keep(SavedFigures.WEEK_KEY, SavedFigures.encode(stamp, it)) }
    }
    android.util.Log.i("Trends", "week in ${android.os.SystemClock.elapsedRealtime() - started} ms")
    showWeek(slot, week, now, updating = false)
}

private suspend fun SettingsActivity.loadProfile(slot: LinearLayout, stamp: FiguresStamp, now: Long, zone: java.time.ZoneId) {
    val (saved, token) = withContext(Dispatchers.IO) {
        SavedFigures.profile(db.getAppState(SavedFigures.PROFILE_KEY)) to runCatching { SecurePrefs.getSecret(this@loadProfile, "discogs_token") }.getOrDefault("")
    }
    val match = saved?.first?.match(stamp)
    if (saved != null) showProfile(slot, saved.second, saved.first.hour * 3600L, token, updating = match != FiguresStamp.Match.SAME, sameDay = match != FiguresStamp.Match.OLDER)
    else holdPlace(slot, 230)
    if (match == FiguresStamp.Match.SAME) return
    val started = android.os.SystemClock.elapsedRealtime()
    val profile = withContext(Dispatchers.IO) {
        val job = coroutineContext
        db.listeningProfile(now, zone) { job.ensureActive() }.also { keep(SavedFigures.PROFILE_KEY, SavedFigures.encode(stamp, it)) }
    }
    android.util.Log.i("Trends", "all time in ${android.os.SystemClock.elapsedRealtime() - started} ms")
    showProfile(slot, profile, now, token, updating = false, sameDay = true)
}

/** Nothing on hand is right for now: keep the space, so the charts below do not jump, but not a card from an earlier day. */
private fun SettingsActivity.holdPlace(slot: LinearLayout, heightDp: Int) {
    slot.minimumHeight = maxOf(slot.height, dp(heightDp))
    slot.removeAllViews()
    slot.tag = null
}

private fun SettingsActivity.showWeek(slot: LinearLayout, week: WeekRecap, at: Long, updating: Boolean) =
    fillSlot(slot, at, week.takeIf { it.plays > 0 }, R.string.week_title, updating) { weekCard(week) }

/** Streaks and this week's song belong to one day: from an older day they are left out until the new ones are in. */
private fun SettingsActivity.showProfile(slot: LinearLayout, p: ListeningProfile, at: Long, token: String, updating: Boolean, sameDay: Boolean) =
    fillSlot(slot, at, (p to sameDay).takeIf { p.songs > 0 }, R.string.profile_title, updating) { profileCard(p, token, sameDay) }

/** Swaps the card in one step, and only when its figures differ from those on screen. [content] null means there is no card to show. */
private fun SettingsActivity.fillSlot(slot: LinearLayout, at: Long, content: Any?, title: Int, updating: Boolean, build: () -> View) {
    slot.minimumHeight = 0
    if (content == null) { slot.removeAllViews(); slot.tag = null; return }
    if (slot.childCount == 0 || slot.tag != content) {
        val card = build()
        slot.removeAllViews()
        slot.addView(card)
        slot.tag = content
    }
    slot.setTag(R.id.figures_at, at)
    slot.findViewWithTag<TextView>(FIGURES_TITLE_TAG)?.let { t ->
        t.setTag(R.id.figures_name, getString(title))
        t.text = getString(title).let { if (updating) getString(R.string.figures_updating, it) else it }
    }
}

private const val FIGURES_TITLE_TAG = "figures_title"

private fun SettingsActivity.profileCard(p: ListeningProfile, token: String, sameDay: Boolean): View {
    val wrap = LinearLayout.LayoutParams.WRAP_CONTENT
    fun text(value: String, sp: Float, colour: Int, medium: Boolean = false) = TextView(this).apply {
        text = value
        textSize = sp
        setTextColor(colour)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        if (medium) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    val primary = getColor(R.color.app_text_primary)
    val secondary = getColor(R.color.app_text_secondary)
    fun figures(items: List<Pair<String, String>>, sp: Float) = LinearLayout(this).apply {
        for ((value, label) in items) addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, wrap, 1f)
            addView(text(value, sp + 4f, primary).apply { typeface = DISPLAY_FACE })
            addView(text(label, 12f, secondary))
        })
    }
    fun days(n: Int) = if (!sameDay) getString(R.string.trends_placeholder) else resources.getQuantityString(R.plurals.profile_days, n, formatPlayCount(n))
    val body = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, 0, 0, 0)
        addView(text(getString(R.string.profile_title), 20f, primary).apply { typeface = DISPLAY_FACE; isAccessibilityHeading = true; tag = FIGURES_TITLE_TAG; setPadding(0, 0, 0, dp(10)) })
        addView(figures(listOf(days(p.streaks.current) to getString(R.string.profile_current_streak), days(p.streaks.longest) to getString(R.string.profile_longest_streak)), 20f))
        addView(figures(listOf(
            formatPlayCount(p.songs) to getString(R.string.profile_songs),
            formatPlayCount(p.artists) to getString(R.string.profile_artists),
            formatPlayCount(p.albums) to getString(R.string.profile_albums),
        ), 16f).apply { setPadding(0, dp(12), 0, 0) })
    }
    p.obsession?.takeIf { sameDay }?.let { o ->
        val art = ImageView(this).apply { layoutParams = LinearLayout.LayoutParams(dp(56), dp(56)).apply { marginEnd = dp(12) } }
        ArtworkRepository.get(this).bindArtwork(art, lifecycleScope, "album", o.artist, o.album.ifBlank { o.title }, discogsToken = token, hints = ArtHints(albumKnown = o.album.isNotBlank(), track = o.title))
        body.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(14), 0, 0)
            isClickable = true
            isFocusable = true
            DesignMotion.pressFeedback(this)
            addView(art)
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, wrap, 1f)
                addView(text(getString(R.string.profile_obsession), 12f, currentAccentColor()))
                addView(text(TextFix.line(o.title), 16f, primary, medium = true))
                addView(text(TextFix.joinMeta(o.artist, resources.getQuantityString(R.plurals.profile_week_plays, o.plays, formatPlayCount(o.plays))), 12f, secondary))
            })
            setOnClickListener { showSongSheet(SongRef(o.artist, o.title, o.album)) { launchTrackWithPreference(o.artist, o.title, o.album, "") } }
        })
    }
    body.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, wrap).apply { topMargin = resources.getDimensionPixelSize(R.dimen.gap_section) }
    return body
}

private fun SettingsActivity.weekCard(w: WeekRecap): View {
    val wrap = LinearLayout.LayoutParams.WRAP_CONTENT
    val primary = getColor(R.color.app_text_primary)
    val secondary = getColor(R.color.app_text_secondary)
    fun text(value: String, sp: Float, colour: Int, medium: Boolean = false) = TextView(this).apply {
        text = value
        textSize = sp
        setTextColor(colour)
        if (medium) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    val body = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, 0, 0, 0)
        addView(text(getString(R.string.week_title), 20f, primary).apply { typeface = DISPLAY_FACE; isAccessibilityHeading = true; tag = FIGURES_TITLE_TAG })
        val change = w.change
        val compare = when {
            change == null -> getString(R.string.week_no_compare)
            change == 0 -> getString(R.string.week_same)
            change > 0 -> getString(R.string.week_up, change)
            else -> getString(R.string.week_down, -change)
        }
        addView(text(compare, 12f, secondary).apply { setPadding(0, dp(2), 0, dp(10)) })
        addView(LinearLayout(context).apply {
            for ((v, label) in listOfNotNull(w.plays to R.string.song_plays, (w.newArtists to R.string.week_new_artists).takeIf { w.hasPast }, (w.newSongs to R.string.week_new_songs).takeIf { w.hasPast })) {
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, wrap, 1f)
                    addView(text(formatPlayCount(v), 24f, if (label != R.string.song_plays && v > 0) currentNewColor() else primary).apply { typeface = DISPLAY_FACE })
                    addView(text(getString(label), 12f, secondary))
                })
            }
        })
        w.topNew?.takeIf { w.hasPast }?.let { (artist, plays) ->
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(12), 0, 0)
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, wrap, 1f)
                    addView(text(getString(R.string.week_top_new), 12f, currentNewColor()))
                    addView(text(TextFix.joinMeta(artist, resources.getQuantityString(R.plurals.profile_week_plays, plays, formatPlayCount(plays))), 16f, primary, medium = true)
                        .apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
                })
                addView(text(getString(R.string.week_find_similar), 14f, currentAccentColor(), medium = true).apply { setPadding(dp(12), 0, 0, 0) })
                minimumHeight = dp(48)
                isClickable = true
                isFocusable = true
                contentDescription = getString(R.string.a11y_find_similar, artist)
                DesignMotion.pressFeedback(this)
                setOnClickListener { diveDeeperOnArtist(artist) }
            })
        }
    }
    body.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, wrap).apply { topMargin = resources.getDimensionPixelSize(R.dimen.gap_section) }
    return body
}
