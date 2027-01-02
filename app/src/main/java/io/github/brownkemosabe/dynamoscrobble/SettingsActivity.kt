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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/** Several plays often arrive together: they are drawn once. */
private const val HISTORY_SETTLE_MS = 400L

private const val STATE_OWNER = "state_owner"

class SettingsActivity : AppCompatActivity() {

    internal lateinit var permissionLauncher: ActivityResultLauncher<Array<String>>
    internal lateinit var spotifyZipPicker: ActivityResultLauncher<Array<String>>
    internal lateinit var appleMusicPicker: ActivityResultLauncher<Array<String>>
    internal lateinit var importHistoryPicker: ActivityResultLauncher<Array<String>>
    internal lateinit var exportCsvLauncher: ActivityResultLauncher<String>
    internal lateinit var exportJsonLauncher: ActivityResultLauncher<String>
    internal lateinit var playlistSaver: ActivityResultLauncher<String>
    internal lateinit var playlistOpener: ActivityResultLauncher<Array<String>>
    internal lateinit var playerPicker: ActivityResultLauncher<Intent>
    internal var onPlayerPicked: ((String) -> Unit)? = null
    internal var pendingPlaylistText: String? = null
    internal var pendingPlaylistLb = ""
    internal var playlistJob: kotlinx.coroutines.Job? = null
    internal var coverJob: kotlinx.coroutines.Job? = null
    internal var playlistCoverJob: kotlinx.coroutines.Job? = null
    internal lateinit var exportJspfLauncher: ActivityResultLauncher<String>
    internal lateinit var backupExportLauncher: ActivityResultLauncher<String>
    internal lateinit var backupImportLauncher: ActivityResultLauncher<Array<String>>

    /** JSPF built and confirmed in the sheet, waiting for the SAF destination. */
    internal var pendingJspfExport: JspfExport? = null
    /** Encrypted backup text built with the passphrase, waiting for the SAF destination. */
    internal var pendingBackupText: String? = null
    /** Settings backup read from disk, waiting for its passphrase. */
    internal var pendingBackupImportText: String? = null
    /** Last completed Trends draw: kept on screen while a refresh computes. */
    internal var lastTrendsRender: TrendsRenderSnapshot? = null
    /** Range (days) the on-screen Trends numbers belong to; a different chip must not show them as its own. */
    internal var lastTrendsRenderRange: Int = Int.MIN_VALUE
    /** Memoised throwbacks: only recomputed when the shuffle seed or the history count changes. */
    internal var cachedThrowbacks: List<DiscoveryPick> = emptyList()
    internal var cachedThrowbacksSeed: Long = Long.MIN_VALUE
    internal var cachedThrowbacksVersion: Long = Long.MIN_VALUE
    internal var cachedThrowbacksDay = 0L
    /** Recently read local play count, so repeated summary refreshes do not re-query the database. */
    internal var lastKnownPlayCount: Long = -1L
    internal var lastKnownPlayCountAt: Long = 0L
    /** A What's New dialog is on screen: never stack a second one. */
    internal var updateNotesShowing: Boolean = false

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
    internal lateinit var topAppBar: View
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
    internal var savedTrends: SavedTrends? = null
    internal var selectedTrendsRangeDays: Int = 7 // 7, 30, 365, -1 (All)

