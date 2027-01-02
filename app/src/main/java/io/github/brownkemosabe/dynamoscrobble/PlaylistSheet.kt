package io.github.brownkemosabe.dynamoscrobble

import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun SettingsActivity.label(value: String, sp: Float, primary: Boolean, medium: Boolean = false) = TextView(this).apply {
    text = value
    textSize = sp
    setTextColor(getColor(if (primary) R.color.app_text_primary else R.color.app_text_secondary))
    if (medium) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
}

private fun monthName() = java.time.LocalDate.now().month.getDisplayName(java.time.format.TextStyle.FULL_STANDALONE, java.util.Locale.getDefault())

/** Opens a mix that is already made: nothing to wait for. */
internal fun SettingsActivity.openMix(m: ReadyMix) {
    val picks = cachedDiscoveryPicks
    val name = getString(m.recipe.title) + " - " + if (m.recipe == Recipe.SEASON) monthName() else java.time.LocalDate.now().format(java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy"))
    showPlaylist(SavedPlaylist(SavedPlaylist.newId(), name, m.tracks, from = mixOrigin(m.recipe, m.tracks)), getString(m.recipe.about), { seed -> db.makePlaylist(m.recipe, seed, picks) }, kept = false)
}

/** The most played songs of the range on screen in Trends. */
internal fun SettingsActivity.playlistFromTrends() {
    val range = selectedTrendsRangeDays
    val zone = java.time.ZoneId.systemDefault()
    val (since, until) = when {
        TrendsRange.isCustom(range) -> TrendsRange.bounds(range, zone)
        range > 0 -> java.time.LocalDate.now(zone).minusDays(range - 1L).atStartOfDay(zone).toEpochSecond() to Long.MAX_VALUE
        else -> 0L to Long.MAX_VALUE
    }
    val period = when {
        TrendsRange.isCustom(range) -> TrendsRange.label(range)
        range > 0 -> getString(R.string.pl_last_days, range)
        else -> getString(R.string.main_all_time)
    }
    preparePlaylist(getString(R.string.pl_top_songs, period), getString(R.string.pl_top_about)) { db.onUsualRecords(PlaylistMaker.best(db.songTotals(since, until))) }
}

private fun SettingsActivity.preparePlaylist(name: String, about: String, make: (Long) -> List<PlaylistTrack>) {
    if (playlistJob?.isActive == true) return
    playlistJob = lifecycleScope.launch {
        val note = launch { delay(500L); Toast.makeText(this@preparePlaylist, R.string.pl_making, Toast.LENGTH_SHORT).show() }
        val tracks = withContext(Dispatchers.IO) { make(System.nanoTime()) }
        note.cancel()
        if (isFinishing || isDestroyed) return@launch
        if (tracks.size < 3) { Toast.makeText(this@preparePlaylist, R.string.pl_not_enough, Toast.LENGTH_LONG).show(); return@launch }
        showPlaylist(SavedPlaylist(SavedPlaylist.newId(), name, tracks), about, null, kept = false)
    }
}

internal fun SettingsActivity.chooseListenBrainzPlaylist() {
    val user = PreferenceManager.getDefaultSharedPreferences(this).getString("verified_username", "").orEmpty().trim()
    val token = getEffectiveLbToken()
    if (user.isBlank() || token.isBlank()) { openListenBrainzAccount(); return }
    if (playlistJob?.isActive == true) return
    playlistJob = lifecycleScope.launch {
        val api = ListenBrainzPlaylists(token, user)
        val note = launch { delay(400L); Toast.makeText(this@chooseListenBrainzPlaylist, R.string.pl_loading, Toast.LENGTH_SHORT).show() }
        val all = withContext(Dispatchers.IO) { api.list() }
        note.cancel()
        if (isFinishing || isDestroyed) return@launch
        if (all.isNullOrEmpty()) { Toast.makeText(this@chooseListenBrainzPlaylist, if (all == null) R.string.pl_lb_unreachable else R.string.pl_lb_none, Toast.LENGTH_LONG).show(); return@launch }
        MaterialAlertDialogBuilder(this@chooseListenBrainzPlaylist).setTitle(R.string.pl_from_lb)
            .setItems(all.map { it.title }.toTypedArray()) { _, i ->
                playlistJob?.cancel()
                playlistJob = lifecycleScope.launch {
                    val got = withContext(Dispatchers.IO) { api.open(all[i].mbid) }
                    if (isFinishing || isDestroyed) return@launch
                    if (got == null) Toast.makeText(this@chooseListenBrainzPlaylist, R.string.pl_lb_unreachable, Toast.LENGTH_LONG).show()
                    else {
                        // An own playlist can be sent back after editing; one made by ListenBrainz becomes the listener's own copy.
                        val own = all[i].creator.equals(user, ignoreCase = true)
                        val source = "lb:" + all[i].mbid
                        val here = withContext(Dispatchers.IO) { PlaylistWriter.settled(); db.savedPlaylists().firstOrNull { (own && it.lbId == all[i].mbid) || it.from == source } }
                        if (isFinishing || isDestroyed) return@launch
                        // Already on this phone, perhaps with changes not sent yet: that copy is the one to open.
                        if (here != null) showPlaylist(here, "", null, kept = true)
                        else showPlaylist(SavedPlaylist(SavedPlaylist.newId(), all[i].title, got.tracks, if (own) all[i].mbid else "", source), getString(R.string.pl_from_lb), null, kept = false)
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null).show()
    }
}

/** A playlist file chosen by the listener. Read on the phone; nothing is sent anywhere. */
internal fun SettingsActivity.openPlaylistFile(uri: android.net.Uri) {
    lifecycleScope.launch {
        val got = withContext(Dispatchers.IO) {
            runCatching {
                contentResolver.openInputStream(uri)?.use { s ->
                    val buf = java.io.ByteArrayOutputStream(); val b = ByteArray(16_384)
                    while (true) { val n = s.read(b); if (n < 0) break; buf.write(b, 0, n); if (buf.size() > 10_000_000) return@use null }
                    PlaylistReader.parse(TextFix.decodeBytes(buf.toByteArray()))
                }
            }.getOrNull()
        }
        if (isFinishing || isDestroyed) return@launch
        if (got == null) Toast.makeText(this@openPlaylistFile, R.string.pl_file_unreadable, Toast.LENGTH_LONG).show()
        else showPlaylist(SavedPlaylist(SavedPlaylist.newId(), got.name.ifBlank { getString(R.string.pl_imported) }, got.tracks), getString(R.string.pl_from_file), null, kept = false)
    }
}

/**
 * The playlist editor: rename, drag into order, remove, add songs. A new mix is a draft until it is kept; the first change keeps
 * it. After that every change is saved as it is made.
 */
internal fun SettingsActivity.showPlaylist(start: SavedPlaylist, about: String, remake: ((Long) -> List<PlaylistTrack>)?, kept: Boolean) {
    var saved = kept
    var lbId = start.lbId
    var deleted = false
    var dirty = false
    val tracks = start.tracks.toMutableList()
    val dialog = BottomSheetDialog(this)
    val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(20), dp(12), 0); setBackgroundColor(getColor(R.color.app_card)) }
    val title = com.google.android.material.textfield.TextInputEditText(this).apply {
        setText(start.name)
        textSize = 20f
        setSingleLine()
        imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
        setTextColor(getColor(R.color.app_text_primary))
        background = null
        setPadding(0, 0, 0, 0)
        contentDescription = getString(R.string.pl_name)
        filters = arrayOf(android.text.InputFilter.LengthFilter(120))
        setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, 0, 0)
    }
    val sub = label("", 14f, primary = false).apply { setPadding(0, dp(2), 0, dp(8)) }
    fun name() = title.text?.toString().orEmpty().trim().ifBlank { start.name }
    var from = start.from
    fun current() = SavedPlaylist(start.id, name(), tracks.toList(), lbId, from)
    lateinit var refresh: () -> Unit
    fun store() { val p = current(); PlaylistWriter.save(db, p) }
    var undoRepeats: com.google.android.material.snackbar.Snackbar? = null
    fun changed() { if (deleted) return; undoRepeats?.dismiss(); undoRepeats = null; dirty = true; if (!saved) { saved = true; Toast.makeText(this, R.string.pl_kept, Toast.LENGTH_SHORT).show() }; store(); refresh() }

    val rv = androidx.recyclerview.widget.RecyclerView(this).apply {
        layoutManager = androidx.recyclerview.widget.LinearLayoutManager(context)
        clipToPadding = false
        setPadding(0, 0, 0, dp(24))
    }
    lateinit var drag: androidx.recyclerview.widget.ItemTouchHelper
    fun remove(at: Int) {
        val gone = tracks.removeAt(at); rv.adapter?.notifyItemRemoved(at); changed()
        com.google.android.material.snackbar.Snackbar.make(root, getString(R.string.pl_removed, gone.title), 5_000)
            .setAction(R.string.pl_undo) { val i = at.coerceAtMost(tracks.size); tracks.add(i, gone); rv.adapter?.notifyItemInserted(i); changed() }.show()
    }
    val adapter = PlaylistRows(this, tracks,
        onPlay = { launchTrackWithPreference(it.artist, it.title, it.album, it.spotifyUri) },
        onRemove = { remove(it) },
        onGrab = { drag.startDrag(it) },
        onMove = { from, to -> tracks.add(to, tracks.removeAt(from)); rv.adapter?.notifyItemMoved(from, to); changed() })
    drag = androidx.recyclerview.widget.ItemTouchHelper(object : androidx.recyclerview.widget.ItemTouchHelper.SimpleCallback(
        androidx.recyclerview.widget.ItemTouchHelper.UP or androidx.recyclerview.widget.ItemTouchHelper.DOWN, androidx.recyclerview.widget.ItemTouchHelper.START) {
        private var moved = false
        override fun isLongPressDragEnabled() = true
        override fun onMove(v: androidx.recyclerview.widget.RecyclerView, a: androidx.recyclerview.widget.RecyclerView.ViewHolder, b: androidx.recyclerview.widget.RecyclerView.ViewHolder): Boolean {
            val from = a.adapterPosition; val to = b.adapterPosition
            if (from < 0 || to < 0) return false
            undoRepeats?.dismiss()
            tracks.add(to, tracks.removeAt(from)); v.adapter?.notifyItemMoved(from, to); moved = true
            return true
        }
        override fun onSwiped(v: androidx.recyclerview.widget.RecyclerView.ViewHolder, d: Int) { v.adapterPosition.takeIf { it >= 0 }?.let { remove(it) } }
        override fun onChildDraw(c: android.graphics.Canvas, v: androidx.recyclerview.widget.RecyclerView, h: androidx.recyclerview.widget.RecyclerView.ViewHolder, dx: Float, dy: Float, state: Int, active: Boolean) {
            if (state == androidx.recyclerview.widget.ItemTouchHelper.ACTION_STATE_SWIPE) h.itemView.alpha = 1f - (kotlin.math.abs(dx) / h.itemView.width).coerceIn(0f, 0.8f)
            super.onChildDraw(c, v, h, dx, dy, state, active)
        }
        override fun onSelectedChanged(v: androidx.recyclerview.widget.RecyclerView.ViewHolder?, state: Int) { super.onSelectedChanged(v, state); if (v != null && state == androidx.recyclerview.widget.ItemTouchHelper.ACTION_STATE_DRAG) { DesignMotion.tick(v.itemView); v.itemView.alpha = 0.85f } }
        override fun clearView(v: androidx.recyclerview.widget.RecyclerView, h: androidx.recyclerview.widget.RecyclerView.ViewHolder) { super.clearView(v, h); h.itemView.alpha = 1f; if (moved) { moved = false; changed() } }
    })
    rv.adapter = adapter
    drag.attachToRecyclerView(rv)

    fun button(textRes: Int, filled: Boolean, onClick: (MaterialButton) -> Unit) = MaterialButton(this, null, if (filled) com.google.android.material.R.attr.materialButtonStyle else com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
        text = getString(textRes)
        textSize = 14f
        // Looks 34dp tall and still takes a 48dp touch.
        minHeight = dp(48); minimumHeight = dp(48)
        insetTop = dp(7); insetBottom = dp(7)
        minWidth = 0; minimumWidth = 0
        setPadding(dp(16), 0, dp(16), 0)
        maxLines = 1
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) }
        setOnClickListener { onClick(this) }
    }
    val keep = button(R.string.pl_keep, filled = true) { changed() }
    fun addSongs() { showSongFinder(tracks.toList()) { t -> tracks.add(t); rv.adapter?.notifyItemInserted(tracks.size - 1); rv.scrollToPosition(tracks.size - 1); changed() } }
    val add = button(R.string.pl_add, filled = true) { addSongs() }
    val again = button(R.string.pl_again, filled = false) { b ->
        b.isEnabled = false
        b.setText(R.string.pl_mixing)
        lifecycleScope.launch {
            val next = withContext(Dispatchers.IO) { remake?.invoke(System.nanoTime()).orEmpty() }
            b.isEnabled = true
            b.setText(R.string.pl_again)
            if (next.isNotEmpty() && !saved) { from = ""; tracks.clear(); tracks.addAll(next); rv.adapter?.notifyDataSetChanged(); rv.scrollToPosition(0); refresh() }
        }
    }
    val more = MaterialButton(this, null, com.google.android.material.R.attr.materialIconButtonStyle).apply {
        setIconResource(R.drawable.ic_more_vert)
        contentDescription = getString(R.string.pl_more_actions)
        minWidth = dp(48); minHeight = dp(48)
    }
    more.setOnClickListener {
        val actions = buildList<Pair<Int, () -> Unit>> {
            if (add.visibility != View.VISIBLE) add(R.string.pl_add to { addSongs() })
            if (tracks.isNotEmpty()) {
                add((if (lbId.isBlank()) R.string.pl_to_lb else R.string.pl_update_lb) to { sendPlaylist(current()) { id -> lbId = id; if (!saved && !deleted && dialog.isShowing) changed() } })
                add(R.string.pl_save_file to { savePlaylistFile(name(), tracks.toList(), lbId) })
                add(R.string.pl_to_list to { lifecycleScope.launch {
                    val n = withContext(Dispatchers.IO) { db.addAllToListeningList(tracks.toList(), name()) }
                    Toast.makeText(this@showPlaylist, resources.getQuantityString(R.plurals.pl_added, n, n), Toast.LENGTH_SHORT).show()
                    if (selectedDiscoverFilter == "Listening List") renderDiscoverCards()
                }; Unit })
            }
            // Never taken out unasked: a repeat can be meant.
            if (SameSong.repeats(tracks).isNotEmpty()) add(R.string.pl_remove_repeats to {
                val before = tracks.toList()
                val gone = SameSong.repeats(before).toSet()
                tracks.clear(); tracks.addAll(before.filterIndexed { i, _ -> i !in gone })
                rv.adapter?.notifyDataSetChanged(); changed()
                // Any later change withdraws the offer, so Undo never overwrites it.
                undoRepeats = com.google.android.material.snackbar.Snackbar.make(root, resources.getQuantityString(R.plurals.pl_repeats_removed, gone.size, gone.size), 6_000)
                    .setAction(R.string.pl_undo) { undoRepeats = null; tracks.clear(); tracks.addAll(before); rv.adapter?.notifyDataSetChanged(); changed() }.also { it.show() }
            })
            if (saved) add(R.string.pl_delete to {
                MaterialAlertDialogBuilder(this@showPlaylist).setTitle(getString(R.string.pl_delete_ask, name())).setMessage(R.string.pl_delete_note)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.pl_delete) { _, _ -> deleted = true; saved = false; PlaylistWriter.delete(db, start.id); dialog.dismiss() }.show()
                Unit
            })
            if (tracks.isNotEmpty()) add(R.string.guide_button to { showPlaylistGuide(lbId, asked = true) })
        }
        MaterialAlertDialogBuilder(this).setItems(actions.map { getString(it.first) }.toTypedArray()) { _, i -> actions[i].second() }.show()
    }
    refresh = {
        sub.text = listOf(resources.getQuantityString(R.plurals.pl_songs, tracks.size, tracks.size), if (saved) getString(R.string.pl_drag_hint) else about).filter { it.isNotBlank() }.joinToString(" \u2022 ")
        keep.visibility = if (saved || tracks.isEmpty()) View.GONE else View.VISIBLE
        add.visibility = if (saved || tracks.isEmpty()) View.VISIBLE else View.GONE
        again.visibility = if (saved || remake == null) View.GONE else View.VISIBLE
    }
    title.setOnEditorActionListener { v, _, _ -> v.clearFocus(); getSystemService(android.view.inputmethod.InputMethodManager::class.java).hideSoftInputFromWindow(v.windowToken, 0); true }
    title.setOnFocusChangeListener { _, has -> if (!has && name() != start.name) changed() }
    root.addView(title)
    root.addView(sub)
    root.addView(LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; addView(keep); addView(again); addView(add); addView(View(context), LinearLayout.LayoutParams(0, 1, 1f)); addView(more); setPadding(0, 0, 0, dp(6)) })
    root.addView(rv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
    root.isFocusableInTouchMode = true
    refresh()
    dialog.setContentView(root, android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, resources.displayMetrics.heightPixels * 9 / 10))
    dialog.setOnDismissListener { if (!deleted && (saved && dirty || name() != start.name)) store(); refreshPlaylistRow() }
    dialog.showExpanded()
}

