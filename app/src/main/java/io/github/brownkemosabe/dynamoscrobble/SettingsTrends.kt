package io.github.brownkemosabe.dynamoscrobble
import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import io.github.brownkemosabe.dynamoscrobble.SettingsActivity.SettingsFragment

// Extension functions of SettingsActivity (split out of the original 2.4k-line class).
// Trends tab: stats, listening clock, taste shift, Music Mix, Spotify/Apple imports, history sync and backfill.
// Members they use are `internal` in SettingsActivity.kt.

/** The plays behind a set of figures. Changes with every new, imported or removed play, and when the window moves on. */
private fun SettingsActivity.trendsStamp(rangeDays: Int): String {
    val now = System.currentTimeMillis() / 1000L
    val localNow = now + java.util.TimeZone.getDefault().getOffset(now * 1000L) / 1000L
    return "$rangeDays|${db.historyStamp()}|${db.tagsVersion.get()}|${java.util.TimeZone.getDefault().id}|${TrendsCacheKey.hourBucketFor(rangeDays, localNow)}"
}

/** While Trends is on screen, redraws it as soon as a play has been added since the last draw. Cheap when nothing changed. */
internal fun SettingsActivity.refreshTrendsIfStale() {
    if (isSettingsOpen || tabTrends.visibility != View.VISIBLE) return
    if (renderTrendsJob?.isActive == true || trendsCheckJob?.isActive == true) return
    trendsCheckJob = lifecycleScope.launch {
        val stamp = withContext(Dispatchers.IO) { trendsStamp(selectedTrendsRangeDays) }
        if (stamp != trendsDrawnStamp && renderTrendsJob?.isActive != true) renderTrends()
    }
}

/** Three lines at most, and none that repeats the top artists or the clock on the same page. */
internal fun shortPalette(text: String) = text.split("\n").map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("On repeat this week") && !it.startsWith("Most of your listening") }.take(3).joinToString("\n")

/** Ranges whose artists have been looked up in this run of the app. */
private val trendsEnrichedRanges = java.util.Collections.synchronizedSet(HashSet<Int>())

/** New-artist counts already worked out, by the state of the history they were read from. */
private val trendsNewArtists = object : java.util.concurrent.ConcurrentHashMap<String, Int>() {}

/**
 * Drops every figure Trends keeps, so the next draw counts all of it again and asks the online account afresh. A new part of the page
 * that keeps its own copy has to be dropped here too: Sync promises the whole page.
 */
internal fun SettingsActivity.forgetTrendsFigures() {
    trendsCache.clear()
    trendsNewArtists.clear()
    trendsEnrichedRanges.clear()
    trendsDrawn.clear()
    trendsDrawnStamp = ""
    profileStamp = null
    returnsStamp = selectedTrendsRangeDays.toString() + "|" // same range, so its records stay on screen until the new ones are in
    cachedThrowbacksVersion = Long.MIN_VALUE
    lbCardDrawnAt = 0L
    ListenBrainzStats.askAgain()
}

/** Draws one section if what it shows has changed, then lets a frame through so a full redraw never blocks a scroll. */
private suspend fun SettingsActivity.trendsSection(host: android.view.ViewGroup, content: Any, draw: () -> Unit) {
    if (host.childCount > 0 && trendsDrawn[host.id] == content) { ArtworkRepository.get(this).retryMissing(host); return }
    draw()
    trendsDrawn[host.id] = content
    kotlinx.coroutines.android.awaitFrame()
}

