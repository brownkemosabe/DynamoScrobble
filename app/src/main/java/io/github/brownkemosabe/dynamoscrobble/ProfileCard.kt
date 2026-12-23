package io.github.brownkemosabe.dynamoscrobble

import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import com.google.android.material.card.MaterialCardView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The all-time card on Trends: streaks, library size and this week's most-played song. Worked out on the phone. */
internal fun SettingsActivity.renderProfileCard(historyStamp: String) {
    val host = findViewById<LinearLayout>(R.id.trends_profile_container) ?: return
    val now = System.currentTimeMillis() / 1000L
    val zone = java.time.ZoneId.systemDefault()
    // A new hour, day or play changes the figures; anything else can reuse the card on screen.
    val key = "$historyStamp|${now / 3600L}|${HistoryDays.dayOf(now, zone)}|$zone"
    if (key == profileKey && host.childCount > 0) return
    profileKey = key
    // Hold the card's place on the first visit, so the charts below do not jump when it arrives.
    if (host.childCount == 0) host.minimumHeight = dp(270)
    lifecycleScope.launch {
        val started = android.os.SystemClock.elapsedRealtime()
        val loaded = withContext(Dispatchers.IO) {
            runCatching {
                val weekStart = java.time.Instant.ofEpochSecond(now).atZone(zone).toLocalDate().minusDays(6).atStartOfDay(zone).toEpochSecond()
                Triple(db.listeningProfile(now, zone), SecurePrefs.getSecret(this@renderProfileCard, "discogs_token"), db.weekRecap(weekStart, now))
            }.getOrNull()
        }
        if (key != profileKey) return@launch
        if (loaded == null) { profileKey = ""; host.minimumHeight = 0; return@launch }
        android.util.Log.i("Trends", "profile in ${android.os.SystemClock.elapsedRealtime() - started} ms")
        val (p, token, week) = loaded
        host.minimumHeight = 0
        host.removeAllViews()
        if (week.plays > 0) host.addView(weekCard(week))
        if (p.songs > 0) host.addView(profileCard(p, token))
    }
}

private fun SettingsActivity.profileCard(p: ListeningProfile, token: String): View {
    val wrap = LinearLayout.LayoutParams.WRAP_CONTENT
    val match = LinearLayout.LayoutParams.MATCH_PARENT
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
            addView(text(value, sp, primary, medium = true))
            addView(text(label, 12f, secondary))
        })
    }
    fun days(n: Int) = resources.getQuantityString(R.plurals.profile_days, n, formatPlayCount(n))
    val body = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(14), dp(14), dp(14))
        addView(text(getString(R.string.profile_title), 15f, primary, medium = true).apply { setPadding(0, 0, 0, dp(10)) })
        addView(figures(listOf(days(p.streaks.current) to getString(R.string.profile_current_streak), days(p.streaks.longest) to getString(R.string.profile_longest_streak)), 20f))
        addView(figures(listOf(
            formatPlayCount(p.songs) to getString(R.string.profile_songs),
            formatPlayCount(p.artists) to getString(R.string.profile_artists),
            formatPlayCount(p.albums) to getString(R.string.profile_albums),
        ), 16f).apply { setPadding(0, dp(12), 0, 0) })
    }
    p.obsession?.let { o ->
        val art = ImageView(this).apply { layoutParams = LinearLayout.LayoutParams(dp(56), dp(56)).apply { marginEnd = dp(12) } }
        ArtworkRepository.get(this).bindArtwork(art, lifecycleScope, "album", o.artist, o.album.ifBlank { o.title }, discogsToken = token)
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
                addView(text(TextFix.line(o.title), 15f, primary, medium = true))
                addView(text(TextFix.joinMeta(o.artist, resources.getQuantityString(R.plurals.profile_week_plays, o.plays, formatPlayCount(o.plays))), 12f, secondary))
            })
            setOnClickListener { showSongSheet(SongRef(o.artist, o.title, o.album)) { launchTrackWithPreference(o.artist, o.title, o.album, "") } }
        })
    }
    return MaterialCardView(this).apply {
        layoutParams = LinearLayout.LayoutParams(match, wrap).apply { topMargin = dp(10) }
        setCardBackgroundColor(getColor(R.color.app_card))
        radius = dp(16).toFloat()
        cardElevation = 0f
        strokeColor = getColor(R.color.app_stroke)
        strokeWidth = dp(1)
        addView(body)
    }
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
        setPadding(dp(14), dp(14), dp(14), dp(14))
        addView(text(getString(R.string.week_title), 15f, primary, medium = true))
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
                    addView(text(formatPlayCount(v), 20f, primary, medium = true))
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
                    addView(text(getString(R.string.week_top_new), 12f, currentAccentColor()))
                    addView(text(TextFix.joinMeta(artist, resources.getQuantityString(R.plurals.profile_week_plays, plays, formatPlayCount(plays))), 15f, primary, medium = true)
                        .apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
                })
                addView(text(getString(R.string.week_find_similar), 13f, currentAccentColor(), medium = true).apply { setPadding(dp(12), 0, 0, 0) })
                minimumHeight = dp(48)
                isClickable = true
                isFocusable = true
                contentDescription = getString(R.string.a11y_find_similar, artist)
                DesignMotion.pressFeedback(this)
                setOnClickListener { diveDeeperOnArtist(artist) }
            })
        }
    }
    return MaterialCardView(this).apply {
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, wrap).apply { topMargin = dp(10) }
        setCardBackgroundColor(getColor(R.color.app_card))
        radius = dp(16).toFloat()
        cardElevation = 0f
        strokeColor = getColor(R.color.app_stroke)
        strokeWidth = dp(1)
        addView(body)
    }
}