/** Song rows: tap to play, drag the handle, or remove. */
private class PlaylistRows(
    private val act: SettingsActivity,
    private val tracks: List<PlaylistTrack>,
    private val onPlay: (PlaylistTrack) -> Unit,
    private val onRemove: (Int) -> Unit,
    private val onGrab: (androidx.recyclerview.widget.RecyclerView.ViewHolder) -> Unit,
    private val onMove: (Int, Int) -> Unit,
) : androidx.recyclerview.widget.RecyclerView.Adapter<PlaylistRows.Row>() {
    class Row(v: LinearLayout, val handle: TextView, val body: LinearLayout, val title: TextView, val artist: TextView, val art: android.widget.ImageView, val heart: android.widget.ImageButton) : androidx.recyclerview.widget.RecyclerView.ViewHolder(v)

    override fun getItemCount() = tracks.size

    /** Read once when the sheet opens, then kept in step with the taps. */
    private val hearts = Marks.all(act, Marks.HEARTS).mapTo(HashSet()) { it.key }

    init {
        // Songs loved before, read off the main thread; their hearts fill when it is done.
        act.lifecycleScope.launch {
            val more = withContext(Dispatchers.IO) { DynamoDbHelper.get(act).heartKeys() }
            if (hearts.addAll(more)) notifyDataSetChanged()
        }
    }

    override fun onCreateViewHolder(parent: android.view.ViewGroup, type: Int): Row = act.run {
        fun one(sp: Float, primary: Boolean) = label("", sp, primary).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        fun mark(s: String) = label(s, 20f, primary = false).apply { gravity = Gravity.CENTER; minWidth = dp(44); minHeight = dp(52) }
        val t = one(15f, true); val a = one(13f, false)
        val handle = mark("\u2261")
        val art = android.widget.ImageView(this).apply { layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(12) }; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(56); isClickable = true; isFocusable = true; addView(t); addView(a); DesignMotion.pressFeedback(this) }
        val row = LinearLayout(this).apply {
            layoutParams = androidx.recyclerview.widget.RecyclerView.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
            setBackgroundColor(getColor(R.color.app_card))
            gravity = Gravity.CENTER_VERTICAL
            addView(art)
            addView(body, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        val heart = heartButton()
        row.addView(heart); row.addView(handle)
        Row(row, handle, body, t, a, art, heart)
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    override fun onBindViewHolder(h: Row, position: Int) {
        val t = tracks[position]
        h.title.text = t.title
        h.artist.text = t.artist
        h.body.setOnClickListener { onPlay(t) }
        val mark = Marks.Mark(Marks.TRACK, t.artist, t.title, t.recordingMbid)
        act.bindHeart(h.heart, mark, mark.key in hearts) { on -> if (on) hearts.add(mark.key) else hearts.remove(mark.key) }
        ArtworkRepository.get(act).bindArtwork(h.art, act.lifecycleScope, "album", t.artist, t.album.ifBlank { t.title },
            hints = ArtHints(t.spotifyUri, t.recordingMbid, albumKnown = t.album.isNotBlank(), track = t.title))
        androidx.core.view.ViewCompat.replaceAccessibilityAction(h.itemView, androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_DISMISS, act.getString(R.string.pl_remove_named, t.title)) { _, _ ->
            h.adapterPosition.takeIf { it >= 0 }?.let(onRemove); true }
        h.handle.contentDescription = act.getString(R.string.pl_move_named, t.title)
        h.handle.setOnTouchListener { _, e -> if (e.actionMasked == android.view.MotionEvent.ACTION_DOWN) onGrab(h); false }
        // Dragging is not possible with a screen reader; the same move is offered as actions.
        androidx.core.view.ViewCompat.replaceAccessibilityAction(h.itemView, androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_SCROLL_BACKWARD, act.getString(R.string.pl_move_up)) { _, _ ->
            val p = h.adapterPosition; if (p > 0) onMove(p, p - 1); true }
        androidx.core.view.ViewCompat.replaceAccessibilityAction(h.itemView, androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_SCROLL_FORWARD, act.getString(R.string.pl_move_down)) { _, _ ->
            val p = h.adapterPosition; if (p in 0 until tracks.size - 1) onMove(p, p + 1); true }
    }
}

/** Finds songs in the history, or takes "Artist - Title" for one that is not there yet. Stays open to add several. */
private fun SettingsActivity.showSongFinder(have: List<PlaylistTrack>, onAdd: (PlaylistTrack) -> Unit) {
    val index = lifecycleScope.async(Dispatchers.Default) { SongIndex(have) }
    val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    val field = com.google.android.material.textfield.TextInputEditText(this).apply { hint = getString(R.string.pl_find_hint); setSingleLine() }
    val body = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(8), dp(20), 0)
        addView(field)
        addView(androidx.core.widget.NestedScrollView(context).apply { addView(list) }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(320)))
    }
    fun show(found: List<PlaylistTrack>, added: SongIndex) {
        list.removeAllViews()
        for (t in found) list.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(52)
            isClickable = true
            isFocusable = true
            val state = label(if (added.has(t)) getString(R.string.pl_in_list) else t.artist, 14f, primary = false).apply { maxLines = 1 }
            addView(label(t.title, 16f, primary = true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
            addView(state)
            DesignMotion.pressFeedback(this)
            setOnClickListener { if (!added.has(t)) { added.add(t); DesignMotion.tick(this); state.text = getString(R.string.pl_in_list); onAdd(t) } }
        })
    }
    var job: kotlinx.coroutines.Job? = null
    field.addTextChangedListener(object : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
        override fun afterTextChanged(e: android.text.Editable?) {
            val q = e?.toString().orEmpty().trim()
            job?.cancel()
            job = lifecycleScope.launch {
                delay(220L)
                val typed = q.split(" - ", limit = 2).takeIf { it.size == 2 && it.all { p -> p.isNotBlank() } }?.let { PlaylistTrack(TextFix.line(it[0]), TextFix.line(it[1])) }
                val found = if (q.length < 2) emptyList() else withContext(Dispatchers.IO) { runCatching { db.findSongs(q.replace(" - ", " ")) }.getOrDefault(emptyList()) }
                show(found + listOfNotNull(typed?.takeIf { t -> found.none { SameSong.same(it, t) } }), index.await())
            }
        }
    })
    MaterialAlertDialogBuilder(this).setTitle(R.string.pl_add).setView(body).setPositiveButton(R.string.pl_done, null).setOnDismissListener { job?.cancel() }.show()
}

