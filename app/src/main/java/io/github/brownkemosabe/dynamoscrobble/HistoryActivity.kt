package io.github.brownkemosabe.dynamoscrobble

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.os.CancellationSignal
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

/** Runs a blocking [read] off the main thread. Cancelling the job calls [stop], and whatever the stopped read throws is dropped. */
internal suspend fun <T> stoppable(stop: () -> Unit, read: () -> T): T = withContext(Dispatchers.IO) {
    kotlinx.coroutines.suspendCancellableCoroutine { c ->
        c.invokeOnCancellation { stop() }
        c.resumeWith(runCatching(read))
    }
}

class HistoryActivity : AppCompatActivity() {

    private lateinit var db: DynamoDbHelper
    private lateinit var rv: RecyclerView
    private lateinit var tvCount: TextView
    private lateinit var etSearch: EditText
    private lateinit var scrubRail: View
    private lateinit var tvScrubPill: TextView
    private lateinit var adapter: HistoryPageAdapter

    private val loadedRows = mutableListOf<HistoryListenRow>()
    private val shownEntries = ArrayList<HistoryEntry>()
    private var countKnown = false
    private val zone = java.time.ZoneId.systemDefault()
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
    private var pageJob: Job? = null
    private var countJob: Job? = null

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        currentJumpBeforeTs?.let { outState.putLong("jump_before_ts", it) }
        outState.putString("active_search", activeSearch)
        activeSourceFilter?.let { outState.putString("active_source", it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
        val accentKey = PreferenceManager.getDefaultSharedPreferences(this).getString("accent_theme", "amber").orEmpty()
        setTheme(R.style.Theme_DynamoScrobble)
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
            artRepo = ArtworkRepository.get(this),
            scope = lifecycleScope,
            discogsToken = dgToken,
            onDelete = ::askDelete,
        ) { row ->
            showSongSheet(SongRef(row), onDelete = { askDelete(row) }) { launchTrack(row) }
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
                R.id.chip_hist_local -> DynamoDbHelper.LOCAL_FILTER
                R.id.chip_hist_spotify -> "Spotify"
                R.id.chip_hist_ytm -> "YouTube Music"
                R.id.chip_hist_tunein -> "TuneIn"
                R.id.chip_hist_lastfm -> "Last.fm"
                R.id.chip_hist_apple -> "Apple Music"
                R.id.chip_hist_bandcamp -> "Bandcamp"
                else -> checkedIds.firstOrNull()?.let { findViewById<View>(it)?.tag as? String }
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
        activeSourceFilter = savedInstanceState?.getString("active_source") ?: intent.getStringExtra(EXTRA_PLAYER)
        activeSourceFilter?.let { showPlayerChip(it) }
        reloadFromStart(jumpBeforeTs = restoredJumpTs)
    }

    /** Marks the chip for [player], adding one when the fixed chips do not cover it, so the active filter is always visible. */
    private fun showPlayerChip(player: String) {
        val group = findViewById<ChipGroup>(R.id.chip_group_history_source)
        val fixed = mapOf(DynamoDbHelper.LOCAL_FILTER to R.id.chip_hist_local, "Spotify" to R.id.chip_hist_spotify, "YouTube Music" to R.id.chip_hist_ytm,
            "TuneIn" to R.id.chip_hist_tunein, "TuneIn Radio" to R.id.chip_hist_tunein, "Last.fm" to R.id.chip_hist_lastfm, "Apple Music" to R.id.chip_hist_apple, "Bandcamp" to R.id.chip_hist_bandcamp)
        val id = fixed[player] ?: com.google.android.material.chip.Chip(this, null, com.google.android.material.R.attr.chipStyle).run {
            id = View.generateViewId()
            text = player
            isCheckable = true
            tag = player
            group.addView(this, 1)
            id
        }
        if (group.checkedChipId != id) group.check(id)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupFastScrubber() {
        val monthFmt = SimpleDateFormat("MMM yyyy", Locale.US)
        var pendingFraction: Float
        scrubRail.setOnTouchListener { v, ev ->
            if (maxTs <= minTs || totalMatching <= 0) {
                tvScrubPill.visibility = View.GONE // the list emptied mid-drag
                return@setOnTouchListener false
            }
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
        lastCursorTs = jumpBeforeTs
        lastCursorId = null
        hasMore = true
        isLoading = true
        countKnown = false // the old total and dates stay in use until the new ones arrive, so the date rail keeps working
        tvCount.text = getString(R.string.history_loading)
        // A new search or filter keeps the old rows up until the new ones are ready, so typing does not blank the screen.
        if (adapter.itemCount == 0) adapter.submitList(listOf(HistoryEntry.Footer(getString(R.string.history_loading))))

        val source = activeSourceFilter
        val query = activeSearch
        // The search before this one is of no use any more, and each one reads the whole history.
        pageJob?.cancel()
        countJob?.cancel()
        pageJob = lifecycleScope.launch {
            // A small first page draws at once. The whole-history count is slower on a search, so it follows on its own.
            val stop = CancellationSignal()
            val page = stoppable(stop::cancel) {
                db.queryHistoryPageKeyset(beforeTs = jumpBeforeTs, beforeId = null, sourceFilter = source, searchQuery = query, limit = FIRST_PAGE_SIZE, stop = stop)
            }
            if (gen != loadGeneration || isFinishing || isDestroyed) return@launch
            loadedRows.clear()
            shownEntries.clear()
            appendPage(page, FIRST_PAGE_SIZE, scrollToTop = true)
        }
        countJob = lifecycleScope.launch {
            val stop = CancellationSignal()
            val bounds = stoppable(stop::cancel) { db.historyBounds(source, query, stop) }
            if (gen != loadGeneration || isFinishing || isDestroyed) return@launch
            totalMatching = bounds.first
            minTs = bounds.second
            maxTs = bounds.third
            countKnown = true
            if (!isLoading) { showCount(); submitShown(scrollToTop = false) }
        }
    }

    private fun loadNextPage() {
        if (isLoading || !hasMore) return
        val gen = loadGeneration
        isLoading = true
        val snapTs = lastCursorTs
        val snapId = lastCursorId
        pageJob = lifecycleScope.launch {
            val stop = CancellationSignal()
            val page = stoppable(stop::cancel) {
                db.queryHistoryPageKeyset(
                    beforeTs = snapTs,
                    beforeId = snapId,
                    sourceFilter = activeSourceFilter,
                    searchQuery = activeSearch,
                    limit = PAGE_SIZE,
                    stop = stop,
                )
            }
            if (gen != loadGeneration || isFinishing || isDestroyed) return@launch
            appendPage(page, PAGE_SIZE, scrollToTop = false)
        }
    }

    private suspend fun appendPage(page: List<HistoryListenRow>, asked: Int, scrollToTop: Boolean) {
        val gen = loadGeneration
        page.lastOrNull()?.let { lastCursorTs = it.listenedAt; lastCursorId = it.id }
        hasMore = page.size >= asked
        val before = loadedRows.takeLast(12)
        // Clean-up of names and dates is done here, off the main thread, so a row only has to set text while scrolling.
        val (fresh, entries) = withContext(Dispatchers.Default) { prepare(before, page) }
        if (gen != loadGeneration || isFinishing || isDestroyed) return
        loadedRows.addAll(fresh)
        shownEntries.addAll(entries)
        isLoading = false
        showCount()
        submitShown(scrollToTop)
        // A page made mostly of copies may not fill the screen, and a list that cannot scroll never asks for more.
        if (hasMore && fresh.size < 20) loadNextPage()
    }

    private fun prepare(before: List<HistoryListenRow>, page: List<HistoryListenRow>): Pair<List<HistoryListenRow>, List<HistoryEntry>> {
        val recent = ArrayDeque(before)
        val fresh = ArrayList<HistoryListenRow>(page.size)
        val out = ArrayList<HistoryEntry>(page.size + 16)
        val today = java.time.LocalDate.now(zone)
        val timeFmt = android.text.format.DateFormat.getTimeFormat(this)
        var day = before.lastOrNull()?.let { HistoryDays.dayOf(it.listenedAt, zone) }
        // One source on its own shows all it holds: a copy there stands for a play the list does not show.
        val copies = if (activeSourceFilter == null) DynamoDbHelper.get(this).copyIds() else emptySet()
        for (r in page) {
            if (r.id in copies || recent.any { ListenDedup.isDuplicate(it, r) }) continue
            recent.addLast(r)
            if (recent.size > 12) recent.removeFirst()
            fresh.add(r)
            val d = HistoryDays.dayOf(r.listenedAt, zone)
            if (d != day) {
                out.add(HistoryEntry.Day(HistoryDays.label(d, today, getString(R.string.history_today), getString(R.string.history_yesterday)), d.toEpochDay()))
                day = d
            }
            val src = TrendsCalculator.formatPlayerDisplay(r.source, r.spotifyUri)
            out.add(HistoryEntry.Row(r, TextFix.line(r.title), TextFix.joinMeta(r.artist, r.album, src), timeFmt.format(Date(r.listenedAt * 1000L)), src))
        }
        return fresh to out
    }

    private fun showCount() {
        val jumped = currentJumpBeforeTs != null
        tvCount.text = when {
            !countKnown -> getString(R.string.history_loading)
            totalMatching == 0 -> getString(R.string.history_empty)
            jumped && loadedRows.isNotEmpty() -> getString(R.string.history_count_from, formatPlayCount(totalMatching),
                SimpleDateFormat("MMM d, yyyy", Locale.US).format(Date(loadedRows.first().listenedAt * 1000L)))
            else -> getString(R.string.history_count_loaded, formatPlayCount(loadedRows.size), formatPlayCount(totalMatching))
        }
    }

    private var scrollToTopPending = false

    private fun submitShown(scrollToTop: Boolean) {
        val footer = when {
            loadedRows.isEmpty() -> getString(R.string.history_empty)
            hasMore || !countKnown -> getString(R.string.history_loading_more)
            else -> getString(R.string.history_end_reached, formatPlayCount(loadedRows.size), formatPlayCount(totalMatching))
        }
        // A list replaced before it is drawn never reports back, so the wish to go to the top is kept for the one that is.
        if (scrollToTop) scrollToTopPending = true
        adapter.submitList(ArrayList<HistoryEntry>(shownEntries.size + 1).apply { addAll(shownEntries); add(HistoryEntry.Footer(footer)) }) {
            if (scrollToTopPending) { scrollToTopPending = false; rv.scrollToPosition(0) }
        }
    }

    private var deleting = false

    /** Looks on the account first, so the question names exactly what will go. Nothing changes without a yes: it cannot be undone. */
    private fun askDelete(row: HistoryListenRow) {
        if (deleting) return
        deleting = true
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val user = prefs.getString("verified_username", "").orEmpty().trim()
        val token = if (StartupGate.requireReady()) SecurePrefs.getSecret(this, "lb_token").trim() else ""
        val account = if (user.isNotBlank() && token.isNotBlank()) DeletePlay.Account(token, user) else null
        lifecycleScope.launch {
            val note = launch { delay(500L); android.widget.Toast.makeText(this@HistoryActivity, R.string.del_checking, android.widget.Toast.LENGTH_SHORT).show() }
            val (rows, listens) = withContext(Dispatchers.IO) {
                val mine = db.samePlays(row)
                val ids = mine.map { it.id }.toSet()
                mine to if (account == null) emptyList() else runCatching { DeletePlay.find(account, mine, mine.flatMap { db.nearbyPlays(it) }.distinctBy { it.id }.filter { it.id !in ids }) }.getOrNull()
            }
            note.cancel()
            deleting = false
            if (isFinishing || isDestroyed) return@launch
            if (listens == null) { android.widget.Toast.makeText(this@HistoryActivity, R.string.del_unreachable, android.widget.Toast.LENGTH_LONG).show(); return@launch }
            confirmDelete(row, rows, account, listens, prefs.getBoolean("enable_lastfm", false))
        }
    }

    private fun confirmDelete(row: HistoryListenRow, rows: List<HistoryListenRow>, account: DeletePlay.Account?, listens: List<DeletePlay.Remote>, lastfm: Boolean) {
        val whenPlayed = android.text.format.DateUtils.formatDateTime(this, row.listenedAt * 1000L,
            android.text.format.DateUtils.FORMAT_SHOW_DATE or android.text.format.DateUtils.FORMAT_SHOW_TIME or android.text.format.DateUtils.FORMAT_SHOW_YEAR)
        val title = TextFix.line(row.title); val artist = TextFix.line(row.artist)
        val clock = android.text.format.DateFormat.getTimeFormat(this)
        val message = when {
            account == null -> getString(R.string.del_phone_only, title, artist, whenPlayed)
            listens.isEmpty() -> getString(R.string.del_none_there, title, artist, whenPlayed)
            else -> getString(R.string.del_both, title, artist, whenPlayed,
                resources.getQuantityString(R.plurals.del_listens, listens.size, listens.size, listens.sortedBy { it.listenedAt }.joinToString(", ") { clock.format(Date(it.listenedAt * 1000L)) }))
        } + if (lastfm) "\n\n" + getString(R.string.del_lastfm) else ""
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(R.string.del_ask)
            .setMessage(message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.del_confirm) { _, _ -> delete(rows, account, listens) }
            .show()
    }

    private fun delete(rows: List<HistoryListenRow>, account: DeletePlay.Account?, listens: List<DeletePlay.Remote>) {
        if (deleting) return
        deleting = true
        lifecycleScope.launch {
            // Leaving the screen must not stop it half way between the account and the phone.
            val outcome = withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                runCatching {
                    DeletePlay.run(account, listens) { remote ->
                        ListenBrainzClient(java.io.File(filesDir, "scrobble_queue")).dropQueued { json -> rows.any { isThisPlay(json, it) } }
                        db.deletePlays(rows, remote)
                    }
                }.getOrDefault(DeletePlay.Outcome.FAILED)
            }
            deleting = false
            if (isFinishing || isDestroyed) return@launch
            android.widget.Toast.makeText(this@HistoryActivity, when (outcome) {
                DeletePlay.Outcome.BOTH -> R.string.del_done_both
                DeletePlay.Outcome.PHONE_ONLY -> R.string.del_done_phone
                DeletePlay.Outcome.NO_COPY -> R.string.del_done_no_copy
                DeletePlay.Outcome.FAILED -> R.string.del_failed
                DeletePlay.Outcome.PARTIAL -> R.string.del_partial
            }, android.widget.Toast.LENGTH_LONG).show()
            if (outcome != DeletePlay.Outcome.FAILED && outcome != DeletePlay.Outcome.PARTIAL) dropShown(rows.map { it.id }.toSet())
        }
    }

    /** Takes the lines out where the listener is, without reading the list again from the top. */
    private fun dropShown(ids: Set<Long>) {
        loadedRows.removeAll { it.id in ids }
        shownEntries.removeAll { it is HistoryEntry.Row && it.item.id in ids }
        // A day with no plays left loses its heading.
        for (i in shownEntries.indices.reversed()) if (shownEntries[i] is HistoryEntry.Day && shownEntries.getOrNull(i + 1) !is HistoryEntry.Row) shownEntries.removeAt(i)
        totalMatching = (totalMatching - ids.size).coerceAtLeast(loadedRows.size)
        showCount()
        submitShown(scrollToTop = false)
    }

    private fun launchTrack(row: HistoryListenRow) = launchTrackWithPreference(row.artist, row.title, row.album, row.spotifyUri)

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun accentStyleFor(key: String): Int = Accents.of(key).style

    companion object {
        /** Opens the history showing one player only. */
        const val EXTRA_PLAYER = "player"
        private const val FIRST_PAGE_SIZE = 60
        private const val PAGE_SIZE = 300
    }
}

sealed class HistoryEntry {
    /** A play with its text already prepared. */
    data class Row(val item: HistoryListenRow, val title: String, val sub: String, val time: String, val source: String) : HistoryEntry()
    data class Day(val label: String, val epochDay: Long) : HistoryEntry()
    data class Footer(val label: String) : HistoryEntry()
}

private class HistoryPageAdapter(
    private val artRepo: ArtworkRepository,
    private val scope: kotlinx.coroutines.CoroutineScope,
    private val discogsToken: String,
    private val onDelete: (HistoryListenRow) -> Unit,
    private val onClick: (HistoryListenRow) -> Unit,
) : ListAdapter<HistoryEntry, RecyclerView.ViewHolder>(DIFF) {

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is HistoryEntry.Row -> 0
        is HistoryEntry.Footer -> 1
        is HistoryEntry.Day -> 2
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inf = LayoutInflater.from(parent.context)
        return if (viewType == 0) {
            RowVH(inf.inflate(R.layout.item_history_row, parent, false))
        } else if (viewType == 2) {
            val d = parent.resources.displayMetrics.density
            DayVH(TextView(parent.context).apply {
                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                setPadding(0, (18 * d).toInt(), 0, (6 * d).toInt())
                textSize = 20f
                typeface = DISPLAY_FACE
                setTextColor(parent.context.getColor(R.color.app_text_primary))
                ViewCompat.setAccessibilityHeading(this, true)
            })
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
            is HistoryEntry.Row -> {
                (holder as RowVH).bind(entry)
                // Have the cover a screen ahead in memory before its row arrives.
                (position + AHEAD).takeIf { it < itemCount }?.let { getItem(it) as? HistoryEntry.Row }?.item?.let {
                    artRepo.prefetchSaved(scope, it.artist, it.album.ifBlank { it.title }, ArtHints(albumKnown = it.album.isNotBlank(), track = it.title))
                }
            }
            is HistoryEntry.Day -> (holder as DayVH).tv.text = entry.label
            is HistoryEntry.Footer -> (holder as FooterVH).tv.text = entry.label
        }
    }

    private inner class RowVH(view: View) : RecyclerView.ViewHolder(view) {
        private val art: android.widget.ImageView = view.findViewById(R.id.iv_hist_art)
        private val title: TextView = view.findViewById(R.id.tv_hist_title)
        private val sub: TextView = view.findViewById(R.id.tv_hist_sub)
        private val time: TextView = view.findViewById(R.id.tv_hist_time)

        init { DesignMotion.pressFeedback(view) }

        fun bind(e: HistoryEntry.Row) {
            val r = e.item
            artRepo.bindArtwork(
                imageView = art,
                scope = scope,
                entityType = "album",
                artist = r.artist,
                albumOrTitle = r.album.ifBlank { r.title },
                discogsToken = discogsToken,
                hints = ArtHints(r.spotifyUri, r.recordingMbid, r.releaseMbid, albumKnown = r.album.isNotBlank(), track = r.title),
            )
            title.text = e.title
            sub.text = e.sub
            time.text = e.time
            itemView.setOnClickListener { onClick(r) }
            itemView.setOnLongClickListener { onDelete(r); true }
            ViewCompat.replaceAccessibilityAction(itemView, androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_LONG_CLICK,
                itemView.context.getString(R.string.del_button), null)
        }
    }

    private class DayVH(val tv: TextView) : RecyclerView.ViewHolder(tv)

    private class FooterVH(val tv: TextView) : RecyclerView.ViewHolder(tv)

    companion object {
        private const val AHEAD = 10
        private val DIFF = object : DiffUtil.ItemCallback<HistoryEntry>() {
            override fun areItemsTheSame(oldItem: HistoryEntry, newItem: HistoryEntry): Boolean = when {
                oldItem is HistoryEntry.Row && newItem is HistoryEntry.Row -> oldItem.item.id == newItem.item.id
                oldItem is HistoryEntry.Day && newItem is HistoryEntry.Day -> oldItem.epochDay == newItem.epochDay
                oldItem is HistoryEntry.Footer && newItem is HistoryEntry.Footer -> true
                else -> false
            }

            override fun areContentsTheSame(oldItem: HistoryEntry, newItem: HistoryEntry): Boolean = oldItem == newItem
        }
    }
}
