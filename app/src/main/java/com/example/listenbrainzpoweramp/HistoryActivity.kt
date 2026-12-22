package com.example.listenbrainzpoweramp

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.ChipGroup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class HistoryActivity : AppCompatActivity() {

    private lateinit var db: DynamoDbHelper
    private lateinit var rv: RecyclerView
    private lateinit var tvCount: TextView
    private lateinit var etSearch: EditText
    private lateinit var scrubRail: View
    private lateinit var tvScrubPill: TextView
    private lateinit var adapter: HistoryPageAdapter

    private val loadedRows = mutableListOf<HistoryListenRow>()
    private var totalMatching = 0
    private var minTs = 0L
    private var maxTs = 0L
    private var lastCursorTs: Long? = null
    private var lastCursorId: Long? = null
    private var hasMore = true
    private var isLoading = false

    private var activeSourceFilter: String? = null
    private var activeSearch: String = ""
    private var currentJumpBeforeTs: Long? = null
    private var searchDebounceJob: Job? = null
    private var loadGeneration = 0

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        currentJumpBeforeTs?.let { outState.putLong("jump_before_ts", it) }
        outState.putString("active_search", activeSearch)
        activeSourceFilter?.let { outState.putString("active_source", it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
        val accentKey = PreferenceManager.getDefaultSharedPreferences(this).getString("accent_theme", "amber").orEmpty()
        setTheme(R.style.Theme_ListenBrainzPowerAmp)
        theme.applyStyle(accentStyleFor(accentKey), true)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_history)
        ArtworkRepository.get(this).warmConnections()

        db = DynamoDbHelper.get(this)

        val root = findViewById<View>(R.id.history_root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        tvCount = findViewById(R.id.tv_history_count)
        etSearch = findViewById(R.id.et_history_search)
        scrubRail = findViewById(R.id.view_history_scrub_rail)
        tvScrubPill = findViewById(R.id.tv_history_scrub_pill)
        rv = findViewById(R.id.rv_history_full)

        findViewById<ImageButton>(R.id.btn_history_back).setOnClickListener { finish() }

        val dgToken = SecurePrefs.getSecret(this, "discogs_token")
        adapter = HistoryPageAdapter(
            defaultAccentColor = accentColorFor(accentKey),
            artRepo = ArtworkRepository.get(this),
            scope = lifecycleScope,
            discogsToken = dgToken,
        ) { row ->
            launchTrack(row)
        }
        val lm = LinearLayoutManager(this)
        rv.setHasFixedSize(true)
        rv.setItemViewCacheSize(24)
        rv.layoutManager = lm
        rv.adapter = adapter
        rv.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0 || isLoading || !hasMore) return
                val lastVisible = lm.findLastVisibleItemPosition()
                if (lastVisible >= adapter.itemCount - 40) {
                    loadNextPage()
                }
            }
        })

        findViewById<ChipGroup>(R.id.chip_group_history_source).setOnCheckedStateChangeListener { _, checkedIds ->
            activeSourceFilter = when (checkedIds.firstOrNull()) {
                R.id.chip_hist_poweramp -> "Poweramp"
                R.id.chip_hist_spotify -> "Spotify"
                R.id.chip_hist_ytm -> "YouTube Music"
                R.id.chip_hist_tunein -> "TuneIn"
                R.id.chip_hist_lastfm -> "Last.fm"
                R.id.chip_hist_apple -> "Apple Music"
                else -> null
            }
            reloadFromStart(jumpBeforeTs = null)
        }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val next = s?.toString().orEmpty()
                if (next == activeSearch) return
                activeSearch = next
                searchDebounceJob?.cancel()
                searchDebounceJob = lifecycleScope.launch {
                    delay(260L)
                    reloadFromStart(jumpBeforeTs = null)
                }
            }
        })

        setupFastScrubber()
        val restoredJumpTs = if (savedInstanceState?.containsKey("jump_before_ts") == true) {
            savedInstanceState.getLong("jump_before_ts")
        } else null
        activeSearch = savedInstanceState?.getString("active_search").orEmpty()
        activeSourceFilter = savedInstanceState?.getString("active_source")
        reloadFromStart(jumpBeforeTs = restoredJumpTs)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupFastScrubber() {
        val monthFmt = SimpleDateFormat("MMM yyyy", Locale.US)
        var pendingFraction: Float
        scrubRail.setOnTouchListener { v, ev ->
            if (maxTs <= minTs || totalMatching <= 0) return@setOnTouchListener false
            val h = v.height.coerceAtLeast(1).toFloat()
            val frac = (ev.y / h).coerceIn(0f, 1f)
            pendingFraction = frac
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    val targetTs = maxTs - (frac * (maxTs - minTs)).toLong()
                    tvScrubPill.text = monthFmt.format(Date(targetTs * 1000L))
                    tvScrubPill.visibility = View.VISIBLE
                    val maxTop = (h - tvScrubPill.height - dp(16)).coerceAtLeast(0f)
                    tvScrubPill.translationY = (frac * maxTop).coerceIn(0f, maxTop)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    tvScrubPill.visibility = View.GONE
                    val targetTs = maxTs - (pendingFraction * (maxTs - minTs)).toLong()
                    if (pendingFraction <= 0.02f) {
                        reloadFromStart(jumpBeforeTs = null)
                    } else {
                        reloadFromStart(jumpBeforeTs = targetTs + 1L)
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    tvScrubPill.visibility = View.GONE
                    true
                }
                else -> false
            }
        }
    }

    private fun reloadFromStart(jumpBeforeTs: Long?) {
        loadGeneration += 1
        val gen = loadGeneration
        currentJumpBeforeTs = jumpBeforeTs
        loadedRows.clear()
        lastCursorTs = jumpBeforeTs
        lastCursorId = null
        hasMore = true
        isLoading = true
        tvCount.text = getString(R.string.history_loading)
        adapter.submitEntries(listOf(HistoryEntry.Footer(getString(R.string.history_loading))))

        lifecycleScope.launch {
            val (bounds, page) = withContext(Dispatchers.IO) {
                val b = db.historyBounds(activeSourceFilter, activeSearch)
                val rows = db.queryHistoryPageKeyset(
                    beforeTs = jumpBeforeTs,
                    beforeId = null,
                    sourceFilter = activeSourceFilter,
                    searchQuery = activeSearch,
                    limit = PAGE_SIZE,
                )
                b to rows
            }
            if (gen != loadGeneration || isFinishing || isDestroyed) return@launch
            totalMatching = bounds.first
            minTs = bounds.second
            maxTs = bounds.third
            isLoading = false
            appendPage(page, jumpedFromTop = jumpBeforeTs != null, scrollToTop = true)
        }
    }

    private fun loadNextPage() {
        if (isLoading || !hasMore) return
        val gen = loadGeneration
        isLoading = true
        val snapTs = lastCursorTs
        val snapId = lastCursorId
        lifecycleScope.launch {
            val page = withContext(Dispatchers.IO) {
                db.queryHistoryPageKeyset(
                    beforeTs = snapTs,
                    beforeId = snapId,
                    sourceFilter = activeSourceFilter,
                    searchQuery = activeSearch,
                    limit = PAGE_SIZE,
                )
            }
            if (gen != loadGeneration || isFinishing || isDestroyed) return@launch
            isLoading = false
            appendPage(page, jumpedFromTop = currentJumpBeforeTs != null, scrollToTop = false)
        }
    }

    private fun appendPage(page: List<HistoryListenRow>, jumpedFromTop: Boolean, scrollToTop: Boolean) {
        if (page.isNotEmpty()) {
            val last = page.last()
            lastCursorTs = last.listenedAt
            lastCursorId = last.id
            hasMore = page.size >= PAGE_SIZE
            for (r in page) {
                val dup = loadedRows.takeLast(12).any { ListenDedup.isDuplicate(it, r) }
                if (!dup) loadedRows.add(r)
            }
        } else {
            hasMore = false
        }

        val countLabel = if (totalMatching == 0) {
            getString(R.string.history_empty)
        } else if (jumpedFromTop && loadedRows.isNotEmpty()) {
            val topDate = SimpleDateFormat("MMM d, yyyy", Locale.US).format(Date(loadedRows.first().listenedAt * 1000L))
            getString(R.string.history_count_from, formatPlayCount(totalMatching), topDate)
        } else {
            getString(R.string.history_count_loaded, formatPlayCount(loadedRows.size), formatPlayCount(totalMatching))
        }
        tvCount.text = countLabel

        val entries = ArrayList<HistoryEntry>(loadedRows.size + 1)
        loadedRows.forEach { entries.add(HistoryEntry.Row(it)) }
        if (loadedRows.isEmpty()) {
            entries.add(HistoryEntry.Footer(getString(R.string.history_empty)))
        } else if (hasMore) {
            entries.add(HistoryEntry.Footer(getString(R.string.history_loading_more)))
        } else {
            entries.add(HistoryEntry.Footer(getString(R.string.history_end_reached, formatPlayCount(loadedRows.size), formatPlayCount(totalMatching))))
        }
        adapter.submitList(entries) {
            if (scrollToTop) rv.scrollToPosition(0)
        }
    }

    private fun launchTrack(row: HistoryListenRow) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val saved = prefs.getString("preferred_streamer_pkg", "").orEmpty()
        if (saved.isNotBlank()) {
            val pkg = if (saved == "WEB") null else saved
            DiscoveryEngine.openInStreamerPackage(this, pkg, row.artist, row.title, row.album, row.spotifyUri)
            return
        }
        val options = DiscoveryEngine.getInstalledStreamers(this)
        val dialog = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(22))
            setBackgroundColor(getColor(R.color.app_card))
        }
        root.addView(TextView(this).apply {
            text = getString(R.string.ui_play, row.title)
            setTextColor(getColor(R.color.app_text_primary))
            textSize = 17f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        root.addView(TextView(this).apply {
            text = row.artist
            setTextColor(getColor(R.color.app_text_secondary))
            textSize = 13f
            setPadding(0, dp(2), 0, dp(12))
        })
        val rememberBox = CheckBox(this).apply {
            text = getString(R.string.ui_remember_as_my_default_music_a)
            setTextColor(getColor(R.color.app_text_secondary))
            textSize = 13f
        }
        for (opt in options) {
            val btn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = getString(R.string.ui_open_in, opt.label)
                minHeight = dp(48); minimumHeight = dp(48); layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                }
                setOnClickListener {
                    if (rememberBox.isChecked) {
                        prefs.edit().putString("preferred_streamer_pkg", opt.packageName ?: "WEB").apply()
                    }
                    dialog.dismiss()
                    DiscoveryEngine.openInStreamerPackage(
                        this@HistoryActivity, opt.packageName, row.artist, row.title, row.album, row.spotifyUri
                    )
                }
            }
            root.addView(btn)
        }
        root.addView(rememberBox)
        dialog.setContentView(root)
        dialog.show()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun accentStyleFor(key: String): Int = when (key) {
        "emerald" -> R.style.ThemeOverlay_Dynamo_Emerald
        "cyan" -> R.style.ThemeOverlay_Dynamo_Cyan
        "crimson" -> R.style.ThemeOverlay_Dynamo_Crimson
        "violet" -> R.style.ThemeOverlay_Dynamo_Violet
        else -> R.style.ThemeOverlay_Dynamo_Amber
    }

    private fun accentColorFor(key: String): Int = when (key) {
        "emerald" -> 0xFF1DB954.toInt()
        "cyan" -> 0xFF38BDF8.toInt()
        "crimson" -> 0xFFFB7185.toInt()
        "violet" -> 0xFFA78BFA.toInt()
        else -> 0xFFF0834B.toInt()
    }

    companion object {
        private const val PAGE_SIZE = 300
    }
}