internal fun SettingsActivity.renderTrends() {
    renderTrendsJob?.cancel()
    renderProfileCard() // beside the report, not after it
    findViewById<TextView>(R.id.btn_throwbacks_shuffle).setTextColor(currentAccentColor())
    val first = lastTrendsRender == null
    val otherRange = lastTrendsRenderRange != selectedTrendsRangeDays
    // On a fresh start the page as last seen comes first, and is counted again right after.
    val saved = if (first) savedTrends?.takeIf { it.range == selectedTrendsRangeDays } else null
    savedTrends = null
    if (first && saved == null) showTrendsLoadingPlaceholders() else tvTrendsSyncStatus.text = getString(R.string.trends_updating)
    renderTrendsJob = lifecycleScope.launch {
        val page = this
        // A range that is ready at once replaces the old one directly. Blanking the page first made every change of range blink.
        val blank = if (!first && otherRange) launch { kotlinx.coroutines.delay(160L); showTrendsLoadingPlaceholders() } else null
        val rangeDays = selectedTrendsRangeDays
        var stamp = ""
        var newArtists = -1
        var genreGroups = emptySet<String>()
        var version = 0L
        lateinit var throwbacksD: kotlinx.coroutines.Deferred<List<DiscoveryPick>>
        val triple = if (saved != null) {
            newArtists = saved.newArtists
            genreGroups = saved.groups
            version = db.historyVersion.value
            Triple(saved.report, saved.plays, EvolutionSnapshot(0.0, 0.0, emptyList(), emptyList(), saved.palette))
        } else withContext(Dispatchers.IO) {
            ensureActive()
            version = db.historyVersion.value
            val now = System.currentTimeMillis() / 1000L
            tagEngine.purgeLegacyTags() // before reading, so old tags are never drawn and then taken away
            stamp = trendsStamp(rangeDays) // read first: a play or a genre that lands during the work triggers another draw
            val tagsAt = db.tagsVersion.get()
            val tagsMap = db.getAllArtistTagsMap()
            val pillars = db.getUserPillars()
            genreGroups = pillars.map { it.name }.toSet()
            val histCount = db.historyCount()
            // Buckets and reuse follow the phone's clock, so yesterday's window is not kept past local midnight.
            val localNow = now + java.util.TimeZone.getDefault().getOffset(now * 1000L) / 1000L
            val today = Math.floorDiv(localNow, 86_400L)
            val key = TrendsCacheKey(
                rangeDays = rangeDays,
                historyCount = histCount,
                newestListenedAt = db.latestHistoryTs(),
                tagCount = tagsAt.toInt(),
                pillarsHash = pillars.hashCode(),
                hourBucket = TrendsCacheKey.hourBucketFor(rangeDays, localNow),
                state = "${db.historyVersion.value}|${java.util.TimeZone.getDefault().id}",
            )
            // Throwbacks search the whole history: reuse them unless the shuffle seed or the history changed. They stand last on the
            // page and are drawn when they are ready; nothing above waits for them.
            val seed = throwbackSeed; val forVersion = version
            throwbacksD = page.async(Dispatchers.IO) {
                if (seed == cachedThrowbacksSeed && forVersion == cachedThrowbacksVersion && today == cachedThrowbacksDay) cachedThrowbacks
                else runCatching { discoveryEngine.generateLocalPicks(seed) }.getOrNull()?.also {
                    cachedThrowbacks = it
                    cachedThrowbacksSeed = seed
                    cachedThrowbacksVersion = forVersion
                    cachedThrowbacksDay = today
                } ?: cachedThrowbacks
            }
            // Same range, same data: draw from memory. Changes after a sync, a range change or edited pillars.
            val computed = trendsCache.get(key) ?: run {
                // Whole local days, the same window the activity strip draws.
                val zone = java.time.ZoneId.systemDefault()
                fun startOfDays(days: Int) = java.time.LocalDate.now(zone).minusDays(days - 1L).atStartOfDay(zone).toEpochSecond()
                val (since, until) = when {
                    TrendsRange.isCustom(rangeDays) -> TrendsRange.bounds(rangeDays, java.time.ZoneId.systemDefault())
                    rangeDays > 0 -> startOfDays(rangeDays) to Long.MAX_VALUE
                    else -> 0L to Long.MAX_VALUE
                }
                val enao: (List<String>) -> EnaoCoord? = { tags -> tagEngine.findEnaoCoord(tags) }
                val job = coroutineContext
                fun report(from: Long, until: Long = Long.MAX_VALUE) = db.withMusicSince(from, until) { rows -> TrendsCalculator.computeStream(rows.onEach { job.ensureActive() }, tagsMap, pillars, enao) }
                // Streamed with no row cap: every listen in the range counts, however large the history.
                val started = android.os.SystemClock.elapsedRealtime()
                // The three windows are independent reads, so they are worked out side by side.
                val fullD = async { report(since, until) }
                val weekD = if (rangeDays == 7) fullD else async { report(startOfDays(7)) }
                val monthD = if (rangeDays == 30) fullD else async { report(startOfDays(30)) }
                val comp = fullD.await()
                ensureActive()
                val rep7 = weekD.await()
                ensureActive()
                val rep30 = monthD.await()
                android.util.Log.i("Trends", "report for $rangeDays days in ${android.os.SystemClock.elapsedRealtime() - started} ms")
                ensureActive()
                val evo = TrendsCalculator.computeEvolution(rep7, rep30, comp, if (rangeDays > 0) "the last $rangeDays days" else "your whole history", pillars.map { it.name }.toSet())
                val firstDay = if (since > 0L) java.time.Instant.ofEpochSecond(since).atZone(zone).toLocalDate() else comp.dailyCounts.firstOrNull()?.let { java.time.LocalDate.ofEpochDay(it.first / 86_400L) }
                val lastDay = minOf(java.time.LocalDate.now(zone), if (until == Long.MAX_VALUE) java.time.LocalDate.MAX else java.time.Instant.ofEpochSecond(until - 1).atZone(zone).toLocalDate())
                val top = comp.topArtists.take(5).map { it.name to it.count }
                if (firstDay != null) comp.evolution = ArtistEvolution.build(top, comp.topTimes, firstDay, lastDay, zone)
                comp.lastPlayAt = db.latestHistoryTs()
                comp.topTracks = comp.topTracks.map { t -> if (t.album.isBlank()) t else db.usualRecord(t.artist, t.title)?.let { u -> t.copy(spotifyUri = u.spotifyUri, recordingMbid = u.recordingMbid.ifBlank { t.recordingMbid }, album = TextFix.line(u.album)) } ?: t }
                Triple(comp, histCount, evo).also { trendsCache.put(key, it) }
            }
            ensureActive()
            newArtists = trendsNewArtists.getOrPut(stamp) {
                val zone = java.time.ZoneId.systemDefault()
                when {
                    TrendsRange.isCustom(rangeDays) -> TrendsRange.bounds(rangeDays, zone).let { (a, b) -> db.newArtistsBetween(a, b) }
                    rangeDays > 0 -> db.newArtistsBetween(java.time.LocalDate.now(zone).minusDays(rangeDays - 1L).atStartOfDay(zone).toEpochSecond(), Long.MAX_VALUE)
                    else -> -1
                }
            }
            computed
        }
        ensureActive()
        // A play landed during the work: figures from before and after it must not meet on one page. A long import gets drawn in between.
        if (db.historyVersion.value != version && trendsRestarts < 3) { trendsRestarts++; blank?.cancel(); renderTrends(); return@launch }
        trendsRestarts = 0
        blank?.cancel()
        val (report, cacheCount, evolution) = triple
        trendsDrawnStamp = stamp
        if (saved == null) renderReturns(report, rangeDays, stamp)
        // Coming back to the tab with nothing new: what is on screen is already right, so leave it alone.
        val shown = lastTrendsRender
        if (shown != null && shown.report === report && lastTrendsRenderRange == rangeDays &&
            report.totalListens > 0 && trendsClockBars.childCount > 0
        ) {
            tvTrendsSyncStatus.text = getString(R.string.ui_local_cache_plays_in_this_range, formatPlayCount(cacheCount), formatPlayCount(report.totalListens))
            refreshOnlineCard(cacheCount, rebuild = false)
            for (id in intArrayOf(R.id.trends_albums_container, R.id.trends_top_artists_container, R.id.trends_top_tracks_container)) ArtworkRepository.get(this@renderTrends).retryMissing(findViewById(id))
            drawThrowbacks(throwbacksD.await())
            return@launch
        }
        // That line compares the last week and month with a longer period, which says nothing about dates the listener picked.
        val until = if (report.lastPlayAt > 0L) "\n" + getString(R.string.palette_until, java.text.SimpleDateFormat("d MMM, HH:mm", Locale.US).format(java.util.Date(report.lastPlayAt * 1000L))) else ""
        tvTrendsEvolution.text = if (TrendsRange.isCustom(rangeDays)) "" else shortPalette(evolution.summaryLine) + until
        findViewById<View>(R.id.card_palette).visibility = if (tvTrendsEvolution.text.isNullOrBlank()) View.GONE else View.VISIBLE

        val rangeChanged = lastTrendsRenderRange != rangeDays
        if (report.totalListens == 0) {
            trendsDrawn.clear()
            // A non-empty local history with an empty range is not the same as "nothing cached": say which it is.
            tvTrendsSyncStatus.text = if (cacheCount > 0) {
                getString(R.string.ui_no_plays_in_range, formatPlayCount(cacheCount))
            } else {
                getString(R.string.ui_independent_explore_mode_0_per)
            }
            findViewById<LinearLayout>(R.id.trends_evolution_container).apply { removeAllViews(); visibility = View.GONE }
            tvKpiListens.text = formatPlayCount(0)
            tvKpiHours.text = String.format(Locale.US, getString(R.string.ui_1fh), 0.0)
            tvKpiArtists.text = formatPlayCount(0)
            tvKpiPeak.text = "-"
            trendsClockBars.removeAllViews()
            renderActivityStrip(emptyList(), rangeDays)
            findViewById<TextView>(R.id.tv_clock_caption)?.text = ""
            trendsPillarsContainer.removeAllViews()
            tvTrendsPillars.visibility = View.GONE
            val exploreGenres = StarterTaste.GENRES.take(8).map { it to it.lowercase(Locale.US) }
            exploreGenres.forEachIndexed { idx, (label, tag) ->
                trendsPillarsContainer.addView(buildProportionRow(label, 25, 0, if (idx == 0) currentAccentColor() else getColor(R.color.app_text_secondary), showPercent = false) {
                    exploreTagInDiscover(tag, label)
                })
            }
            trendsGenresChips.removeAllViews()
            StarterTaste.STYLES.map { it.lowercase(Locale.US) }.shuffled().take(8).forEach { st ->
                val chip = com.google.android.material.chip.Chip(this@renderTrends).apply {
                    text = st.split(' ').joinToString(" ") { w -> w.replaceFirstChar { it.titlecase(Locale.US) } }
                    isCheckable = false
                    textSize = 12f
                    setOnClickListener { exploreTagInDiscover(st, st) }
                }
                trendsGenresChips.addView(chip)
            }
            trendsPlayersBar.removeAllViews()
            trendsPlayersLegend.removeAllViews()
            findViewById<LinearLayout>(R.id.trends_albums_container).removeAllViews()
            trendsTopArtistsContainer.removeAllViews()
            trendsTopTracksContainer.removeAllViews()
            lastTrendsRender = TrendsRenderSnapshot(report, cacheCount, evolution)
            lastTrendsRenderRange = rangeDays
            renderListenBrainzStatsCard(findViewById<LinearLayout>(R.id.lb_stats_container))
            if (saved == null) drawThrowbacks(throwbacksD.await()) // old favourites do not depend on the range
            return@launch
        }
        if (isFinishing || isDestroyed) return@launch
        // Sections are drawn over several frames. Until the last one is in, the page belongs to no range, so a draw that is cut
        // short is never taken for a finished one.
        lastTrendsRenderRange = Int.MIN_VALUE

        tvTrendsSyncStatus.text = getString(
            R.string.ui_local_cache_plays_in_this_range,
            formatPlayCount(cacheCount),
            formatPlayCount(report.totalListens),
        )
        tvKpiListens.text = formatPlayCount(report.totalListens)
        // From a thousand hours on, a tenth says nothing and takes room from the next figure.
        tvKpiHours.text = if (report.totalHours >= 1_000) formatPlayCount(Math.round(report.totalHours).toInt()) + "h" else String.format(Locale.US, getString(R.string.ui_1fh), report.totalHours)
        tvKpiArtists.text = formatPlayCount(report.uniqueArtists)
        // How far the listener ranged: artists met for the first time, or over a whole history, how many genres.
        val genresHeard = report.genreCount
        tvKpiPeak.text = formatPlayCount(if (newArtists >= 0) newArtists else genresHeard)
        tvKpiPeak.setTextColor(if (newArtists > 0) currentNewColor() else getColor(R.color.app_text_primary))
        findViewById<TextView>(R.id.tv_kpi_discovery_label).setText(if (newArtists >= 0) R.string.week_new_artists else R.string.kpi_genres)
        findViewById<TextView>(R.id.tv_clock_caption).text = report.peakHour?.takeIf { report.totalListens > 0 }?.let { getString(R.string.clock_busiest, String.format(Locale.US, "%02d:00", it)) }.orEmpty()

        val albumsHost = findViewById<LinearLayout>(R.id.trends_albums_container)
        trendsSection(albumsHost, report.topAlbums) { drawTopAlbums(albumsHost, report.topAlbums) }

        // 1. 24-Hour Listening Clock
        trendsSection(trendsClockBars, report.hourlyCounts to report.peakHour) {
            trendsClockBars.removeAllViews()
            val maxHourCount = (report.hourlyCounts.maxOrNull() ?: 1).coerceAtLeast(1)
            for (h in 0 until 24) {
                val c = report.hourlyCounts.getOrElse(h) { 0 }
                val bar = View(this@renderTrends)
                val hDp = if (c == 0) 4 else (8 + (52 * c / maxHourCount))
                val lp = LinearLayout.LayoutParams(0, dp(hDp), 1f).apply {
                    marginStart = dp(1)
                    marginEnd = dp(1)
                }
                bar.layoutParams = lp
                val isPeak = h == report.peakHour && c > 0
                val bg = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = dp(3).toFloat()
                    setColor(if (isPeak) currentAccentColor() else if (c > 0) 0xFF636B87.toInt() else 0xFF181A22.toInt())
                }
                bar.background = bg
                trendsClockBars.addView(bar)
            }
        }

        // 1b. Listening activity strip: plays per day, folded into at most 30 bars.
        trendsSection(findViewById<LinearLayout>(R.id.trends_activity_bars), Triple(report.dailyCounts, rangeDays, java.time.LocalDate.now())) {
            renderActivityStrip(report.dailyCounts, rangeDays)
        }

        val mixItems = TrendsCalculator.headlineGenres(report, genreGroups).take(8)
        // 2. Standard Genres (canonical broad genres only, never blended with specific styles)
        trendsSection(trendsPillarsContainer, Triple(mixItems, report.taggedListens, report.totalListens)) {
            trendsPillarsContainer.removeAllViews()
            tvTrendsPillars.visibility = View.GONE
            if (report.taggedListens < report.totalListens) {
                trendsPillarsContainer.addView(TextView(this@renderTrends).apply {
                    text = "Genres are known for ${formatPlayCount(report.taggedListens)} of ${formatPlayCount(report.totalListens)} plays"
                    setTextColor(getColor(R.color.app_text_secondary))
                    textSize = 12f
                })
            }
            mixItems.forEachIndexed { idx, item ->
                trendsPillarsContainer.addView(buildProportionRow(item.name, TrendsCalculator.pctOf(item.count, mixItems[0].count), item.count, if (idx == 0) currentAccentColor() else getColor(R.color.app_text_secondary), totalCount = report.taggedListens) {
                    val tag = item.name.lowercase(Locale.US)
                    exploreTagInDiscover(tag, item.name)
                })
            }
        }

        val styleChips = report.styles.ifEmpty { report.genres.filter { it.name !in genreGroups } }.take(10)
        // 3. Specific Styles Chip Cloud (strictly subgenres/styles, separate from broad Standard Genres)
        trendsSection(trendsGenresChips, styleChips) {
            trendsGenresChips.removeAllViews()
            styleChips.forEach { st ->
                val chip = com.google.android.material.chip.Chip(this@renderTrends).apply {
                    text = "${st.name} (${formatPlayCount(st.count)})"
                    isCheckable = false
                    textSize = 14f
                    chipStrokeWidth = 0f
                    chipBackgroundColor = ColorStateList.valueOf(getColor(R.color.app_card_alt))
                    setOnClickListener {
                        showSubgenreDeepDiveSheet(st.name)
                    }
                }
                trendsGenresChips.addView(chip)
            }
        }

        // Auto-classify untagged active-range artists once per session
        if (!autoEnrichedTrendsOnce && report.artistsByPlays.isNotEmpty()) {
            autoEnrichedTrendsOnce = true
            trendsEnrichedRanges.add(rangeDays)
            lifecycleScope.launch {
                val didEnrich = withContext(Dispatchers.IO) {
                    tagEngine.enrichTopArtists(report.artistsByPlays, maxToFetch = 40) > 0
                }
                if (didEnrich && !isFinishing && !isDestroyed) renderTrends()
            }
        }

        else if (trendsEnrichedRanges.add(rangeDays) && report.artistsByPlays.isNotEmpty()) {
            // An older period has its own artists: learn the genres of the most played ones, a few at a time.
            lifecycleScope.launch {
                val learned = withContext(Dispatchers.IO) { tagEngine.enrichTopArtists(report.artistsByPlays, maxToFetch = 15) > 0 }
                if (learned && !isFinishing && !isDestroyed && selectedTrendsRangeDays == rangeDays) renderTrends()
            }
        }

        // 4. Players Stacked Horizontal Bar + Legend
        trendsSection(trendsPlayersLegend, report.players to report.totalListens) {
            trendsPlayersBar.removeAllViews()
            trendsPlayersLegend.removeAllViews()
            val playerPalette = intArrayOf(0xFFF0834B.toInt(), 0xFF1DB954.toInt(), 0xFFFF4B4B.toInt(), 0xFF5B9BD5.toInt(), 0xFFBB6BD9.toInt())
            report.players.take(5).forEachIndexed { idx, pl ->
                // A player keeps its colour whatever its place in the list.
                val color = when (pl.name) { "Spotify" -> playerPalette[1]; "YouTube Music" -> playerPalette[2]; else -> intArrayOf(playerPalette[0], playerPalette[3], playerPalette[4])[idx % 3] }
                val seg = View(this@renderTrends).apply {
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, pl.count.coerceAtLeast(1).toFloat()).apply {
                        if (idx > 0) marginStart = dp(2)
                    }
                    background = android.graphics.drawable.GradientDrawable().apply {
                        cornerRadius = dp(4).toFloat()
                        setColor(color)
                    }
                }
                trendsPlayersBar.addView(seg)

                val row = LinearLayout(this@renderTrends).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(0, dp(3), 0, dp(3))
                }
                val dot = View(this@renderTrends).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) }
                    background = android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.OVAL
                        setColor(color)
                    }
                }
                val lbl = TextView(this@renderTrends).apply {
                    text = pl.name
                    setTextColor(getColor(R.color.app_text_primary))
                    textSize = 14f
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val valTxt = TextView(this@renderTrends).apply {
                    text = "${TrendsCalculator.formatShare(pl.count, report.playerPlays)} (${formatPlayCount(pl.count)})"
                    setTextColor(getColor(R.color.app_text_secondary))
                    textSize = 12f
                }
                row.minimumHeight = dp(40)
                row.isClickable = true
                row.isFocusable = true
                row.setOnClickListener {
                    startActivity(Intent(this@renderTrends, HistoryActivity::class.java).putExtra(HistoryActivity.EXTRA_PLAYER, pl.name))
                }
                row.addView(dot)
                row.addView(lbl)
                row.addView(valTxt)
                trendsPlayersLegend.addView(row)
            }
            if (report.players.isEmpty()) {
                trendsPlayersLegend.addView(TextView(this@renderTrends).apply {
                    text = "No playback-app plays attributed in this range"
                    setTextColor(getColor(R.color.app_text_secondary))
                    textSize = 12f
                })
            } else {
                val attributedSum = report.playerPlays
                if (attributedSum < report.totalListens) {
                    trendsPlayersLegend.addView(TextView(this@renderTrends).apply {
                        text = getString(R.string.ui_players_attributed_note, formatPlayCount(attributedSum), formatPlayCount(report.totalListens))
                        setTextColor(getColor(R.color.app_text_secondary))
                        textSize = 12f
                        setPadding(0, dp(6), 0, 0)
                    })
                }
            }
        }

        // 5. Top Artists (ranked bars)
        trendsSection(trendsTopArtistsContainer, report.topArtists.take(5)) {
            trendsTopArtistsContainer.removeAllViews()
            report.topArtists.take(5).forEachIndexed { idx, a ->
                trendsTopArtistsContainer.addView(buildRankRow(idx + 1, "artist", a.name, TextFix.line(a.name), "", a.count, report.topArtists[0].count) { diveDeeperOnArtist(a.name) })
            }
        }

        // 6. Top Tracks (1-Tap Play)
        val evolutionHost = findViewById<LinearLayout>(R.id.trends_evolution_container)
        val spread = report.evolution
        evolutionHost.visibility = if (spread == null) View.GONE else View.VISIBLE
        if (spread != null) trendsSection(evolutionHost, spread) { drawArtistEvolution(evolutionHost, spread) }
        trendsSection(trendsTopTracksContainer, report.topTracks.take(5)) {
            trendsTopTracksContainer.removeAllViews()
            report.topTracks.take(5).forEachIndexed { idx, t ->
                trendsTopTracksContainer.addView(buildRankRow(idx + 1, "album", t.artist, TextFix.line(t.title), TextFix.line(t.artist), t.count, report.topTracks[0].count,
                    t.album, ArtHints(t.spotifyUri, t.recordingMbid, albumKnown = t.album.isNotBlank(), track = t.title)) {
                    showSongSheet(SongRef(t.artist, t.title, "", t.spotifyUri)) { launchTrackWithPreference(t.artist, t.title, "", t.spotifyUri) }
                })
            }
        }

        lastTrendsRender = TrendsRenderSnapshot(report, cacheCount, evolution)
        lastTrendsRenderRange = rangeDays
        if (saved != null) { trendsDrawnStamp = ""; renderTrends(); return@launch } // now the real count, drawn over it section by section
        refreshOnlineCard(cacheCount, rebuild = rangeChanged)
        val seen = SavedTrends(rangeDays, report, cacheCount, newArtists, genreGroups, evolution.summaryLine)
        if (!TrendsRange.isCustom(rangeDays)) lifecycleScope.launch(Dispatchers.IO) { runCatching { db.putAppState(SavedTrends.KEY, SavedTrends.encode(seen)) } }
        drawThrowbacks(throwbacksD.await())
    }
}