    // Discover Tab Views
    internal lateinit var tvDiscoverStatus: TextView
    internal lateinit var discoverCardsContainer: LinearLayout
    internal var cachedDiscoveryPicks: List<DiscoveryPick> = emptyList()
    internal var selectedDiscoverFilter: String = "All"
    internal var autoEnrichedTrendsOnce: Boolean = false
    internal var renderTrendsJob: kotlinx.coroutines.Job? = null
    internal var nowHistoryJob: kotlinx.coroutines.Job? = null
    /** The plays the Now list is showing, so an unchanged list is not rebuilt. */
    internal var nowShownHearts = 0
    internal var nowShownRuns: List<PlayRun> = emptyList()
    internal val nowOpenRuns = HashSet<String>()
    internal var discoverOpenJob: kotlinx.coroutines.Job? = null
    internal var genreJob: kotlinx.coroutines.Job? = null
    /** What the Last 7 days and All time cards were worked out from, and the work itself. */
    internal var profileStamp: FiguresStamp? = null
    internal var profileRetry: kotlinx.coroutines.Job? = null
    internal var returnsJob: kotlinx.coroutines.Job? = null
    internal var returnsStamp: String = ""
    internal var trendsRestarts: Int = 0
    internal var profileCheckJob: kotlinx.coroutines.Job? = null
    internal var profileJob: kotlinx.coroutines.Job? = null
    /** What each Trends section was last drawn from, by view id, so an unchanged one is left alone. */
    internal val trendsDrawn = HashMap<Int, Any>()
    /** What the Trends figures on screen were worked out from; see [refreshTrendsIfStale]. */
    internal var trendsDrawnStamp: String = ""
    /** Dates chosen with the Dates chip, packed by [TrendsRange]; 0 until some are chosen. */
    internal var customTrendsRange: Int = 0
    private lateinit var exportHistoryLauncher: androidx.activity.result.ActivityResultLauncher<String>
    private lateinit var exportHistoryCsvLauncher: androidx.activity.result.ActivityResultLauncher<String>
    internal var trendsCheckJob: kotlinx.coroutines.Job? = null
    internal var lbCardDrawnAt: Long = 0L
    /** What the online card is still loading, and whether the account answered the last time. */
    internal var lbCardJobs: List<kotlinx.coroutines.Job> = emptyList()
    internal var lbCardFailed = false
    internal var lbPhonePlays: TextView? = null
    internal var renderDiscoverJob: kotlinx.coroutines.Job? = null
    /** True while a Discover refresh runs: the Refresh button is disabled and a second tap does nothing. */
    internal var discoverRefreshing: Boolean = false
    /** When the picks on screen were generated (ms). 0 = unknown. */
    internal var discoverPicksAt: Long = 0L
    /** When a refresh last started, success or not. The new-plays trigger waits 15 minutes after it, so a failing network cannot cause a refresh on every tab open. */
    internal var discoverLastAttemptAt: Long = 0L
    /**
     * Focus view (Find Similar / tag explore): its own list, so the main picks in [cachedDiscoveryPicks] are never overwritten.
     * Empty = the normal Discover feed. Leaving the focus view (Back button, system Back, a filter chip, Refresh) only clears this.
     */
    internal var discoverFocusPicks: List<DiscoveryPick> = emptyList()
    internal val discoverCustomPicks: Boolean get() = discoverFocusPicks.isNotEmpty()
    /** Names the focused view (Find Similar / explore) so the header says what you are looking at. */
    internal var discoverFocusLabel: String = ""
    /** Genre slug source for the user-tapped Bandcamp discover button in a focus view. */
    internal var discoverFocusBandcampGenre: String = ""
    internal var discoverFocusJob: kotlinx.coroutines.Job? = null
    /** What the Discover list was last built from; an unchanged signature means a tab switch needs no rebuild. */
    internal var lastDiscoverSig: Int = 0
    internal var lastRadioChoices: List<RadioChoice> = emptyList()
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
        outState.putString(STATE_OWNER, javaClass.name)
        if (::bottomNav.isInitialized) outState.putInt("selected_tab", bottomNav.selectedItemId)
        outState.putBoolean("settings_open", isSettingsOpen)
        outState.putInt("trends_range", selectedTrendsRangeDays)
        outState.putInt("trends_custom", customTrendsRange)
    }

    override fun onCreate(restored: Bundle?) {
        // State saved by a build with other class names cannot be restored; starting fresh beats crashing after an update.
        val savedInstanceState = restored?.takeIf { it.getString(STATE_OWNER) == javaClass.name }
        androidx.appcompat.app.AppCompatDelegate.setDefaultNightMode(androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_YES)
        val accentKey = PreferenceManager.getDefaultSharedPreferences(this).getString("accent_theme", "amber").orEmpty()
        setTheme(R.style.Theme_DynamoScrobble)
        theme.applyStyle(accentOverlayStyleFor(accentKey), true)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.settings_activity)

        db = DynamoDbHelper.get(this)
        savedInstanceState?.let {
            selectedTrendsRangeDays = it.getInt("trends_range", selectedTrendsRangeDays)
            customTrendsRange = it.getInt("trends_custom", 0)
            if (customTrendsRange != 0) findViewById<com.google.android.material.chip.Chip>(R.id.chip_custom).text = TrendsRange.label(customTrendsRange)
        }
        tagEngine = TagEnrichmentEngine(this, db, discogsClient)
        syncManager = HistorySyncManager(this, db)
        discoveryEngine = DiscoveryEngine(this, db, discogsClient, tagEngine)

        val root = findViewById<View>(R.id.root_container)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        bindViews()
        maybeShowStartupState()

        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isSettingsOpen) {
                    if (supportFragmentManager.backStackEntryCount > 0) {
                        supportFragmentManager.popBackStack()
                    } else {
                        closeSettingsPane()
                    }
                } else if (bottomNav.selectedItemId == R.id.nav_discover && discoverCustomPicks) {
                    exitDiscoverFocus()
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

        importHistoryPicker =
            registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null) {
                    runHistoryImport(uri)
                }
            }

        exportCsvLauncher =
            registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
                if (uri != null) writeListeningListExport(uri, isJson = false)
            }

        playlistSaver = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri -> if (uri != null) writePlaylistFile(uri) }
        playlistOpener = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) openPlaylistFile(uri) }
        playerPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
            val pkg = r.data?.component?.packageName
            if (r.resultCode == RESULT_OK && pkg != null) onPlayerPicked?.invoke(pkg)
            onPlayerPicked = null
        }
        exportJsonLauncher =
            registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
                if (uri != null) writeListeningListExport(uri, isJson = true)
            }

        exportJspfLauncher =
            registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
                if (uri != null) writeJspfExport(uri)
            }

        exportHistoryLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri -> if (uri != null) writeHistoryExport(uri, csv = false) }
        exportHistoryCsvLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri -> if (uri != null) writeHistoryExport(uri, csv = true) }

        backupExportLauncher =
            registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
                if (uri != null) writeBackupExport(uri)
            }

        backupImportLauncher =
            registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null) readBackupForImport(uri)
            }

        requestNeededPermissions()
        startScrobblerServiceIfNeeded()
        launchGuidedWalkthroughIfFirstRun()
        maybeShowPostUpdateNotes()
        BackgroundJobs.ensureScheduled(this)
        if (intent?.getBooleanExtra(BackgroundJobs.EXTRA_SHOW_UPDATE, false) == true) {
            intent.removeExtra(BackgroundJobs.EXTRA_SHOW_UPDATE)
            checkForGitHubUpdates(manual = true)
        } else {
            checkForGitHubUpdates(manual = false)
        }
        // The last known pages, read while the first one is being drawn, so that no tab opens blank.
        lifecycleScope.launch {
            launch { withContext(Dispatchers.IO) { SavedTrends.decode(runCatching { db.getAppState(SavedTrends.KEY) }.getOrNull()) }?.let { if (lastTrendsRender == null) savedTrends = it } }
            loadDiscoverPicksIfNeeded()
            // Drawn now, while the listener looks at the first tab. Yesterday's anniversaries are left for the refresh to replace.
            if (cachedDiscoveryPicks.isNotEmpty() && discoverCardsContainer.childCount == 0 && renderDiscoverJob?.isActive != true) {
                if (!PickText.sameDay(discoverPicksAt, System.currentTimeMillis())) cachedDiscoveryPicks = cachedDiscoveryPicks.filter { it.lane != "Today History" }
                renderDiscoverCards()
            }
        }
        if (savedInstanceState == null) openShortcut(intent)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                ServiceStatusStore.state.collect { s ->
                    renderStatus(s)
                    if (s.lastScrobbleSummary != lastObservedScrobbleSummary) {
                        lastObservedScrobbleSummary = s.lastScrobbleSummary
                        renderNowLiveHistory()
                        refreshTrendsIfStale()
                    }
                }
            }
        }

        // Every figure on screen follows the history itself, whatever changed it, and the phone's calendar.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                val clock = object : android.content.BroadcastReceiver() {
                    override fun onReceive(c: android.content.Context?, i: Intent?) = figuresOutOfDate()
                }
                val turns = android.content.IntentFilter().apply { addAction(Intent.ACTION_DATE_CHANGED); addAction(Intent.ACTION_TIMEZONE_CHANGED); addAction(Intent.ACTION_TIME_CHANGED) }
                ContextCompat.registerReceiver(this@SettingsActivity, clock, turns, ContextCompat.RECEIVER_NOT_EXPORTED)
                try {
                    db.historyVersion.collectLatest { delay(HISTORY_SETTLE_MS); figuresOutOfDate() }
                } finally {
                    unregisterReceiver(clock)
                }
            }
        }

        // Read the saved Discover picks once the first screen has settled, so the tab opens with them ready.
        lifecycleScope.launch {
            delay(600L)
            withContext(Dispatchers.IO) { DiscoveryEngine.getInstalledStreamers(applicationContext) }
        }

        // Real-time ListenBrainz + local feed ticker while app is active
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                var tick = 0
                launch { delay(400L); prepareEverything() }
                while (true) {
                    // Now and Trends show plays as they arrive. Discover only needs them for its next refresh.
                    if (tabNow.visibility == View.VISIBLE || tabTrends.visibility == View.VISIBLE || tick % 8 == 0) {
                        syncNowLive(showToast = false)
                    }
                    if (tabDiscover.visibility == View.VISIBLE && tick % 4 == 0) refreshRadios()
                    tick++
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
        topAppBar = findViewById(R.id.top_app_bar)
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
        findViewById<View>(R.id.now_session_info_area).setOnClickListener { showActivityLogSheet() }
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
        renderNowLiveHistory()
        pillAccount.setOnClickListener { openListenBrainzAccount() }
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
            val chosen = checkedIds.firstOrNull()
            if (chosen == R.id.chip_custom) {
                if (customTrendsRange != 0) { selectedTrendsRangeDays = customTrendsRange; renderTrends() }
                return@setOnCheckedStateChangeListener
            }
            selectedTrendsRangeDays = when (chosen) {
                R.id.chip_7d -> 7
                R.id.chip_30d -> 30
                R.id.chip_1y -> 365
                else -> -1
            }
            renderTrends()
        }
        findViewById<View>(R.id.chip_custom).setOnClickListener { pickTrendsDates() }
        @Suppress("UNCHECKED_CAST")
        (supportFragmentManager.findFragmentByTag("trends_dates") as? com.google.android.material.datepicker.MaterialDatePicker<androidx.core.util.Pair<Long, Long>>)?.let { bindTrendsPicker(it) }
        findViewById<View>(R.id.btn_trends_playlist).setOnClickListener { playlistFromTrends() }

        // Discover controls (mode chip + single Refresh action)
        findViewById<MaterialButton>(R.id.btn_discover_refresh).setOnClickListener {
            if (discoverCustomPicks) exitDiscoverFocus(render = !discoverRefreshing)
            refreshDiscoverPicks(forceNetwork = true)
        }
        findViewById<ChipGroup>(R.id.chip_group_discover).setOnCheckedStateChangeListener { _, checkedIds ->
            if (suppressDiscoverChipListener) return@setOnCheckedStateChangeListener
            // Any chip leaves the focus view: a filter never has to show "Nothing here yet" because of a Find Similar.
            discoverFocusJob?.cancel()
            discoverFocusPicks = emptyList(); discoverFocusLabel = ""; discoverFocusBandcampGenre = ""; lastRenderedDiscoverFilter = ""
            selectedDiscoverFilter = when (checkedIds.firstOrNull()) {
                R.id.chip_disc_list -> "Listening List"
                R.id.chip_disc_loved -> "Loved"
                R.id.chip_disc_shelf -> "Shelf"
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
            ArtworkRepository.get(this).warmConnections()
            val prevIdx = contentTabIndex(lastContentTabId)
            val nextIdx = contentTabIndex(item.itemId)
            val slideDir = if (isSettingsOpen) 0 else (nextIdx - prevIdx).coerceIn(-1, 1)
            lastContentTabId = item.itemId
            if (prevIdx != nextIdx && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) DesignMotion.tick(bottomNav)
            isSettingsOpen = false
            topAppBar.visibility = View.VISIBLE
            btnOpenSettings.visibility = View.VISIBLE
            bottomNav.visibility = View.VISIBLE
            bottomNavPillCard.visibility = View.VISIBLE
            bottomNavDivider.visibility = if (PreferenceManager.getDefaultSharedPreferences(this).getString("nav_bar_style", "classic") == "classic") View.VISIBLE else View.GONE
            val targetView = when (item.itemId) {
                R.id.nav_trends -> tabTrends
                R.id.nav_discover -> tabDiscover
                else -> tabNow
            }
            findViewById<TextView>(R.id.tv_top_title).text = item.title
            transitionToPanel(targetView, slideDir)
            when (item.itemId) {
                R.id.nav_now -> renderNowLiveHistory()
                R.id.nav_trends -> renderTrends()
                R.id.nav_discover -> onDiscoverTabOpened()
            }
            bottomNav.post { applyNavSpacing() }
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

    /**
     * Moves between the tabs and Settings. The old panel leaves quickly while the new one settles in from the side it lives on,
     * so there is never an empty frame between them. Safe to interrupt at any point.
     */
    internal fun transitionToPanel(targetView: View, slideDir: Int = 0) {
        val animate = DesignMotion.animationsEnabled(this)
        val leaving = panels().firstOrNull { it !== targetView && it.visibility == View.VISIBLE }
        val interrupted = targetView.visibility == View.VISIBLE
        for (v in panels()) {
            v.animate().cancel()
            if (v !== targetView && (v !== leaving || !animate)) hidePanel(v)
        }
        if (!animate) { targetView.alpha = 1f; targetView.translationX = 0f; targetView.translationY = 0f; targetView.visibility = View.VISIBLE; return }
        leaving?.animate()?.alpha(0f)?.translationX((-slideDir * dp(20)).toFloat())?.setStartDelay(0L)?.setDuration(90L)
            ?.setInterpolator(androidx.interpolator.view.animation.FastOutLinearInInterpolator())?.withLayer()?.withEndAction { hidePanel(leaving) }?.start()
        if (!interrupted) {
            targetView.alpha = 0f
            targetView.translationX = (slideDir * dp(28)).toFloat()
            targetView.translationY = if (slideDir == 0) dp(8).toFloat() else 0f
            targetView.visibility = View.VISIBLE
        }
        targetView.animate().alpha(1f).translationX(0f).translationY(0f)
            .setStartDelay(if (leaving != null && !interrupted) 45L else 0L).setDuration(210L)
            .setInterpolator(android.view.animation.PathInterpolator(0.05f, 0.7f, 0.1f, 1f)).withLayer().withEndAction(null).start()
    }

    private fun panels() = listOf(tabNow, tabTrends, tabDiscover, tabSettings)

    private fun hidePanel(v: View) { v.visibility = View.GONE; v.alpha = 1f; v.translationX = 0f; v.translationY = 0f }

    internal fun openSettingsSubScreen(xmlRes: Int, title: String) {
        supportFragmentManager
            .beginTransaction()
            .setCustomAnimations(R.animator.pane_enter, R.animator.pane_exit, R.animator.pane_pop_enter, R.animator.pane_pop_exit)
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
        // One header at a time: the settings pane carries its own back arrow and title.
        topAppBar.visibility = View.GONE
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
        topAppBar.visibility = View.VISIBLE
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
        openShortcut(intent)
    }

    /** Home-screen shortcuts (long press on the icon). Anything unknown is ignored. */
    private fun openShortcut(intent: Intent?) {
        when (intent?.action) {
            "$packageName.OPEN_DISCOVER" -> bottomNav.selectedItemId = R.id.nav_discover
            "$packageName.OPEN_LIST" -> {
                bottomNav.selectedItemId = R.id.nav_discover
                findViewById<ChipGroup>(R.id.chip_group_discover).check(R.id.chip_disc_list)
            }
            "$packageName.OPEN_HISTORY" -> startActivity(Intent(this, HistoryActivity::class.java))
        }
    }

    /** Calendar for a Trends range of the listener's own choosing. Cancelling goes back to the range that was on. */
    private fun pickTrendsDates() {
        if (!SheetGate.pass()) return
        val utc = java.time.ZoneOffset.UTC
        fun ms(d: java.time.LocalDate) = d.atStartOfDay(utc).toInstant().toEpochMilli()
        val builder = com.google.android.material.datepicker.MaterialDatePicker.Builder.dateRangePicker()
            .setTitleText(R.string.trends_custom_title)
            .setCalendarConstraints(com.google.android.material.datepicker.CalendarConstraints.Builder()
                .setValidator(com.google.android.material.datepicker.DateValidatorPointBackward.before(ms(java.time.LocalDate.now()) + 1L)).build())
        if (customTrendsRange != 0) {
            val (a, b) = TrendsRange.days(customTrendsRange)
            builder.setSelection(androidx.core.util.Pair(ms(a), ms(b)))
        }
        val picker = builder.build()
        bindTrendsPicker(picker)
        picker.show(supportFragmentManager, "trends_dates")
    }

    /** Also called for a calendar that Android restored after a rotation, which has lost its listeners. */
    private fun bindTrendsPicker(picker: com.google.android.material.datepicker.MaterialDatePicker<androidx.core.util.Pair<Long, Long>>) {
        val utc = java.time.ZoneOffset.UTC
        picker.addOnPositiveButtonClickListener { sel ->
            fun day(v: Long) = java.time.Instant.ofEpochMilli(v).atZone(utc).toLocalDate()
            customTrendsRange = TrendsRange.custom(day(sel.first), day(sel.second))
            findViewById<com.google.android.material.chip.Chip>(R.id.chip_custom).text = TrendsRange.label(customTrendsRange)
            selectedTrendsRangeDays = customTrendsRange
            renderTrends()
        }
        picker.addOnDismissListener {
            if (customTrendsRange == 0) findViewById<ChipGroup>(R.id.chip_group_range).check(when (selectedTrendsRangeDays) {
                7 -> R.id.chip_7d; 30 -> R.id.chip_30d; 365 -> R.id.chip_1y; else -> R.id.chip_all
            })
        }
    }

    fun launchExportHistory() {
        showChoice(getString(R.string.export_history_title), listOf(getString(R.string.export_history_json), getString(R.string.export_history_csv)), -1) { which ->
            val name = "dynamoscrobble_history_${java.time.LocalDate.now()}"
            if (which == 0) exportHistoryLauncher.launch("$name.jsonl") else exportHistoryCsvLauncher.launch("$name.csv")
        }
    }

    private fun writeHistoryExport(uri: Uri, csv: Boolean) {
        Toast.makeText(this, R.string.export_history_running, Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val stream = contentResolver.openOutputStream(uri) ?: error("Could not open the file")
                    stream.bufferedWriter(Charsets.UTF_8).use { w -> db.withHistorySince(0L) { rows -> HistoryExport.write(rows, w, csv) } }
                }
            }
            if (isFinishing || isDestroyed) return@launch
            Toast.makeText(this@SettingsActivity, res.fold(
                { getString(R.string.export_history_done, formatPlayCount(it)) }, { getString(R.string.export_history_failed, it.message ?: it.javaClass.simpleName) }), Toast.LENGTH_LONG).show()
        }
    }

    override fun onResume() {
        super.onResume()
        val autoWakeEnabled = PlaybackNotificationListener.isEnabled(this)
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

    /**
     * One What's New pop-up after an upgrade. A fresh install writes the marker when onboarding is
     * dismissed, so it sees nothing; a missing or corrupt marker on an existing install counts as an
     * upgrade. The marker is written only when the dialog is dismissed, so an interrupted launch retries.
     */
    internal fun maybeShowPostUpdateNotes() {
        if (updateNotesShowing) return
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val onboardingComplete = prefs.getBoolean("walkthrough_done_v1", false) &&
            prefs.getBoolean("privacy_accepted_v1", false)
        if (!onboardingComplete) return
        val marker = prefs.getString(UpdateNotesPolicy.KEY_LAST_SEEN_VERSION, null)
        if (UpdateNotesPolicy.decide(marker, AppMeta.VERSION_NAME) != UpdateNotesAction.SHOW) return
        findViewById<View>(R.id.root_container)?.post {
            if (!isFinishing && !isDestroyed) showUpdateNotesDialog(writeMarkerOnDismiss = true)
        }
    }

    fun launchSpotifyZipPicker() {
        spotifyZipPicker.launch(arrayOf("application/zip", "application/json", "application/octet-stream", "*/*"))
    }

    fun launchImportHistoryPicker() {
        importHistoryPicker.launch(arrayOf("application/json", "text/csv", "text/comma-separated-values", "text/plain", "application/octet-stream", "*/*"))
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

    // ---- Listening List as a ListenBrainz playlist (JSPF) ------------------------------------

    private fun datedSuffix(): String =
        java.text.SimpleDateFormat("d MMM yyyy", Locale.UK).format(java.util.Date())

    fun launchExportListeningListJspf() {
        lifecycleScope.launch {
            val prefs = PreferenceManager.getDefaultSharedPreferences(this@SettingsActivity)
            val creator = prefs.getString("verified_username", "").orEmpty().trim()
                .ifBlank { getString(R.string.jspf_creator_fallback) }
            val items = withContext(Dispatchers.IO) { db.getListeningList() }
            if (items.isEmpty()) {
                Toast.makeText(this@SettingsActivity, getString(R.string.jspf_list_empty), Toast.LENGTH_SHORT).show()
                return@launch
            }
            val export = withContext(Dispatchers.IO) {
                val built = ListeningListExporter.toJspf(items, creator, java.time.Instant.now())
                // The playlist carries the export date, matching the file name.
                runCatching {
                    val root = org.json.JSONObject(built.json)
                    root.getJSONObject("playlist")
                        .put("title", getString(R.string.jspf_playlist_title, datedSuffix()))
                    JspfExport(root.toString(2), built.included, built.omitted)
                }.getOrDefault(built)
            }
            if (isFinishing || isDestroyed) return@launch
            if (export.included == 0) {
                AlertDialog.Builder(this@SettingsActivity)
                    .setTitle(getString(R.string.jspf_none_title))
                    .setMessage(getString(R.string.jspf_none_body, export.omitted))
                    .setPositiveButton(getString(R.string.ui_ok), null)
                    .show()
                return@launch
            }
            showJspfExportConfirmation(export) {
                pendingJspfExport = export
                exportJspfLauncher.launch("DynamoScrobble Listening List - ${datedSuffix()}.jspf")
            }
        }
    }

    private fun writeJspfExport(uri: Uri) {
        val export = pendingJspfExport
        pendingJspfExport = null
        if (export == null) return
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val stream = contentResolver.openOutputStream(uri)
                        ?: error("Could not open destination file")
                    stream.use { out ->
                        out.write(export.json.toByteArray(Charsets.UTF_8))
                        out.flush()
                    }
                }
            }
            if (isFinishing || isDestroyed) return@launch
            res.onSuccess {
                PreferenceManager.getDefaultSharedPreferences(this@SettingsActivity)
                    .edit().putString("last_jspf_export_summary", getString(R.string.jspf_exported_summary, export.included, export.omitted)).apply()
                Toast.makeText(
                    this@SettingsActivity,
                    getString(R.string.jspf_exported_toast, export.included, export.omitted),
                    Toast.LENGTH_LONG,
                ).show()
                (supportFragmentManager.findFragmentById(R.id.settings) as? SettingsFragment)?.refreshDynamicSummaries()
            }.onFailure {
                Toast.makeText(this@SettingsActivity, getString(R.string.export_failed_generic), Toast.LENGTH_LONG).show()
            }
        }
    }

    // ---- Encrypted settings and account-key backup ------------------------------------------

    private fun backupFileName(): String = "DynamoScrobble backup - ${datedSuffix()}.dsbk"

    fun launchBackupExport() {
        lifecycleScope.launch {
            val keyCount = withContext(Dispatchers.IO) {
                listOf("lb_token", "discogs_token", "lfm_api_key", "lfm_api_secret", "lfm_session_key")
                    .count { SecurePrefs.getSecret(this@SettingsActivity, it).isNotBlank() }
            }
            showBackupExportSheet(keyCount) { passphrase -> startBackupExport(passphrase) }
        }
    }

    private fun startBackupExport(passphrase: String) {
        lifecycleScope.launch {
            val chars = passphrase.toCharArray()
            val res = withContext(Dispatchers.IO) {
                runCatching { SettingsBackupManager.export(this@SettingsActivity, chars) }
            }
            chars.fill('\u0000')
            if (isFinishing || isDestroyed) return@launch
            res.onSuccess { text ->
                pendingBackupText = text
                backupExportLauncher.launch(backupFileName())
            }.onFailure {
                AlertDialog.Builder(this@SettingsActivity)
                    .setTitle(getString(R.string.backup_failed_title))
                    .setMessage(getString(R.string.backup_failed_generic))
                    .setPositiveButton(getString(R.string.ui_ok), null)
                    .show()
            }
        }
    }

    private fun writeBackupExport(uri: Uri) {
        val text = pendingBackupText
        pendingBackupText = null
        if (text == null) return
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val stream = contentResolver.openOutputStream(uri)
                        ?: error("Could not open destination file")
                    stream.use { out ->
                        out.write(text.toByteArray(Charsets.UTF_8))
                        out.flush()
                    }
                }
            }
            if (isFinishing || isDestroyed) return@launch
            res.onSuccess {
                Toast.makeText(this@SettingsActivity, getString(R.string.backup_exported), Toast.LENGTH_LONG).show()
            }.onFailure {
                Toast.makeText(this@SettingsActivity, getString(R.string.backup_failed_generic), Toast.LENGTH_LONG).show()
            }
        }
    }

    fun launchBackupImport() {
        backupImportLauncher.launch(arrayOf("application/octet-stream", "application/json", "*/*"))
    }

    private fun readBackupForImport(uri: Uri) {
        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
                }.getOrDefault("")
            }
            if (isFinishing || isDestroyed) return@launch
            if (text.isBlank()) {
                Toast.makeText(this@SettingsActivity, getString(R.string.backup_failed_generic), Toast.LENGTH_LONG).show()
                return@launch
            }
            pendingBackupImportText = text
            showBackupImportPassphraseSheet { passphrase -> startBackupInspect(passphrase) }
        }
    }

    private fun startBackupInspect(passphrase: String) {
        val text = pendingBackupImportText ?: return
        lifecycleScope.launch {
            val chars = passphrase.toCharArray()
            val preview = withContext(Dispatchers.IO) {
                runCatching { SettingsBackupManager.inspect(this@SettingsActivity, text, chars) }.getOrNull()
            }
            chars.fill('\u0000')
            if (isFinishing || isDestroyed) return@launch
            if (preview == null || !preview.ok) {
                pendingBackupImportText = null
                AlertDialog.Builder(this@SettingsActivity)
                    .setTitle(getString(R.string.backup_not_restored_title))
                    .setMessage(getString(R.string.backup_not_restored_body))
                    .setPositiveButton(getString(R.string.ui_ok), null)
                    .show()
                return@launch
            }
            if (preview.blockers.isNotEmpty()) {
                pendingBackupImportText = null
                AlertDialog.Builder(this@SettingsActivity)
                    .setTitle(getString(R.string.backup_not_restored_title))
                    .setMessage(getString(R.string.backup_blocked_queue))
                    .setPositiveButton(getString(R.string.ui_ok), null)
                    .show()
                return@launch
            }
            showBackupImportConfirmation(preview)
        }
    }

    private fun showBackupImportConfirmation(preview: BackupPreview) {
        val counts = getString(R.string.backup_confirm_counts, preview.settingCount, preview.credentialNames.size)
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.backup_confirm_title))
            .setMessage(getString(R.string.backup_confirm_body) + "\n\n" + counts)
            .setPositiveButton(getString(R.string.backup_restore_action)) { _, _ -> applyBackupImport(preview) }
            .setNegativeButton(getString(R.string.ui_cancel), null)
            .show()
    }

    private fun applyBackupImport(preview: BackupPreview) {
        pendingBackupImportText = null
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { SettingsBackupManager.apply(this@SettingsActivity, preview) }
            if (isFinishing || isDestroyed) return@launch
            result.onSuccess {
                Toast.makeText(this@SettingsActivity, getString(R.string.backup_restored), Toast.LENGTH_LONG).show()
                // Settings and keys changed under the running UI: rebuild it and reschedule the background work.
                BackgroundJobs.ensureScheduled(this@SettingsActivity)
                LocalPlayers.load(this@SettingsActivity) // restored players count at once
                recreate()
            }.onFailure {
                AlertDialog.Builder(this@SettingsActivity)
                    .setTitle(getString(R.string.backup_not_restored_title))
                    .setMessage(getString(R.string.backup_not_restored_body))
                    .setPositiveButton(getString(R.string.ui_ok), null)
                    .show()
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
            // Only the result text is stored; the live count is appended when it is shown.
            val display = summaryWithLiveCount(msg, total)
            prefs.edit().putString("last_lb_sync_summary", msg).apply()
            tvTrendsSyncStatus.text = display
            Toast.makeText(this@SettingsActivity, display, Toast.LENGTH_LONG).show()
            (supportFragmentManager.findFragmentById(R.id.settings) as? SettingsFragment)?.refreshDynamicSummaries()
            renderNowLiveHistory()
            renderTrends()
        }
    }

    fun triggerHistorySync() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val lbUser = prefs.getString("verified_username", "").orEmpty().trim()
        val lbToken = getEffectiveLbToken()

        if (trendsSyncJob?.isActive == true) return // one at a time; the status line says it is working
        if (bottomNav.selectedItemId != R.id.nav_trends) bottomNav.selectedItemId = R.id.nav_trends
        tvTrendsSyncStatus.text = getString(R.string.ui_starting_history_sync)
        val button = findViewById<MaterialButton>(R.id.btn_trends_sync)
        button.isEnabled = false
        button.setText(R.string.trends_syncing)
        trendsSyncJob = lifecycleScope.launch {
            // First everything this phone can count by itself; that waits for no network.
            forgetTrendsFigures()
            renderTrends()
            var reached = lbUser.isNotBlank()
            var added = 0
            if (reached) withContext(Dispatchers.IO) {
                fun say(msg: String) = runOnUiThread { tvTrendsSyncStatus.text = msg }
                runCatching {
                    // A network error is told in words, not thrown.
                    val new = syncManager.syncListenBrainz(lbUser, lbToken, maxPages = 10, fullBackfill = false) { say(it) }
                    added += new.inserted
                    reached = new.message.startsWith("Synced")
                    if (!reached) return@runCatching
                    // Listens that arrived on ListenBrainz with past dates (importers, offline scrobblers).
                    val recent = syncManager.syncRecentWindow(lbUser, lbToken)
                    added += recent.inserted
                    if (recent.message.startsWith("ListenBrainz did not")) reached = false
                    // Old plays are compared a little here; the background job goes on from there, so the button is not held for minutes.
                    val rec = syncManager.reconcileStep(lbUser, lbToken, maxPages = 3) { say(it) }
                    added += rec.inserted
                    if (!rec.done) BackgroundJobs.scheduleLbSyncNow(this@SettingsActivity)
                }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it; reached = false }
            }
            renderTrends()
            // Done means every part is drawn, not only the first.
            do {
                val parts = listOfNotNull(renderTrendsJob, returnsJob, profileJob) + lbCardJobs
                parts.forEach { it.join() }
            } while ((listOfNotNull(renderTrendsJob, returnsJob, profileJob) + lbCardJobs).any { it.isActive })
            if (lbCardFailed) reached = false
            val time = java.text.SimpleDateFormat("HH:mm", Locale.US).format(java.util.Date())
            Toast.makeText(this@SettingsActivity, when {
                lbUser.isBlank() -> getString(R.string.trends_refreshed_phone, time)
                reached -> getString(R.string.trends_refreshed, time, formatPlayCount(added))
                else -> getString(R.string.trends_refreshed_offline, time)
            }, Toast.LENGTH_SHORT).show()
            if (reached) learnGenresAfterSync()
        }.also { job -> job.invokeOnCompletion { button.post { button.isEnabled = true; button.setText(R.string.trends_sync_label) } } }
    }

    /** Genres of much-played artists that are not known yet. One lookup a second, so it follows quietly and redraws only when it learned any. */
    private fun learnGenresAfterSync() = lifecycleScope.launch {
        val learned = withContext(Dispatchers.IO) {
            runCatching {
                fun top(since: Long, n: Int) = db.queryMusicSince(since, limit = 3_000).groupBy { it.normArtist }.entries.sortedByDescending { it.value.size }.take(n).map { it.value.first().artist }
                tagEngine.enrichTopArtists(artists = (top(System.currentTimeMillis() / 1000L - 30L * 86_400L, 20) + top(0L, 15)).distinct().take(30), maxToFetch = 30)
            }.getOrDefault(0)
        }
        if (learned > 0) { trendsCache.clear(); if (tabTrends.visibility == View.VISIBLE) renderTrends() }
    }

    private var trendsSyncJob: kotlinx.coroutines.Job? = null

    private fun figuresOutOfDate() {
        if (isSettingsOpen || isFinishing || isDestroyed) return
        if (tabNow.visibility == View.VISIBLE) renderNowLiveHistory()
        refreshTrendsIfStale()
    }

    internal fun applyNavigationBarStyle() {
        if (!::bottomNavPillCard.isInitialized || !::bottomNav.isInitialized) return
        findViewById<TextView>(R.id.tv_top_title).text = bottomNav.menu.findItem(bottomNav.selectedItemId)?.title
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val style = prefs.getString("nav_bar_style", "classic").orEmpty()
        val frost = prefs.getString("nav_glass_frost", "balanced").orEmpty()
        val showLabels = prefs.getBoolean("nav_show_labels", true)
        val accentBorder = prefs.getBoolean("nav_glass_accent_border", false)
        val accent = currentAccentColor()

        bottomNav.labelVisibilityMode = if (showLabels) {
            com.google.android.material.navigation.NavigationBarView.LABEL_VISIBILITY_LABELED
        } else {
            com.google.android.material.navigation.NavigationBarView.LABEL_VISIBILITY_UNLABELED
        }

        // The chosen tab is told by its coloured icon and bold name alone. Clear, not switched off, so the spacing stays the same.
        bottomNav.itemActiveIndicatorColor = android.content.res.ColorStateList.valueOf(android.graphics.Color.TRANSPARENT)
        // Icon and name together stand in the middle of the bar. The clear space round the icon is taller than the letters' own, so equal
        // paddings would set the pair too low; 4dp top / 14dp bottom centres icon+label vertically inside the 64dp bar.
        bottomNav.itemPaddingTop = dp(if (showLabels) 4 else 9)
        bottomNav.itemPaddingBottom = dp(if (showLabels) 14 else 9)

        val lp = bottomNavPillCard.layoutParams as android.widget.FrameLayout.LayoutParams
        val navLp = bottomNav.layoutParams
        val scrollBottomPad: Int
        if (style == "classic") {
            lp.width = android.view.ViewGroup.LayoutParams.MATCH_PARENT
            lp.gravity = android.view.Gravity.BOTTOM
            lp.setMargins(0, 0, 0, 0)
            bottomNavPillCard.layoutParams = lp
            bottomNav.setPaddingRelative(dp(8), 0, dp(8), 0)
            navLp.height = dp(if (showLabels) 64 else 52)
            bottomNav.layoutParams = navLp
            bottomNavDivider.layoutParams = (bottomNavDivider.layoutParams as android.widget.FrameLayout.LayoutParams).apply { bottomMargin = navLp.height }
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
            // Option 2: equal icon centres with symmetric 8dp side padding on both AMOLED and Glass pills (approved on device).
            bottomNav.setPaddingRelative(dp(8), 0, dp(8), 0)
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
                    // Solid: even at 98% a white title could be read through the pill. The sheen is in the two colours.
                    "subtle" -> 0xFF22252E.toInt() to 0xFF121318.toInt()
                    "frosted" -> 0xFF2A2D38.toInt() to 0xFF161820.toInt()
                    else -> 0xFF252832.toInt() to 0xFF14161D.toInt()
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
        bottomNav.removeOnLayoutChangeListener(navSpacer)
        bottomNav.addOnLayoutChangeListener(navSpacer)
        bottomNav.requestLayout()
        bottomNav.post { applyNavSpacing() }
    }

    /** Runs after every layout of the bar, so it also follows text size, rotation and a hidden name. */
    private val navSpacer = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyNavSpacing() }

    /**
     * Option 2 on pills (AMOLED and Glass): equal 3-slot icon centres with zero horizontal shift and symmetric 20dp side padding.
     * Docked bar keeps equal visual label gaps via [NavSpacing].
     */
    private fun applyNavSpacing() {
        val items = (bottomNav.getChildAt(0) as? android.view.ViewGroup)?.let { m -> (0 until m.childCount).map { m.getChildAt(it) } }.orEmpty()
        if (items.isEmpty()) return
        val style = PreferenceManager.getDefaultSharedPreferences(this).getString("nav_bar_style", "classic").orEmpty()
        if (style != "classic") {
            items.forEach { it.translationX = 0f }
            return
        }
        val labeled = bottomNav.labelVisibilityMode != com.google.android.material.navigation.NavigationBarView.LABEL_VISIBILITY_UNLABELED
        val selectedId = bottomNav.selectedItemId
        val widths = items.map { item ->
            val icon = item.findViewById<View>(com.google.android.material.R.id.navigation_bar_item_icon_view)?.width ?: 0
            val large = item.findViewById<TextView>(com.google.android.material.R.id.navigation_bar_item_large_label_view)
            val small = item.findViewById<TextView>(com.google.android.material.R.id.navigation_bar_item_small_label_view)
            if (labeled && large != null && small != null && small.textSize != large.textSize) {
                small.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, large.textSize)
            }
            val shown = if (!labeled) null else if (item.id == selectedId) large else small
            maxOf(icon.toFloat(), shown?.let { it.paint.measureText(it.text.toString()) } ?: 0f)
        }
        val room = items.sumOf { it.width }.toFloat()
        NavSpacing.shifts(widths, room, bottomNav.paddingLeft.toFloat()).forEachIndexed { i, x -> items[i].translationX = x }
    }

    private var startupDialog: AlertDialog? = null
    private var startupPollToken: Int = 0

    /** Generic startup/recovery UI. No credential, identity, journal detail or exception text is shown. */
    private fun maybeShowStartupState() {
        if (StartupGate.isReady) {
            startupDialog?.dismiss()
            startupDialog = null
            return
        }
        startupDialog?.dismiss()
        val pollToken = ++startupPollToken
        val recovery = StartupGate.recoveryRequired
        val builder = AlertDialog.Builder(this)
            .setCancelable(false)
            .setTitle(if (recovery) R.string.startup_recovery_title else R.string.startup_setup_title)
            .setMessage(if (recovery) R.string.startup_recovery_body else R.string.startup_setup_body)
        if (recovery) {
            builder.setPositiveButton(R.string.startup_retry) { _, _ -> runStartupAttempt() }
            builder.setNegativeButton(R.string.startup_discard) { _, _ -> confirmDiscardRestore() }
        }
        startupDialog = builder.show()
        val shownRecovery = recovery
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        handler.postDelayed(object : Runnable {
            override fun run() {
                if (isFinishing || isDestroyed || pollToken != startupPollToken) return
                when {
                    StartupGate.isReady -> { startupDialog?.dismiss(); recreate() }
                    StartupGate.recoveryRequired && !shownRecovery -> { startupDialog?.dismiss(); maybeShowStartupState() }
                    else -> handler.postDelayed(this, 300)
                }
            }
        }, 300)
    }

    private fun runStartupAttempt() {
        Thread({ StartupGate.ensureReady(this) }, "startup-retry").start()
        maybeShowStartupState()
    }

    private fun confirmDiscardRestore() {
        AlertDialog.Builder(this)
            .setTitle(R.string.startup_discard_title)
            .setMessage(R.string.startup_discard_body)
            .setPositiveButton(R.string.startup_discard_action) { _, _ ->
                Thread({
                    SettingsBackupManager.discardPendingRestore(this)
                    StartupGate.ensureReady(this)
                }, "startup-discard").start()
                maybeShowStartupState()
            }
            .setNegativeButton(R.string.startup_cancel, null)
            .show()
    }

    internal fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    internal fun getEffectiveLbToken(): String {
        if (!StartupGate.requireReady()) return ""
        return SecurePrefs.getSecret(this, "lb_token").trim()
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
            findPreference<Preference>("sub_backup")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.openSettingsSubScreen(R.xml.prefs_backup, getString(R.string.backup_screen_title))
                true
            }
            findPreference<Preference>("whats_changed_row")?.setOnPreferenceClickListener {
                // Reopens the notes only: never writes the seen marker.
                (activity as? SettingsActivity)?.showUpdateNotesDialog(writeMarkerOnDismiss = false)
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
                (activity as? SettingsActivity)?.showListenBrainzAccount()
                true
            }
            findPreference<Preference>("connect_lastfm_row")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.showConnectLastFmSheet()
                true
            }
            findPreference<Preference>("connect_discogs_row")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.showDiscogsAccount()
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
            findPreference<Preference>("add_local_player_row")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.pickPlayer {}
                true
            }
            findPreference<Preference>("default_local_player_row")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.showMusicPlayers()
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
            findPreference<Preference>("import_spotify_zip")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.launchSpotifyZipPicker()
                true
            }
            findPreference<Preference>("import_history_file")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.launchImportHistoryPicker()
                true
            }
            findPreference<Preference>("import_apple_zip")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.launchAppleMusicPicker()
                true
            }
            findPreference<Preference>("is_this_music")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.showIsThisMusic()
                true
            }
            findPreference<Preference>("export_history")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.launchExportHistory()
                true
            }
            findPreference<Preference>("export_list_jspf")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.launchExportListeningListJspf()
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
            findPreference<Preference>("backup_export_row")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.launchBackupExport()
                true
            }
            findPreference<Preference>("backup_import_row")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.launchBackupImport()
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
                val options = arrayOf("32 MB", "64 MB", "128 MB", "200 MB", "300 MB")
                val values = intArrayOf(32, 64, 128, 200, 300)
                AlertDialog.Builder(requireContext())
                    .setTitle("Storage for artwork & metadata")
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
            preferenceScreen?.let { wrapRowTitles(it) }
            refreshDynamicSummaries()
        }

        /** Two-line titles instead of "…" on long setting names. */
        private fun wrapRowTitles(group: androidx.preference.PreferenceGroup) {
            for (i in 0 until group.preferenceCount) {
                val p = group.getPreference(i)
                p.isSingleLineTitle = false
                if (p is androidx.preference.PreferenceGroup) wrapRowTitles(p)
            }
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
            val host = activity as? SettingsActivity
            val token = host?.getEffectiveLbToken().orEmpty()
            val tokenStatus = ServiceStatusStore.state.value.tokenStatus
            val cachedUser = prefs.getString("verified_username", "").orEmpty().trim()

            findPreference<Preference>("connect_token_row")?.summary = when {
                token.isEmpty() -> getString(R.string.ob_lb_row_summary)
                tokenStatus.startsWith("Connected as ", ignoreCase = true) -> "$tokenStatus (tap to open or change)"
                cachedUser.isNotEmpty() -> "Connected as $cachedUser (tap to open or change)"
                else -> "Token saved - tap to edit"
            }

            val lfmUser = prefs.getString("lfm_username", "").orEmpty().trim()
            val lfmSk = SecurePrefs.getSecret(ctx, "lfm_session_key")
            findPreference<Preference>("connect_lastfm_row")?.summary =
                if (lfmSk.isNotBlank() && lfmUser.isNotBlank()) "Connected as $lfmUser"
                else "Not connected - tap to add Last.fm API key & sign in"

            val discogsUser = prefs.getString("discogs_username", "").orEmpty().trim()
            val discogsToken = SecurePrefs.getSecret(ctx, "discogs_token")
            findPreference<Preference>("connect_discogs_row")?.summary =
                if (discogsToken.isNotBlank() && discogsUser.isNotBlank()) "Connected as $discogsUser (tap to open or change)"
                else if (discogsToken.isNotBlank()) "Token saved"
                else getString(R.string.ob_discogs_row_summary)

            val listenerEnabled = PlaybackNotificationListener.isEnabled(ctx)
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
            findPreference<Preference>("cache_ceiling_mb")?.summary = "Artwork & metadata only - cleared above $ceilingMb MB. Plays are never deleted."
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

            val accentKey = prefs.getString("accent_theme", "amber").orEmpty()
            findPreference<Preference>("appearance_accent_row")?.summary =
                "AMOLED black • ${host?.accentDisplayName(accentKey) ?: "Dynamo Amber"}"
            val navStyle = prefs.getString("nav_bar_style", "classic").orEmpty()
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
                host?.musicPlayersSummary().orEmpty()
            fun stored(key: String): String? = prefs.getString(key, null)?.takeIf { it.isNotBlank() }

            fun applyCountSummaries(count: Long) {
                findPreference<Preference>("sync_lb_history")?.summary =
                    stored("last_lb_sync_summary")?.let { summaryWithLiveCount(it, count) }
                        ?: getString(R.string.prefs_sync_lb_summary)
                findPreference<Preference>("sync_lb_backfill")?.summary =
                    stored("last_lb_backfill_summary")?.let { summaryWithLiveCount(it, count) }
                        ?: getString(R.string.prefs_sync_lb_backfill_summary)
                findPreference<Preference>("export_list_jspf")?.summary =
                    stored("last_jspf_export_summary") ?: getString(R.string.jspf_row_summary)
                findPreference<Preference>("import_spotify_zip")?.summary =
                    stored("last_spotify_import_summary") ?: getString(R.string.prefs_import_spotify_summary)
                findPreference<Preference>("import_apple_zip")?.summary =
                    stored("last_apple_import_summary") ?: getString(R.string.prefs_import_apple_summary)
            }

            val cachedCount = host?.lastKnownPlayCount ?: -1L
            val countFresh = cachedCount >= 0L &&
                System.currentTimeMillis() - (host?.lastKnownPlayCountAt ?: 0L) < 5_000L
            if (countFresh) {
                applyCountSummaries(cachedCount)
            } else {
                lifecycleScope.launch {
                    val count = withContext(Dispatchers.IO) { DynamoDbHelper.get(ctx).historyCount().toLong() }
                    host?.lastKnownPlayCount = count
                    host?.lastKnownPlayCountAt = System.currentTimeMillis()
                    if (isAdded) applyCountSummaries(count)
                }
            }
        }
    }
}
