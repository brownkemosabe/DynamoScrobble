package io.github.brownkemosabe.dynamoscrobble

import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Works the panel out after the report is drawn, from the same pass over the plays, and swaps it in one step. */
internal fun SettingsActivity.renderReturns(report: TrendsReport, rangeDays: Int, stamp: String) {
    val host = findViewById<LinearLayout>(R.id.trends_returns_container) ?: return
    if (stamp == returnsStamp && host.childCount > 0) {
        ArtworkRepository.get(this).retryMissing(host)
        // The same plays under other tags: the panel stands, and the new report lets go of its tallies.
        report.returns?.let { l -> lifecycleScope.launch(Dispatchers.IO) { runCatching { l.work(RecordReturns.minDays(rangeDays)) } } }
        return
    }
    returnsJob?.cancel()
    val otherRange = returnsStamp.substringBefore('|') != stamp.substringBefore('|')
    // Another range's records must not stay under the new chip; their place is kept so nothing below moves.
    if (otherRange && host.childCount > 0) { host.minimumHeight = host.height; host.removeAllViews() }
    returnsStamp = stamp
    val ledger = report.returns
    if (ledger == null || report.totalListens == 0) { host.removeAllViews(); host.minimumHeight = 0; host.visibility = View.GONE; return }
    returnsJob = lifecycleScope.launch {
        val shown = withContext(Dispatchers.IO) {
            runCatching {
                val zone = java.time.ZoneId.systemDefault()
                val since = when {
                    TrendsRange.isCustom(rangeDays) -> TrendsRange.bounds(rangeDays, zone).first
                    rangeDays > 0 -> java.time.LocalDate.now(zone).minusDays(rangeDays - 1L).atStartOfDay(zone).toEpochSecond()
                    else -> 0L
                }
                val started = android.os.SystemClock.elapsedRealtime()
                db.markNew(ledger.work(RecordReturns.minDays(rangeDays)), since).also { android.util.Log.i("Trends", "returns in ${android.os.SystemClock.elapsedRealtime() - started} ms") }
            }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull()?.takeIf { TrendsQa.returns(it, rangeDays) }
        }
        if (stamp != returnsStamp) return@launch
        if (shown == null) {
            android.util.Log.w("Trends", "returns: hidden by the quality check")
            host.removeAllViews(); host.minimumHeight = 0; host.visibility = View.GONE; returnsStamp = ""
            return@launch
        }
        host.visibility = View.VISIBLE
        if (host.childCount == 0 || host.tag != shown) { drawReturns(host, shown); host.tag = shown } else ArtworkRepository.get(this@renderReturns).retryMissing(host)
        host.minimumHeight = 0
    }
}

private fun SettingsActivity.line(value: String, sp: Float, colour: Int, lines: Int = 1) = TextView(this).apply {
    text = value
    textSize = sp
    setTextColor(colour)
    maxLines = lines
    ellipsize = TextUtils.TruncateAt.END
}

private fun SettingsActivity.openReturn(i: ReturnItem, songs: Boolean) {
    val s = i.sample
    if (songs) showSongSheet(SongRef(s)) { launchTrackWithPreference(s.artist, s.title, s.album, s.spotifyUri) }
    else showLinerNotesSheet(DiscoveryPick(artist = i.artist, title = i.name, album = i.name, lane = TOP_ALBUMS_LANE, reason = "", spotifyUri = "", entityType = "album"))
}

private fun SettingsActivity.bindReturn(art: ImageView, i: ReturnItem, songs: Boolean) {
    val s = i.sample
    ArtworkRepository.get(this).bindArtwork(art, lifecycleScope, "album", s.artist, s.album.ifBlank { s.title },
        hints = ArtHints(s.spotifyUri, s.recordingMbid, s.releaseMbid, albumKnown = s.album.isNotBlank(), track = if (songs) s.title else ""))
}