/** Old favourites and songs caught on the radio, the last section of Trends. */
private suspend fun SettingsActivity.drawThrowbacks(throwbacks: List<DiscoveryPick>) {
    trendsSection(trendsThrowbacksContainer, throwbacks) {
        trendsThrowbacksContainer.removeAllViews()
        if (throwbacks.isEmpty()) {
            trendsThrowbacksContainer.addView(
                TextView(this@drawThrowbacks).apply {
                    text = getString(R.string.ui_no_90_day_throwbacks_or_tunein)
                    setTextColor(getColor(R.color.app_text_secondary))
                    textSize = 12f
                }
            )
        } else {
            val radio = throwbacks.filter { it.lane == "Radio Catch" }
            val old = throwbacks.filter { it.lane != "Radio Catch" }
            val shownOld = old.take(maxOf(3, 6 - radio.size))
            (shownOld + radio.take(6 - shownOld.size)).forEach { tb ->
                trendsThrowbacksContainer.addView(buildRankRow(0, "album", tb.artist, TextFix.line(tb.title), TextFix.joinMeta(TextFix.line(tb.artist), tb.reason), 0, 1,
                    tb.album, ArtHints(tb.spotifyUri, tb.recordingMbid, albumKnown = tb.album.isNotBlank(), track = tb.title)) {
                    showSongSheet(SongRef(tb.artist, tb.title, tb.album, tb.spotifyUri)) { launchTrackWithPreference(tb.artist, tb.title, tb.album, tb.spotifyUri) }
                })
            }
        }
    }
}

