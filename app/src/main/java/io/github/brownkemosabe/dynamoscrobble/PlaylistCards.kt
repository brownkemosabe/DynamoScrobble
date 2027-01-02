package io.github.brownkemosabe.dynamoscrobble

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** A mix that is already made when the listener sees its card. */
data class ReadyMix(val recipe: Recipe, val tracks: List<PlaylistTrack>)

/** Names a set of songs, whatever their order, so a kept mix is recognised as the one still on offer. */
internal fun mixOrigin(recipe: Recipe, tracks: List<PlaylistTrack>) = "mix:${recipe.name}:" + tracks.map { it.key }.sorted().hashCode()

/** Mixes the listener has not kept yet. Their own copy stands for the ones they have. */
internal fun mixesToOffer(mine: List<SavedPlaylist>, mixes: List<ReadyMix>): List<ReadyMix> {
    val kept = mine.map { it.from }.filter { it.isNotBlank() }.toSet()
    return mixes.filter { mixOrigin(it.recipe, it.tracks) !in kept }
}

/** The ready-made mixes: built ahead of time, stored, and made afresh each day or after enough new listening. */
internal object ReadyMixes {
    private const val KEY = "ready_mixes"
    private const val MIN_SONGS = 5
    private const val NEW_PLAYS = 25

    fun encode(stamp: String, mixes: List<ReadyMix>): String = JSONObject().put("s", stamp).put("m", JSONArray().also { a ->
        for (m in mixes) a.put(JSONObject().put("r", m.recipe.name).put("p", SavedPlaylist("", "", m.tracks).toJson()))
    }).toString()

    fun decode(s: String?): Pair<String, List<ReadyMix>> = runCatching {
        val o = JSONObject(s!!); val a = o.getJSONArray("m")
        o.getString("s") to (0 until a.length()).mapNotNull { i ->
            val m = a.getJSONObject(i)
            val r = Recipe.entries.firstOrNull { it.name == m.getString("r") } ?: return@mapNotNull null
            SavedPlaylist.fromJson(m.getString("p"))?.let { ReadyMix(r, it.tracks) }
        }
    }.getOrDefault("" to emptyList())

    fun stored(db: DynamoDbHelper): List<ReadyMix> = decode(db.getAppState(KEY)).second

    /** Changes once a day, with every [NEW_PLAYS] plays, and when Discover has new suggestions. */
    private fun stamp(db: DynamoDbHelper, picks: List<DiscoveryPick>) =
        "m4|${java.time.LocalDate.now()}|${(db.historyCount() - db.leftOutIds().size) / NEW_PLAYS}|${db.leftOutIds().hashCode()}|${picks.filter { it.recordingMbid.isNotBlank() }.map { it.recordingMbid }.hashCode()}"

    @Synchronized fun upToDate(db: DynamoDbHelper, picks: List<DiscoveryPick>): List<ReadyMix> {
        val want = stamp(db, picks)
        val (have, old) = decode(db.getAppState(KEY))
        if (have == want) return old
        val seed = System.nanoTime()
        val made = Recipe.entries.map { ReadyMix(it, db.onUsualRecords(db.makePlaylist(it, seed, picks))) }.filter { it.tracks.size >= MIN_SONGS }
        db.putAppState(KEY, encode(want, made))
        return made
    }
}

private const val PLAYLIST_ROW = "playlist_row"
private const val PREVIEW_ROWS = 4

private sealed interface PlaylistCard {
    data class Mine(val p: SavedPlaylist) : PlaylistCard
    data class Mix(val m: ReadyMix) : PlaylistCard
    data object Start : PlaylistCard
}

/** The last row of Discover: the listener's playlists, today's mixes, and a card to start or bring in one. */
internal fun SettingsActivity.addPlaylistRow() {
    val sec = layoutInflater.inflate(R.layout.item_crate_section, discoverCardsContainer, false)
    sec.tag = PLAYLIST_ROW
    sec.findViewById<TextView>(R.id.tv_crate_section_title).setText(R.string.pl_title)
    sec.findViewById<TextView>(R.id.tv_crate_section_sub).setText(R.string.pl_row_about)
    sec.findViewById<RecyclerView>(R.id.rv_crate_carousel).apply {
        layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
        itemAnimator = null
        overScrollMode = View.OVER_SCROLL_NEVER
        isNestedScrollingEnabled = false
        adapter = PlaylistCards(this@addPlaylistRow)
    }
    discoverCardsContainer.addView(sec)
    refreshPlaylistRow()
}

/** Shows what is stored at once, then swaps in fresher mixes if any are due. */
internal fun SettingsActivity.refreshPlaylistRow() {
    val sec = discoverCardsContainer.findViewWithTag<View>(PLAYLIST_ROW) ?: return
    val cards = sec.findViewById<RecyclerView>(R.id.rv_crate_carousel).adapter as PlaylistCards
    lifecycleScope.launch {
        fun show(mine: List<SavedPlaylist>, all: List<ReadyMix>) {
            val mixes = mixesToOffer(mine, all)
            if (isFinishing || isDestroyed) return
            cards.submit(mine.map { PlaylistCard.Mine(it) } + mixes.map { PlaylistCard.Mix(it) } + PlaylistCard.Start)
            sec.findViewById<TextView>(R.id.tv_crate_section_count).text = "${mine.size + mixes.size}"
        }
        val (mine, old) = withContext(Dispatchers.IO) { PlaylistWriter.settled(); db.savedPlaylists() to ReadyMixes.stored(db) }
        show(mine, old)
        val picks = cachedDiscoveryPicks
        val fresh = withContext(Dispatchers.IO) { runCatching { ReadyMixes.upToDate(db, picks) }.getOrDefault(old) }
        if (fresh != old) show(withContext(Dispatchers.IO) { PlaylistWriter.settled(); db.savedPlaylists() }, fresh)
    }
}