sealed class HistoryEntry {
    data class Row(val item: HistoryListenRow) : HistoryEntry()
    data class Footer(val label: String) : HistoryEntry()
}

private class HistoryPageAdapter(
    private val defaultAccentColor: Int,
    private val artRepo: ArtworkRepository,
    private val scope: kotlinx.coroutines.CoroutineScope,
    private val discogsToken: String,
    private val onClick: (HistoryListenRow) -> Unit,
) : ListAdapter<HistoryEntry, RecyclerView.ViewHolder>(DIFF) {

    private val timeFmtRecent = SimpleDateFormat("HH:mm", Locale.US)
    private val timeFmtYear = SimpleDateFormat("d MMM yyyy", Locale.US)
    private val timeFmtMonth = SimpleDateFormat("d MMM, HH:mm", Locale.US)

    fun submitEntries(items: List<HistoryEntry>) {
        submitList(items)
    }

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is HistoryEntry.Row -> 0
        is HistoryEntry.Footer -> 1
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inf = LayoutInflater.from(parent.context)
        return if (viewType == 0) {
            RowVH(inf.inflate(R.layout.item_history_row, parent, false))
        } else {
            val tv = TextView(parent.context).apply {
                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                setPadding(0, 32, 0, 48)
                gravity = android.view.Gravity.CENTER
                textSize = 12f
                setTextColor(parent.context.getColor(R.color.app_text_secondary))
            }
            FooterVH(tv)
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val entry = getItem(position)) {
            is HistoryEntry.Row -> (holder as RowVH).bind(entry.item)
            is HistoryEntry.Footer -> (holder as FooterVH).tv.text = entry.label
        }
    }

    private inner class RowVH(view: View) : RecyclerView.ViewHolder(view) {
        private val art: android.widget.ImageView = view.findViewById(R.id.iv_hist_art)
        private val dot: View = view.findViewById(R.id.view_hist_dot)
        private val title: TextView = view.findViewById(R.id.tv_hist_title)
        private val sub: TextView = view.findViewById(R.id.tv_hist_sub)
        private val time: TextView = view.findViewById(R.id.tv_hist_time)

        fun bind(r: HistoryListenRow) {
            artRepo.bindArtwork(
                imageView = art,
                scope = scope,
                entityType = "album",
                artist = r.artist,
                albumOrTitle = r.album.ifBlank { r.title },
                discogsToken = discogsToken,
                cornerRadiusDp = 8,
                hints = ArtHints(r.spotifyUri, r.recordingMbid, r.releaseMbid),
            )
            val badgeColor = when {
                r.source.contains("Spotify", true) -> 0xFF1DB954.toInt()
                r.source.contains("Poweramp", true) -> 0xFFF0834B.toInt()
                r.source.contains("YouTube", true) -> 0xFFFF4B4B.toInt()
                r.source.contains("TuneIn", true) -> 0xFFA78BFA.toInt()
                r.source.contains("Last", true) -> 0xFFEF4444.toInt()
                r.source.contains("Apple", true) -> 0xFFFB7185.toInt()
                else -> defaultAccentColor
            }
            dot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(badgeColor)
            }
            title.text = TextFix.line(r.title)
            val src = TrendsCalculator.formatPlayerDisplay(r.source, r.spotifyUri)
            // The dot is colour-coded; this gives it a non-colour cue for screen readers.
            dot.contentDescription = itemView.context.getString(R.string.a11y_played_from, src)
            sub.text = TextFix.joinMeta(r.artist, r.album, src)
            val nowSec = System.currentTimeMillis() / 1000L
            val age = (nowSec - r.listenedAt).coerceAtLeast(0L)
            time.text = when {
                age < 60L -> "Just now"
                age < 3600L -> "${age / 60L}m ago"
                age < 86_400L -> timeFmtRecent.format(Date(r.listenedAt * 1000L))
                age < 180L * 86_400L -> timeFmtMonth.format(Date(r.listenedAt * 1000L))
                else -> timeFmtYear.format(Date(r.listenedAt * 1000L))
            }
            itemView.setOnClickListener { onClick(r) }
        }
    }

    private class FooterVH(val tv: TextView) : RecyclerView.ViewHolder(tv)

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<HistoryEntry>() {
            override fun areItemsTheSame(oldItem: HistoryEntry, newItem: HistoryEntry): Boolean = when {
                oldItem is HistoryEntry.Row && newItem is HistoryEntry.Row -> oldItem.item.id == newItem.item.id
                oldItem is HistoryEntry.Footer && newItem is HistoryEntry.Footer -> true
                else -> false
            }

            override fun areContentsTheSame(oldItem: HistoryEntry, newItem: HistoryEntry): Boolean = oldItem == newItem
        }
    }
}