/** A new play only updates this phone's count. The card and its charts are rebuilt on a range change or when over 5 minutes old. */
private fun SettingsActivity.refreshOnlineCard(phonePlays: Int, rebuild: Boolean) {
    val host = findViewById<LinearLayout>(R.id.lb_stats_container)
    if (!rebuild && host.childCount > 0 && System.currentTimeMillis() - lbCardDrawnAt <= 5L * 60_000L) {
        lbPhonePlays?.text = LbCardText.plays(phonePlays.toLong())
        return
    }
    // Keep the space while it reloads, so the page does not jump under a reader.
    host.minimumHeight = host.height
    renderListenBrainzStatsCard(host) // lets the height go once its charts are in
}

/** The last completed Trends draw, kept on screen while a refresh computes. */
internal data class TrendsRenderSnapshot(
    val report: TrendsReport,
    val historyCount: Int,
    val evolution: EvolutionSnapshot,
)

/** Loading placeholders: never the XML defaults dressed up as real zeros. */
internal fun SettingsActivity.showTrendsLoadingPlaceholders() {
    tvKpiListens.text = getString(R.string.trends_placeholder)
    tvKpiHours.text = getString(R.string.trends_placeholder)
    tvKpiArtists.text = getString(R.string.trends_placeholder)
    tvKpiPeak.text = getString(R.string.trends_placeholder)
    tvTrendsSyncStatus.text = getString(R.string.trends_loading)
    // Palette and evolution lines describe the old range; clear them rather than show stale wording.
    tvTrendsEvolution.text = ""
    trendsDrawn.clear()
    returnsJob?.cancel()
    findViewById<LinearLayout>(R.id.trends_returns_container)?.removeAllViews()
    // The previous range's charts and lists must not sit under the newly chosen chip.
    listOf(trendsClockBars, trendsPillarsContainer, trendsGenresChips, trendsPlayersBar, trendsPlayersLegend,
        trendsTopArtistsContainer, trendsTopTracksContainer, trendsThrowbacksContainer).forEach { it.removeAllViews() }
    findViewById<LinearLayout>(R.id.trends_activity_bars)?.removeAllViews()
    findViewById<LinearLayout>(R.id.trends_albums_container)?.removeAllViews()
    findViewById<LinearLayout>(R.id.trends_evolution_container)?.apply { removeAllViews(); visibility = View.GONE }
    findViewById<TextView>(R.id.trends_activity_caption)?.text = ""
    findViewById<TextView>(R.id.tv_clock_caption)?.text = ""
    findViewById<LinearLayout>(R.id.lb_stats_container)?.removeAllViews()
    trendsPillarsContainer.removeAllViews()
    tvTrendsPillars.visibility = View.GONE
}