private fun SettingsActivity.drawReturns(host: LinearLayout, r: RecordReturns) {
    host.removeAllViews()
    val white = getColor(R.color.app_text_primary)
    val grey = getColor(R.color.app_text_secondary)
    host.addView(TextView(this, null, 0, R.style.Text_Dynamo_Section).apply { setText(if (r.songs) R.string.returns_songs_title else R.string.returns_title); isAccessibilityHeading = true })
    fun days(n: Int) = resources.getQuantityString(R.plurals.returns_days, n, formatPlayCount(n))
    fun tappable(v: LinearLayout, i: ReturnItem) = v.apply {
        isClickable = true
        isFocusable = true
        contentDescription = listOfNotNull(i.name, i.artist, days(i.days), getString(R.string.returns_new).takeIf { i.isNew }).joinToString(", ")
        DesignMotion.pressFeedback(this)
        setOnClickListener { openReturn(i, r.songs) }
    }
    if (r.items.isEmpty()) {
        host.addView(line(resources.getQuantityString(R.plurals.returns_nothing, r.minDays, r.minDays), 14f, grey).apply { setPadding(0, dp(8), 0, 0) })
    } else {
        host.addView(line(getString(if (r.songs) R.string.returns_songs_about else R.string.returns_about), 14f, grey, 2).apply { setPadding(0, dp(2), 0, dp(12)) })
        val lead = r.items[0]
        host.addView(tappable(LinearLayout(this), lead).apply {
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(getColor(R.color.app_card_alt))
            addView(ImageView(context).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO; bindReturn(this, lead, r.songs) }, LinearLayout.LayoutParams(dp(136), dp(136)))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(4), dp(12), dp(4))
                addView(line(formatPlayCount(lead.days), 48f, currentAccentColor()).apply { typeface = DISPLAY_FACE; includeFontPadding = false })
                addView(line(getString(R.string.returns_different_days), 14f, white))
                addView(line(lead.name, 20f, white, 1).apply { typeface = DISPLAY_FACE; setPadding(0, dp(6), 0, 0) })
                addView(line(lead.artist, 14f, grey))
                if (lead.isNew) addView(line(getString(R.string.returns_new), 14f, currentNewColor()))
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        })
        val rest = r.items.drop(1)
        if (rest.isNotEmpty()) {
            val gap = dp(8)
            val side = ((host.width.takeIf { it > 0 } ?: (resources.displayMetrics.widthPixels - dp(32))) - 2 * gap) / 3
            host.addView(LinearLayout(this).apply {
                isBaselineAligned = false
                setPadding(0, gap, 0, 0)
                rest.forEachIndexed { n, i ->
                    addView(coverTile(side, i.name, i.artist, days(i.days), i.isNew, bind = { bindReturn(it, i, r.songs) }) { openReturn(i, r.songs) },
                        LinearLayout.LayoutParams(side, LinearLayout.LayoutParams.WRAP_CONTENT).apply { if (n > 0) marginStart = gap })
                }
            })
        }
    }
    r.sitting?.let { s ->
        val first = s.plays.last()
        val what = listOfNotNull(resources.getQuantityString(R.plurals.returns_sitting_songs, s.songs, formatPlayCount(s.songs)), s.minutes?.let { if (it >= 60) getString(R.string.returns_hours, it / 60, it % 60) else getString(R.string.returns_minutes, it) }, TextFix.line(first.album), mainArtist(s)).joinToString(", ")
        host.addView(line(getString(R.string.returns_sitting, what), 14f, white, 3).apply {
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(48)
            setPadding(0, dp(12), 0, dp(4))
            isClickable = true
            isFocusable = true
            DesignMotion.pressFeedback(this)
            setOnClickListener { showSitting(s) }
        })
    }
    if (!r.songs && r.withoutAlbum > 0) host.addView(line(resources.getQuantityString(R.plurals.returns_no_album, r.withoutAlbum, formatPlayCount(r.withoutAlbum)), 12f, grey, 2).apply { setPadding(0, dp(4), 0, 0) })
}

/** The name most of the songs share. */
private fun mainArtist(s: AlbumSitting) = TextFix.line(TrackNormalizer.primaryArtist(s.plays.groupingBy { it.artist }.eachCount().maxByOrNull { it.value }!!.key))

/** The songs of the sitting, in the order they were played. A song played twice is listed once, as it is counted. */
private fun SettingsActivity.showSitting(s: AlbumSitting) {
    val dialog = BottomSheetDialog(this)
    val first = s.plays.first()
    val zone = java.time.ZoneId.systemDefault()
    val root = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(20), dp(20), dp(24))
        setBackgroundColor(getColor(R.color.app_card))
        addView(line(TextFix.line(s.plays.last().album), 24f, getColor(R.color.app_text_primary), 3).apply { typeface = DISPLAY_FACE })
        val day = java.time.Instant.ofEpochSecond(first.listenedAt).atZone(zone).format(java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy", java.util.Locale.US))
        addView(line(TextFix.joinMeta(mainArtist(s), day), 14f, getColor(R.color.app_text_secondary), 2).apply { setPadding(0, dp(4), 0, dp(12)) })
    }
    for (p in s.plays.distinctBy { it.normTitle }) root.addView(line(TextFix.line(p.title), 16f, getColor(R.color.app_text_primary), 2).apply {
        gravity = Gravity.CENTER_VERTICAL
        minHeight = dp(48)
        isClickable = true
        isFocusable = true
        setOnClickListener { dialog.dismiss(); showSongSheet(SongRef(p)) { launchTrackWithPreference(p.artist, p.title, p.album, p.spotifyUri) } }
    })
    showScrollableSheet(dialog, root)
}