/** From a song page: into one of the listener's playlists, or a new one. */
internal fun androidx.appcompat.app.AppCompatActivity.addToPlaylist(t: PlaylistTrack) {
    lifecycleScope.launch {
        val db = DynamoDbHelper.get(this@addToPlaylist)
        val mine = withContext(Dispatchers.IO) { db.savedPlaylists() }
        if (isFinishing || isDestroyed) return@launch
        MaterialAlertDialogBuilder(this@addToPlaylist).setTitle(R.string.pl_add_to)
            .setItems((mine.map { it.name } + getString(R.string.pl_new)).toTypedArray()) { _, i ->
                lifecycleScope.launch {
                    val p = mine.getOrNull(i) ?: SavedPlaylist(SavedPlaylist.newId(), getString(R.string.pl_new_name), emptyList())
                    val fresh = p.tracks.none { SameSong.same(it, t) }
                    if (fresh) {
                        PlaylistWriter.save(db, p.copy(tracks = p.tracks + t)); PlaylistWriter.settled()
                        (this@addToPlaylist as? SettingsActivity)?.refreshPlaylistRow()
                    }
                    Toast.makeText(this@addToPlaylist, getString(if (fresh) R.string.pl_added_to else R.string.pl_already_in, p.name), Toast.LENGTH_SHORT).show()
                }
            }.setNegativeButton(android.R.string.cancel, null).show()
    }
}