internal fun SettingsActivity.buildProportionRow(
    label: String,
    percent: Int,
    count: Int,
    barColor: Int,
    showPercent: Boolean = true,
    totalCount: Int = 0,
    onClick: (() -> Unit)? = null,
): LinearLayout {
    val container = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(5), 0, dp(5))
        if (onClick != null) {
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }
    val topRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = android.view.Gravity.CENTER_VERTICAL
    }
    val lbl = TextView(this).apply {
        text = label
        setTextColor(getColor(R.color.app_text_primary))
        textSize = 14f
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    }
    val right = TextView(this).apply {
        val shareText = if (totalCount > 0) TrendsCalculator.formatShare(count, totalCount) else "$percent%"
        text = if (showPercent) "$shareText (${formatPlayCount(count)})" else getString(R.string.ui_plays_2, formatPlayCount(count))
        setTextColor(getColor(R.color.app_text_secondary))
        textSize = 12f
    }
    topRow.addView(lbl)
    topRow.addView(right)

    val track = android.widget.FrameLayout(this).apply {
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(6)).apply {
            topMargin = dp(4)
        }
        background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = dp(3).toFloat()
            setColor(0xFF232838.toInt())
        }
    }
    val fillRow = LinearLayout(this).apply {
        layoutParams = android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
        )
        orientation = LinearLayout.HORIZONTAL
    }
    val fill = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, percent.coerceIn(1, 100).toFloat())
        background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = dp(3).toFloat()
            setColor(barColor)
        }
    }
    val rest = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, (100 - percent.coerceIn(1, 100)).toFloat())
    }
    fillRow.addView(fill)
    fillRow.addView(rest)
    track.addView(fillRow)

    container.addView(topRow)
    container.addView(track)
    return container
}

