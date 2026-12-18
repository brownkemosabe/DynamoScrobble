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

    internal lateinit var permissionLauncher: ActivityResultLauncher<Array<String>>
    internal lateinit var spotifyZipPicker: ActivityResultLauncher<Array<String>>
    internal lateinit var appleMusicPicker: ActivityResultLauncher<Array<String>>
    internal lateinit var exportCsvLauncher: ActivityResultLauncher<String>
    internal lateinit var exportJsonLauncher: ActivityResultLauncher<String>

    internal lateinit var db: DynamoDbHelper
    internal lateinit var tagEngine: TagEnrichmentEngine
    internal lateinit var syncManager: HistorySyncManager
    internal lateinit var discoveryEngine: DiscoveryEngine
    internal val lastFmClient = LastFmClient()
    internal val discogsClient = DiscogsClient()

    internal lateinit var tabNow: NestedScrollView
    internal lateinit var tabTrends: NestedScrollView
    internal lateinit var tabDiscover: NestedScrollView
    internal lateinit var tabSettings: NestedScrollView
    internal lateinit var bottomNav: BottomNavigationView
    internal lateinit var bottomNavPillCard: MaterialCardView
    internal lateinit var bottomNavDivider: View
    internal lateinit var btnOpenSettings: ImageButton
    internal var isSettingsOpen: Boolean = false
    private var lastContentTabId: Int = R.id.nav_now
    private var swipeDownX: Float = 0f
    private var swipeDownY: Float = 0f
    private var swipeActive: Boolean = false
    private var swipeIgnoreGesture: Boolean = false
    private var swipeVelocityTracker: android.view.VelocityTracker? = null

    // Now Tab Views
    internal lateinit var pillServiceState: TextView
    internal lateinit var pillAccount: LinearLayout
    internal lateinit var ivAccountIcon: ImageView
    internal lateinit var ivMusicBadge: ImageView
    internal lateinit var tvAccountPill: TextView
    internal lateinit var tvPlaybackSource: TextView
    internal lateinit var tvNowPlaying: TextView
    internal lateinit var tvNowPlayingSub: TextView
    internal lateinit var tvLastScrobble: TextView
    internal lateinit var tvQueueBadge: TextView
    internal lateinit var tvNowLbLive: TextView
    internal lateinit var tvNowTodayCount: TextView
    internal lateinit var tvNowActiveTargets: TextView
    internal lateinit var nowLiveHistoryContainer: LinearLayout
    internal var liveHistorySyncJob: kotlinx.coroutines.Job? = null
    internal var lastObservedScrobbleSummary: String = ""

    internal lateinit var cardSetup: MaterialCardView
    internal lateinit var tvSetupSubtitle: TextView
    internal lateinit var ivSetupToken: ImageView
    internal lateinit var tvSetupTokenDesc: TextView
    internal lateinit var btnSetupToken: MaterialButton
    internal lateinit var ivSetupListener: ImageView
    internal lateinit var tvSetupListenerDesc: TextView
    internal lateinit var btnSetupListener: MaterialButton
    internal lateinit var ivSetupPermissions: ImageView
    internal lateinit var tvSetupPermissionsDesc: TextView
    internal lateinit var btnSetupPermissions: MaterialButton

    // Trends Tab Views
    internal lateinit var tvTrendsSyncStatus: TextView
    internal lateinit var tvKpiListens: TextView
    internal lateinit var tvKpiHours: TextView
    internal lateinit var tvKpiArtists: TextView
    internal lateinit var tvKpiPeak: TextView
    internal lateinit var trendsClockBars: LinearLayout
    internal lateinit var tvTrendsEvolution: TextView
    internal lateinit var trendsPillarsContainer: LinearLayout
    internal lateinit var tvTrendsPillars: TextView
    internal lateinit var trendsGenresChips: ChipGroup
    internal lateinit var trendsPlayersBar: LinearLayout
    internal lateinit var trendsPlayersLegend: LinearLayout
    internal lateinit var trendsTopArtistsContainer: LinearLayout
    internal lateinit var trendsTopTracksContainer: LinearLayout
    internal lateinit var trendsThrowbacksContainer: LinearLayout
    internal var throwbackSeed: Long = 0L
    internal var selectedTrendsRangeDays: Int = 7 // 7, 30, 365, -1 (All)

    // Discover Tab Views
    internal lateinit var tvDiscoverStatus: TextView
    internal lateinit var discoverCardsContainer: LinearLayout
    internal var cachedDiscoveryPicks: List<DiscoveryPick> = emptyList()
    internal var selectedDiscoverFilter: String = "All"
    internal var autoEnrichedTrendsOnce: Boolean = false
    internal var renderTrendsJob: kotlinx.coroutines.Job? = null
    internal var renderDiscoverJob: kotlinx.coroutines.Job? = null
    /** True while a Discover refresh runs: the Refresh button is disabled and a second tap does nothing. */
    internal var discoverRefreshing: Boolean = false
    /** When the picks on screen were generated (ms). 0 = unknown. */
    internal var discoverPicksAt: Long = 0L
    /** Picks from a deep dive or tag explore: kept on screen, never replaced by an automatic refresh. */
    internal var discoverCustomPicks: Boolean = false
    /** What the Discover list was last built from; an unchanged signature means a tab switch needs no rebuild. */
    internal var lastDiscoverSig: Int = 0
    internal var lastRenderedDiscoverFilter: String = ""
    /** Local calendar day (yyyy-MM-dd) of the last Discover render; a different day on resume means Today's Picks and Today in History are stale. */
    internal var discoverRenderedDayKey: String = ""
    /** Where the Artist/Album of the Day descriptions are written when they arrive: always the views of the latest render. */
    internal var dailyBlurbViews: Map<String, TextView> = emptyMap()
    /** When the running description fetch started (ms), 0 = none. A fetch older than 90 s no longer blocks a new one. */
    internal var dailyEnrichStartedAt: Long = 0L
    /** Computed Trends reports, one per range; see TrendsCacheKey for what invalidates them. */
    internal val trendsCache = TrendsCache<Triple<TrendsReport, Int, EvolutionSnapshot>>()
    internal var suppressDiscoverChipListener: Boolean = false

    // Sheets state
    internal var activeLogSheetTextView: TextView? = null
    internal var activeTokenSheetFeedback: TextView? = null
    internal var activeTokenSheetDialog: BottomSheetDialog? = null
    internal var awaitingTokenVerify: Boolean = false
    /** True while the Discover "Add Discogs" banner is on screen this session. */
    internal var discogsBannerActive: Boolean = false
    internal var pendingLastFmAuthToken: String = ""

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::bottomNav.isInitialized) outState.putInt("selected_tab", bottomNav.selectedItemId)
        outState.putBoolean("settings_open", isSettingsOpen)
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
                if (isSettingsOpen) {
                    if (supportFragmentManager.backStackEntryCount > 0) {
                        supportFragmentManager.popBackStack()
                    } else {
                        closeSettingsPane()
                    }
                } else if (bottomNav.selectedItemId != R.id.nav_now) {
                    bottomNav.selectedItemId = R.id.nav_now
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
        savedInstanceState?.getInt("selected_tab", 0)?.takeIf { it != 0 }?.let { bottomNav.selectedItemId = it }
        if (savedInstanceState?.getBoolean("settings_open", false) == true) {
            openSettingsPane()
        }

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

        exportCsvLauncher =
            registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
                if (uri != null) writeListeningListExport(uri, isJson = false)
            }

        exportJsonLauncher =
            registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
                if (uri != null) writeListeningListExport(uri, isJson = true)
            }

        requestNeededPermissions()
        startScrobblerServiceIfNeeded()
        launchGuidedWalkthroughIfFirstRun()
        BackgroundJobs.ensureScheduled(this)
        if (intent?.getBooleanExtra(BackgroundJobs.EXTRA_SHOW_UPDATE, false) == true) {
            intent.removeExtra(BackgroundJobs.EXTRA_SHOW_UPDATE)
            checkForGitHubUpdates(manual = true)
        } else {
            checkForGitHubUpdates(manual = false)
        }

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

    internal fun bindViews() {
        tabNow = findViewById(R.id.tab_now)
        tabTrends = findViewById(R.id.tab_trends)
        tabDiscover = findViewById(R.id.tab_discover)
        tabSettings = findViewById(R.id.tab_settings)
        bottomNav = findViewById(R.id.bottom_nav)
        bottomNavPillCard = findViewById(R.id.bottom_nav_pill_card)
        bottomNavDivider = findViewById(R.id.bottom_nav_divider)
        btnOpenSettings = findViewById(R.id.btn_open_settings)

        pillServiceState = findViewById(R.id.pill_service_state)
        pillAccount = findViewById(R.id.pill_account)
        ivAccountIcon = findViewById(R.id.iv_account_icon)
        ivMusicBadge = findViewById(R.id.iv_music_badge)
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
        findViewById<View>(R.id.btn_throwbacks_shuffle).setOnClickListener {
            throwbackSeed = System.nanoTime()
            renderTrends()
        }

        tvNowLbLive = findViewById(R.id.tv_now_lb_live)
        tvNowTodayCount = findViewById(R.id.tv_now_today_count)
        tvNowActiveTargets = findViewById(R.id.tv_now_active_targets)
        nowLiveHistoryContainer = findViewById(R.id.now_live_history_container)
        findViewById<View>(R.id.now_session_info_area).setOnClickListener { openSettingsPane() }
        findViewById<MaterialButton>(R.id.btn_now_activity).setOnClickListener { showActivityLogSheet() }
        findViewById<MaterialButton>(R.id.btn_now_sync_live).setOnClickListener { syncNowLive(showToast = true) }
        findViewById<MaterialButton>(R.id.btn_now_view_all_history).setOnClickListener { showAllHistorySheet() }

        tvDiscoverStatus = findViewById(R.id.tv_discover_status)
        discoverCardsContainer = findViewById(R.id.discover_cards_container)

        btnOpenSettings.setOnClickListener { openSettingsPane() }
        findViewById<ImageButton>(R.id.btn_settings_back).setOnClickListener {
            if (supportFragmentManager.backStackEntryCount > 0) {
                supportFragmentManager.popBackStack()
            } else {
                closeSettingsPane()
            }
        }
        val accent = currentAccentColor()
        tvKpiListens.setTextColor(accent)
        val navIconStates = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(accent, getColor(R.color.app_text_secondary)),
        )
        bottomNav.itemIconTintList = navIconStates
        bottomNav.itemTextColor = navIconStates
        applyNavigationBarStyle()
        findViewById<ImageView>(R.id.iv_header_glyph)?.imageTintList = null
        renderNowLiveHistory()
        pillAccount.setOnClickListener { showConnectTokenSheet() }
        tvQueueBadge.setOnClickListener {
            if (ServiceStatusStore.state.value.queuedCount > 0) {
                triggerVerifyAndFlush()
                Toast.makeText(this, getString(R.string.ui_syncing_queued_listens), Toast.LENGTH_SHORT).show()
            }
        }

        btnSetupToken.setOnClickListener { showConnectTokenSheet() }
        btnSetupListener.setOnClickListener { openNotificationAccessWithDisclosure() }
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

        // Discover controls (mode chip + single Refresh action)
        findViewById<MaterialButton>(R.id.btn_discover_refresh).setOnClickListener { refreshDiscoverPicks(forceNetwork = true) }
        findViewById<ChipGroup>(R.id.chip_group_discover).setOnCheckedStateChangeListener { _, checkedIds ->
            if (suppressDiscoverChipListener) return@setOnCheckedStateChangeListener
            selectedDiscoverFilter = when (checkedIds.firstOrNull()) {
                R.id.chip_disc_list -> "Listening List"
                R.id.chip_disc_history -> "Today History"
                R.id.chip_disc_artists -> "Recommended Artists"
                R.id.chip_disc_albums -> "Albums Worth Hearing"
                R.id.chip_disc_deepcuts -> "Deep Cuts"
                R.id.chip_disc_foryou -> "Pathbreaking"
                R.id.chip_disc_lateral -> "Fresh"
                R.id.chip_disc_rediscover -> "Builds On"
                R.id.chip_disc_cf -> "Listeners Like You"
                else -> "All"
            }
            renderDiscoverCards()
        }

        bottomNav.setOnItemSelectedListener { item ->
            val prevIdx = contentTabIndex(lastContentTabId)
            val nextIdx = contentTabIndex(item.itemId)
            val slideDir = if (isSettingsOpen) 0 else (nextIdx - prevIdx).coerceIn(-1, 1)
            lastContentTabId = item.itemId
            isSettingsOpen = false
            btnOpenSettings.visibility = View.VISIBLE
            bottomNav.visibility = View.VISIBLE
            bottomNavPillCard.visibility = View.VISIBLE
            bottomNavDivider.visibility = if (PreferenceManager.getDefaultSharedPreferences(this).getString("nav_bar_style", "solid_pill") == "classic") View.VISIBLE else View.GONE
            val targetView = when (item.itemId) {
                R.id.nav_trends -> tabTrends
                R.id.nav_discover -> tabDiscover
                else -> tabNow
            }
            transitionToPanel(targetView, slideDir)
            when (item.itemId) {
                R.id.nav_now -> renderNowLiveHistory()
                R.id.nav_trends -> renderTrends()
                R.id.nav_discover -> onDiscoverTabOpened()
            }
            true
        }
    }

    private fun contentTabIndex(tabId: Int): Int = when (tabId) {
        R.id.nav_trends -> 1
        R.id.nav_discover -> 2
        else -> 0
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        if (isSettingsOpen || !::tabNow.isInitialized) return super.dispatchTouchEvent(ev)
        when (ev.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                swipeDownX = ev.rawX
                swipeDownY = ev.rawY
                swipeActive = false
                swipeIgnoreGesture = isPointInHorizontalScrollable(
                    findViewById(R.id.root_container), ev.rawX.toInt(), ev.rawY.toInt()
                )
                swipeVelocityTracker?.recycle()
                swipeVelocityTracker = android.view.VelocityTracker.obtain().apply { addMovement(ev) }
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                swipeVelocityTracker?.addMovement(ev)
                if (swipeActive) {
                    dragCurrentPanel(ev.rawX - swipeDownX)
                    return true
                }
                if (!swipeIgnoreGesture) {
                    val dx = ev.rawX - swipeDownX
                    val dy = ev.rawY - swipeDownY
                    val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop
                    if (kotlin.math.abs(dx) > slop * 1.75f && kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.5f) {
                        swipeActive = true
                        val cancelEv = android.view.MotionEvent.obtain(ev).apply {
                            action = android.view.MotionEvent.ACTION_CANCEL
                        }
                        super.dispatchTouchEvent(cancelEv)
                        cancelEv.recycle()
                        dragCurrentPanel(dx)
                        return true
                    }
                }
            }
            android.view.MotionEvent.ACTION_UP -> {
                swipeVelocityTracker?.addMovement(ev)
                swipeVelocityTracker?.computeCurrentVelocity(1000)
                val vx = swipeVelocityTracker?.xVelocity ?: 0f
                swipeVelocityTracker?.recycle()
                swipeVelocityTracker = null
                if (swipeActive) {
                    val dx = ev.rawX - swipeDownX
                    swipeActive = false
                    swipeIgnoreGesture = false
                    var switched = false
                    if (kotlin.math.abs(dx) >= dp(40) &&
                        (kotlin.math.abs(dx) >= dp(84) || kotlin.math.abs(vx) >= 250f)
                    ) {
                        val cur = contentTabIndex(bottomNav.selectedItemId)
                        val next = if (dx < 0) (cur + 1).coerceAtMost(2) else (cur - 1).coerceAtLeast(0)
                        if (next != cur) {
                            switched = true
                            bottomNav.selectedItemId = when (next) {
                                1 -> R.id.nav_trends
                                2 -> R.id.nav_discover
                                else -> R.id.nav_now
                            }
                        }
                    }
                    if (!switched) settleCurrentPanel()
                    return true
                }
                swipeIgnoreGesture = false
            }
            android.view.MotionEvent.ACTION_CANCEL -> {
                if (swipeActive) settleCurrentPanel()
                swipeActive = false
                swipeIgnoreGesture = false
                swipeVelocityTracker?.recycle()
                swipeVelocityTracker = null
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun currentContentPanel(): View = when (contentTabIndex(bottomNav.selectedItemId)) {
        1 -> tabTrends
        2 -> tabDiscover
        else -> tabNow
    }

    /** Lets the visible tab follow the finger while swiping (rubber-banded at the first/last tab). */
    private fun dragCurrentPanel(dx: Float) {
        val cur = contentTabIndex(bottomNav.selectedItemId)
        val atEdge = (dx < 0 && cur >= 2) || (dx > 0 && cur <= 0)
        currentContentPanel().translationX = dx * (if (atEdge) 0.15f else 0.4f)
    }

    private fun settleCurrentPanel() {
        currentContentPanel().animate()
            .translationX(0f)
            .setDuration(160L)
            .setInterpolator(androidx.interpolator.view.animation.FastOutSlowInInterpolator())
            .start()
    }

    private fun isPointInHorizontalScrollable(view: View, rawX: Int, rawY: Int): Boolean {
        if (view.visibility != View.VISIBLE) return false
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        if (rawX < loc[0] || rawX > loc[0] + view.width || rawY < loc[1] || rawY > loc[1] + view.height) {
            return false
        }
        if (view is android.widget.HorizontalScrollView &&
            (view.canScrollHorizontally(-1) || view.canScrollHorizontally(1))
        ) {
            return true
        }
        if (view is androidx.recyclerview.widget.RecyclerView &&
            view.layoutManager?.canScrollHorizontally() == true
        ) {
            return true
        }
        if (view is android.view.ViewGroup) {
            for (i in view.childCount - 1 downTo 0) {
                if (isPointInHorizontalScrollable(view.getChildAt(i), rawX, rawY)) return true
            }
        }
        return false
    }

    internal fun transitionToPanel(targetView: View, slideDir: Int = 0) {
        listOf(tabNow, tabTrends, tabDiscover, tabSettings).forEach { v ->
            if (v !== targetView) {
                v.animate().cancel()
                v.translationX = 0f
                v.visibility = View.GONE
            }
        }
        val animatorScale = android.provider.Settings.Global.getFloat(
            contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f
        )
        val transitionScale = android.provider.Settings.Global.getFloat(
            contentResolver, android.provider.Settings.Global.TRANSITION_ANIMATION_SCALE, 1f
        )
        val effectiveScale = minOf(animatorScale, transitionScale)
        if (effectiveScale <= 0f) {
            targetView.alpha = 1f
            targetView.translationX = 0f
            targetView.translationY = 0f
            targetView.visibility = View.VISIBLE
        } else if (targetView.visibility != View.VISIBLE) {
            val crisp = effectiveScale <= 0.5f
            targetView.alpha = 0f
            if (slideDir != 0) {
                targetView.translationX = (slideDir * dp(if (crisp) 14 else 28)).toFloat()
                targetView.translationY = 0f
            } else {
                targetView.translationX = 0f
                targetView.translationY = dp(if (crisp) 4 else 8).toFloat()
            }
            targetView.visibility = View.VISIBLE
            targetView.animate()
                .alpha(1f)
                .translationX(0f)
                .translationY(0f)
                .setDuration(if (crisp) 105L else 175L)
                .setInterpolator(androidx.interpolator.view.animation.FastOutSlowInInterpolator())
                .withLayer()
                .start()
        }
    }

    internal fun openSettingsSubScreen(xmlRes: Int, title: String) {
        supportFragmentManager
            .beginTransaction()
            .replace(R.id.settings, SettingsFragment.newInstance(xmlRes, title))
            .addToBackStack(title)
            .commit()
    }

    internal fun refreshAllSettingsSummaries() {
        (supportFragmentManager.findFragmentById(R.id.settings) as? SettingsFragment)?.refreshDynamicSummaries()
    }

    internal fun openSettingsPane() {
        isSettingsOpen = true
        btnOpenSettings.visibility = View.INVISIBLE
        bottomNav.visibility = View.GONE
        bottomNavPillCard.visibility = View.GONE
        bottomNavDivider.visibility = View.GONE
        refreshAllSettingsSummaries()
        transitionToPanel(tabSettings)
    }

    internal fun closeSettingsPane() {
        while (supportFragmentManager.backStackEntryCount > 0) {
            supportFragmentManager.popBackStackImmediate()
        }
        findViewById<TextView>(R.id.tv_settings_title)?.text = getString(R.string.ui_settings)
        isSettingsOpen = false
        btnOpenSettings.visibility = View.VISIBLE
        bottomNav.visibility = View.VISIBLE
        bottomNavPillCard.visibility = View.VISIBLE
        applyNavigationBarStyle()
        val targetView = when (bottomNav.selectedItemId) {
            R.id.nav_trends -> tabTrends
            R.id.nav_discover -> tabDiscover
            else -> tabNow
        }
        transitionToPanel(targetView)
        if (targetView === tabNow) renderNowLiveHistory()
        else if (targetView === tabTrends) renderTrends()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Tapped the "new version" notification while the app was already open.
        if (intent.getBooleanExtra(BackgroundJobs.EXTRA_SHOW_UPDATE, false)) checkForGitHubUpdates(manual = true)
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
        // Back after midnight: Today's Picks and Today in History belong to yesterday, so rebuild them for the new day.
        if (!isSettingsOpen && bottomNav.selectedItemId == R.id.nav_discover &&
            discoverRenderedDayKey.isNotEmpty() && discoverRenderedDayKey != DailyPicksStore.todayKey()
        ) {
            onDiscoverTabOpened()
        }
    }

    fun launchSpotifyZipPicker() {
        spotifyZipPicker.launch(arrayOf("application/zip", "application/json", "application/octet-stream", "*/*"))
    }

    fun launchAppleMusicPicker() {
        appleMusicPicker.launch(arrayOf("text/csv", "text/comma-separated-values", "application/zip", "*/*"))
    }

    fun launchExportListeningListCsv() {
        exportCsvLauncher.launch("dynamoscrobble_listening_list.csv")
    }

    fun launchExportListeningListJson() {
        exportJsonLauncher.launch("dynamoscrobble_listening_list.json")
    }

    private fun writeListeningListExport(uri: Uri, isJson: Boolean) {
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val items = db.getListeningList()
                    val content = if (isJson) ListeningListExporter.toJson(items) else ListeningListExporter.toCsv(items)
                    val stream = contentResolver.openOutputStream(uri)
                        ?: error("Could not open destination file")
                    stream.use { out ->
                        out.write(content.toByteArray(Charsets.UTF_8))
                        out.flush()
                    }
                    items.size
                }
            }
            if (isFinishing || isDestroyed) return@launch
            val fmt = if (isJson) "JSON" else "CSV"
            res.onSuccess { count ->
                Toast.makeText(this@SettingsActivity, "Exported $count tracks as $fmt", Toast.LENGTH_SHORT).show()
            }.onFailure { err ->
                Toast.makeText(this@SettingsActivity, "Export failed: ${err.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    fun triggerListenBrainzHistorySync() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val lbUser = prefs.getString("verified_username", "").orEmpty().trim()
        val lbToken = getEffectiveLbToken()
        if (lbUser.isBlank()) {
            Toast.makeText(this, getString(R.string.ui_connect_listenbrainz_first), Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, getString(R.string.ui_syncing_listenbrainz), Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val (msg, total) = withContext(Dispatchers.IO) {
                val res = syncManager.syncListenBrainz(lbUser, lbToken, maxPages = 10, fullBackfill = false)
                val win = syncManager.syncRecentWindow(lbUser, lbToken)
                val rec = syncManager.reconcileStep(lbUser, lbToken, maxPages = 25)
                if (!rec.done) BackgroundJobs.scheduleLbSyncNow(this@SettingsActivity)
                SyncSummary.text(res.inserted + win.inserted + rec.inserted, rec) to db.historyCount()
            }
            if (isFinishing || isDestroyed) return@launch
            val summary = "$msg • $total plays cached"
            prefs.edit().putString("last_lb_sync_summary", summary).apply()
            tvTrendsSyncStatus.text = summary
            Toast.makeText(this@SettingsActivity, summary, Toast.LENGTH_LONG).show()
            (supportFragmentManager.findFragmentById(R.id.settings) as? SettingsFragment)?.refreshDynamicSummaries()
            renderNowLiveHistory()
            renderTrends()
        }
    }

    fun triggerLastFmHistorySync() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val lfmKey = SecurePrefs.getSecret(this, "lfm_api_key")
        val lfmUser = prefs.getString("lfm_username", "").orEmpty().trim()
        if (lfmKey.isBlank() || lfmUser.isBlank()) {
            Toast.makeText(this, getString(R.string.ui_connect_lastfm_first), Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, getString(R.string.ui_syncing_lastfm), Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val (msg, total) = withContext(Dispatchers.IO) {
                val res = syncManager.syncLastFmRecent(lastFmClient, lfmKey, lfmUser, maxPages = 10)
                res.message to db.historyCount()
            }
            if (isFinishing || isDestroyed) return@launch
            val summary = "$msg • $total plays cached"
            prefs.edit().putString("last_lfm_sync_summary", summary).apply()
            tvTrendsSyncStatus.text = summary
            Toast.makeText(this@SettingsActivity, summary, Toast.LENGTH_LONG).show()
            (supportFragmentManager.findFragmentById(R.id.settings) as? SettingsFragment)?.refreshDynamicSummaries()
            renderNowLiveHistory()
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
            Toast.makeText(this, getString(R.string.ui_connect_listenbrainz_or_last_f), Toast.LENGTH_SHORT).show()
            return
        }

        bottomNav.selectedItemId = R.id.nav_trends
        tvTrendsSyncStatus.text = getString(R.string.ui_starting_history_sync)
        lifecycleScope.launch {
            val (res, totalCount) = withContext(Dispatchers.IO) {
                var totalIns = 0
                if (lbUser.isNotBlank()) {
                    val lbRes = syncManager.syncListenBrainz(lbUser, lbToken, maxPages = 10, fullBackfill = false) { msg ->
                        runOnUiThread { tvTrendsSyncStatus.text = msg }
                    }
                    totalIns += lbRes.inserted
                    // Listens that arrived on ListenBrainz with past dates (importers, offline scrobblers).
                    totalIns += syncManager.syncRecentWindow(lbUser, lbToken).inserted
                    val rec = syncManager.reconcileStep(lbUser, lbToken, maxPages = 25) { msg ->
                        runOnUiThread { tvTrendsSyncStatus.text = msg }
                    }
                    totalIns += rec.inserted
                    if (!rec.done) BackgroundJobs.scheduleLbSyncNow(this@SettingsActivity)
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
            tvTrendsSyncStatus.text = getString(R.string.ui_synced_new_local_cache_listens, res, totalCount)
            renderTrends()
        }
    }

    internal fun applyNavigationBarStyle() {
        if (!::bottomNavPillCard.isInitialized || !::bottomNav.isInitialized) return
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val style = prefs.getString("nav_bar_style", "solid_pill").orEmpty()
        val frost = prefs.getString("nav_glass_frost", "balanced").orEmpty()
        val showLabels = prefs.getBoolean("nav_show_labels", true)
        val accentBorder = prefs.getBoolean("nav_glass_accent_border", false)
        val accent = currentAccentColor()

        bottomNav.labelVisibilityMode = if (showLabels) {
            com.google.android.material.navigation.NavigationBarView.LABEL_VISIBILITY_LABELED
        } else {
            com.google.android.material.navigation.NavigationBarView.LABEL_VISIBILITY_UNLABELED
        }

        val lp = bottomNavPillCard.layoutParams as android.widget.FrameLayout.LayoutParams
        val navLp = bottomNav.layoutParams
        val scrollBottomPad: Int
        if (style == "classic") {
            lp.width = android.view.ViewGroup.LayoutParams.MATCH_PARENT
            lp.gravity = android.view.Gravity.BOTTOM
            lp.setMargins(0, 0, 0, 0)
            bottomNavPillCard.layoutParams = lp
            navLp.height = dp(if (showLabels) 64 else 52)
            bottomNav.layoutParams = navLp
            bottomNavPillCard.radius = 0f
            bottomNavPillCard.cardElevation = 0f
            bottomNavPillCard.strokeWidth = 0
            bottomNavPillCard.setCardBackgroundColor(getColor(R.color.app_bg))
            bottomNav.background = null
            if (!isSettingsOpen) bottomNavDivider.visibility = View.VISIBLE
            scrollBottomPad = dp(76)
        } else {
            lp.width = dp(244)
            lp.gravity = android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL
            lp.setMargins(0, 0, 0, dp(16))
            bottomNavPillCard.layoutParams = lp
            val fontScale = resources.configuration.fontScale
            navLp.height = if (fontScale > 1.15f) android.view.ViewGroup.LayoutParams.WRAP_CONTENT else dp(if (showLabels) 64 else 50)
            bottomNav.minimumHeight = dp(if (showLabels) 64 else 50)
            bottomNav.layoutParams = navLp
            bottomNavPillCard.radius = dp(32).toFloat()
            bottomNavPillCard.cardElevation = dp(10).toFloat()
            bottomNavPillCard.strokeWidth = dp(1)
            bottomNavDivider.visibility = View.GONE

            val borderColor = if (accentBorder) {
                (0x88 shl 24) or (accent and 0x00FFFFFF)
            } else if (style == "solid_pill") {
                getColor(R.color.app_stroke)
            } else {
                when (frost) {
                    "subtle" -> 0x26FFFFFF.toInt()
                    "frosted" -> 0x4DFFFFFF.toInt()
                    else -> 0x38FFFFFF.toInt()
                }
            }
            bottomNavPillCard.strokeColor = borderColor

            if (style == "solid_pill") {
                bottomNavPillCard.setCardBackgroundColor(getColor(R.color.app_card))
                bottomNav.background = null
            } else {
                bottomNavPillCard.setCardBackgroundColor(android.graphics.Color.TRANSPARENT)
                val (topColor, botColor) = when (frost) {
                    "subtle" -> 0xA622252E.toInt() to 0x99121318.toInt()
                    "frosted" -> 0xE02A2D38.toInt() to 0xD4161820.toInt()
                    else -> 0xC8252832.toInt() to 0xB814161D.toInt()
                }
                val glassDrawable = android.graphics.drawable.GradientDrawable(
                    android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(topColor, botColor),
                ).apply {
                    cornerRadius = dp(28).toFloat()
                }
                bottomNav.background = glassDrawable
            }
            scrollBottomPad = dp(84)
        }
        listOf(tabNow, tabTrends, tabDiscover).forEach { sv ->
            sv.setPadding(sv.paddingLeft, sv.paddingTop, sv.paddingRight, scrollBottomPad)
        }
    }

    internal fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    internal fun getEffectiveLbToken(): String {
        val enc = SecurePrefs.getSecret(this, "lb_token")
        return enc.ifBlank { PreferenceManager.getDefaultSharedPreferences(this).getString("token", "").orEmpty().trim() }
    }

    fun triggerVerifyAndFlush() {
        val intent = Intent(this, ForegroundService::class.java).apply {
            action = ForegroundService.ACTION_FLUSH_AND_VALIDATE
        }
        runCatching { ContextCompat.startForegroundService(this, intent) }
    }


    class SettingsFragment : PreferenceFragmentCompat() {
        private lateinit var documentTreeOpener: ActivityResultLauncher<Uri?>

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            val prefRes = arguments?.getInt(ARG_PREF_RES, R.xml.root_preferences) ?: R.xml.root_preferences
            setPreferencesFromResource(prefRes, rootKey)

            findPreference<Preference>("sub_accounts")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.openSettingsSubScreen(R.xml.prefs_accounts, "Accounts & Destinations")
                true
            }
            findPreference<Preference>("sub_players")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.openSettingsSubScreen(R.xml.prefs_players, "Players & Playback")
                true
            }
            findPreference<Preference>("sub_appearance")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.openSettingsSubScreen(R.xml.prefs_appearance, "Appearance & Navigation")
                true
            }
            findPreference<Preference>("sub_history")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.openSettingsSubScreen(R.xml.prefs_history, "History, Imports & Export")
                true
            }
            findPreference<Preference>("sub_system")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.openSettingsSubScreen(R.xml.prefs_system, "Permissions, Battery & Cache")
                true
            }
            findPreference<Preference>("sub_filters")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.openSettingsSubScreen(R.xml.prefs_filters, "Advanced Track Filters")
                true
            }

            documentTreeOpener =
                registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
                    uri?.let { root ->
                        runCatching {
                            requireContext().contentResolver.takePersistableUriPermission(
                                root, Intent.FLAG_GRANT_READ_URI_PERMISSION
                            )
                            Log.v("SettingsFragment", "Granted tree URI: $root")
                            ServiceStatusStore.log("Granted music folder: $root")
                            Toast.makeText(requireContext(), getString(R.string.ui_music_folder_added), Toast.LENGTH_SHORT).show()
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
                Toast.makeText(requireContext(), getString(R.string.ui_checking_connections_syncing_q), Toast.LENGTH_SHORT).show()
                true
            }
            findPreference<Preference>("appearance_accent_row")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.showAccentThemeSheet()
                true
            }
            findPreference<Preference>("nav_bar_style_row")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.showNavBarStyleSheet()
                true
            }
            findPreference<Preference>("nav_glass_frost_row")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.showGlassFrostSheet()
                true
            }
            findPreference<Preference>("nav_show_labels")?.setOnPreferenceChangeListener { _, _ ->
                view?.post { (activity as? SettingsActivity)?.applyNavigationBarStyle() }
                true
            }
            findPreference<Preference>("nav_glass_accent_border")?.setOnPreferenceChangeListener { _, _ ->
                view?.post { (activity as? SettingsActivity)?.applyNavigationBarStyle() }
                true
            }
            findPreference<Preference>("open_lb_music_services")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.openWebLink("https://listenbrainz.org/settings/music-services/details/")
                true
            }
            findPreference<Preference>("default_streaming_row")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.showDefaultStreamerPicker()
                true
            }
            findPreference<Preference>("default_local_player_row")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.showDefaultLocalPlayerPicker()
                true
            }
            findPreference<Preference>("sync_lb_history")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.triggerListenBrainzHistorySync()
                true
            }
            findPreference<Preference>("sync_lb_backfill")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.runFullBackfillSync(fromSettings = true)
                true
            }
            findPreference<Preference>("sync_lastfm_history")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.triggerLastFmHistorySync()
                true
            }
            findPreference<Preference>("import_spotify_zip")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.launchSpotifyZipPicker()
                true
            }
            findPreference<Preference>("import_apple_zip")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.launchAppleMusicPicker()
                true
            }
            findPreference<Preference>("export_list_csv")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.launchExportListeningListCsv()
                true
            }
            findPreference<Preference>("export_list_json")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.launchExportListeningListJson()
                true
            }
            findPreference<Preference>("auto_wake")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.openNotificationAccessWithDisclosure()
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
            findPreference<Preference>("cache_ceiling_mb")?.setOnPreferenceClickListener {
                val repo = ArtworkRepository.get(requireContext())
                val options = arrayOf("32 MB", "64 MB", "128 MB", "256 MB")
                val values = intArrayOf(32, 64, 128, 256)
                AlertDialog.Builder(requireContext())
                    .setTitle("Cache storage ceiling")
                    .setItems(options) { _, which ->
                        repo.setCacheCeilingMb(values[which])
                        refreshDynamicSummaries()
                    }
                    .show()
                true
            }
            findPreference<Preference>("clear_cache_row")?.setOnPreferenceClickListener {
                val ctx = requireContext()
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { ArtworkRepository.get(ctx).clearAllCache() }
                    refreshDynamicSummaries()
                    Toast.makeText(ctx, "Artwork & metadata cache cleared", Toast.LENGTH_SHORT).show()
                }
                true
            }
            findPreference<Preference>("replay_walkthrough_row")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.launchGuidedWalkthrough(fromSandbox = true)
                true
            }
            findPreference<Preference>("about_row")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.showAboutSheet()
                true
            }
            findPreference<Preference>("credits_row")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.showCreditsSheet()
                true
            }
            findPreference<Preference>("check_updates_row")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.checkForGitHubUpdates(manual = true)
                true
            }
            findPreference<Preference>("how_to_use_row")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.showHowToUseSheet()
                true
            }
            findPreference<Preference>(BackgroundJobs.KEY_OTA_DAILY)?.setOnPreferenceChangeListener { _, newVal ->
                val ctx = requireContext()
                PreferenceManager.getDefaultSharedPreferences(ctx).edit().putBoolean(BackgroundJobs.KEY_OTA_DAILY, newVal as? Boolean ?: true).apply()
                BackgroundJobs.ensureScheduled(ctx)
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
                        .setTitle(getString(R.string.ui_last_recorded_issue))
                        .setMessage(err)
                        .setPositiveButton(getString(R.string.ui_ok), null)
                        .setNeutralButton("Clear") { _, _ ->
                            prefs.edit().remove("error").apply()
                            refreshDynamicSummaries()
                        }
                        .show()
                } else {
                    Toast.makeText(requireContext(), getString(R.string.ui_no_issues_recorded), Toast.LENGTH_SHORT).show()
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
            val title = arguments?.getString(ARG_TITLE) ?: getString(R.string.ui_settings)
            activity?.findViewById<TextView>(R.id.tv_settings_title)?.text = title
            refreshDynamicSummaries()
        }

        companion object {
            private const val ARG_PREF_RES = "pref_res"
            private const val ARG_TITLE = "pref_title"

            fun newInstance(prefRes: Int, title: String): SettingsFragment = SettingsFragment().apply {
                arguments = Bundle().apply {
                    putInt(ARG_PREF_RES, prefRes)
                    putString(ARG_TITLE, title)
                }
            }
        }

        fun refreshDynamicSummaries() {
            val ctx = context ?: return
            val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
            val token = (activity as? SettingsActivity)?.getEffectiveLbToken()
                ?: prefs.getString("token", "").orEmpty().trim()
            val tokenStatus = ServiceStatusStore.state.value.tokenStatus
            val cachedUser = prefs.getString("verified_username", "").orEmpty().trim()

            findPreference<Preference>("connect_token_row")?.summary = when {
                token.isEmpty() -> getString(R.string.ob_lb_row_summary)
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
                if (discogsToken.isNotBlank() && discogsUser.isNotBlank()) "Connected as $discogsUser (tap to update)"
                else if (discogsToken.isNotBlank()) "Token saved"
                else getString(R.string.ob_discogs_row_summary)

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

            val artRepo = ArtworkRepository.get(ctx)
            val ceilingMb = artRepo.getCacheCeilingMb()
            findPreference<Preference>("cache_ceiling_mb")?.summary = "Oldest items are cleared above $ceilingMb MB"
            lifecycleScope.launch {
                val sizeMb = withContext(Dispatchers.IO) {
                    artRepo.getCacheSizeBytes() / (1024.0 * 1024.0)
                }
                if (isAdded) {
                    findPreference<Preference>("clear_cache_row")?.summary =
                        String.format(Locale.US, "Current cache: %.1f MB - tap to purge", sizeMb)
                }
            }
            findPreference<Preference>("check_updates_row")?.summary =
                "Current: v${GitHubOtaUpdater.currentVersionName(ctx)} • Check GitHub Releases"

            val host = activity as? SettingsActivity
            val accentKey = prefs.getString("accent_theme", "amber").orEmpty()
            findPreference<Preference>("appearance_accent_row")?.summary =
                "AMOLED black • ${host?.accentDisplayName(accentKey) ?: "Dynamo Amber"}"
            val navStyle = prefs.getString("nav_bar_style", "solid_pill").orEmpty()
            val glassFrost = prefs.getString("nav_glass_frost", "balanced").orEmpty()
            findPreference<Preference>("nav_bar_style_row")?.summary =
                host?.navBarStyleLabel(navStyle) ?: "Detached Pill (AMOLED)"
            findPreference<Preference>("nav_glass_frost_row")?.apply {
                isEnabled = navStyle == "glass_pill"
                summary = if (navStyle == "glass_pill") {
                    host?.glassFrostLabel(glassFrost) ?: "Balanced"
                } else {
                    "Only applies to Liquid Glass Pill"
                }
            }
            findPreference<Preference>("default_streaming_row")?.summary =
                host?.defaultStreamerLabel() ?: "Always ask"
            findPreference<Preference>("default_local_player_row")?.summary =
                host?.defaultLocalPlayerLabel() ?: "Always ask"
            findPreference<Preference>("sync_lb_history")?.summary =
                prefs.getString("last_lb_sync_summary", null) ?: "Pull recent plays from ListenBrainz into Trends"
            findPreference<Preference>("sync_lb_backfill")?.summary =
                prefs.getString("last_lb_backfill_summary", null) ?: "Pull your entire older archive from ListenBrainz"
            findPreference<Preference>("sync_lastfm_history")?.summary =
                prefs.getString("last_lfm_sync_summary", null) ?: "Pull recent plays from your connected Last.fm account"
            findPreference<Preference>("import_spotify_zip")?.summary =
                prefs.getString("last_spotify_import_summary", null) ?: "Load your Spotify export (ZIP or JSON) into Trends & Discover"
            findPreference<Preference>("import_apple_zip")?.summary =
                prefs.getString("last_apple_import_summary", null) ?: "Load your Apple Music Play Activity CSV or ZIP export"
        }
    }
}
