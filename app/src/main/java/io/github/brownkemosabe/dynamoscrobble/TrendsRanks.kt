package io.github.brownkemosabe.dynamoscrobble

import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope

/** Marks a pick page opened from the listener's own top albums: there is nothing to hide from recommendations. */
internal const val TOP_ALBUMS_LANE = "Top albums"

/** Condensed and heavy: names and figures. The same face as Text.Dynamo in themes.xml. */
internal val DISPLAY_FACE: Typeface by lazy { Typeface.create("sans-serif-condensed", Typeface.BOLD) }

/** Songs played one after another from one album, newest first. A single play is a run of one. [goesOn]: older plays of it were not read. */
data class PlayRun(val plays: List<HistoryListenRow>, val goesOn: Boolean = false) {
    val latest get() = plays.first()
    /** One key per play. A sitting that grows, or whose oldest plays fall out of the read, still shares plays with the one before. */
    val keys get() = plays.map { "${it.listenedAt}|${it.normArtist}|${it.normTitle}" }

    companion object {
        /** At most [max] runs. [more]: there are older plays beyond the last one given. Plays without an album never join: a shared artist alone is not one sitting with a record. */
        fun group(newestFirst: List<HistoryListenRow>, max: Int, more: Boolean = false): List<PlayRun> {
            var reachedEnd = true
            val runs = ArrayList<MutableList<HistoryListenRow>>()
            for (r in newestFirst) {
                val open = runs.lastOrNull()
                val prev = open?.last()
                if (prev != null && r.album.isNotBlank() && r.normArtist == prev.normArtist &&
                    (r.album == prev.album || TrackNormalizer.albumKey(r.album) == TrackNormalizer.albumKey(prev.album))
                ) {
                    open.add(r)
                } else {
                    if (runs.size == max) { reachedEnd = false; break }
                    runs.add(mutableListOf(r))
                }
            }
            return runs.mapIndexed { i, it -> PlayRun(it, goesOn = more && reachedEnd && i == runs.lastIndex) }
        }
    }
}