internal fun SettingsActivity.showEditPillarsDialog() {
    val current = db.getUserPillars()
    val layout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(48, 24, 48, 8)
    }
    val etName = EditText(this).apply { hint = "Pillar name (e.g., Post-Rock & Chill)" }
    val etKw = EditText(this).apply { hint = "Comma-separated tags (e.g., post-rock,ambient,shoegaze)" }
    layout.addView(TextView(this).apply {
        text = getString(R.string.ui_current, current.joinToString(", ") { it.name })
        textSize = 12f
    })
    layout.addView(etName)
    layout.addView(etKw)
    AlertDialog.Builder(this)
        .setTitle(getString(R.string.ui_add_update_pillar))
        .setView(layout)
        .setPositiveButton(getString(R.string.ui_save_2)) { _, _ ->
            val n = etName.text.toString().trim()
            val k = etKw.text.toString().trim()
            if (n.isNotEmpty() && k.isNotEmpty()) {
                db.upsertUserPillar(n, k)
                renderTrends()
            }
        }
        .setNegativeButton(getString(R.string.ui_cancel), null)
        .show()
}

internal fun SettingsActivity.runSpotifyImport(uri: Uri) {
    val stayedInSettings = tabSettings.visibility == View.VISIBLE
    if (!stayedInSettings) bottomNav.selectedItemId = R.id.nav_trends
    tvTrendsSyncStatus.text = getString(R.string.ui_importing_spotify_streaming_hi)
    Toast.makeText(this, getString(R.string.ui_importing_spotify_streaming_hi), Toast.LENGTH_SHORT).show()
    lifecycleScope.launch {
        val stats = withContext(Dispatchers.IO) {
            val res = SpotifyImportParser.importFromUri(this@runSpotifyImport, uri, db) { msg ->
                runOnUiThread { tvTrendsSyncStatus.text = msg }
            }
            val topArtists = db.queryMusicSince(0L, limit = 3_000)
                .groupBy { it.normArtist }
                .entries.sortedByDescending { it.value.size }
                .take(25)
                .map { it.value.first().artist }
            tagEngine.enrichTopArtists(
                artists = topArtists,
                maxToFetch = 25,
            )
            res
        }
        if (isFinishing || isDestroyed) return@launch
        val summary = if (stats.followedArtistsSeeded > 0) {
            "Spotify: +${stats.insertedRows} plays • +${stats.followedArtistsSeeded} followed artists"
        } else {
            "Spotify: +${stats.insertedRows} added (${stats.parsedRows} plays, ${stats.skippedShortOrPodcast} skipped)"
        }
        PreferenceManager.getDefaultSharedPreferences(this@runSpotifyImport)
            .edit().putString("last_spotify_import_summary", summary).apply()
        tvTrendsSyncStatus.text = summary
        Toast.makeText(this@runSpotifyImport, summary, Toast.LENGTH_LONG).show()
        (supportFragmentManager.findFragmentById(R.id.settings) as? SettingsFragment)?.refreshDynamicSummaries()
        renderTrends()
        renderNowLiveHistory()
    }
}