private class PlaylistCards(private val act: SettingsActivity) : RecyclerView.Adapter<PlaylistCards.Card>() {
    private class Line(val row: LinearLayout, val art: ImageView, val title: TextView, val artist: TextView)
    class Card(v: View, val title: TextView, val sub: TextView, private val lineViews: Any) : RecyclerView.ViewHolder(v) {
        @Suppress("UNCHECKED_CAST") internal fun <T> lines() = lineViews as List<T>
    }

    private var items: List<PlaylistCard> = emptyList()

    @android.annotation.SuppressLint("NotifyDataSetChanged")
    fun submit(next: List<PlaylistCard>) { if (next != items) { items = next; notifyDataSetChanged() } }

    override fun getItemCount() = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Card = act.run {
        fun one(sp: Float, primary: Boolean, medium: Boolean = false) = label("", sp, primary, medium).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        val title = one(16f, true, true); val sub = one(12f, false)
        val lines = List(PREVIEW_ROWS) {
            val art = ImageView(this).apply { layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(12) }; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
            val t = one(14f, true); val a = one(12f, false)
            Line(LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(48)
                addView(art)
                addView(LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; addView(t); addView(a) }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }, art, t, a)
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), dp(8), dp(10))
            addView(title); addView(sub.apply { setPadding(0, dp(2), 0, dp(6)) })
            lines.forEach { addView(it.row) }
        }
        // Wide enough to read, narrow enough that the next card shows there is more to the side.
        val width = minOf(resources.displayMetrics.widthPixels * 3 / 4, dp(320))
        val card = com.google.android.material.card.MaterialCardView(this).apply {
            layoutParams = RecyclerView.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(10) }
            radius = dp(8).toFloat()
            cardElevation = 0f
            strokeWidth = 0
            setCardBackgroundColor(android.graphics.Color.TRANSPARENT)
            addView(body)
            DesignMotion.pressFeedback(this)
        }
        Card(card, title, sub, lines)
    }

    override fun onBindViewHolder(h: Card, position: Int) = act.run {
        val lines = h.lines<Line>()
        h.itemView.setOnClickListener(null); h.itemView.isClickable = false
        fun songs(name: String, about: String, tracks: List<PlaylistTrack>, open: () -> Unit) {
            h.title.text = name
            h.sub.text = about
            h.itemView.contentDescription = "$name. $about"
            h.itemView.setOnClickListener { open() }
            val art = ArtworkRepository.get(this)
            lines.forEachIndexed { i, l ->
                val t = tracks.getOrNull(i)
                l.row.setOnClickListener(null); l.row.isClickable = false
                l.row.visibility = if (t == null) View.INVISIBLE else View.VISIBLE
                l.art.visibility = View.VISIBLE
                l.artist.visibility = View.VISIBLE
                if (t == null) return@forEachIndexed
                l.title.text = t.title
                l.artist.text = t.artist
                art.bindArtwork(l.art, lifecycleScope, "album", t.artist, t.album.ifBlank { t.title },
                    hints = ArtHints(t.spotifyUri, t.recordingMbid, albumKnown = t.album.isNotBlank(), track = t.title))
            }
        }
        when (val c = items[position]) {
            is PlaylistCard.Mine -> songs(c.p.name, resources.getQuantityString(R.plurals.pl_songs, c.p.tracks.size, c.p.tracks.size) + " \u2022 " + getString(R.string.pl_yours_one), c.p.tracks) {
                // The stored one, not the card's: a song may have been added since the card was drawn.
                lifecycleScope.launch {
                    val now = withContext(Dispatchers.IO) { PlaylistWriter.settled(); db.savedPlaylists().firstOrNull { it.id == c.p.id } }
                    if (now != null && !isFinishing && !isDestroyed) showPlaylist(now, "", null, kept = true)
                }
            }
            is PlaylistCard.Mix -> songs(getString(c.m.recipe.title), getString(c.m.recipe.about), c.m.tracks) { openMix(c.m) }
            PlaylistCard.Start -> {
                h.title.setText(R.string.pl_start)
                h.sub.setText(R.string.pl_start_about)
                h.itemView.contentDescription = null
                val choices = listOf<Pair<Int, () -> Unit>>(
                    R.string.pl_new to { showPlaylist(SavedPlaylist(SavedPlaylist.newId(), getString(R.string.pl_new_name), emptyList()), "", null, kept = false) },
                    R.string.pl_from_lb to { chooseListenBrainzPlaylist() },
                    R.string.pl_from_file to { playlistOpener.launch(arrayOf("*/*")) },
                )
                lines.forEachIndexed { i, l ->
                    val x = choices.getOrNull(i)
                    l.row.visibility = if (x == null) View.INVISIBLE else View.VISIBLE
                    l.art.visibility = View.GONE
                    l.artist.visibility = View.GONE
                    if (x != null) { l.title.setText(x.first); l.row.isClickable = true; l.row.setOnClickListener { x.second() } }
                }
            }
        }
    }
}
