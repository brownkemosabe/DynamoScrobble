package com.example.listenbrainzpoweramp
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import com.example.listenbrainzpoweramp.SettingsActivity.SettingsFragment

// Extension functions of SettingsActivity (split out of the original 2.4k-line class).
// Trends tab: stats, listening clock, taste shift, Music Mix, Spotify/Apple imports, history sync and backfill.
// Members they use are `internal` in SettingsActivity.kt.

internal fun SettingsActivity.renderTrends() {
    renderTrendsJob?.cancel()
    findViewById<TextView>(R.id.btn_throwbacks_shuffle).setTextColor(currentAccentColor())
    if (lastTrendsRender == null || lastTrendsRenderRange != selectedTrendsRangeDays) showTrendsLoadingPlaceholders() else tvTrendsSyncStatus.text = getString(R.string.trends_updating)
    renderTrendsJob = lifecycleScope.launch {
        val rangeDays = selectedTrendsRangeDays
        val (triple, throwbacks) = withContext(Dispatchers.IO) {
            ensureActive()
            val now = System.currentTimeMillis() / 1000L
            val tagsMap = db.getAllArtistTagsMap()
            val pillars = db.getUserPillars()
            val histCount = db.historyCount()
            val key = TrendsCacheKey(
                rangeDays = rangeDays,
                historyCount = histCount,
                newestListenedAt = db.latestHistoryTs(),
                tagCount = tagsMap.size,
                pillarsHash = pillars.hashCode(),
                hourBucket = TrendsCacheKey.hourBucketFor(rangeDays, now),
            )
            // Same range, same data: draw from memory. Changes after a sync, a range change or edited pillars.
            val computed = trendsCache.get(key) ?: run {
                val since = if (rangeDays > 0) now - (rangeDays.toLong() * 86_400L) else 0L
                // Streamed with no row cap: every listen in the range counts, however large the history.
                val enao: (List<String>) -> EnaoCoord? = { tags -> tagEngine.findEnaoCoord(tags) }
                val comp = db.withHistorySince(since) { TrendsCalculator.computeStream(it, tagsMap, pillars, enao) }
                ensureActive()
                val rep7 = if (rangeDays == 7) comp else db.withHistorySince(now - 7L * 86_400L) { TrendsCalculator.computeStream(it, tagsMap, pillars, enao) }
                ensureActive()
                val rep30 = if (rangeDays == 30) comp else db.withHistorySince(now - 30L * 86_400L) { TrendsCalculator.computeStream(it, tagsMap, pillars, enao) }
                ensureActive()
                val evo = TrendsCalculator.computeEvolution(rep7, rep30, comp, if (rangeDays > 0) "the last $rangeDays days" else "your whole history", pillars.map { it.name }.toSet())
                Triple(comp, histCount, evo).also { trendsCache.put(key, it) }
            }
            ensureActive()
            // Throwbacks are a whole-history pick: reuse them unless the shuffle seed or the history changed.
            val picks = if (throwbackSeed == cachedThrowbacksSeed && computed.second == cachedThrowbacksCount) {
                cachedThrowbacks
            } else {
                discoveryEngine.generateLocalPicks(throwbackSeed).also {
                    cachedThrowbacks = it
                    cachedThrowbacksSeed = throwbackSeed
                    cachedThrowbacksCount = computed.second
                }
            }
            computed to picks
        }
        ensureActive()
        val (report, cacheCount, evolution) = triple
        tvTrendsEvolution.text = evolution.summaryLine

        if (report.totalListens == 0) {
            // A non-empty local history with an empty range is not the same as "nothing cached": say which it is.
            tvTrendsSyncStatus.text = if (cacheCount > 0) {
                getString(R.string.ui_no_plays_in_range, formatPlayCount(cacheCount))
            } else {
                getString(R.string.ui_independent_explore_mode_0_per)
            }
            tvKpiListens.text = formatPlayCount(0)
            tvKpiHours.text = String.format(Locale.US, getString(R.string.ui_1fh), 0.0)
            tvKpiArtists.text = formatPlayCount(0)
            tvKpiPeak.text = "-"
            trendsClockBars.removeAllViews()
            trendsPillarsContainer.removeAllViews()
            tvTrendsPillars.visibility = View.GONE
            val exploreGenres = listOf(
                "Jazz" to "jazz",
                "Soul" to "soul",
                "Blues" to "blues",
                "Rock" to "rock",
                "Folk" to "folk",
                "Electronic" to "electronic",
            )
            val mixPalette = intArrayOf(0xFFF0834B.toInt(), 0xFF5B9BD5.toInt(), 0xFF6FCF97.toInt(), 0xFFBB6BD9.toInt())
            exploreGenres.forEachIndexed { idx, (label, tag) ->
                trendsPillarsContainer.addView(buildProportionRow(label, 25, 0, mixPalette[idx % mixPalette.size], showPercent = false) {
                    exploreTagInDiscover(tag, label)
                })
            }
            trendsGenresChips.removeAllViews()
            listOf("modal jazz", "post-bop", "progressive rock", "post-rock", "neo-soul", "delta blues", "ambient", "hindustani").forEach { st ->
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
            trendsTopArtistsContainer.removeAllViews()
            trendsTopTracksContainer.removeAllViews()
            trendsThrowbacksContainer.removeAllViews()
            lastTrendsRender = TrendsRenderSnapshot(report, cacheCount, evolution, throwbacks)
            lastTrendsRenderRange = rangeDays
            renderListenBrainzStatsCard(findViewById<LinearLayout>(R.id.lb_stats_container))
            return@launch
        }
        if (isFinishing || isDestroyed) return@launch

        tvTrendsSyncStatus.text = getString(
            R.string.ui_local_cache_plays_in_this_range,
            formatPlayCount(cacheCount),
            formatPlayCount(report.totalListens),
        )
        tvKpiListens.text = formatPlayCount(report.totalListens)
        tvKpiHours.text = String.format(Locale.US, getString(R.string.ui_1fh), report.totalHours)
        tvKpiArtists.text = formatPlayCount(report.uniqueArtists)
        tvKpiPeak.text = report.peakHour?.let { String.format(Locale.US, "%02d:00", it) } ?: "-"

        // 1. 24-Hour Listening Clock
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
                setColor(if (isPeak) currentAccentColor() else if (c > 0) 0xFF3E4458.toInt() else 0xFF181A22.toInt())
            }
            bar.background = bg
            trendsClockBars.addView(bar)
        }

        // 2. Standard Genres (canonical broad genres only, never blended with specific styles)
        trendsPillarsContainer.removeAllViews()
        tvTrendsPillars.visibility = View.GONE
        val mixPalette = intArrayOf(0xFFF0834B.toInt(), 0xFF5B9BD5.toInt(), 0xFF6FCF97.toInt(), 0xFFBB6BD9.toInt(), 0xFFF2C94C.toInt())
        val genreGroups = db.getUserPillars().map { it.name }.toSet()
        val mixItems = TrendsCalculator.headlineGenres(report, genreGroups).take(8)
        mixItems.forEachIndexed { idx, item ->
            trendsPillarsContainer.addView(buildProportionRow(item.name, item.percent, item.count, mixPalette[idx % mixPalette.size]) {
                val tag = item.name.lowercase(Locale.US)
                exploreTagInDiscover(tag, item.name)
            })
        }

        // 3. Specific Styles Chip Cloud (strictly subgenres/styles, separate from broad Standard Genres)
        trendsGenresChips.removeAllViews()
        val styleChips = report.styles.ifEmpty {
            report.genres.filter { it.name !in genreGroups }
        }
        styleChips.take(10).forEach { st ->
            val chip = com.google.android.material.chip.Chip(this@renderTrends).apply {
                text = "${st.name} (${st.count})"
                isCheckable = false
                textSize = 12f
                setOnClickListener {
                    showSubgenreDeepDiveSheet(st.name)
                }
            }
            trendsGenresChips.addView(chip)
        }

        // Auto-classify untagged active-range artists once per session
        if (!autoEnrichedTrendsOnce && report.topArtists.isNotEmpty()) {
            autoEnrichedTrendsOnce = true
            lifecycleScope.launch {
                val didEnrich = withContext(Dispatchers.IO) {
                    val lfmKey = SecurePrefs.getSecret(this@renderTrends, "lfm_api_key")
                    val dgToken = SecurePrefs.getSecret(this@renderTrends, "discogs_token")
                    val topNames = report.topArtists.take(15).map { it.name }
                    tagEngine.enrichTopArtists(lfmKey, topNames, maxToFetch = 12, discogsToken = dgToken) > 0
                }
                if (didEnrich && !isFinishing && !isDestroyed) renderTrends()
            }
        }

        // 4. Players Stacked Horizontal Bar + Legend
        trendsPlayersBar.removeAllViews()
        trendsPlayersLegend.removeAllViews()
        val playerPalette = intArrayOf(0xFFF0834B.toInt(), 0xFF1DB954.toInt(), 0xFFFF4B4B.toInt(), 0xFF5B9BD5.toInt(), 0xFFBB6BD9.toInt())
        report.players.take(5).forEachIndexed { idx, pl ->
            val color = playerPalette[idx % playerPalette.size]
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
                textSize = 13f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val valTxt = TextView(this@renderTrends).apply {
                text = "${pl.percent}% (${formatPlayCount(pl.count)})"
                setTextColor(getColor(R.color.app_text_secondary))
                textSize = 12f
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
            val attributedSum = report.players.sumOf { it.count }
            if (attributedSum < report.totalListens) {
                trendsPlayersLegend.addView(TextView(this@renderTrends).apply {
                    text = getString(R.string.ui_players_attributed_note, formatPlayCount(attributedSum), formatPlayCount(report.totalListens))
                    setTextColor(getColor(R.color.app_text_secondary))
                    textSize = 11f
                    setPadding(0, dp(6), 0, 0)
                })
            }
        }

        // 5. Top Artists (ranked bars)
        trendsTopArtistsContainer.removeAllViews()
        val maxArt = (report.topArtists.firstOrNull()?.count ?: 1).coerceAtLeast(1)
        report.topArtists.take(5).forEachIndexed { idx, a ->
            val pct = ((a.count * 100.0) / maxArt).toInt().coerceIn(8, 100)
            trendsTopArtistsContainer.addView(
                buildProportionRow("#${idx + 1}  ${a.name}", pct, a.count, 0xFF5B9BD5.toInt(), showPercent = false)
            )
        }

        // 6. Top Tracks (1-Tap Play)
        trendsTopTracksContainer.removeAllViews()
        report.topTracks.take(5).forEachIndexed { idx, t ->
            val row = LinearLayout(this@renderTrends).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, dp(5), 0, dp(5))
            }
            val col = LinearLayout(this@renderTrends).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val titleTv = TextView(this@renderTrends).apply {
                text = "#${idx + 1}  ${t.title}"
                setTextColor(getColor(R.color.app_text_primary))
                textSize = 13f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            val subTv = TextView(this@renderTrends).apply {
                text = getString(R.string.ui_plays, t.artist, formatPlayCount(t.count))
                setTextColor(getColor(R.color.app_text_secondary))
                textSize = 11f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            col.addView(titleTv)
            col.addView(subTv)
            val playBtn = MaterialButton(this@renderTrends, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = getString(R.string.card_play)
                textSize = 11f
                minHeight = dp(48); minimumHeight = dp(48); layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                insetTop = 0
                insetBottom = 0
                setPadding(dp(10), 0, dp(10), 0)
                setOnClickListener { launchTrackWithPreference(t.artist, t.title, "", t.spotifyUri) }
            }
            row.addView(col)
            row.addView(playBtn)
            trendsTopTracksContainer.addView(row)
        }

        // 7. Throwbacks & Radio Catch (historical plays & TuneIn catches)
        trendsThrowbacksContainer.removeAllViews()
        if (throwbacks.isEmpty()) {
            trendsThrowbacksContainer.addView(
                TextView(this@renderTrends).apply {
                    text = getString(R.string.ui_no_90_day_throwbacks_or_tunein)
                    setTextColor(getColor(R.color.app_text_secondary))
                    textSize = 12f
                }
            )
        } else {
            throwbacks.take(6).forEach { tb ->
                val row = LinearLayout(this@renderTrends).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(0, dp(5), 0, dp(5))
                }
                val col = LinearLayout(this@renderTrends).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                col.addView(TextView(this@renderTrends).apply {
                    text = tb.title
                    setTextColor(getColor(R.color.app_text_primary))
                    textSize = 13f
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
                col.addView(TextView(this@renderTrends).apply {
                    text = TextFix.joinMeta(tb.artist, tb.reason)
                    setTextColor(getColor(R.color.app_text_secondary))
                    textSize = 11f
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
                val playBtn = MaterialButton(this@renderTrends, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    text = getString(R.string.card_play)
                    textSize = 11f
                    minHeight = dp(48); minimumHeight = dp(48); layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    insetTop = 0
                    insetBottom = 0
                    setPadding(dp(10), 0, dp(10), 0)
                    setOnClickListener { launchTrackWithPreference(tb.artist, tb.title, tb.album, tb.spotifyUri) }
                }
                row.addView(col)
                row.addView(playBtn)
                trendsThrowbacksContainer.addView(row)
            }
        }
        lastTrendsRender = TrendsRenderSnapshot(report, cacheCount, evolution, throwbacks)
        lastTrendsRenderRange = rangeDays
        renderListenBrainzStatsCard(findViewById<LinearLayout>(R.id.lb_stats_container))
    }
}

/** The last completed Trends draw, kept on screen while a refresh computes. */
internal data class TrendsRenderSnapshot(
    val report: TrendsReport,
    val historyCount: Int,
    val evolution: EvolutionSnapshot,
    val throwbacks: List<DiscoveryPick>,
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
    trendsPillarsContainer.removeAllViews()
    tvTrendsPillars.visibility = View.GONE
}

internal fun SettingsActivity.buildProportionRow(
    label: String,
    percent: Int,
    count: Int,
    barColor: Int,
    showPercent: Boolean = true,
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
        textSize = 13f
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    }
    val right = TextView(this).apply {
        text = if (showPercent) "$percent% (${formatPlayCount(count)})" else getString(R.string.ui_plays_2, formatPlayCount(count))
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
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, percent.coerceIn(4, 100).toFloat())
        background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = dp(3).toFloat()
            setColor(barColor)
        }
    }
    val rest = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, (100 - percent.coerceIn(4, 100)).toFloat())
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
            val topArtists = db.queryHistorySince(0L, limit = 3_000)
                .groupBy { it.normArtist }
                .entries.sortedByDescending { it.value.size }
                .take(25)
                .map { it.value.first().artist }
            tagEngine.enrichTopArtists(
                lastFmApiKey = SecurePrefs.getSecret(this@runSpotifyImport, "lfm_api_key"),
                artists = topArtists,
                maxToFetch = 25,
                discogsToken = SecurePrefs.getSecret(this@runSpotifyImport, "discogs_token"),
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
            val topArtists = db.queryHistorySince(0L, limit = 3_000)
                .groupBy { it.normArtist }
                .entries.sortedByDescending { it.value.size }
                .take(25)
                .map { it.value.first().artist }
            tagEngine.enrichTopArtists(
                lastFmApiKey = SecurePrefs.getSecret(this@runAppleMusicImport, "lfm_api_key"),
                artists = topArtists,
                maxToFetch = 25,
                discogsToken = SecurePrefs.getSecret(this@runAppleMusicImport, "discogs_token"),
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