internal fun SettingsActivity.runAppleMusicImport(uri: Uri) {
    val stayedInSettings = tabSettings.visibility == View.VISIBLE
    if (!stayedInSettings) bottomNav.selectedItemId = R.id.nav_trends
    tvTrendsSyncStatus.text = getString(R.string.ui_importing_apple_music_play_act)
    Toast.makeText(this, getString(R.string.ui_importing_apple_music_play_act), Toast.LENGTH_SHORT).show()
    lifecycleScope.launch {
        val stats = withContext(Dispatchers.IO) {
            val res = AppleMusicImportParser.importFromUri(this@runAppleMusicImport, uri, db) { msg ->
                runOnUiThread { tvTrendsSyncStatus.text = msg }
            }
            val topArtists = db.queryMusicSince(0L, limit = 3_000)
                .groupBy { it.normArtist }
                .entries.sortedByDescending { it.value.size }
                .take(25)
                .map { it.value.first().artist }
            tagEngine.enrichTopArtists(
                artists = topArtists,
                maxToFetch = 25,
            )
            res
        }
        if (isFinishing || isDestroyed) return@launch
        val summary = "Apple Music: +${stats.insertedRows} added (${stats.parsedRows} plays, ${stats.skippedShortOrPodcast} skipped)"
        PreferenceManager.getDefaultSharedPreferences(this@runAppleMusicImport)
            .edit().putString("last_apple_import_summary", summary).apply()
        tvTrendsSyncStatus.text = summary
        Toast.makeText(this@runAppleMusicImport, summary, Toast.LENGTH_LONG).show()
        (supportFragmentManager.findFragmentById(R.id.settings) as? SettingsFragment)?.refreshDynamicSummaries()
        renderTrends()
        renderNowLiveHistory()
    }
}

internal fun SettingsActivity.runFullBackfillSync(fromSettings: Boolean = false) {
    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    val lbUser = prefs.getString("verified_username", "").orEmpty().trim()
    val lbToken = getEffectiveLbToken()
    if (lbUser.isBlank()) {
        Toast.makeText(this, getString(R.string.ui_connect_listenbrainz_first), Toast.LENGTH_SHORT).show()
        return
    }
    if (!fromSettings) bottomNav.selectedItemId = R.id.nav_trends
    tvTrendsSyncStatus.text = getString(R.string.ui_starting_full_listenbrainz_bac)
    Toast.makeText(this, getString(R.string.ui_starting_full_listenbrainz_bac), Toast.LENGTH_SHORT).show()
    lifecycleScope.launch {
        val (res, total) = withContext(Dispatchers.IO) {
            // A full check walks the whole ListenBrainz history (newest to oldest) and adds only what is missing, so gaps
            // in the middle are filled too. What does not fit in this run carries on in the background.
            val rec = syncManager.reconcileStep(lbUser, lbToken, maxPages = 50, forceWalk = true) { msg ->
                runOnUiThread { tvTrendsSyncStatus.text = msg }
            }
            if (!rec.done) BackgroundJobs.scheduleLbSyncNow(this@runFullBackfillSync)
            rec.inserted to db.historyCount()
        }
        if (isFinishing || isDestroyed) return@launch
        val stored = getString(R.string.ui_full_backfill_added, formatPlayCount(res))
        prefs.edit().putString("last_lb_backfill_summary", stored).apply()
        val summary = summaryWithLiveCount(stored, total)
        tvTrendsSyncStatus.text = summary
        Toast.makeText(this@runFullBackfillSync, summary, Toast.LENGTH_LONG).show()
        (supportFragmentManager.findFragmentById(R.id.settings) as? SettingsFragment)?.refreshDynamicSummaries()
        renderTrends()
        renderNowLiveHistory()
    }
}


/** Draws the listening-activity strip. Weekly bars for a year, monthly-ish for all time, daily for 7 and 30 days; at most 30 bars. */
internal fun SettingsActivity.renderActivityStrip(daily: List<Pair<Long, Int>>, rangeDays: Int) {
    val bars = findViewById<LinearLayout>(R.id.trends_activity_bars) ?: return
    val caption = findViewById<TextView>(R.id.trends_activity_caption) ?: return
    bars.removeAllViews()
    // Ranges with two ends always draw every day of the range (empty days included), so a quiet week does not look like a busy one.
    val padded = if (rangeDays in 1..31) {
        val tz = java.util.TimeZone.getDefault()
        val nowSec = System.currentTimeMillis() / 1000L
        val todayLocal = nowSec + tz.getOffset(nowSec * 1000L) / 1000L
        val today = todayLocal - Math.floorMod(todayLocal, 86_400L)
        val byDay = daily.toMap()
        (rangeDays - 1 downTo 0).map { d -> (today - d * 86_400L) to (byDay[today - d * 86_400L] ?: 0) }
    } else if (TrendsRange.isCustom(rangeDays) && daily.isNotEmpty()) {
        val (a, b) = TrendsRange.days(rangeDays)
        val byDay = daily.toMap()
        (a.toEpochDay()..minOf(b, java.time.LocalDate.now()).toEpochDay()).map { d -> d * 86_400L to (byDay[d * 86_400L] ?: 0) }
    } else daily
    val buckets = TrendsCalculator.bucketDays(padded, 30)
    if (buckets.isEmpty() || buckets.all { it.second == 0 }) {
        caption.text = getString(R.string.trends_activity_empty)
        bars.contentDescription = getString(R.string.trends_activity_empty)
        return
    }
    val max = buckets.maxOf { it.second }.coerceAtLeast(1)
    val peakIdx = buckets.indices.maxByOrNull { buckets[it].second } ?: 0
    val fmt = java.text.SimpleDateFormat("d MMM yyyy", Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
    fun day(sec: Long) = fmt.format(java.util.Date(sec * 1000L))
    // A bar can stand for many days: name both ends.
    fun label(i: Int): String {
        val start = buckets[i].first
        val end = (if (i + 1 < buckets.size) buckets[i + 1].first else padded.last().first + 86_400L) - 86_400L
        val span = if (end > start) "${day(start)} to ${day(end)}" else day(start)
        return "$span \u2022 ${formatPlayCount(buckets[i].second)} plays"
    }
    buckets.forEachIndexed { i, b ->
        val hDp = if (b.second == 0) 2 else 6 + (48 * b.second / max)
        bars.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(hDp), 1f).apply { marginStart = dp(1); marginEnd = dp(1) }
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(2).toFloat()
                setColor(if (i == peakIdx) currentAccentColor() else if (b.second > 0) 0xFF636B87.toInt() else 0xFF181A22.toInt())
            }
            setOnClickListener { caption.text = label(i) }
        })
    }
    caption.text = "Busiest: " + label(peakIdx)
    bars.contentDescription = "Listening activity, peak " + label(peakIdx)
}


