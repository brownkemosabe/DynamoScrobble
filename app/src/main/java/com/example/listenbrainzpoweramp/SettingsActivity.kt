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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class SettingsActivity : AppCompatActivity() {

    private lateinit var permissionLauncher: ActivityResultLauncher<Array<String>>
    private lateinit var spotifyZipPicker: ActivityResultLauncher<Array<String>>
    private lateinit var appleMusicPicker: ActivityResultLauncher<Array<String>>

    private lateinit var db: DynamoDbHelper
    private lateinit var tagEngine: TagEnrichmentEngine
    private lateinit var syncManager: HistorySyncManager
    private lateinit var discoveryEngine: DiscoveryEngine
    private val lastFmClient = LastFmClient()
    private val discogsClient = DiscogsClient()

    private lateinit var tabNow: NestedScrollView
    private lateinit var tabTrends: NestedScrollView
    private lateinit var tabDiscover: NestedScrollView
    private lateinit var bottomNav: BottomNavigationView

    // Now Tab Views
    private lateinit var pillServiceState: TextView
    private lateinit var pillAccount: LinearLayout
    private lateinit var ivAccountIcon: ImageView
    private lateinit var tvAccountPill: TextView
    private lateinit var tvPlaybackSource: TextView
    private lateinit var tvNowPlaying: TextView
    private lateinit var tvNowPlayingSub: TextView
    private lateinit var tvLastScrobble: TextView
    private lateinit var tvQueueBadge: TextView
    private lateinit var tvNowLbLive: TextView
    private lateinit var nowLiveHistoryContainer: LinearLayout
    private var liveHistorySyncJob: kotlinx.coroutines.Job? = null
    private var lastObservedScrobbleSummary: String = ""

    private lateinit var cardSetup: MaterialCardView
    private lateinit var tvSetupSubtitle: TextView
    private lateinit var ivSetupToken: ImageView
    private lateinit var tvSetupTokenDesc: TextView
    private lateinit var btnSetupToken: MaterialButton
    private lateinit var ivSetupListener: ImageView
    private lateinit var tvSetupListenerDesc: TextView
    private lateinit var btnSetupListener: MaterialButton
    private lateinit var ivSetupPermissions: ImageView
    private lateinit var tvSetupPermissionsDesc: TextView
    private lateinit var btnSetupPermissions: MaterialButton

    // Trends Tab Views
    private lateinit var tvTrendsSyncStatus: TextView
    private lateinit var tvKpiListens: TextView
    private lateinit var tvKpiHours: TextView
    private lateinit var tvKpiArtists: TextView
    private lateinit var tvKpiPeak: TextView
    private lateinit var trendsClockBars: LinearLayout
    private lateinit var tvTrendsEvolution: TextView
    private lateinit var trendsPillarsContainer: LinearLayout
    private lateinit var tvTrendsPillars: TextView
    private lateinit var trendsGenresChips: ChipGroup
    private lateinit var trendsPlayersBar: LinearLayout
    private lateinit var trendsPlayersLegend: LinearLayout
    private lateinit var trendsTopArtistsContainer: LinearLayout
    private lateinit var trendsTopTracksContainer: LinearLayout
    private lateinit var trendsThrowbacksContainer: LinearLayout
    private var selectedTrendsRangeDays: Int = 7 // 7, 30, 365, -1 (All)

    // Discover Tab Views
    private lateinit var tvDiscoverStatus: TextView
    private lateinit var btnDefaultStreamer: MaterialButton
    private lateinit var discoverCardsContainer: LinearLayout
    private var cachedDiscoveryPicks: List<DiscoveryPick> = emptyList()
    private var selectedDiscoverFilter: String = "All"
    private var autoEnrichedTrendsOnce: Boolean = false
    private var renderTrendsJob: kotlinx.coroutines.Job? = null
    private var renderDiscoverJob: kotlinx.coroutines.Job? = null
    private var suppressDiscoverChipListener: Boolean = false

    // Sheets state
    private var activeLogSheetTextView: TextView? = null
    private var activeTokenSheetFeedback: TextView? = null
    private var activeTokenSheetDialog: BottomSheetDialog? = null
    private var awaitingTokenVerify: Boolean = false
    private var pendingLastFmAuthToken: String = ""

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::bottomNav.isInitialized) outState.putInt("selected_tab", bottomNav.selectedItemId)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        androidx.appcompat.app.AppCompatDelegate.setDefaultNightMode(androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_YES)
        val accentKey = PreferenceManager.getDefaultSharedPreferences(this).getString("accent_theme", "amber").orEmpty()
        setTheme(R.style.Theme_ListenBrainzPowerAmp)
        theme.applyStyle(accentOverlayStyleFor(accentKey), true)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.settings_activity)

        db = DynamoDbHelper.get(this)
        tagEngine = TagEnrichmentEngine(this, db, lastFmClient, discogsClient)
        syncManager = HistorySyncManager(this, db)
        discoveryEngine = DiscoveryEngine(this, db, lastFmClient, discogsClient, tagEngine)

        val root = findViewById<View>(R.id.root_container)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        bindViews()

        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (bottomNav.selectedItemId != R.id.nav_now) {
                    bottomNav.selectedItemId = R.id.nav_now
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
        savedInstanceState?.getInt("selected_tab", 0)?.takeIf { it != 0 }?.let { bottomNav.selectedItemId = it }

        if (savedInstanceState == null) {
            supportFragmentManager
                .beginTransaction()
                .replace(R.id.settings, SettingsFragment())
                .commit()
        }

        permissionLauncher =
            registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
                refreshSetupChecklist()
                startScrobblerServiceIfNeeded()
            }

        spotifyZipPicker =
            registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null) {
                    runSpotifyImport(uri)
                }
            }

        appleMusicPicker =
            registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null) {
                    runAppleMusicImport(uri)
                }
            }

        requestNeededPermissions()
        startScrobblerServiceIfNeeded()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                ServiceStatusStore.state.collect { s ->
                    renderStatus(s)
                    if (s.lastScrobbleSummary != lastObservedScrobbleSummary) {
                        lastObservedScrobbleSummary = s.lastScrobbleSummary
                        renderNowLiveHistory()
                    }
                }
            }
        }

        // Real-time ListenBrainz + local feed ticker while app is active
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    if (tabNow.visibility == View.VISIBLE) {
                        syncNowLive(showToast = false)
                    }
                    delay(15_000L)
                }
            }
        }
    }

    private fun bindViews() {
        tabNow = findViewById(R.id.tab_now)
        tabTrends = findViewById(R.id.tab_trends)
        tabDiscover = findViewById(R.id.tab_discover)
        bottomNav = findViewById(R.id.bottom_nav)

        pillServiceState = findViewById(R.id.pill_service_state)
        pillAccount = findViewById(R.id.pill_account)
        ivAccountIcon = findViewById(R.id.iv_account_icon)
        tvAccountPill = findViewById(R.id.tv_account_pill)
        tvPlaybackSource = findViewById(R.id.tv_playback_source)
        tvNowPlaying = findViewById(R.id.tv_now_playing)
        tvNowPlayingSub = findViewById(R.id.tv_now_playing_sub)
        tvLastScrobble = findViewById(R.id.tv_last_scrobble)
        tvQueueBadge = findViewById(R.id.tv_queue_badge)

        cardSetup = findViewById(R.id.card_setup)
        tvSetupSubtitle = findViewById(R.id.tv_setup_subtitle)
        ivSetupToken = findViewById(R.id.iv_setup_token)
        tvSetupTokenDesc = findViewById(R.id.tv_setup_token_desc)
        btnSetupToken = findViewById(R.id.btn_setup_token)
        ivSetupListener = findViewById(R.id.iv_setup_listener)
        tvSetupListenerDesc = findViewById(R.id.tv_setup_listener_desc)
        btnSetupListener = findViewById(R.id.btn_setup_listener)
        ivSetupPermissions = findViewById(R.id.iv_setup_permissions)
        tvSetupPermissionsDesc = findViewById(R.id.tv_setup_permissions_desc)
        btnSetupPermissions = findViewById(R.id.btn_setup_permissions)

        tvTrendsSyncStatus = findViewById(R.id.tv_trends_sync_status)
        tvKpiListens = findViewById(R.id.tv_kpi_listens)
        tvKpiHours = findViewById(R.id.tv_kpi_hours)
        tvKpiArtists = findViewById(R.id.tv_kpi_artists)
        tvKpiPeak = findViewById(R.id.tv_kpi_peak)
        trendsClockBars = findViewById(R.id.trends_clock_bars)
        tvTrendsEvolution = findViewById(R.id.tv_trends_evolution)
        trendsPillarsContainer = findViewById(R.id.trends_pillars_container)
        tvTrendsPillars = findViewById(R.id.tv_trends_pillars)
        trendsGenresChips = findViewById(R.id.trends_genres_chips)
        trendsPlayersBar = findViewById(R.id.trends_players_bar)
        trendsPlayersLegend = findViewById(R.id.trends_players_legend)
        trendsTopArtistsContainer = findViewById(R.id.trends_top_artists_container)
        trendsTopTracksContainer = findViewById(R.id.trends_top_tracks_container)
        trendsThrowbacksContainer = findViewById(R.id.trends_throwbacks_container)

        tvNowLbLive = findViewById(R.id.tv_now_lb_live)
        nowLiveHistoryContainer = findViewById(R.id.now_live_history_container)
        findViewById<MaterialButton>(R.id.btn_now_sync_live).setOnClickListener { syncNowLive(showToast = true) }
        findViewById<MaterialButton>(R.id.btn_now_view_all_history).setOnClickListener { showAllHistorySheet() }

        tvDiscoverStatus = findViewById(R.id.tv_discover_status)
        btnDefaultStreamer = findViewById(R.id.btn_default_streamer)
        discoverCardsContainer = findViewById(R.id.discover_cards_container)
        updateDefaultStreamerLabel()
        btnDefaultStreamer.setOnClickListener { showDefaultStreamerPicker() }

        val moreBtn = findViewById<ImageButton>(R.id.btn_more_menu)
        moreBtn.setOnClickListener { showMoreMenu(moreBtn) }
        val accent = currentAccentColor()
        tvKpiListens.setTextColor(accent)
        bottomNav.itemIconTintList = ColorStateList.valueOf(accent)
        findViewById<ImageView>(R.id.iv_header_glyph)?.imageTintList = null
        renderNowLiveHistory()
        pillAccount.setOnClickListener { showConnectTokenSheet() }
        tvQueueBadge.setOnClickListener {
            if (ServiceStatusStore.state.value.queuedCount > 0) {
                triggerVerifyAndFlush()
                Toast.makeText(this, "Syncing queued listens...", Toast.LENGTH_SHORT).show()
            }
        }

        btnSetupToken.setOnClickListener { showConnectTokenSheet() }
        btnSetupListener.setOnClickListener {
            runCatching { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
        }
        btnSetupPermissions.setOnClickListener {
            if (!hasAudioAndNotificationPermissions()) {
                requestNeededPermissions()
            } else {
                requestIgnoreBatteryOptimization()
            }
        }

        // Trends controls
        findViewById<MaterialButton>(R.id.btn_trends_sync).setOnClickListener { triggerHistorySync() }
        findViewById<MaterialButton>(R.id.btn_edit_pillars).setOnClickListener { showEditPillarsDialog() }
        findViewById<ChipGroup>(R.id.chip_group_range).setOnCheckedStateChangeListener { _, checkedIds ->
            selectedTrendsRangeDays = when (checkedIds.firstOrNull()) {
                R.id.chip_7d -> 7
                R.id.chip_30d -> 30
                R.id.chip_1y -> 365
                else -> -1
            }
            renderTrends()
        }

        // Discover controls
        findViewById<MaterialButton>(R.id.btn_crate_dig).setOnClickListener { triggerCrateDig() }
        findViewById<MaterialButton>(R.id.btn_discover_refresh).setOnClickListener { refreshDiscoverPicks(forceNetwork = true) }
        findViewById<ChipGroup>(R.id.chip_group_discover).setOnCheckedStateChangeListener { _, checkedIds ->
            if (suppressDiscoverChipListener) return@setOnCheckedStateChangeListener
            selectedDiscoverFilter = when (checkedIds.firstOrNull()) {
                R.id.chip_disc_list -> "Listening List"
                R.id.chip_disc_foryou -> "Pathbreaking"
                R.id.chip_disc_lateral -> "Fresh"
                R.id.chip_disc_rediscover -> "Builds On"
                R.id.chip_disc_radio -> "Weekly Gems"
                R.id.chip_disc_cf -> "Listeners Like You"
                else -> "All"
            }
            renderDiscoverCards()
        }

        // Bottom Navigation with Poweramp-inspired smooth fade/slide transition
        bottomNav.setOnItemSelectedListener { item ->
            val targetView = when (item.itemId) {
                R.id.nav_trends -> tabTrends
                R.id.nav_discover -> tabDiscover
                else -> tabNow
            }
            listOf(tabNow, tabTrends, tabDiscover).forEach { v ->
                if (v !== targetView) {
                    v.animate().cancel()
                    v.visibility = View.GONE
                }
            }
            val animationsOn = android.provider.Settings.Global.getFloat(
                contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f
            ) > 0f
            if (!animationsOn) {
                targetView.alpha = 1f
                targetView.translationY = 0f
                targetView.visibility = View.VISIBLE
            } else if (targetView.visibility != View.VISIBLE) {
                targetView.alpha = 0f
                targetView.translationY = dp(8).toFloat()
                targetView.visibility = View.VISIBLE
                targetView.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(190L)
                    .setInterpolator(android.view.animation.DecelerateInterpolator())
                    .start()
            }
            when (item.itemId) {
                R.id.nav_now -> renderNowLiveHistory()
                R.id.nav_trends -> renderTrends()
                R.id.nav_discover -> {
                    if (cachedDiscoveryPicks.isEmpty()) {
                        // Show the last picks instantly, then refresh quietly if they are stale.
                        val (saved, savedAt) = loadSavedDiscoverPicks()
                        if (saved.isNotEmpty()) {
                            cachedDiscoveryPicks = saved
                            renderDiscoverCards()
                            if (System.currentTimeMillis() - savedAt > 30 * 60 * 1000L) refreshDiscoverPicks(forceNetwork = false)
                        } else {
                            refreshDiscoverPicks(forceNetwork = false)
                        }
                    } else renderDiscoverCards()
                }
            }
            true
        }
    }

    override fun onResume() {
        super.onResume()
        val autoWakeEnabled = PowerampNotificationListener.isEnabled(this)
        ServiceStatusStore.update {
            it.copy(
                autoSleepMode = if (autoWakeEnabled) {
                    "Auto-sleep ON (stops when players pause)"
                } else {
                    "Always-on (enable Auto-Wake below)"
                }
            )
        }
        refreshSetupChecklist()
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        PulseWakeReceiver.schedulePulse(this, prefs.getBoolean("battery_safe_pulse", true))
        (supportFragmentManager.findFragmentById(R.id.settings) as? SettingsFragment)?.refreshDynamicSummaries()
        syncNowLive(showToast = false)
    }

    fun launchSpotifyZipPicker() {
        spotifyZipPicker.launch(arrayOf("application/zip", "application/json", "application/octet-stream", "*/*"))
    }

    private fun runSpotifyImport(uri: Uri) {
        bottomNav.selectedItemId = R.id.nav_trends
        tvTrendsSyncStatus.text = "Importing Spotify streaming history..."
        lifecycleScope.launch {
            val stats = withContext(Dispatchers.IO) {
                val res = SpotifyImportParser.importFromUri(this@SettingsActivity, uri, db) { msg ->
                    runOnUiThread { tvTrendsSyncStatus.text = msg }
                }
                val topArtists = db.queryHistorySince(0L, limit = 3_000)
                    .groupBy { it.normArtist }
                    .entries.sortedByDescending { it.value.size }
                    .take(25)
                    .map { it.value.first().artist }
                tagEngine.enrichTopArtists(
                    lastFmApiKey = SecurePrefs.getSecret(this@SettingsActivity, "lfm_api_key"),
                    artists = topArtists,
                    maxToFetch = 25,
                    discogsToken = SecurePrefs.getSecret(this@SettingsActivity, "discogs_token"),
                )
                res
            }
            tvTrendsSyncStatus.text =
                "Spotify import: +${stats.insertedRows} listens added (${stats.parsedRows} music plays, ${stats.skippedShortOrPodcast} skipped)."
            renderTrends()
        }
    }

    fun triggerHistorySync() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val lbUser = prefs.getString("verified_username", "").orEmpty().trim()
        val lbToken = getEffectiveLbToken()
        val lfmKey = SecurePrefs.getSecret(this, "lfm_api_key")
        val lfmUser = prefs.getString("lfm_username", "").orEmpty().trim()

        if (lbUser.isBlank() && lfmUser.isBlank()) {
            Toast.makeText(this, "Connect ListenBrainz or Last.fm first", Toast.LENGTH_SHORT).show()
            return
        }

        bottomNav.selectedItemId = R.id.nav_trends
        tvTrendsSyncStatus.text = "Starting history sync..."
        lifecycleScope.launch {
            val (res, totalCount) = withContext(Dispatchers.IO) {
                var totalIns = 0
                if (lbUser.isNotBlank()) {
                    val lbRes = syncManager.syncListenBrainz(lbUser, lbToken, maxPages = 10, fullBackfill = false) { msg ->
                        runOnUiThread { tvTrendsSyncStatus.text = msg }
                    }
                    totalIns += lbRes.inserted
                }
                if (lfmKey.isNotBlank() && lfmUser.isNotBlank()) {
                    val lfmRes = syncManager.syncLastFmRecent(lastFmClient, lfmKey, lfmUser, maxPages = 3)
                    totalIns += lfmRes.inserted
                }
                val now = System.currentTimeMillis() / 1000L
                val thirtyDaysAgo = now - (30L * 86_400L)
                val recentTop = db.queryHistorySince(thirtyDaysAgo, limit = 3_000)
                    .groupBy { it.normArtist }
                    .entries.sortedByDescending { it.value.size }
                    .take(20)
                    .map { it.value.first().artist }
                val allTimeTop = db.queryHistorySince(0L, limit = 3_000)
                    .groupBy { it.normArtist }
                    .entries.sortedByDescending { it.value.size }
                    .take(15)
                    .map { it.value.first().artist }
                val topArtists = (recentTop + allTimeTop).distinct().take(30)
                tagEngine.enrichTopArtists(
                    lastFmApiKey = lfmKey,
                    artists = topArtists,
                    maxToFetch = 30,
                    discogsToken = SecurePrefs.getSecret(this@SettingsActivity, "discogs_token"),
                )
                totalIns to db.historyCount()
            }
            tvTrendsSyncStatus.text = "Synced (+$res new). Local cache: $totalCount listens."
            renderTrends()
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun renderTrends() {
        renderTrendsJob?.cancel()
        renderTrendsJob = lifecycleScope.launch {
            val (triple, throwbacks) = withContext(Dispatchers.IO) {
                val now = System.currentTimeMillis() / 1000L
                val since = if (selectedTrendsRangeDays > 0) now - (selectedTrendsRangeDays.toLong() * 86_400L) else 0L
                val rows = db.queryHistorySince(since, limit = 50_000)
                val rows7d = db.queryHistorySince(now - 7L * 86_400L, limit = 5_000)
                val rows30d = db.queryHistorySince(now - 30L * 86_400L, limit = 15_000)
                val tagsMap = db.getAllArtistTagsMap()
                val pillars = db.getUserPillars()
                val comp = TrendsCalculator.compute(rows, tagsMap, pillars) { tags -> tagEngine.findEnaoCoord(tags) }
                val rep7 = TrendsCalculator.compute(rows7d, tagsMap, pillars) { tags -> tagEngine.findEnaoCoord(tags) }
                val rep30 = TrendsCalculator.compute(rows30d, tagsMap, pillars) { tags -> tagEngine.findEnaoCoord(tags) }
                val evo = TrendsCalculator.computeEvolution(rep7, rep30)
                Triple(comp, db.historyCount(), evo) to discoveryEngine.generateLocalPicks()
            }
            val (report, cacheCount, evolution) = triple
            tvTrendsEvolution.text = evolution.summaryLine

            if (report.totalListens == 0) {
                tvTrendsSyncStatus.text = "Independent Explore mode (0 personal listens cached). Tap any style or genre below, or tap Sync."
                tvKpiListens.text = "0"
                tvKpiHours.text = "0.0h"
                tvKpiArtists.text = "0"
                tvKpiPeak.text = "-"
                trendsClockBars.removeAllViews()
                trendsPillarsContainer.removeAllViews()
                tvTrendsPillars.visibility = View.GONE
                val exploreThemes = listOf(
                    "Groove & Soul" to "jazz",
                    "Atmospheric & Late Night" to "ambient",
                    "High-Energy & Anthemic" to "hard rock",
                    "Acoustic & Intimate" to "folk",
                )
                val mixPalette = intArrayOf(0xFFF0834B.toInt(), 0xFF5B9BD5.toInt(), 0xFF6FCF97.toInt(), 0xFFBB6BD9.toInt())
                exploreThemes.forEachIndexed { idx, (label, tag) ->
                    trendsPillarsContainer.addView(buildProportionRow(label, 25, 0, mixPalette[idx % mixPalette.size], showPercent = false) {
                        exploreTagInDiscover(tag, label)
                    })
                }
                trendsGenresChips.removeAllViews()
                listOf("jazz", "rock", "electronic", "ambient", "folk", "hip-hop", "classical", "blues").forEach { g ->
                    val chip = com.google.android.material.chip.Chip(this@SettingsActivity).apply {
                        text = g.replaceFirstChar { it.titlecase(Locale.US) }
                        isCheckable = false
                        textSize = 12f
                        setOnClickListener { exploreTagInDiscover(g, g) }
                    }
                    trendsGenresChips.addView(chip)
                }
                trendsPlayersBar.removeAllViews()
                trendsPlayersLegend.removeAllViews()
                trendsTopArtistsContainer.removeAllViews()
                trendsTopTracksContainer.removeAllViews()
                trendsThrowbacksContainer.removeAllViews()
                return@launch
            }
            if (isFinishing || isDestroyed) return@launch

            tvTrendsSyncStatus.text = "Local cache: $cacheCount listens • ${report.totalListens} in this range"
            tvKpiListens.text = report.totalListens.toString()
            tvKpiHours.text = String.format(Locale.US, "%.1fh", report.totalHours)
            tvKpiArtists.text = report.uniqueArtists.toString()
            tvKpiPeak.text = report.peakHour?.let { String.format(Locale.US, "%02d:00", it) } ?: "-"

            // 1. 24-Hour Listening Clock
            trendsClockBars.removeAllViews()
            val maxHourCount = (report.hourlyCounts.maxOrNull() ?: 1).coerceAtLeast(1)
            for (h in 0 until 24) {
                val c = report.hourlyCounts.getOrElse(h) { 0 }
                val bar = View(this@SettingsActivity)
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

            // 2. Your Music Mix (Pillars & Moods with colored proportion bars)
            trendsPillarsContainer.removeAllViews()
            tvTrendsPillars.visibility = View.GONE
            val mixPalette = intArrayOf(0xFFF0834B.toInt(), 0xFF5B9BD5.toInt(), 0xFF6FCF97.toInt(), 0xFFBB6BD9.toInt(), 0xFFF2C94C.toInt())
            val mixItems = (report.pillars.take(4) + report.themes.take(2))
            mixItems.forEachIndexed { idx, item ->
                trendsPillarsContainer.addView(buildProportionRow(item.name, item.percent, item.count, mixPalette[idx % mixPalette.size]) {
                    val tag = when {
                        item.name.contains("Groove", true) -> "jazz"
                        item.name.contains("Atmospheric", true) -> "ambient"
                        item.name.contains("High-Energy", true) -> "hard rock"
                        item.name.contains("Acoustic", true) -> "folk"
                        else -> item.name
                    }
                    exploreTagInDiscover(tag, item.name)
                })
            }

            // 3. Top Genres Chip Cloud (tapping opens Subgenre Lineage Deep-Dive!)
            trendsGenresChips.removeAllViews()
            report.genres.take(8).forEach { g ->
                val chip = com.google.android.material.chip.Chip(this@SettingsActivity).apply {
                    text = "${g.name} (${g.count})"
                    isCheckable = false
                    textSize = 12f
                    setOnClickListener {
                        showSubgenreDeepDiveSheet(g.name)
                    }
                }
                trendsGenresChips.addView(chip)
            }

            // Auto-classify untagged active-range artists once per session
            if (!autoEnrichedTrendsOnce && report.topArtists.isNotEmpty()) {
                autoEnrichedTrendsOnce = true
                lifecycleScope.launch {
                    val didEnrich = withContext(Dispatchers.IO) {
                        val lfmKey = SecurePrefs.getSecret(this@SettingsActivity, "lfm_api_key")
                        val dgToken = SecurePrefs.getSecret(this@SettingsActivity, "discogs_token")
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
                val seg = View(this@SettingsActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, pl.count.coerceAtLeast(1).toFloat()).apply {
                        if (idx > 0) marginStart = dp(2)
                    }
                    background = android.graphics.drawable.GradientDrawable().apply {
                        cornerRadius = dp(4).toFloat()
                        setColor(color)
                    }
                }
                trendsPlayersBar.addView(seg)

                val row = LinearLayout(this@SettingsActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(0, dp(3), 0, dp(3))
                }
                val dot = View(this@SettingsActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) }
                    background = android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.OVAL
                        setColor(color)
                    }
                }
                val lbl = TextView(this@SettingsActivity).apply {
                    text = pl.name
                    setTextColor(getColor(R.color.app_text_primary))
                    textSize = 13f
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val valTxt = TextView(this@SettingsActivity).apply {
                    text = "${pl.percent}% (${pl.count})"
                    setTextColor(getColor(R.color.app_text_secondary))
                    textSize = 12f
                }
                row.addView(dot)
                row.addView(lbl)
                row.addView(valTxt)
                trendsPlayersLegend.addView(row)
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
                val row = LinearLayout(this@SettingsActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(0, dp(5), 0, dp(5))
                }
                val col = LinearLayout(this@SettingsActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val titleTv = TextView(this@SettingsActivity).apply {
                    text = "#${idx + 1}  ${t.title}"
                    setTextColor(getColor(R.color.app_text_primary))
                    textSize = 13f
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }
                val subTv = TextView(this@SettingsActivity).apply {
                    text = "${t.artist} • ${t.count} plays"
                    setTextColor(getColor(R.color.app_text_secondary))
                    textSize = 11f
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }
                col.addView(titleTv)
                col.addView(subTv)
                val playBtn = MaterialButton(this@SettingsActivity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    text = "Play"
                    textSize = 11f
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(32))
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
                    TextView(this@SettingsActivity).apply {
                        text = "No 90-day throwbacks or TuneIn catches yet."
                        setTextColor(getColor(R.color.app_text_secondary))
                        textSize = 12f
                    }
                )
            } else {
                throwbacks.take(6).forEach { tb ->
                    val row = LinearLayout(this@SettingsActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = android.view.Gravity.CENTER_VERTICAL
                        setPadding(0, dp(5), 0, dp(5))
                    }
                    val col = LinearLayout(this@SettingsActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    col.addView(TextView(this@SettingsActivity).apply {
                        text = tb.title
                        setTextColor(getColor(R.color.app_text_primary))
                        textSize = 13f
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    })
                    col.addView(TextView(this@SettingsActivity).apply {
                        text = "${tb.artist} • ${tb.reason}"
                        setTextColor(getColor(R.color.app_text_secondary))
                        textSize = 11f
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    })
                    val playBtn = MaterialButton(this@SettingsActivity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                        text = "Play"
                        textSize = 11f
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(32))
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
        }
    }

    private fun buildProportionRow(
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
            text = if (showPercent) "$percent% ($count)" else "$count plays"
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

    private fun selectDiscoverAllFilterSilently() {
        selectedDiscoverFilter = "All"
        suppressDiscoverChipListener = true
        findViewById<ChipGroup>(R.id.chip_group_discover).check(R.id.chip_disc_all)
        suppressDiscoverChipListener = false
    }

    private fun triggerCrateDig() {
        val lbToken = getEffectiveLbToken()
        val dgToken = SecurePrefs.getSecret(this, "discogs_token")
        if (lbToken.isBlank() && dgToken.isBlank()) {
            Toast.makeText(this, "Connect ListenBrainz or Discogs to find deep cuts", Toast.LENGTH_SHORT).show()
            return
        }
        selectDiscoverAllFilterSilently()
        tvDiscoverStatus.text = "Digging rare crates & iconic labels..."
        lifecycleScope.launch {
            val picks = withContext(Dispatchers.IO) {
                discoveryEngine.generateCrateDigPicks(lbToken, dgToken)
            }
            if (isFinishing || isDestroyed) return@launch
            if (picks.isNotEmpty()) {
                cachedDiscoveryPicks = picks
            } else {
                Toast.makeText(this@SettingsActivity, "No crate picks returned - try again", Toast.LENGTH_SHORT).show()
            }
            renderDiscoverCards()
        }
    }

    private fun showLinerNotesSheet(pick: DiscoveryPick) {
        val dgToken = SecurePrefs.getSecret(this, "discogs_token")
        val dialog = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(22))
            setBackgroundColor(getColor(R.color.app_card))
        }
        val titleTv = TextView(this).apply {
            text = pick.title
            setTextColor(getColor(R.color.app_text_primary))
            textSize = 18f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val artistTv = TextView(this).apply {
            text = pick.artist + if (pick.album.isNotBlank() && !pick.album.equals(pick.title, true)) " • ${pick.album}" else ""
            setTextColor(getColor(R.color.app_accent))
            textSize = 13f
            setPadding(0, dp(2), 0, dp(8))
        }
        val reasonTv = TextView(this).apply {
            text = "Why this pick: ${pick.reason}"
            setTextColor(getColor(R.color.app_text_primary))
            textSize = 13f
            setPadding(0, 0, 0, dp(10))
        }
        val bioTv = TextView(this).apply {
            text = if (dgToken.isNotBlank()) "Loading Discogs liner notes..." else "Connect Discogs for artist liner notes."
            setTextColor(getColor(R.color.app_text_secondary))
            textSize = 12f
            setPadding(0, 0, 0, dp(14))
        }
        if (dgToken.isNotBlank()) {
            lifecycleScope.launch {
                val bio = withContext(Dispatchers.IO) { discogsClient.fetchArtistBioSnippet(dgToken, pick.artist) }
                if (dialog.isShowing && !isFinishing && !isDestroyed) {
                    bioTv.text = if (bio.isNotBlank()) bio else "No additional Discogs profile notes."
                }
            }
        }
        val playBtn = MaterialButton(this).apply {
            text = "Play Now"
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)).apply {
                bottomMargin = dp(8)
            }
            setOnClickListener {
                dialog.dismiss()
                launchTrackWithPreference(pick.artist, pick.title, pick.album, pick.spotifyUri)
            }
        }
        val listBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "+ Add to Listening List"
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)).apply {
                bottomMargin = dp(8)
            }
            lifecycleScope.launch {
                val saved = withContext(Dispatchers.IO) { db.isInListeningList(pick.artist, pick.title) }
                if (dialog.isShowing && !isFinishing && !isDestroyed) {
                    text = if (saved) "Remove from Listening List" else "+ Add to Listening List"
                }
            }
            setOnClickListener {
                val k = TrackNormalizer.buildKey(pick.artist, pick.title)
                lifecycleScope.launch {
                    val nowSaved = withContext(Dispatchers.IO) {
                        val existing = db.getListeningList().firstOrNull {
                            TrackNormalizer.buildKey(it.artist, it.title) == k
                        }
                        if (existing != null) {
                            db.removeFromListeningList(existing.id)
                            false
                        } else {
                            db.addToListeningList(
                                artist = pick.artist,
                                title = pick.title,
                                album = pick.album,
                                sourceHint = pick.reason,
                                recordingMbid = pick.recordingMbid,
                                spotifyUri = pick.spotifyUri,
                            )
                            true
                        }
                    }
                    dialog.dismiss()
                    renderDiscoverCards()
                    Toast.makeText(
                        this@SettingsActivity,
                        if (nowSaved) "Added to Listening List" else "Removed from Listening List",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
        val moreBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Dive Deeper on ${pick.artist}"
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44))
            setOnClickListener {
                dialog.dismiss()
                diveDeeperOnArtist(pick.artist)
            }
        }
        root.addView(titleTv)
        root.addView(artistTv)
        root.addView(reasonTv)
        root.addView(bioTv)
        root.addView(playBtn)
        root.addView(listBtn)
        root.addView(moreBtn)
        dialog.setContentView(root)
        dialog.show()
    }

    private fun showSubgenreDeepDiveSheet(genreLabel: String) {
        val nearby = tagEngine.findNearbyEnaoGenres(genreLabel, limit = 4)
        val dialog = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(22))
            setBackgroundColor(getColor(R.color.app_card))
        }
        val title = TextView(this).apply {
            text = genreLabel
            setTextColor(getColor(R.color.app_text_primary))
            textSize = 19f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val sub = TextView(this).apply {
            text = "Dive deeper into $genreLabel - landmark albums, deep cuts & related styles"
            setTextColor(getColor(R.color.app_text_secondary))
            textSize = 13f
            setPadding(0, dp(4), 0, dp(12))
        }
        val artistsTv = TextView(this).apply {
            text = "Matching artists in your library: loading..."
            setTextColor(getColor(R.color.app_text_primary))
            textSize = 13f
            setPadding(0, 0, 0, dp(12))
        }
        lifecycleScope.launch {
            val matching = withContext(Dispatchers.IO) {
                val low = genreLabel.lowercase(Locale.US)
                db.getAllArtistTagsMap().values
                    .filter { entry -> entry.tags.any { it.contains(low, ignoreCase = true) } }
                    .take(5)
                    .joinToString(", ") { it.displayArtist }
            }
            if (dialog.isShowing && !isFinishing && !isDestroyed) {
                artistsTv.text = if (matching.isNotBlank()) "In your library: $matching" else "Explore new territory in $genreLabel"
            }
        }
        root.addView(title)
        root.addView(sub)
        root.addView(artistsTv)

        val exploreBtn = MaterialButton(this).apply {
            text = "Explore Landmark Albums & Tracks"
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(46)).apply {
                bottomMargin = dp(10)
            }
            setOnClickListener {
                dialog.dismiss()
                exploreTagInDiscover(genreLabel, genreLabel)
            }
        }
        root.addView(exploreBtn)

        if (nearby.isNotEmpty()) {
            val nearTitle = TextView(this).apply {
                text = "Nearby styles on Every Noise:"
                setTextColor(getColor(R.color.app_text_secondary))
                textSize = 12f
                setPadding(0, dp(4), 0, dp(6))
            }
            root.addView(nearTitle)
            val chips = ChipGroup(this)
            for (n in nearby) {
                val c = com.google.android.material.chip.Chip(this).apply {
                    text = n
                    isCheckable = false
                    textSize = 12f
                    setOnClickListener {
                        dialog.dismiss()
                        exploreTagInDiscover(n, n)
                    }
                }
                chips.addView(c)
            }
            root.addView(chips)
        }
        dialog.setContentView(root)
        dialog.show()
    }

    private fun diveDeeperOnArtist(artist: String) {
        val lbToken = getEffectiveLbToken()
        selectDiscoverAllFilterSilently()
        bottomNav.selectedItemId = R.id.nav_discover
        if (lbToken.isBlank()) {
            Toast.makeText(this, "Connect ListenBrainz to dive deeper on $artist", Toast.LENGTH_SHORT).show()
            return
        }
        tvDiscoverStatus.text = "Diving deeper from $artist..."
        lifecycleScope.launch {
            val picks = withContext(Dispatchers.IO) {
                discoveryEngine.generateArtistDeepDivePicks(artist, lbToken)
            }
            if (isFinishing || isDestroyed) return@launch
            if (picks.isNotEmpty()) {
                cachedDiscoveryPicks = picks
            } else {
                Toast.makeText(this@SettingsActivity, "No additional matches for $artist", Toast.LENGTH_SHORT).show()
            }
            renderDiscoverCards()
        }
    }

    private fun exploreTagInDiscover(tag: String, label: String) {
        val lbToken = getEffectiveLbToken()
        val dgToken = SecurePrefs.getSecret(this, "discogs_token")
        selectDiscoverAllFilterSilently()
        bottomNav.selectedItemId = R.id.nav_discover
        if (lbToken.isBlank() && dgToken.isBlank()) {
            Toast.makeText(this, "Connect ListenBrainz or Discogs to explore $label", Toast.LENGTH_SHORT).show()
            return
        }
        tvDiscoverStatus.text = "Exploring $label (albums & deep cuts)..."
        lifecycleScope.launch {
            val picks = withContext(Dispatchers.IO) {
                discoveryEngine.generateIndependentGenrePicks(tag, lbToken, dgToken)
            }
            if (isFinishing || isDestroyed) return@launch
            if (picks.isNotEmpty()) {
                cachedDiscoveryPicks = picks
            } else {
                Toast.makeText(this@SettingsActivity, "No matches for $label right now", Toast.LENGTH_SHORT).show()
            }
            renderDiscoverCards()
        }
    }

    private fun saveDiscoverPicks(picks: List<DiscoveryPick>) {
        val arr = org.json.JSONArray()
        picks.forEach {
            arr.put(
                org.json.JSONObject()
                    .put("a", it.artist).put("t", it.title).put("al", it.album).put("l", it.lane)
                    .put("r", it.reason).put("m", it.recordingMbid).put("s", it.spotifyUri)
            )
        }
        PreferenceManager.getDefaultSharedPreferences(this).edit()
            .putString("discover_cache", arr.toString())
            .putLong("discover_cache_at", System.currentTimeMillis())
            .apply()
    }

    private fun loadSavedDiscoverPicks(): Pair<List<DiscoveryPick>, Long> {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val raw = prefs.getString("discover_cache", null) ?: return emptyList<DiscoveryPick>() to 0L
        val picks = runCatching {
            val arr = org.json.JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                DiscoveryPick(
                    artist = o.optString("a"), title = o.optString("t"), album = o.optString("al"),
                    lane = o.optString("l"), reason = o.optString("r"),
                    recordingMbid = o.optString("m"), spotifyUri = o.optString("s"),
                ).takeIf { it.artist.isNotBlank() && it.title.isNotBlank() }
            }
        }.getOrDefault(emptyList())
        return picks to prefs.getLong("discover_cache_at", 0L)
    }

    private fun refreshDiscoverPicks(forceNetwork: Boolean) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val lbUser = prefs.getString("verified_username", "").orEmpty().trim()
        val lbToken = getEffectiveLbToken()
        val lfmKey = SecurePrefs.getSecret(this, "lfm_api_key")
        val dgToken = SecurePrefs.getSecret(this, "discogs_token")

        tvDiscoverStatus.text = "Updating picks..."
        val hadPicks = cachedDiscoveryPicks.isNotEmpty()
        if (!hadPicks) {
            discoverCardsContainer.removeAllViews()
            addEmptyDiscoverNote("Finding music based on what you play. The first search can take up to a minute.")
        }
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                kotlinx.coroutines.withTimeoutOrNull(75_000L) {
                    runCatching {
                        val p = discoveryEngine.generatePicks(
                            lbUsername = lbUser,
                            lbToken = lbToken,
                            lastFmApiKey = if (forceNetwork || lbToken.isNotBlank()) lfmKey else "",
                            discogsToken = dgToken,
                        )
                        p to db.getListeningList().size
                    }.getOrNull()
                }
            }
            if (result == null) {
                tvDiscoverStatus.text = "Couldn't refresh picks"
                if (hadPicks) return@launch
                discoverCardsContainer.removeAllViews()
                addEmptyDiscoverNote("We couldn't reach the music services. Check your connection and tap Refresh to try again.")
                return@launch
            }
            val (picks, listSize) = result
            cachedDiscoveryPicks = picks
            saveDiscoverPicks(picks)
            tvDiscoverStatus.text = "${picks.size} new picks • $listSize saved"
            renderDiscoverCards()
        }
    }

    private fun accentOverlayStyleFor(key: String): Int = when (key) {
        "emerald" -> R.style.ThemeOverlay_Dynamo_Emerald
        "cyan" -> R.style.ThemeOverlay_Dynamo_Cyan
        "crimson" -> R.style.ThemeOverlay_Dynamo_Crimson
        "violet" -> R.style.ThemeOverlay_Dynamo_Violet
        else -> R.style.ThemeOverlay_Dynamo_Amber
    }

    private fun currentAccentColor(): Int {
        val key = PreferenceManager.getDefaultSharedPreferences(this).getString("accent_theme", "amber").orEmpty()
        return when (key) {
            "emerald" -> 0xFF1DB954.toInt()
            "cyan" -> 0xFF38BDF8.toInt()
            "crimson" -> 0xFFFB7185.toInt()
            "violet" -> 0xFFA78BFA.toInt()
            else -> 0xFFF0834B.toInt()
        }
    }

    private fun showMoreMenu(anchor: View) {
        val popup = android.widget.PopupMenu(this, anchor)
        val menu = popup.menu
        menu.add(0, 1, 0, "Import Spotify History")
        menu.add(0, 2, 1, "Import Apple Music History")
        menu.add(0, 3, 2, "Sync Full Listening History")
        menu.add(0, 4, 3, "Appearance & Accent Color")
        menu.add(0, 5, 4, "Playback & Sync Activity")
        menu.add(0, 6, 5, "How to Use")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> launchSpotifyZipPicker()
                2 -> appleMusicPicker.launch(arrayOf("text/csv", "text/comma-separated-values", "application/zip", "*/*"))
                3 -> runFullBackfillSync()
                4 -> showAccentThemeSheet()
                5 -> showActivityLogSheet()
                6 -> showHowToUseSheet()
            }
            true
        }
        popup.show()
    }

    private fun showAccentThemeSheet() {
        val options = listOf(
            "amber" to "Dynamo Amber (#F0834B)",
            "emerald" to "Vinyl Emerald (#1DB954)",
            "cyan" to "Electric Cyan (#38BDF8)",
            "crimson" to "Studio Crimson (#FB7185)",
            "violet" to "Midnight Violet (#A78BFA)",
        )
        val current = PreferenceManager.getDefaultSharedPreferences(this).getString("accent_theme", "amber").orEmpty()
        val labels = options.map { (k, label) -> if (k == current) "$label ✓" else label }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("AMOLED Accent Theme")
            .setItems(labels) { _, idx ->
                val chosen = options[idx].first
                PreferenceManager.getDefaultSharedPreferences(this).edit().putString("accent_theme", chosen).apply()
                recreate()
            }
            .show()
    }

    private fun runAppleMusicImport(uri: Uri) {
        bottomNav.selectedItemId = R.id.nav_trends
        tvTrendsSyncStatus.text = "Importing Apple Music play activity..."
        lifecycleScope.launch {
            val stats = withContext(Dispatchers.IO) {
                val res = AppleMusicImportParser.importFromUri(this@SettingsActivity, uri, db) { msg ->
                    runOnUiThread { tvTrendsSyncStatus.text = msg }
                }
                val topArtists = db.queryHistorySince(0L, limit = 3_000)
                    .groupBy { it.normArtist }
                    .entries.sortedByDescending { it.value.size }
                    .take(25)
                    .map { it.value.first().artist }
                tagEngine.enrichTopArtists(
                    lastFmApiKey = SecurePrefs.getSecret(this@SettingsActivity, "lfm_api_key"),
                    artists = topArtists,
                    maxToFetch = 25,
                    discogsToken = SecurePrefs.getSecret(this@SettingsActivity, "discogs_token"),
                )
                res
            }
            if (isFinishing || isDestroyed) return@launch
            tvTrendsSyncStatus.text =
                "Apple Music: +${stats.insertedRows} listens added (${stats.parsedRows} plays, ${stats.skippedShortOrPodcast} skipped)."
            renderTrends()
            renderNowLiveHistory()
        }
    }

    private fun runFullBackfillSync() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val lbUser = prefs.getString("verified_username", "").orEmpty().trim()
        val lbToken = getEffectiveLbToken()
        if (lbUser.isBlank()) {
            Toast.makeText(this, "Connect ListenBrainz first", Toast.LENGTH_SHORT).show()
            return
        }
        bottomNav.selectedItemId = R.id.nav_trends
        tvTrendsSyncStatus.text = "Starting full ListenBrainz backfill..."
        lifecycleScope.launch {
            val (res, total) = withContext(Dispatchers.IO) {
                val syncRes = syncManager.syncListenBrainz(lbUser, lbToken, maxPages = 50, fullBackfill = true) { msg ->
                    runOnUiThread { tvTrendsSyncStatus.text = msg }
                }
                syncRes.inserted to db.historyCount()
            }
            if (isFinishing || isDestroyed) return@launch
            tvTrendsSyncStatus.text = "Full backfill: +$res added. Total cache: $total listens."
            renderTrends()
            renderNowLiveHistory()
        }
    }

    private fun syncNowLive(showToast: Boolean) {
        if (liveHistorySyncJob?.isActive == true) return
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val lbUser = prefs.getString("verified_username", "").orEmpty().trim()
        val lbToken = getEffectiveLbToken()
        if (lbUser.isBlank()) {
            renderNowLiveHistory()
            return
        }
        liveHistorySyncJob = lifecycleScope.launch {
            val (snap, total) = withContext(Dispatchers.IO) {
                syncManager.syncLiveRecent(lbUser, lbToken) to db.historyCount()
            }
            if (isFinishing || isDestroyed) return@launch
            val localPb = ServiceStatusStore.state.value.playbackState
            val localIsPlaying = localPb.endsWith("PLAYING", ignoreCase = true)
            val lbSrcLower = snap.nowPlayingSource.lowercase(Locale.US)
            val lbEchoesInactiveLocal = snap.nowPlayingSource.isNotBlank() &&
                ("poweramp" in lbSrcLower || "youtube" in lbSrcLower || "tunein" in lbSrcLower) &&
                (!localIsPlaying || !localPb.startsWith(snap.nowPlayingSource, ignoreCase = true))
            tvNowLbLive.text = when {
                !lbEchoesInactiveLocal && snap.nowPlayingArtist.isNotBlank() && snap.nowPlayingTrack.isNotBlank() ->
                    "Live (${snap.nowPlayingSource}): ${snap.nowPlayingArtist} - ${snap.nowPlayingTrack}"
                snap.insertedCount > 0 ->
                    "Synced +${snap.insertedCount} from ListenBrainz • $total plays cached"
                else ->
                    "Real-time ListenBrainz sync active • $total plays cached"
            }
            renderNowLiveHistory()
            if (showToast) {
                Toast.makeText(
                    this@SettingsActivity,
                    if (snap.insertedCount > 0) "Added ${snap.insertedCount} new play${if (snap.insertedCount == 1) "" else "s"}" else "Up to date",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    private fun collapseCrossSourceDuplicates(rawRecent: List<HistoryListenRow>, maxItems: Int): List<HistoryListenRow> {
        val recent = mutableListOf<HistoryListenRow>()
        for (r in rawRecent) {
            val dup = recent.any {
                it.normArtist == r.normArtist && it.normTitle == r.normTitle &&
                    kotlin.math.abs(it.listenedAt - r.listenedAt) <= 600L &&
                    !it.source.equals(r.source, ignoreCase = true)
            }
            if (!dup) recent.add(r)
            if (recent.size >= maxItems) break
        }
        return recent
    }

    private fun renderNowLiveHistory() {
        lifecycleScope.launch {
            val rawRecent = withContext(Dispatchers.IO) { db.queryHistorySince(0L, limit = 18) }
            if (isFinishing || isDestroyed) return@launch
            val recent = collapseCrossSourceDuplicates(rawRecent, maxItems = 6)
            nowLiveHistoryContainer.removeAllViews()
            if (recent.isEmpty()) {
                nowLiveHistoryContainer.addView(
                    TextView(this@SettingsActivity).apply {
                        text = "No recent scrobbles yet. Play a track or tap Sync now."
                        setTextColor(getColor(R.color.app_text_secondary))
                        textSize = 12f
                    }
                )
                return@launch
            }
            val nowSec = System.currentTimeMillis() / 1000L
            for (row in recent) {
                nowLiveHistoryContainer.addView(buildHistoryFeedRow(row, nowSec))
            }
        }
    }

    private fun buildHistoryFeedRow(r: HistoryListenRow, nowSec: Long): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
            isClickable = true
            isFocusable = true
            setOnClickListener { launchTrackWithPreference(r.artist, r.title, r.album, r.spotifyUri) }
        }
        val badgeColor = when {
            r.source.contains("Spotify", true) -> 0xFF1DB954.toInt()
            r.source.contains("Poweramp", true) -> 0xFFF0834B.toInt()
            r.source.contains("YouTube", true) -> 0xFFFF4B4B.toInt()
            r.source.contains("TuneIn", true) -> 0xFFA78BFA.toInt()
            else -> currentAccentColor()
        }
        val dot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(10) }
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(badgeColor)
            }
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(TextView(this).apply {
            text = r.title
            setTextColor(getColor(R.color.app_text_primary))
            textSize = 13f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        col.addView(TextView(this).apply {
            text = "${r.artist} • ${r.source.ifBlank { "ListenBrainz" }}"
            setTextColor(getColor(R.color.app_text_secondary))
            textSize = 11f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        val agoSec = (nowSec - r.listenedAt).coerceAtLeast(0L)
        val timeText = when {
            agoSec < 60L -> "Just now"
            agoSec < 3600L -> "${agoSec / 60L}m ago"
            agoSec < 86_400L -> "${agoSec / 3600L}h ago"
            else -> "${agoSec / 86_400L}d ago"
        }
        val timeTv = TextView(this).apply {
            text = timeText
            setTextColor(getColor(R.color.app_text_secondary))
            textSize = 11f
            setPadding(dp(8), 0, 0, 0)
        }
        row.addView(dot)
        row.addView(col)
        row.addView(timeTv)
        return row
    }

    private fun showAllHistorySheet() {
        val dialog = BottomSheetDialog(this)
        val scroll = android.widget.ScrollView(this).apply {
            setBackgroundColor(getColor(R.color.app_card))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(22))
        }
        val title = TextView(this).apply {
            text = "Real-Time Scrobble History"
            setTextColor(getColor(R.color.app_text_primary))
            textSize = 18f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, 0, 0, dp(10))
        }
        root.addView(title)
        lifecycleScope.launch {
            val rows = withContext(Dispatchers.IO) { db.queryHistorySince(0L, limit = 80) }
            if (!dialog.isShowing || isFinishing || isDestroyed) return@launch
            val deduped = collapseCrossSourceDuplicates(rows, maxItems = 50)
            val nowSec = System.currentTimeMillis() / 1000L
            for (r in deduped) {
                root.addView(buildHistoryFeedRow(r, nowSec))
            }
        }
        scroll.addView(root)
        dialog.setContentView(scroll)
        dialog.show()
    }

    private fun renderDiscoverCards() {
        renderDiscoverJob?.cancel()
        renderDiscoverJob = lifecycleScope.launch {
            val savedList = withContext(Dispatchers.IO) { db.getListeningList() }
            if (isFinishing || isDestroyed) return@launch
            val savedByKey = savedList.associateBy { TrackNormalizer.buildKey(it.artist, it.title) }
            tvDiscoverStatus.text = "${cachedDiscoveryPicks.size} picks • ${savedList.size} saved"
            discoverCardsContainer.removeAllViews()

            if (selectedDiscoverFilter == "Listening List") {
                if (savedList.isEmpty()) {
                    addEmptyDiscoverNote("Your Listening List is empty. Tap + Save on any recommendation to keep it here.")
                    return@launch
                }
                for (item in savedList) {
                    val card = layoutInflater.inflate(R.layout.item_discovery_card, discoverCardsContainer, false)
                    bindLaneBadge(card.findViewById(R.id.tv_pick_lane), "Listening List")
                    card.findViewById<TextView>(R.id.tv_pick_reason).text = item.sourceHint.ifBlank { "Saved" }
                    card.findViewById<TextView>(R.id.tv_pick_title).text = item.title
                    card.findViewById<TextView>(R.id.tv_pick_artist).text = item.artist
                    card.findViewById<MaterialButton>(R.id.btn_open_streamer).setOnClickListener {
                        launchTrackWithPreference(item.artist, item.title, item.album, item.spotifyUri)
                    }
                    card.findViewById<MaterialButton>(R.id.btn_open_ytm).setOnClickListener {
                        showStreamerChooserSheet(item.artist, item.title, item.album, item.spotifyUri)
                    }
                    bindLocalButton(card.findViewById(R.id.btn_open_local), item.artist, item.title)
                    val btnToggle = card.findViewById<MaterialButton>(R.id.btn_toggle_list)
                    btnToggle.text = "Remove"
                    btnToggle.setOnClickListener {
                        lifecycleScope.launch {
                            withContext(Dispatchers.IO) { db.removeFromListeningList(item.id) }
                            renderDiscoverCards()
                        }
                    }
                    discoverCardsContainer.addView(card)
                }
                return@launch
            }

            val filtered = if (selectedDiscoverFilter == "All") {
                // Mix the categories so the first screen shows variety, not 8 picks from one lane.
                val groups = cachedDiscoveryPicks.groupBy { it.lane }.values.map { it.toMutableList() }
                val mixed = ArrayList<DiscoveryPick>(cachedDiscoveryPicks.size)
                while (groups.any { it.isNotEmpty() }) {
                    for (g in groups) if (g.isNotEmpty()) mixed.add(g.removeAt(0))
                }
                mixed
            } else {
                cachedDiscoveryPicks.filter { it.lane == selectedDiscoverFilter }
            }
            if (filtered.isEmpty()) {
                addEmptyDiscoverNote("Nothing here yet. Tap Refresh, or sync your history under Trends so we know your taste.")
                return@launch
            }

            for (pick in filtered) {
                val card = layoutInflater.inflate(R.layout.item_discovery_card, discoverCardsContainer, false)
                bindLaneBadge(card.findViewById(R.id.tv_pick_lane), pick.lane)
                card.findViewById<TextView>(R.id.tv_pick_reason).text = pick.reason
                card.findViewById<TextView>(R.id.tv_pick_title).text = pick.title
                card.findViewById<TextView>(R.id.tv_pick_artist).text = pick.artist
                card.setOnClickListener { showLinerNotesSheet(pick) }

                card.findViewById<MaterialButton>(R.id.btn_open_streamer).setOnClickListener {
                    launchTrackWithPreference(pick.artist, pick.title, pick.album, pick.spotifyUri)
                }
                card.findViewById<MaterialButton>(R.id.btn_open_ytm).setOnClickListener {
                    showStreamerChooserSheet(pick.artist, pick.title, pick.album, pick.spotifyUri)
                }
                bindLocalButton(card.findViewById(R.id.btn_open_local), pick.artist, pick.title)

                val key = TrackNormalizer.buildKey(pick.artist, pick.title)
                val btnList = card.findViewById<MaterialButton>(R.id.btn_toggle_list)
                var isSaved = key in savedByKey
                btnList.text = if (isSaved) "Saved ✓" else "+ Save"
                btnList.setOnClickListener {
                    lifecycleScope.launch {
                        val (nowSaved, totalSaved) = withContext(Dispatchers.IO) {
                            val existing = db.getListeningList().firstOrNull {
                                TrackNormalizer.buildKey(it.artist, it.title) == key
                            }
                            val savedFlag = if (existing != null) {
                                db.removeFromListeningList(existing.id)
                                false
                            } else {
                                db.addToListeningList(
                                    artist = pick.artist,
                                    title = pick.title,
                                    album = pick.album,
                                    sourceHint = pick.reason,
                                    recordingMbid = pick.recordingMbid,
                                    spotifyUri = pick.spotifyUri,
                                )
                                db.isInListeningList(pick.artist, pick.title)
                            }
                            savedFlag to db.getListeningList().size
                        }
                        isSaved = nowSaved
                        DynamoQaGate.verifyButtonAction(
                            if (nowSaved) "Save to Listening List" else "Remove from Listening List",
                            true,
                            "${pick.artist} - ${pick.title}",
                        )
                        btnList.text = if (nowSaved) "Saved ✓" else "+ Save"
                        tvDiscoverStatus.text = "${cachedDiscoveryPicks.size} new picks • $totalSaved saved"
                        Toast.makeText(
                            this@SettingsActivity,
                            if (nowSaved) "Saved to Listening List" else "Removed from Listening List",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
                discoverCardsContainer.addView(card)
            }
        }
    }

    private fun bindLaneBadge(tv: TextView, lane: String) {
        val (label, bgColor) = when (lane) {
            "Pathbreaking" -> "Something Different" to 0xFF3E271E.toInt()
            "Fresh" -> "New Releases" to 0xFF1E3329.toInt()
            "Builds On" -> "Because You Listen" to 0xFF1F2D3D.toInt()
            "Weekly Gems" -> "Weekly Picks" to 0xFF2E223A.toInt()
            "Listeners Like You" -> "Listeners Like You" to 0xFF2A3A2E.toInt()
            else -> lane to 0xFF2A2F42.toInt()
        }
        tv.text = label
        tv.backgroundTintList = android.content.res.ColorStateList.valueOf(bgColor)
    }

    private fun bindLocalButton(btnLocal: MaterialButton, artist: String, title: String) {
        lifecycleScope.launch {
            val localUri = withContext(Dispatchers.IO) {
                DiscoveryEngine.hasLocalAudioMatch(this@SettingsActivity, artist, title)
            }
            if (localUri != null) {
                btnLocal.visibility = View.VISIBLE
                btnLocal.setOnClickListener {
                    runCatching {
                        val playIntent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(localUri, "audio/*")
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        startActivity(playIntent)
                    }.onFailure {
                        Toast.makeText(this@SettingsActivity, "No local audio player found", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun updateDefaultStreamerLabel() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val saved = prefs.getString("preferred_streamer_pkg", "").orEmpty()
        val label = when {
            saved.isBlank() -> "Ask"
            saved == "WEB" -> "Web"
            else -> DiscoveryEngine.getInstalledStreamers(this).firstOrNull { it.packageName == saved }?.label ?: "Ask"
        }
        btnDefaultStreamer.text = "App: $label"
    }

    private fun launchTrackWithPreference(artist: String, title: String, album: String, spotifyUri: String) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val saved = prefs.getString("preferred_streamer_pkg", "").orEmpty()
        if (saved.isBlank()) {
            showStreamerChooserSheet(artist, title, album, spotifyUri)
        } else {
            val targetPkg = if (saved == "WEB") null else saved
            val ok = DiscoveryEngine.openInStreamerPackage(this, targetPkg, artist, title, album, spotifyUri)
            DynamoQaGate.verifyButtonAction("Open Streamer", ok, "$artist - $title")
        }
    }

    private fun showStreamerChooserSheet(artist: String, title: String, album: String, spotifyUri: String) {
        val options = DiscoveryEngine.getInstalledStreamers(this)
        val dialog = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(22))
            setBackgroundColor(getColor(R.color.app_card))
        }
        val heading = TextView(this).apply {
            text = "Play \"$title\""
            setTextColor(getColor(R.color.app_text_primary))
            textSize = 17f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val sub = TextView(this).apply {
            text = artist
            setTextColor(getColor(R.color.app_text_secondary))
            textSize = 13f
            setPadding(0, dp(2), 0, dp(12))
        }
        val rememberBox = android.widget.CheckBox(this).apply {
            text = "Remember as my default music app"
            setTextColor(getColor(R.color.app_text_secondary))
            textSize = 13f
        }
        root.addView(heading)
        root.addView(sub)
        for (opt in options) {
            val btn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "Open in ${opt.label}"
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)).apply {
                    bottomMargin = dp(8)
                }
                setOnClickListener {
                    if (rememberBox.isChecked) {
                        val value = opt.packageName ?: "WEB"
                        PreferenceManager.getDefaultSharedPreferences(this@SettingsActivity)
                            .edit().putString("preferred_streamer_pkg", value).apply()
                        updateDefaultStreamerLabel()
                    }
                    dialog.dismiss()
                    val ok = DiscoveryEngine.openInStreamerPackage(
                        this@SettingsActivity, opt.packageName, artist, title, album, spotifyUri
                    )
                    DynamoQaGate.verifyButtonAction("Open Streamer (${opt.label})", ok, "$artist - $title")
                }
            }
            root.addView(btn)
        }
        root.addView(rememberBox)
        dialog.setContentView(root)
        dialog.show()
    }

    private fun showDefaultStreamerPicker() {
        val options = DiscoveryEngine.getInstalledStreamers(this)
        val labels = (listOf("Always ask me") + options.map { it.label }).toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Default Music App")
            .setItems(labels) { _, which ->
                val value = if (which == 0) "" else (options[which - 1].packageName ?: "WEB")
                PreferenceManager.getDefaultSharedPreferences(this)
                    .edit().putString("preferred_streamer_pkg", value).apply()
                updateDefaultStreamerLabel()
            }
            .show()
    }

    private fun addEmptyDiscoverNote(msg: String) {
        val tv = TextView(this).apply {
            text = msg
            setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.app_text_secondary))
            textSize = 14f
            setPadding(8, 24, 8, 24)
        }
        discoverCardsContainer.addView(tv)
    }

    private fun showEditPillarsDialog() {
        val current = db.getUserPillars()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val etName = EditText(this).apply { hint = "Pillar name (e.g., Post-Rock & Chill)" }
        val etKw = EditText(this).apply { hint = "Comma-separated tags (e.g., post-rock,ambient,shoegaze)" }
        layout.addView(TextView(this).apply {
            text = "Current: ${current.joinToString(", ") { it.name }}"
            textSize = 12f
        })
        layout.addView(etName)
        layout.addView(etKw)
        AlertDialog.Builder(this)
            .setTitle("Add / Update Pillar")
            .setView(layout)
            .setPositiveButton("Save") { _, _ ->
                val n = etName.text.toString().trim()
                val k = etKw.text.toString().trim()
                if (n.isNotEmpty() && k.isNotEmpty()) {
                    db.upsertUserPillar(n, k)
                    renderTrends()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun renderStatus(s: AppStatusSnapshot) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val hasToken = getEffectiveLbToken().isNotBlank()
        val autoWakeEnabled = PowerampNotificationListener.isEnabled(this)

        val (serviceLabel, serviceTone) = when {
            !hasToken -> "Setup needed" to Tone.WARN
            s.serviceRunning && s.playbackState.contains("PLAYING", ignoreCase = true) ->
                "Scrobbling" to Tone.OK
            s.serviceRunning -> "Listening (Ready)" to Tone.OK
            autoWakeEnabled -> "Ready" to Tone.IDLE
            else -> "Idle" to Tone.IDLE
        }
        applyPillStyle(pillServiceState, serviceTone)
        pillServiceState.text = serviceLabel

        val tokenMsg = s.tokenStatus
        val cachedUser = prefs.getString("verified_username", "").orEmpty().trim()
        if (tokenMsg.startsWith("Connected as ", ignoreCase = true)) {
            val u = tokenMsg.removePrefix("Connected as ").trim()
            if (u.isNotEmpty() && u != cachedUser) {
                prefs.edit().putString("verified_username", u).apply()
            }
        }
        val activeCachedUser = if (hasToken) prefs.getString("verified_username", "").orEmpty().trim() else ""
        val isAuthFailure = tokenMsg.contains("Invalid", ignoreCase = true) ||
            tokenMsg.contains("401") ||
            tokenMsg.contains("HTTP 403")
        val isTransientIssue = tokenMsg.contains("Network error", ignoreCase = true) ||
            tokenMsg.contains("unavailable", ignoreCase = true)

        val (acctLabel, acctTone) = when {
            !hasToken -> "Connect account" to Tone.WARN
            tokenMsg.startsWith("Connected as ", ignoreCase = true) ->
                tokenMsg.removePrefix("Connected as ").trim() to Tone.OK
            isAuthFailure -> "Check token" to Tone.WARN
            activeCachedUser.isNotEmpty() ->
                activeCachedUser to if (isTransientIssue) Tone.IDLE else Tone.OK
            isTransientIssue -> "Offline check" to Tone.IDLE
            else -> "Token saved" to Tone.IDLE
        }
        applyAccountPillStyle(acctTone, acctLabel)

        val rawTrack = s.currentTrackSummary
        val parsedTrack = parseBracketPrefixed(rawTrack)
        val isPlaying = s.playbackState.contains("PLAYING", ignoreCase = true)
        val isPaused = s.playbackState.contains("PAUSED", ignoreCase = true)

        if (rawTrack != "None" && rawTrack.isNotBlank()) {
            val sourceName = parsedTrack.first ?: "Music Player"
            val stateWord = when {
                isPlaying -> "Playing"
                isPaused -> "Paused"
                else -> "Ready"
            }
            tvPlaybackSource.text = "$sourceName • $stateWord"
            tvNowPlaying.text = parsedTrack.second
            val metaFriendly = simplifyMetadataSummary(s.currentMbidSummary, sourceName)
            if (metaFriendly.isNotBlank()) {
                tvNowPlayingSub.text = metaFriendly
                tvNowPlayingSub.visibility = View.VISIBLE
            } else {
                tvNowPlayingSub.visibility = View.GONE
            }
        } else {
            tvPlaybackSource.text = if (autoWakeEnabled) "Auto-sleep ready" else "Waiting for playback"
            tvNowPlaying.text = if (hasToken) "Tracking your plays" else "Connect ListenBrainz to start"
            tvNowPlayingSub.text = if (hasToken) {
                "Play a song in any enabled player."
            } else {
                "Tap Connect below to paste your ListenBrainz User Token."
            }
            tvNowPlayingSub.visibility = View.VISIBLE
        }

        val persistedLast = prefs.getString("last_scrobble_summary", "").orEmpty().trim()
        val effectiveLast = if (s.lastScrobbleSummary != "None yet" && s.lastScrobbleSummary.isNotBlank()) {
            if (s.lastScrobbleSummary != persistedLast) {
                prefs.edit().putString("last_scrobble_summary", s.lastScrobbleSummary).apply()
            }
            s.lastScrobbleSummary
        } else {
            persistedLast.ifEmpty { "None yet" }
        }
        tvLastScrobble.text = formatLastScrobble(effectiveLast)
        if (s.queuedCount > 0) {
            tvQueueBadge.text = "${s.queuedCount} queued • Sync"
            applyPillStyle(tvQueueBadge, Tone.WARN)
        } else {
            tvQueueBadge.text = "All synced"
            applyPillStyle(tvQueueBadge, Tone.IDLE)
        }

        activeLogSheetTextView?.text = if (s.recentLogs.isEmpty()) {
            "No activity yet. Press Play in any enabled player."
        } else {
            s.recentLogs.joinToString("\n")
        }

        if (awaitingTokenVerify) {
            val feedback = activeTokenSheetFeedback
            if (feedback != null) {
                feedback.visibility = View.VISIBLE
                if (tokenMsg.startsWith("Connected as ", ignoreCase = true)) {
                    feedback.setTextColor(ContextCompat.getColor(this, R.color.app_ok_fg))
                    feedback.text = tokenMsg
                    awaitingTokenVerify = false
                    lifecycleScope.launch {
                        delay(700)
                        if (!isFinishing && !isDestroyed && activeTokenSheetDialog?.isShowing == true) {
                            activeTokenSheetDialog?.dismiss()
                        }
                    }
                } else if (isAuthFailure ||
                    tokenMsg.contains("Network error", ignoreCase = true) ||
                    tokenMsg.contains("unavailable", ignoreCase = true) ||
                    tokenMsg.contains("HTTP ", ignoreCase = true)
                ) {
                    feedback.setTextColor(ContextCompat.getColor(this, R.color.app_warn_fg))
                    feedback.text = "Couldn't sign in. Check that your User Token is copied in full from listenbrainz.org/settings."
                    awaitingTokenVerify = false
                } else {
                    feedback.setTextColor(ContextCompat.getColor(this, R.color.app_text_secondary))
                    feedback.text = tokenMsg
                }
            }
        }

        refreshSetupChecklist()
        (supportFragmentManager.findFragmentById(R.id.settings) as? SettingsFragment)?.refreshDynamicSummaries()
    }

    private fun getEffectiveLbToken(): String {
        val enc = SecurePrefs.getSecret(this, "lb_token")
        return enc.ifBlank { PreferenceManager.getDefaultSharedPreferences(this).getString("token", "").orEmpty().trim() }
    }

    private fun refreshSetupChecklist() {
        val hasToken = getEffectiveLbToken().isNotBlank()
        val hasListener = PowerampNotificationListener.isEnabled(this)
        val hasPerms = hasAudioAndNotificationPermissions()

        if (hasToken && hasListener && hasPerms) {
            cardSetup.visibility = View.GONE
            return
        }

        cardSetup.visibility = View.VISIBLE
        val remaining = listOf(hasToken, hasListener, hasPerms).count { !it }
        tvSetupSubtitle.text = if (remaining == 1) "1 step left to finish setup." else "$remaining steps left - takes less than a minute."

        updateSetupStep(hasToken, ivSetupToken, tvSetupTokenDesc, btnSetupToken, "Sign in with your User Token", "Token saved", "Connect")
        updateSetupStep(hasListener, ivSetupListener, tvSetupListenerDesc, btnSetupListener, "Needed for auto-sleep & streaming players", "Auto-sleep & player access enabled", "Enable")
        updateSetupStep(
            hasPerms, ivSetupPermissions, tvSetupPermissionsDesc, btnSetupPermissions,
            "Allow notifications & audio tag reading",
            "Permissions configured", "Allow"
        )
    }

    private fun updateSetupStep(
        done: Boolean,
        icon: ImageView,
        desc: TextView,
        btn: MaterialButton,
        pendingDesc: String,
        doneDesc: String,
        pendingBtn: String,
    ) {
        if (done) {
            icon.setImageResource(R.drawable.ic_check_circle)
            icon.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.app_ok_fg))
            desc.text = doneDesc
            btn.text = "Done"
            btn.isEnabled = false
        } else {
            icon.setImageResource(R.drawable.ic_warning)
            icon.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.app_warn_fg))
            desc.text = pendingDesc
            btn.text = pendingBtn
            btn.isEnabled = true
        }
    }

    fun showConnectTokenSheet() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val dialog = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.sheet_connect_token, null)
        dialog.setContentView(view)

        val etToken = view.findViewById<TextInputEditText>(R.id.et_token)
        val tvFeedback = view.findViewById<TextView>(R.id.tv_token_sheet_status)
        val btnOpenSite = view.findViewById<MaterialButton>(R.id.btn_open_lb_settings)
        val btnPaste = view.findViewById<MaterialButton>(R.id.btn_paste_token)
        val btnSave = view.findViewById<MaterialButton>(R.id.btn_save_token)

        etToken.setText(getEffectiveLbToken())
        activeTokenSheetFeedback = tvFeedback
        activeTokenSheetDialog = dialog
        awaitingTokenVerify = false

        btnOpenSite.setOnClickListener {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(getString(R.string.listenbrainz_settings_url)))) }
        }
        btnPaste.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
            if (clipText.isNotEmpty()) etToken.setText(clipText)
            else Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
        }
        btnSave.setOnClickListener {
            val entered = etToken.text?.toString()?.trim().orEmpty()
            if (entered.isEmpty()) {
                tvFeedback.visibility = View.VISIBLE
                tvFeedback.setTextColor(ContextCompat.getColor(this, R.color.app_warn_fg))
                tvFeedback.text = "Paste your User Token from listenbrainz.org/settings first."
                return@setOnClickListener
            }
            val current = getEffectiveLbToken()
            if (!SecurePrefs.putSecret(this, "lb_token", entered)) {
                tvFeedback.visibility = View.VISIBLE
                tvFeedback.setTextColor(ContextCompat.getColor(this, R.color.app_warn_fg))
                tvFeedback.text = "Couldn't save your token securely on this device. Try again after restarting your phone."
                return@setOnClickListener
            }
            val edit = prefs.edit().putString("token", entered)
            if (current != entered) edit.remove("verified_username")
            edit.apply()
            awaitingTokenVerify = true
            tvFeedback.visibility = View.VISIBLE
            tvFeedback.setTextColor(ContextCompat.getColor(this, R.color.app_text_secondary))
            tvFeedback.text = "Verifying token with ListenBrainz..."
            startScrobblerServiceIfNeeded()
            triggerVerifyAndFlush()
            refreshSetupChecklist()
            (supportFragmentManager.findFragmentById(R.id.settings) as? SettingsFragment)?.refreshDynamicSummaries()
        }

        dialog.setOnDismissListener {
            activeTokenSheetFeedback = null
            activeTokenSheetDialog = null
            awaitingTokenVerify = false
        }
        dialog.show()
    }

    fun showConnectLastFmSheet() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val dialog = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.sheet_connect_lastfm, null)
        dialog.setContentView(view)

        val etKey = view.findViewById<TextInputEditText>(R.id.et_lfm_key)
        val etSecret = view.findViewById<TextInputEditText>(R.id.et_lfm_secret)
        val tvStatus = view.findViewById<TextView>(R.id.tv_lfm_status)
        val btnCreate = view.findViewById<MaterialButton>(R.id.btn_open_lfm_api_create)
        val btnAuth = view.findViewById<MaterialButton>(R.id.btn_lfm_authorize)
        val btnFinish = view.findViewById<MaterialButton>(R.id.btn_lfm_finish)

        etKey.setText(SecurePrefs.getSecret(this, "lfm_api_key"))
        etSecret.setText(SecurePrefs.getSecret(this, "lfm_api_secret"))

        btnCreate.setOnClickListener {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(getString(R.string.lastfm_api_create_url)))) }
        }

        btnAuth.setOnClickListener {
            val k = etKey.text?.toString()?.trim().orEmpty()
            val s = etSecret.text?.toString()?.trim().orEmpty()
            if (k.isBlank() || s.isBlank()) {
                tvStatus.visibility = View.VISIBLE
                tvStatus.text = "Enter API Key and Shared Secret first."
                return@setOnClickListener
            }
            SecurePrefs.putSecret(this, "lfm_api_key", k)
            SecurePrefs.putSecret(this, "lfm_api_secret", s)
            tvStatus.visibility = View.VISIBLE
            tvStatus.text = "Requesting auth token..."
            lifecycleScope.launch {
                val (token, msg) = withContext(Dispatchers.IO) { lastFmClient.getAuthToken(k, s) }
                if (token != null) {
                    pendingLastFmAuthToken = token
                    tvStatus.text = "Approve in browser, then return and tap 2. Finish Sign-In."
                    val authUrl = "https://www.last.fm/api/auth/?api_key=$k&token=$token"
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(authUrl))) }
                } else {
                    tvStatus.text = msg
                }
            }
        }

        btnFinish.setOnClickListener {
            val k = etKey.text?.toString()?.trim().orEmpty()
            val s = etSecret.text?.toString()?.trim().orEmpty()
            if (pendingLastFmAuthToken.isBlank()) {
                tvStatus.visibility = View.VISIBLE
                tvStatus.text = "Tap 1. Authorize first."
                return@setOnClickListener
            }
            tvStatus.visibility = View.VISIBLE
            tvStatus.text = "Completing Last.fm session..."
            lifecycleScope.launch {
                val (creds, msg) = withContext(Dispatchers.IO) { lastFmClient.getSession(k, s, pendingLastFmAuthToken) }
                if (creds != null) {
                    SecurePrefs.putSecret(this@SettingsActivity, "lfm_session_key", creds.sessionKey)
                    prefs.edit()
                        .putString("lfm_username", creds.username)
                        .putBoolean("enable_lastfm", true)
                        .apply()
                    tvStatus.setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.app_ok_fg))
                    tvStatus.text = msg
                    (supportFragmentManager.findFragmentById(R.id.settings) as? SettingsFragment)?.refreshDynamicSummaries()
                    delay(700)
                    if (!isFinishing && !isDestroyed && dialog.isShowing) dialog.dismiss()
                } else {
                    tvStatus.setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.app_warn_fg))
                    tvStatus.text = msg
                }
            }
        }

        dialog.show()
    }

    fun showConnectDiscogsSheet() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val dialog = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.sheet_connect_discogs, null)
        dialog.setContentView(view)

        val etToken = view.findViewById<TextInputEditText>(R.id.et_discogs_token)
        val tvStatus = view.findViewById<TextView>(R.id.tv_discogs_status)
        val btnOpen = view.findViewById<MaterialButton>(R.id.btn_open_discogs_dev)
        val btnPaste = view.findViewById<MaterialButton>(R.id.btn_paste_discogs)
        val btnSave = view.findViewById<MaterialButton>(R.id.btn_save_discogs)

        etToken.setText(SecurePrefs.getSecret(this, "discogs_token"))
        btnOpen.setOnClickListener {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.discogs.com/settings/developers"))) }
        }
        btnPaste.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
            if (clipText.isNotEmpty()) etToken.setText(clipText)
            else Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
        }
        btnSave.setOnClickListener {
            val entered = etToken.text?.toString()?.trim().orEmpty()
            if (entered.isBlank()) {
                tvStatus.visibility = View.VISIBLE
                tvStatus.text = "Paste your Discogs Personal Access Token first."
                return@setOnClickListener
            }
            SecurePrefs.putSecret(this, "discogs_token", entered)
            tvStatus.visibility = View.VISIBLE
            tvStatus.setTextColor(ContextCompat.getColor(this, R.color.app_text_secondary))
            tvStatus.text = "Verifying Discogs token..."
            lifecycleScope.launch {
                val (ok, msg) = withContext(Dispatchers.IO) { discogsClient.verifyToken(entered) }
                if (ok) {
                    prefs.edit().putString("discogs_username", msg.removePrefix("Connected as ").trim()).apply()
                    tvStatus.setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.app_ok_fg))
                    tvStatus.text = msg
                    (supportFragmentManager.findFragmentById(R.id.settings) as? SettingsFragment)?.refreshDynamicSummaries()
                    delay(700)
                    if (!isFinishing && !isDestroyed && dialog.isShowing) dialog.dismiss()
                } else {
                    tvStatus.setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.app_warn_fg))
                    tvStatus.text = msg
                }
            }
        }
        dialog.show()
    }

    fun showHowToUseSheet() {
        val dialog = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.sheet_how_to_use, null)
        view.findViewById<MaterialButton>(R.id.btn_close_guide).setOnClickListener { dialog.dismiss() }
        dialog.setContentView(view)
        dialog.show()
    }

    fun showActivityLogSheet() {
        val dialog = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.sheet_activity_log, null)
        val tvLogs = view.findViewById<TextView>(R.id.tv_sheet_logs)
        val btnCopy = view.findViewById<MaterialButton>(R.id.btn_copy_logs)

        activeLogSheetTextView = tvLogs
        val logs = ServiceStatusStore.state.value.recentLogs
        tvLogs.text = if (logs.isEmpty()) "No activity yet." else logs.joinToString("\n")
        btnCopy.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("DynamoScrobble Logs", tvLogs.text))
            Toast.makeText(this, "Activity logs copied", Toast.LENGTH_SHORT).show()
        }
        dialog.setOnDismissListener { activeLogSheetTextView = null }
        dialog.setContentView(view)
        dialog.show()
    }

    fun triggerVerifyAndFlush() {
        val intent = Intent(this, ForegroundService::class.java).apply {
            action = ForegroundService.ACTION_FLUSH_AND_VALIDATE
        }
        runCatching { ContextCompat.startForegroundService(this, intent) }
    }

    private fun hasAudioAndNotificationPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean =
        (getSystemService(POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)

    private fun requestIgnoreBatteryOptimization() {
        if (isIgnoringBatteryOptimizations()) {
            AlertDialog.Builder(this)
                .setTitle("Battery optimization")
                .setMessage("Background battery usage is already unrestricted for DynamoScrobble.")
                .setPositiveButton("OK", null)
                .show()
        } else {
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                )
            }
        }
    }

    private fun requestNeededPermissions() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.READ_MEDIA_AUDIO)
            }
        } else if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        if (needed.isNotEmpty()) permissionLauncher.launch(needed.toTypedArray())
    }

    private fun startScrobblerServiceIfNeeded() {
        val autoWakeEnabled = PowerampNotificationListener.isEnabled(this)
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        if (!autoWakeEnabled || am.isMusicActive || !ForegroundService.isRunningNow) {
            runCatching {
                ContextCompat.startForegroundService(applicationContext, Intent(applicationContext, ForegroundService::class.java))
            }
        }
    }

    private enum class Tone { OK, WARN, IDLE }

    private fun applyPillStyle(view: TextView, tone: Tone) {
        val (bgRes, fgRes) = when (tone) {
            Tone.OK -> R.color.app_ok_bg to R.color.app_ok_fg
            Tone.WARN -> R.color.app_warn_bg to R.color.app_warn_fg
            Tone.IDLE -> R.color.app_idle_bg to R.color.app_idle_fg
        }
        view.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, bgRes))
        view.setTextColor(ContextCompat.getColor(this, fgRes))
    }

    private fun applyAccountPillStyle(tone: Tone, label: String) {
        val (bgRes, fgRes) = when (tone) {
            Tone.OK -> R.color.app_ok_bg to R.color.app_ok_fg
            Tone.WARN -> R.color.app_warn_bg to R.color.app_warn_fg
            Tone.IDLE -> R.color.app_idle_bg to R.color.app_idle_fg
        }
        val fg = ContextCompat.getColor(this, fgRes)
        pillAccount.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, bgRes))
        tvAccountPill.setTextColor(fg)
        tvAccountPill.text = label
        ivAccountIcon.imageTintList = ColorStateList.valueOf(fg)
    }

    private fun parseBracketPrefixed(raw: String): Pair<String?, String> {
        val trimmed = raw.trim()
        if (trimmed.startsWith("[")) {
            val end = trimmed.indexOf(']')
            if (end > 1) return trimmed.substring(1, end).trim() to trimmed.substring(end + 1).trim()
        }
        return null to trimmed
    }

    private fun simplifyMetadataSummary(raw: String, sourceName: String): String {
        if (raw == "-" || raw.isBlank()) return ""
        return when {
            raw.contains("File tags read", ignoreCase = true) -> {
                val hasMbid = Regex("ArtMBIDs:\\s*[1-9]").containsMatchIn(raw) ||
                    (raw.contains("RecMBID:") && !raw.contains("RecMBID: none")) ||
                    (raw.contains("RelMBID:") && !raw.contains("RelMBID: none"))
                if (hasMbid) "Local audio tags & MusicBrainz IDs ready" else "Local audio tags read"
            }
            raw.contains("live stream", ignoreCase = true) -> "Live radio stream (scrobbles after 30s)"
            sourceName.contains("YouTube", ignoreCase = true) ||
                sourceName.contains("Spotify", ignoreCase = true) ||
                sourceName.contains("Apple", ignoreCase = true) -> "Media playback stream"
            else -> ""
        }
    }

    private fun formatLastScrobble(raw: String): String {
        if (raw.isBlank() || raw == "None yet") return "None yet"
        val (_, body) = parseBracketPrefixed(raw)
        val atIdx = body.lastIndexOf(" @ ")
        if (atIdx > 0) {
            val track = body.substring(0, atIdx).trim()
            val tail = body.substring(atIdx + 3).trim()
            val timeShort = tail.take(5)
            return when {
                tail.contains("(OK)") -> "$track • $timeShort"
                tail.contains("Queued") -> "$track • queued offline"
                else -> "$track • $tail"
            }
        }
        return body
    }

    class SettingsFragment : PreferenceFragmentCompat() {
        private lateinit var documentTreeOpener: ActivityResultLauncher<Uri?>

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            setPreferencesFromResource(R.xml.root_preferences, rootKey)

            documentTreeOpener =
                registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
                    uri?.let { root ->
                        runCatching {
                            requireContext().contentResolver.takePersistableUriPermission(
                                root, Intent.FLAG_GRANT_READ_URI_PERMISSION
                            )
                            Log.v("SettingsFragment", "Granted tree URI: $root")
                            ServiceStatusStore.log("Granted music folder: $root")
                            Toast.makeText(requireContext(), "Music folder added", Toast.LENGTH_SHORT).show()
                        }.onFailure {
                            ServiceStatusStore.log("Folder permission could not persist: ${it.message}")
                        }
                    }
                }

            findPreference<Preference>("connect_token_row")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.showConnectTokenSheet()
                true
            }
            findPreference<Preference>("connect_lastfm_row")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.showConnectLastFmSheet()
                true
            }
            findPreference<Preference>("connect_discogs_row")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.showConnectDiscogsSheet()
                true
            }
            findPreference<Preference>("verify_flush")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.triggerVerifyAndFlush()
                Toast.makeText(requireContext(), "Checking connections & syncing queue...", Toast.LENGTH_SHORT).show()
                true
            }
            findPreference<Preference>("sync_lb_history")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.triggerHistorySync()
                true
            }
            findPreference<Preference>("import_spotify_zip")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.launchSpotifyZipPicker()
                true
            }
            findPreference<Preference>("auto_wake")?.setOnPreferenceClickListener {
                runCatching { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }.onFailure {
                    Toast.makeText(requireContext(), "Open Notification Access in Android Settings", Toast.LENGTH_SHORT).show()
                }
                true
            }
            findPreference<Preference>("battery_opt")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.requestIgnoreBatteryOptimization()
                true
            }
            findPreference<Preference>("dirperm")?.setOnPreferenceClickListener {
                runCatching { documentTreeOpener.launch(null) }
                true
            }
            findPreference<Preference>("how_to_use_row")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.showHowToUseSheet()
                true
            }
            findPreference<Preference>("battery_safe_pulse")?.setOnPreferenceChangeListener { _, newVal ->
                PulseWakeReceiver.schedulePulse(requireContext(), newVal as? Boolean ?: true)
                true
            }
            findPreference<Preference>("activity_log_row")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.showActivityLogSheet()
                true
            }
            findPreference<Preference>("last_error_row")?.setOnPreferenceClickListener {
                val prefs = PreferenceManager.getDefaultSharedPreferences(requireContext())
                val err = prefs.getString("error", "").orEmpty().trim()
                if (err.isNotEmpty()) {
                    AlertDialog.Builder(requireContext())
                        .setTitle("Last recorded issue")
                        .setMessage(err)
                        .setPositiveButton("OK", null)
                        .setNeutralButton("Clear") { _, _ ->
                            prefs.edit().remove("error").apply()
                            refreshDynamicSummaries()
                        }
                        .show()
                } else {
                    Toast.makeText(requireContext(), "No issues recorded", Toast.LENGTH_SHORT).show()
                }
                true
            }
            refreshDynamicSummaries()
        }

        override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
            super.onViewCreated(view, savedInstanceState)
            listView?.apply {
                isNestedScrollingEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
            }
        }

        override fun onResume() {
            super.onResume()
            refreshDynamicSummaries()
        }

        fun refreshDynamicSummaries() {
            val ctx = context ?: return
            val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
            val token = (activity as? SettingsActivity)?.getEffectiveLbToken()
                ?: prefs.getString("token", "").orEmpty().trim()
            val tokenStatus = ServiceStatusStore.state.value.tokenStatus
            val cachedUser = prefs.getString("verified_username", "").orEmpty().trim()

            findPreference<Preference>("connect_token_row")?.summary = when {
                token.isEmpty() -> "Not connected - tap to paste your ListenBrainz User Token"
                tokenStatus.startsWith("Connected as ", ignoreCase = true) -> "$tokenStatus (tap to update)"
                cachedUser.isNotEmpty() -> "Connected as $cachedUser (tap to update)"
                else -> "Token saved (${token.take(6)}...) - tap to edit"
            }

            val lfmUser = prefs.getString("lfm_username", "").orEmpty().trim()
            val lfmSk = SecurePrefs.getSecret(ctx, "lfm_session_key")
            findPreference<Preference>("connect_lastfm_row")?.summary =
                if (lfmSk.isNotBlank() && lfmUser.isNotBlank()) "Connected as $lfmUser"
                else "Not connected - tap to add Last.fm API key & sign in"

            val discogsUser = prefs.getString("discogs_username", "").orEmpty().trim()
            val discogsToken = SecurePrefs.getSecret(ctx, "discogs_token")
            findPreference<Preference>("connect_discogs_row")?.summary =
                if (discogsToken.isNotBlank() && discogsUser.isNotBlank()) "Connected as $discogsUser"
                else if (discogsToken.isNotBlank()) "Token saved"
                else "Not connected - tap to add Discogs token"

            val listenerEnabled = PowerampNotificationListener.isEnabled(ctx)
            findPreference<Preference>("auto_wake")?.summary = if (listenerEnabled) {
                "Enabled - sleeps when idle and wakes for enabled players"
            } else {
                "Not enabled - tap to grant Notification Access"
            }

            val pm = ctx.getSystemService(POWER_SERVICE) as PowerManager
            findPreference<Preference>("battery_opt")?.summary =
                if (pm.isIgnoringBatteryOptimizations(ctx.packageName)) {
                    "Unrestricted - background scrobbling allowed"
                } else {
                    "Tap to allow unrestricted background usage"
                }

            val err = prefs.getString("error", "").orEmpty().trim()
            findPreference<Preference>("last_error_row")?.summary = if (err.isEmpty()) "None" else err
        }
    }
}
