package io.github.brownkemosabe.dynamoscrobble

import android.view.View
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Keeps a song's heart: on the phone always, and on the listener's ListenBrainz page when the song can be matched. */
internal fun AppCompatActivity.heartSong(m: Marks.Mark, on: Boolean, said: (Int) -> Unit) {
    lifecycleScope.launch {
        val message = withContext(Dispatchers.IO) {
            Marks.put(this@heartSong, Marks.HEARTS, m, on)
            val db = DynamoDbHelper.get(this@heartSong)
            db.setLoved(TrackNormalizer.normalizeArtist(m.artist), TrackNormalizer.normalizeTitle(m.title), on)
            val enabled = androidx.preference.PreferenceManager.getDefaultSharedPreferences(this@heartSong).getBoolean("enable_listenbrainz", true)
            val token = if (enabled) SecurePrefs.getSecret(this@heartSong, "lb_token") else ""
            if (token.isBlank()) return@withContext R.string.love_phone_only
            val id = m.mbid.ifBlank { db.songMarks(TrackNormalizer.normalizeArtist(m.artist), TrackNormalizer.normalizeTitle(m.title)).first }.ifBlank {
                val sp = applicationContext.getSharedPreferences("dynamo_mbid_stores", android.content.Context.MODE_PRIVATE)
                val matcher = MbidMatcher(MbidStore({ sp.getString("mbid_match_store_v1", null) }, { sp.edit().putString("mbid_match_store_v1", it).apply() }), ListenBrainzClient.defaultClient())
                runCatching { matcher.resolve(token, m.artist, m.title) }.getOrNull()?.takeIf { it.found && !it.partial }?.recordingMbid.orEmpty()
            }
            if (id.isBlank()) R.string.love_no_match
            else if (ListenBrainzClient(java.io.File(filesDir, "love_unused")).submitFeedback(token, id, if (on) 1 else 0) is SubmitResult.Success) R.string.love_sent else R.string.love_failed
        }
        if (!isFinishing && !isDestroyed) said(message)
    }
}

/** The small heart beside a song on Now. */
internal fun AppCompatActivity.songHeart(p: HistoryListenRow, hearts: Set<String>): ImageButton {
    val m = Marks.Mark(Marks.TRACK, p.artist, p.title, p.recordingMbid)
    var on = p.loved || m.key in hearts
    val d = resources.displayMetrics.density
    return ImageButton(this).apply {
        layoutParams = LinearLayout.LayoutParams((48 * d).toInt(), (48 * d).toInt())
        setBackgroundColor(android.graphics.Color.TRANSPARENT)
        fun draw() {
            setImageResource(if (on) R.drawable.ic_heart_filled else R.drawable.ic_heart)
            contentDescription = getString(if (on) R.string.heart_on else R.string.heart_off, TextFix.line(p.title))
        }
        draw()
        setOnClickListener {
            on = !on; draw(); DesignMotion.tick(this)
            heartSong(m, on) { android.widget.Toast.makeText(context, it, android.widget.Toast.LENGTH_SHORT).show() }
        }
    }
}

/** The heart and "On my shelf" for an artist, an album or a song, as two quiet buttons side by side. */
internal fun AppCompatActivity.marksRow(m: Marks.Mark, root: View, withHeart: Boolean = true): View {
    val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    val buttons = LinearLayout(this).apply { isBaselineAligned = false }
    val note = TextView(this).apply { textSize = 12f; setTextColor(getColor(R.color.app_text_secondary)); visibility = View.GONE }
    fun quiet() = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
        minHeight = (48 * resources.displayMetrics.density).toInt()
        isEnabled = false
    }
    val heart = quiet()
    val shelf = quiet()
    val gap = (8 * resources.displayMetrics.density).toInt()
    if (withHeart) buttons.addView(heart, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = gap })
    buttons.addView(shelf, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    row.addView(buttons)
    row.addView(note)
    var hearted = false
    var shelved = false
    fun draw() {
        heart.text = getString(if (hearted) R.string.song_loved else R.string.song_love)
        heart.setIconResource(if (hearted) R.drawable.ic_heart_filled else R.drawable.ic_heart)
        shelf.text = getString(if (shelved) R.string.shelf_on else R.string.shelf_add)
        shelf.icon = if (shelved) androidx.core.content.ContextCompat.getDrawable(this, R.drawable.ic_tick) else null
    }
    draw()
    lifecycleScope.launch {
        var onPhone = 0
        withContext(Dispatchers.IO) {
            val hearts = Marks.all(this@marksRow, Marks.HEARTS)
            hearted = if (m.kind == Marks.ARTIST) Marks.artistHearted(hearts, m.artist) else hearts.any { it.key == m.key }
            shelved = Marks.shelved(this@marksRow, m)
            if (m.kind == Marks.ALBUM) onPhone = Marks.songsOnPhone(this@marksRow, m.artist, m.title)
        }
        if (onPhone > 0) { note.text = resources.getQuantityString(R.plurals.shelf_have, onPhone, onPhone); note.visibility = View.VISIBLE }
        heart.isEnabled = true; shelf.isEnabled = true
        draw()
    }
    heart.setOnClickListener {
        val want = !hearted
        hearted = want; draw(); DesignMotion.tick(heart)
        if (m.kind == Marks.TRACK) heartSong(m, want) { Snackbar.make(root, it, Snackbar.LENGTH_SHORT).show() }
        else {
            Marks.put(this, Marks.HEARTS, m, want)
            // A heart on a song or album of theirs still holds the artist's.
            if (m.kind == Marks.ARTIST && !want && Marks.artistHearted(Marks.all(this, Marks.HEARTS), m.artist)) {
                hearted = true; draw(); Snackbar.make(root, R.string.heart_held, Snackbar.LENGTH_LONG).show()
            } else Snackbar.make(root, R.string.love_phone_only, Snackbar.LENGTH_SHORT).show()
        }
    }
    shelf.setOnClickListener {
        val want = !shelved
        shelved = want; draw(); DesignMotion.tick(shelf)
        Marks.setShelved(this, m, want)
        Snackbar.make(root, if (want) R.string.shelf_added else R.string.shelf_removed, Snackbar.LENGTH_LONG)
            .setAction(R.string.pl_undo) { shelved = !want; draw(); Marks.setShelved(this, m, !want) }.show()
    }
    return row
}