/**
 * One-shot import of a listening-history export (JSON, JSONL or CSV) chosen through the system file picker.
 * Nothing leaves the phone. The user sees a preview with the skip counts and confirms before any row is written.
 */
internal fun SettingsActivity.runHistoryImport(uri: Uri) {
    lifecycleScope.launch {
        val parsed = withContext(Dispatchers.IO) {
            runCatching {
                // Read through a byte counter: some providers report no length, so the cap must hold while reading.
                val cap = 32L * 1024L * 1024L
                val bytes = contentResolver.openInputStream(uri)?.use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        // Too big to hold at once: fine when it has one play per line, which is read a line at a time.
                        if (total > cap) return@runCatching contentResolver.openInputStream(uri)?.bufferedReader()?.use { SelfHostedHistoryParser.parseLines(it) }
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                } ?: return@runCatching null
                SelfHostedHistoryParser.parse(TextFix.decodeBytes(bytes), uri.lastPathSegment.orEmpty())
            }.getOrNull()
        }
        if (isFinishing || isDestroyed) return@launch
        if (parsed == null) {
            androidx.appcompat.app.AlertDialog.Builder(this@runHistoryImport)
                .setTitle("Could not read the file")
                .setMessage("The file could not be read as a listening history. Nothing was imported.")
                .setPositiveButton("OK", null).show()
            return@launch
        }
        val skipped = parsed.skippedNoIdentity + parsed.skippedNoTime + parsed.skippedBadTime
        if (parsed.listens.isEmpty()) {
            androidx.appcompat.app.AlertDialog.Builder(this@runHistoryImport)
                .setTitle("Nothing to import")
                .setMessage("No usable plays were found. Skipped: $skipped (no artist or title ${parsed.skippedNoIdentity}, no time ${parsed.skippedNoTime}, bad time ${parsed.skippedBadTime}).")
                .setPositiveButton("OK", null).show()
            return@launch
        }
        val df = java.text.SimpleDateFormat("d MMM yyyy", Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
        val range = "${df.format(java.util.Date(parsed.minTs * 1000L))} to ${df.format(java.util.Date(parsed.maxTs * 1000L))}"
        val extra = buildString {
            if (skipped > 0) append("\n$skipped rows skipped (no artist or title ${parsed.skippedNoIdentity}, no time ${parsed.skippedNoTime}, bad time ${parsed.skippedBadTime}).")
            if (parsed.duplicatesInFile > 0) append("\n${parsed.duplicatesInFile} duplicates inside the file are ignored.")
            if (parsed.truncated > 0) append("\nThe file is very large: ${parsed.truncated} rows beyond the first ${formatPlayCount(SelfHostedHistoryParser.MAX_ROWS)} are not imported.")
        }
        androidx.appcompat.app.AlertDialog.Builder(this@runHistoryImport)
            .setTitle("Import ${formatPlayCount(parsed.listens.size)} plays?")
            .setMessage("$range.$extra\n\nThe file stays on this phone. Plays already in your history, identical to the second, are skipped.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Import") { _, _ -> commitHistoryImport(parsed) }
            .show()
    }
}

private fun SettingsActivity.commitHistoryImport(parsed: ImportParseResult) {
    tvTrendsSyncStatus.text = "Importing ${formatPlayCount(parsed.listens.size)} plays..."
    lifecycleScope.launch {
        val inserted = withContext(Dispatchers.IO) {
            var total = 0
            parsed.listens.chunked(500).forEach { chunk ->
                val rows = chunk.map { l ->
                    HistoryListenRow(
                        id = 0L, source = l.source.ifBlank { "Import" }, artist = l.artist, title = l.title, album = l.album,
                        normArtist = TrackNormalizer.normalizeArtist(l.artist), normTitle = TrackNormalizer.normalizeTitle(l.title),
                        durationMs = l.durationMs, listenedAt = l.listenedAt, recordingMbid = l.recordingMbid, releaseMbid = l.releaseMbid,
                        spotifyUri = l.spotifyUri, genres = emptyList(), pillar = "", theme = "", loved = l.loved,
                    )
                }
                total += db.insertHistoryExact(rows)
            }
            total
        }
        if (isFinishing || isDestroyed) return@launch
        val already = parsed.listens.size - inserted
        val summary = "Import: +${formatPlayCount(inserted)} added, ${formatPlayCount(already)} already in your history"
        PreferenceManager.getDefaultSharedPreferences(this@commitHistoryImport)
            .edit().putString("last_history_import_summary", summary).apply()
        tvTrendsSyncStatus.text = summary
        Toast.makeText(this@commitHistoryImport, summary, Toast.LENGTH_LONG).show()
        (supportFragmentManager.findFragmentById(R.id.settings) as? SettingsFragment)?.refreshDynamicSummaries()
        renderTrends()
        renderNowLiveHistory()
    }
}