/** Playlists on their way to ListenBrainz, so a second tap cannot create a second copy. */
private val sendingPlaylists: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

/** Asks first, then creates or updates a playlist on the listener's own account. Songs without a MusicBrainz id are looked up. */
private fun SettingsActivity.sendPlaylist(p: SavedPlaylist, onSent: (String) -> Unit) {
    val user = PreferenceManager.getDefaultSharedPreferences(this).getString("verified_username", "").orEmpty().trim()
    val token = getEffectiveLbToken()
    if (user.isBlank() || token.isBlank()) { openListenBrainzAccount(); return }
    val isNew = p.lbId.isBlank()
    MaterialAlertDialogBuilder(this).setTitle(if (isNew) R.string.pl_to_lb else R.string.pl_update_lb)
        .setMessage(getString(if (isNew) R.string.pl_send_ask else R.string.pl_update_ask, p.name, user))
        .setNegativeButton(android.R.string.cancel, null)
        .setPositiveButton(if (isNew) R.string.pl_send else R.string.pl_update) { _, _ ->
            if (!sendingPlaylists.add(p.id)) return@setPositiveButton
            Toast.makeText(this, R.string.pl_sending, Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                val sp = applicationContext.getSharedPreferences("dynamo_mbid_stores", android.content.Context.MODE_PRIVATE)
                val matcher = MbidMatcher(MbidStore({ sp.getString("mbid_match_store_v1", null) }, { sp.edit().putString("mbid_match_store_v1", it).apply() }), ListenBrainzClient.defaultClient())
                val (id, sent) = withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) { try {
                    val ready = p.tracks.map { t ->
                        if (t.recordingMbid.isNotBlank()) t
                        else runCatching { matcher.resolve(token, t.artist, t.title) }.getOrNull()?.takeIf { it.found && !it.partial }?.let { t.copy(recordingMbid = it.recordingMbid) } ?: t
                    }.filter { it.recordingMbid.isNotBlank() }
                    val api = ListenBrainzPlaylists(token, user)
                    when {
                        ready.isEmpty() -> null to 0
                        // A reply that was lost last time leaves a copy behind: that one is updated, not joined by a second.
                        isNew -> (api.sentBefore(p.name, ready)?.let { Created(it, ready.size) } ?: api.create(p.name, ready)).let { it?.id to (it?.sent ?: ready.size) }
                        else -> (if (api.update(p.lbId, p.name, ready)) p.lbId else null) to ready.size
                    }.also { (got, _) -> if (isNew && got != null) PlaylistWriter.sent(db, p.id, got) }
                } finally { sendingPlaylists.remove(p.id) } }
                if (isFinishing || isDestroyed) return@launch
                if (id == null) { Toast.makeText(this@sendPlaylist, if (sent == 0) R.string.pl_none_matched else R.string.pl_lb_unreachable, Toast.LENGTH_LONG).show(); return@launch }
                onSent(id)
                MaterialAlertDialogBuilder(this@sendPlaylist).setTitle(R.string.pl_sent_title).setMessage(getString(R.string.pl_sent, sent, p.tracks.size))
                    .setPositiveButton(R.string.pl_open) { _, _ -> openWebLink("https://listenbrainz.org/playlist/$id/") }
                    .setNegativeButton(R.string.guide_button) { _, _ -> showPlaylistGuide(id, asked = true) }
                    .setNeutralButton(R.string.ui_ok, null).show()
            }
        }.show()
}