/** One line of a ranked list: place, cover, name, plays, and a bar that compares it with first place. Place 0 is a plain song row. */
internal fun SettingsActivity.buildRankRow(
    place: Int, entityType: String, artist: String, name: String, under: String, plays: Int, most: Int, album: String = "", hints: ArtHints = ArtHints(), onTap: () -> Unit,
): View = LinearLayout(this).apply {
    gravity = Gravity.CENTER_VERTICAL
    minimumHeight = dp(68)
    isClickable = true
    isFocusable = true
    DesignMotion.pressFeedback(this)
    setOnClickListener { onTap() }
    if (entityType == "artist") androidx.core.view.ViewCompat.replaceAccessibilityAction(this, androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK, getString(R.string.a11y_find_similar, name), null)
    if (place > 0) addView(TextView(context).apply {
        text = place.toString()
        typeface = DISPLAY_FACE
        textSize = 20f
        setTextColor(if (place == 1) currentAccentColor() else getColor(R.color.app_text_secondary))
        minWidth = dp(28)
    })
    val art = ImageView(context)
    addView(art, LinearLayout.LayoutParams(dp(56), dp(56)).apply { marginEnd = dp(12) })
    ArtworkRepository.get(this@buildRankRow).bindArtwork(art, lifecycleScope, entityType, artist, if (entityType == "artist") artist else album.ifBlank { name }, hints = hints)
    addView(LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        fun line(value: String, sp: Float, colour: Int) = addView(TextView(context).apply {
            text = value
            textSize = sp
            setTextColor(getColor(colour))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        line(name, 16f, R.color.app_text_primary)
        if (under.isNotBlank()) line(under, 14f, R.color.app_text_secondary)
        if (place > 0) {
        val share = TrendsCalculator.pctOf(plays, most.coerceAtLeast(1)).coerceIn(1, 100)
        addView(LinearLayout(context).apply {
            weightSum = 100f
            setBackgroundColor(getColor(R.color.app_card_alt))
            addView(View(context).apply { setBackgroundColor(if (place == 1) currentAccentColor() else getColor(R.color.app_text_secondary)) }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, share.toFloat()))
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(3)).apply { topMargin = dp(6) })
        }
    }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    if (place > 0) addView(TextView(context).apply {
        text = formatPlayCount(plays)
        contentDescription = resources.getQuantityString(R.plurals.marks_plays, plays, formatPlayCount(plays))
        textSize = 16f
        fontFeatureSettings = "tnum"
        setTextColor(getColor(R.color.app_text_primary))
        setPadding(dp(12), 0, 0, 0)
    })
}

/** A cover and its name in one tile: the strip joins the lower edge, never covers the art, and is as high on every tile. */
internal fun SettingsActivity.coverTile(side: Int, name: String, artist: String, figure: String, isNew: Boolean, bind: (ImageView) -> Unit, onTap: () -> Unit): View = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    isClickable = true
    isFocusable = true
    contentDescription = listOfNotNull(name, artist, figure, getString(R.string.returns_new).takeIf { isNew }).joinToString(", ")
    DesignMotion.pressFeedback(this)
    setOnClickListener { onTap() }
    addView(ImageView(context).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO; bind(this) }, LinearLayout.LayoutParams(side, side))
    addView(LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(getColor(R.color.app_card_alt))
        setPadding(dp(8), dp(6), dp(8), dp(8))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        fun line(value: CharSequence, sp: Float, colour: Int, lines: Int = 1) = addView(TextView(context).apply { text = value; textSize = sp; setTextColor(colour); maxLines = lines; ellipsize = TextUtils.TruncateAt.END })
        line(name, 14f, getColor(R.color.app_text_primary))
        line(artist, 12f, getColor(R.color.app_text_secondary))
        line(android.text.SpannableStringBuilder(figure).apply {
            if (isNew) { append("  "); val at = length; append(getString(R.string.returns_new)); setSpan(android.text.style.ForegroundColorSpan(currentNewColor()), at, length, 0) }
        }, 12f, getColor(R.color.app_text_primary), lines = 2)
    }, LinearLayout.LayoutParams(side, LinearLayout.LayoutParams.WRAP_CONTENT))
}

/** Two rows of three covers, most played first. Fewer than three albums say too little for a grid. */
internal fun SettingsActivity.drawTopAlbums(host: LinearLayout, albums: List<TopAlbumSummary>) {
    host.removeAllViews()
    if (albums.size < 3) { host.visibility = View.GONE; return }
    host.visibility = View.VISIBLE
    host.addView(TextView(this, null, 0, R.style.Text_Dynamo_Section).apply {
        text = getString(R.string.trends_top_albums)
        isAccessibilityHeading = true
        setPadding(0, 0, 0, dp(12))
    })
    val gap = dp(8)
    val side = ((host.width.takeIf { it > 0 } ?: (resources.displayMetrics.widthPixels - dp(32))) - 2 * gap) / 3
    albums.take(if (albums.size >= 6) 6 else 3).chunked(3).forEachIndexed { r, three ->
        host.addView(LinearLayout(this).apply {
            if (r > 0) setPadding(0, gap, 0, 0)
            three.forEachIndexed { c, a ->
                addView(coverTile(side, a.album, a.artist, resources.getQuantityString(R.plurals.marks_plays, a.count, formatPlayCount(a.count)), false, bind = {
                    ArtworkRepository.get(this@drawTopAlbums).bindArtwork(it, lifecycleScope, "album", a.artist, a.album, hints = ArtHints(a.spotifyUri, a.recordingMbid, a.releaseMbid, albumKnown = true))
                }) {
                    showLinerNotesSheet(DiscoveryPick(artist = a.artist, title = a.album, album = a.album, lane = TOP_ALBUMS_LANE, reason = "", spotifyUri = "", entityType = "album"))
                }, LinearLayout.LayoutParams(side, LinearLayout.LayoutParams.WRAP_CONTENT).apply { if (c > 0) marginStart = gap })
            }
        })
    }
}