internal fun savedKind(item: ListeningListItem): String = when {
    item.notes == Marks.ARTIST || item.notes == Marks.ALBUM || item.notes == Marks.TRACK -> item.notes
    item.artist.trim().equals(item.title.trim(), ignoreCase = true) -> Marks.ARTIST
    item.album.isNotBlank() && TrackNormalizer.albumKey(item.album) == TrackNormalizer.albumKey(item.title) -> Marks.ALBUM
    else -> Marks.TRACK
}

internal fun pickKind(p: DiscoveryPick): String = when (p.entityType) {
    "artist" -> Marks.ARTIST
    "album" -> Marks.ALBUM
    else -> Marks.TRACK
}

/** The Loved and Your shelf lists on Discover: what was marked, grouped, each removable. */
internal suspend fun SettingsActivity.addMarkList(set: String) {
    val (own, loved) = withContext(Dispatchers.IO) { Marks.all(this@addMarkList, set) to if (set == Marks.HEARTS) DynamoDbHelper.get(this@addMarkList).lovedSongs() else emptyList() }
    if (isFinishing || isDestroyed) return
    // Loved also shows songs hearted earlier or on ListenBrainz, and the artists their songs and albums hold.
    val songs = if (set == Marks.HEARTS) (own + loved.map { Marks.Mark(Marks.TRACK, it.first, it.second) }).distinctBy { it.key } else own
    val held = if (set == Marks.HEARTS) songs.filter { it.kind != Marks.ARTIST }.map { Marks.Mark(Marks.ARTIST, it.artist, it.artist) } else emptyList()
    val marks = (songs + held).distinctBy { it.key }
    if (marks.isEmpty()) { addEmptyDiscoverNote(getString(if (set == Marks.HEARTS) R.string.loved_empty else R.string.shelf_empty)); return }
    for ((kind, title) in listOf(Marks.ARTIST to R.string.disc_chip_artists, Marks.ALBUM to R.string.disc_chip_albums, Marks.TRACK to R.string.disc_chip_tracks)) {
        val group = marks.filter { it.kind == kind }
        if (group.isEmpty()) continue
        discoverCardsContainer.addView(groupHeading(getString(title), group.size))
        for (m in group) discoverCardsContainer.addView(LinearLayout(this).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                minimumHeight = dp(56)
                addView(TextView(context).apply { text = TextFix.line(if (m.kind == Marks.ARTIST) m.artist else m.title); textSize = 16f; setTextColor(getColor(R.color.app_text_primary)) })
                if (m.kind != Marks.ARTIST) addView(TextView(context).apply { text = TextFix.line(m.artist); textSize = 13f; setTextColor(getColor(R.color.app_text_secondary)) })
                isClickable = true; isFocusable = true
                setOnClickListener { launchTrackWithPreference(m.artist, if (m.kind == Marks.ARTIST) m.artist else m.title, if (m.kind == Marks.ALBUM) m.title else "", "", m.kind) }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            // An artist held by a song or album goes when that does.
            if (m.kind != Marks.ARTIST || set == Marks.SHELF || own.any { it.key == m.key }) addView(MaterialButton(context, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
                setText(R.string.ui_remove)
                setOnClickListener {
                    if (set == Marks.SHELF) Marks.setShelved(this@addMarkList, m, false)
                    else if (m.kind == Marks.TRACK) heartSong(m, false) {}
                    else Marks.put(this@addMarkList, Marks.HEARTS, m, false)
                    (this@apply.parent as View).visibility = View.GONE
                }
            })
        })
    }
    discoverCardsContainer.addView(android.widget.Space(this).apply { layoutParams = LinearLayout.LayoutParams(1, dp(96)) })
}

internal fun SettingsActivity.groupHeading(title: String, count: Int): TextView = TextView(this).apply {
    text = "$title ($count)"
    textSize = 20f
    typeface = DISPLAY_FACE
    setTextColor(getColor(R.color.app_text_primary))
    setPadding(0, dp(16), 0, dp(6))
    androidx.core.view.ViewCompat.setAccessibilityHeading(this, true)
}