private fun SettingsActivity.savePlaylistFile(name: String, tracks: List<PlaylistTrack>, lbId: String) {
    pendingPlaylistLb = lbId
    val formats = listOf("CSV", "JSON", "JSPF")
    MaterialAlertDialogBuilder(this).setTitle(R.string.pl_save_file)
        .setItems(formats.map { getString(if (it == "JSPF") R.string.pl_format_jspf else R.string.pl_format_any, it) }.toTypedArray()) { _, i ->
            val items = tracks.map { it.toListItem() }
            val creator = PreferenceManager.getDefaultSharedPreferences(this).getString("verified_username", "").orEmpty().ifBlank { getString(R.string.jspf_creator_fallback) }
            pendingPlaylistText = when (formats[i]) {
                "CSV" -> ListeningListExporter.toCsv(items)
                "JSON" -> ListeningListExporter.toJson(items)
                else -> ListenBrainzPlaylists.createBody(name, tracks, creator)
            }
            playlistSaver.launch(name.replace(Regex("[\\\\/:*?\"<>|]"), "-") + "." + formats[i].lowercase())
        }.setNegativeButton(android.R.string.cancel, null).show()
}

internal fun SettingsActivity.writePlaylistFile(uri: android.net.Uri) {
    val body = pendingPlaylistText ?: return
    pendingPlaylistText = null
    lifecycleScope.launch {
        val ok = withContext(Dispatchers.IO) { runCatching { contentResolver.openOutputStream(uri)!!.use { it.write(body.toByteArray(Charsets.UTF_8)) } }.isSuccess }
        Toast.makeText(this@writePlaylistFile, if (ok) R.string.pl_saved else R.string.export_failed_generic, Toast.LENGTH_SHORT).show()
        if (ok) showPlaylistGuide(pendingPlaylistLb)
    }
}
