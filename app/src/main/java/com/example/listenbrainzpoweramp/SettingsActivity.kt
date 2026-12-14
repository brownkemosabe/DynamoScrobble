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
    private lateinit var tvTrendsKpis: TextView
    private lateinit var tvTrendsPillars: TextView
    private lateinit var tvTrendsTopLists: TextView
    private var selectedTrendsRangeDays: Int = 7 // 7, 30, 365, -1 (All)

    // Discover Tab Views
    private lateinit var tvDiscoverStatus: TextView
    private lateinit var discoverCardsContainer: LinearLayout
    private var cachedDiscoveryPicks: List<DiscoveryPick> = emptyList()
    private var selectedDiscoverFilter: String = "All"

    // Sheets state
    private var activeLogSheetTextView: TextView? = null
    private var activeTokenSheetFeedback: TextView? = null
    private var activeTokenSheetDialog: BottomSheetDialog? = null
    private var awaitingTokenVerify: Boolean = false
    private var pendingLastFmAuthToken: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.settings_activity)

        db = DynamoDbHelper.get(this)
        tagEngine = TagEnrichmentEngine(this, db, lastFmClient, discogsClient)
        syncManager = HistorySyncManager(this, db)
        discoveryEngine = DiscoveryEngine(this, db, lastFmClient)

        val root = findViewById<View>(R.id.root_container)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        bindViews()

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

        requestNeededPermissions()
        startScrobblerServiceIfNeeded()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                ServiceStatusStore.state.collect { s ->
                    renderStatus(s)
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
        tvTrendsKpis = findViewById(R.id.tv_trends_summary_kpis)
        tvTrendsPillars = findViewById(R.id.tv_trends_pillars)
        tvTrendsTopLists = findViewById(R.id.tv_trends_top_lists)

        tvDiscoverStatus = findViewById(R.id.tv_discover_status)
        discoverCardsContainer = findViewById(R.id.discover_cards_container)

        findViewById<ImageButton>(R.id.btn_how_to_use).setOnClickListener { showHowToUseSheet() }
        findViewById<ImageButton>(R.id.btn_activity_log).setOnClickListener { showActivityLogSheet() }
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
        findViewById<MaterialButton>(R.id.btn_trends_import_spotify).setOnClickListener { launchSpotifyZipPicker() }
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
        findViewById<MaterialButton>(R.id.btn_discover_refresh).setOnClickListener { refreshDiscoverPicks(forceNetwork = true) }
        findViewById<ChipGroup>(R.id.chip_group_discover).setOnCheckedStateChangeListener { _, checkedIds ->
            selectedDiscoverFilter = when (checkedIds.firstOrNull()) {
                R.id.chip_disc_list -> "Listening List"
                R.id.chip_disc_foryou -> "For You"
                R.id.chip_disc_lateral -> "Lateral"
                R.id.chip_disc_rediscover -> "Rediscover"
                R.id.chip_disc_radio -> "Radio Catch"
                else -> "All"
            }
            renderDiscoverCards()
        }

        // Bottom Navigation
        bottomNav.setOnItemSelectedListener { item ->
            tabNow.visibility = if (item.itemId == R.id.nav_now) View.VISIBLE else View.GONE
            tabTrends.visibility = if (item.itemId == R.id.nav_trends) View.VISIBLE else View.GONE
            tabDiscover.visibility = if (item.itemId == R.id.nav_discover) View.VISIBLE else View.GONE
            when (item.itemId) {
                R.id.nav_trends -> renderTrends()
                R.id.nav_discover -> {
                    if (cachedDiscoveryPicks.isEmpty()) refreshDiscoverPicks(forceNetwork = false)
                    else renderDiscoverCards()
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
    }

    fun launchSpotifyZipPicker() {
        spotifyZipPicker.launch(arrayOf("application/zip", "application/json", "application/octet-stream", "*/*"))
    }

    private fun runSpotifyImport(uri: Uri) {
        bottomNav.selectedItemId = R.id.nav_trends
        tvTrendsSyncStatus.text = "Importing Spotify streaming history..."
        lifecycleScope.launch {
            val stats = withContext(Dispatchers.IO) {
                SpotifyImportParser.importFromUri(this@SettingsActivity, uri, db) { msg ->
                    runOnUiThread { tvTrendsSyncStatus.text = msg }
                }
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
                    val lbRes = syncManager.syncListenBrainz(lbUser, lbToken, maxPages = 5, fullBackfill = false) { msg ->
                        runOnUiThread { tvTrendsSyncStatus.text = msg }
                    }
                    totalIns += lbRes.inserted
                }
                if (lfmKey.isNotBlank() && lfmUser.isNotBlank()) {
                    val lfmRes = syncManager.syncLastFmRecent(lastFmClient, lfmKey, lfmUser, maxPages = 3)
                    totalIns += lfmRes.inserted
                }
                val topArtists = db.queryHistorySince(0L, limit = 3_000)
                    .groupBy { it.normArtist }
                    .entries.sortedByDescending { it.value.size }
                    .take(25)
                    .map { it.value.first().artist }
                tagEngine.enrichTopArtists(
                    lastFmApiKey = lfmKey,
                    artists = topArtists,
                    maxToFetch = 15,
                    discogsToken = SecurePrefs.getSecret(this@SettingsActivity, "discogs_token"),
                )
                totalIns to db.historyCount()
            }
            tvTrendsSyncStatus.text = "Synced (+$res new). Local cache: $totalCount listens."
            renderTrends()
        }
    }

    private fun renderTrends() {
        lifecycleScope.launch {
            val (report, cacheCount) = withContext(Dispatchers.IO) {
                val now = System.currentTimeMillis() / 1000L
                val since = if (selectedTrendsRangeDays > 0) now - (selectedTrendsRangeDays.toLong() * 86_400L) else 0L
                val rows = db.queryHistorySince(since, limit = 50_000)
                val tagsMap = db.getAllArtistTagsMap()
                val pillars = db.getUserPillars()
                TrendsCalculator.compute(rows, tagsMap, pillars) { tags -> tagEngine.findEnaoCoord(tags) } to db.historyCount()
            }

            if (report.totalListens == 0) {
                tvTrendsSyncStatus.text = "Local cache: $cacheCount listens. Tap Sync ListenBrainz or Import Spotify."
                tvTrendsKpis.text = "No listens in this timeframe yet."
                tvTrendsPillars.text = "Sync your history or play music to build Pillar & Theme breakdowns."
                tvTrendsTopLists.text = "Top Artists, Genres & Players appear here once synced."
                return@launch
            }

            val hrs = String.format(Locale.US, "%.1f", report.totalHours)
            val peak = report.peakHour?.let { String.format(Locale.US, "%02d:00", it) } ?: "-"
            tvTrendsKpis.text = "${report.totalListens} listens  •  $hrs hrs  •  ${report.uniqueArtists} artists  •  Peak $peak"

            tvTrendsPillars.text = buildString {
                appendLine("Pillars:")
                report.pillars.forEach { p -> appendLine("  • ${p.name}: ${p.percent}% (${p.count})") }
                appendLine()
                appendLine("Themes:")
                report.themes.forEach { t -> appendLine("  • ${t.name}: ${t.percent}% (${t.count})") }
            }.trimEnd()

            tvTrendsTopLists.text = buildString {
                if (report.genres.isNotEmpty()) {
                    appendLine("Top Genres: ${report.genres.take(6).joinToString(", ") { it.name }}")
                    appendLine()
                }
                appendLine("Players:")
                report.players.forEach { pl -> appendLine("  • ${pl.name}: ${pl.percent}% (${pl.count})") }
                appendLine()
                appendLine("Top Artists:")
                report.topArtists.take(6).forEachIndexed { i, a -> appendLine("  ${i + 1}. ${a.name} (${a.count})") }
                appendLine()
                appendLine("Top Tracks:")
                report.topTracks.take(6).forEachIndexed { i, t -> appendLine("  ${i + 1}. ${t.artist} - ${t.title} (${t.count})") }
            }.trimEnd()
        }
    }

    private fun refreshDiscoverPicks(forceNetwork: Boolean) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val lbUser = prefs.getString("verified_username", "").orEmpty().trim()
        val lbToken = getEffectiveLbToken()
        val lfmKey = SecurePrefs.getSecret(this, "lfm_api_key")

        tvDiscoverStatus.text = if (forceNetwork) "Refreshing recommendations..." else "Loading local & cached picks..."
        lifecycleScope.launch {
            val (picks, listSize) = withContext(Dispatchers.IO) {
                val p = discoveryEngine.generatePicks(
                    lbUsername = if (forceNetwork || lbUser.isNotBlank()) lbUser else "",
                    lbToken = if (forceNetwork) lbToken else "",
                    lastFmApiKey = if (forceNetwork) lfmKey else "",
                )
                p to db.getListeningList().size
            }
            cachedDiscoveryPicks = picks
            tvDiscoverStatus.text = "${picks.size} picks + $listSize in Listening List"
            renderDiscoverCards()
        }
    }

    private fun renderDiscoverCards() {
        discoverCardsContainer.removeAllViews()
        if (selectedDiscoverFilter == "Listening List") {
            lifecycleScope.launch {
                val saved = withContext(Dispatchers.IO) { db.getListeningList() }
                if (isFinishing || isDestroyed) return@launch
                discoverCardsContainer.removeAllViews()
                if (saved.isEmpty()) {
                    addEmptyDiscoverNote("Your Listening List is empty. Tap + List on any recommendation to save it here.")
                    return@launch
                }
                for (item in saved) {
                    val card = layoutInflater.inflate(R.layout.item_discovery_card, discoverCardsContainer, false)
                    card.findViewById<TextView>(R.id.tv_pick_lane).text = "Listening List"
                    card.findViewById<TextView>(R.id.tv_pick_reason).text = item.sourceHint.ifBlank { "Saved" }
                    card.findViewById<TextView>(R.id.tv_pick_title).text = item.title
                    card.findViewById<TextView>(R.id.tv_pick_artist).text = item.artist
                    card.findViewById<MaterialButton>(R.id.btn_open_streamer).setOnClickListener {
                        val ok = DiscoveryEngine.openInDefaultStreamer(this@SettingsActivity, item.artist, item.title, item.album, item.spotifyUri)
                        DynamoQaGate.verifyButtonAction("Open Streamer (List)", ok, "${item.artist} - ${item.title}")
                    }
                    card.findViewById<MaterialButton>(R.id.btn_open_ytm).setOnClickListener {
                        DiscoveryEngine.openInYouTubeMusic(this@SettingsActivity, item.artist, item.title)
                    }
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
            }
            return
        }

        val filtered = if (selectedDiscoverFilter == "All") {
            cachedDiscoveryPicks
        } else {
            cachedDiscoveryPicks.filter { it.lane == selectedDiscoverFilter }
        }
        if (filtered.isEmpty()) {
            addEmptyDiscoverNote("No picks in this lane yet. Tap Refresh or sync your history under Trends.")
            return
        }

        for (pick in filtered) {
            val card = layoutInflater.inflate(R.layout.item_discovery_card, discoverCardsContainer, false)
            card.findViewById<TextView>(R.id.tv_pick_lane).text = pick.lane
            card.findViewById<TextView>(R.id.tv_pick_reason).text = pick.reason
            card.findViewById<TextView>(R.id.tv_pick_title).text = pick.title
            card.findViewById<TextView>(R.id.tv_pick_artist).text = pick.artist

            card.findViewById<MaterialButton>(R.id.btn_open_streamer).setOnClickListener {
                val ok = DiscoveryEngine.openInDefaultStreamer(this, pick.artist, pick.title, pick.album, pick.spotifyUri)
                DynamoQaGate.verifyButtonAction("Open Streamer", ok, "${pick.artist} - ${pick.title}")
            }
            card.findViewById<MaterialButton>(R.id.btn_open_ytm).setOnClickListener {
                DiscoveryEngine.openInYouTubeMusic(this, pick.artist, pick.title)
            }

            val btnLocal = card.findViewById<MaterialButton>(R.id.btn_open_local)
            lifecycleScope.launch {
                val localUri = withContext(Dispatchers.IO) {
                    DiscoveryEngine.hasLocalAudioMatch(this@SettingsActivity, pick.artist, pick.title)
                }
                if (localUri != null) {
                    btnLocal.visibility = View.VISIBLE
                    btnLocal.setOnClickListener {
                        runCatching {
                            val playIntent = Intent(Intent.ACTION_VIEW).apply {
                                setDataAndType(localUri, "audio/*")
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            startActivity(playIntent)
                        }
                    }
                }
            }

            val btnList = card.findViewById<MaterialButton>(R.id.btn_toggle_list)
            lifecycleScope.launch {
                val saved = withContext(Dispatchers.IO) { db.isInListeningList(pick.artist, pick.title) }
                btnList.text = if (saved) "Saved ✓" else "+ List"
            }
            btnList.setOnClickListener {
                lifecycleScope.launch {
                    val verified = withContext(Dispatchers.IO) {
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
                    DynamoQaGate.verifyButtonAction("Save to Listening List", verified, "${pick.artist} - ${pick.title}")
                    btnList.text = if (verified) "Saved ✓" else "+ List"
                    Toast.makeText(this@SettingsActivity, if (verified) "Added to Listening List" else "Save failed", Toast.LENGTH_SHORT).show()
                }
            }
            discoverCardsContainer.addView(card)
        }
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
                "Active" to Tone.OK
            s.serviceRunning -> "Standby" to Tone.OK
            autoWakeEnabled -> "Auto-sleep" to Tone.IDLE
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
            tvNowPlaying.text = if (hasToken) "Ready to scrobble" else "Connect ListenBrainz to start"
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
                    feedback.text = "$tokenMsg - check your User Token on listenbrainz.org/settings."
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
            SecurePrefs.putSecret(this, "lb_token", entered)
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

    fun showQaAuditDialog() {
        val qa = DynamoQaGate.snapshot()
        val body = buildString {
            appendLine("Scrobbles verified: ${qa.scrobblesPassed} (rejected: ${qa.scrobblesRejected})")
            appendLine("Recommendations verified: ${qa.recsPassed} (rejected: ${qa.recsRejected})")
            appendLine("UI actions verified: ${qa.actionsVerified}")
            appendLine()
            if (qa.recentChecks.isEmpty()) {
                append("No QA events recorded in this session yet.")
            } else {
                appendLine("Recent QA Checks:")
                qa.recentChecks.take(12).forEach { appendLine(it) }
            }
        }
        AlertDialog.Builder(this)
            .setTitle("Built-in QA Audit")
            .setMessage(body)
            .setPositiveButton("OK", null)
            .show()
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
                runCatching { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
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
            findPreference<Preference>("qa_audit_row")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.showQaAuditDialog()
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
