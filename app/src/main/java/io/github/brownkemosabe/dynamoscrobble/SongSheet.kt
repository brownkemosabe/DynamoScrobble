package io.github.brownkemosabe.dynamoscrobble

import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.ZoneId

/** Which song to show. */
internal data class SongRef(
    val artist: String,
    val title: String,
    val album: String,
    val spotifyUri: String = "",
    val recordingMbid: String = "",
    val releaseMbid: String = "",
) {
    constructor(r: HistoryListenRow) : this(r.artist, r.title, r.album, r.spotifyUri, r.recordingMbid, r.releaseMbid)
}

/** Song page: cover, how often and when it was played, where, plus Play and Save. Local history only. */
internal fun AppCompatActivity.showSongSheet(song: SongRef, onDelete: (() -> Unit)? = null, onPlay: () -> Unit) {
    val d = resources.displayMetrics.density
    fun dp(v: Int) = (v * d).toInt()
    fun text(value: String, sp: Float, primary: Boolean, medium: Boolean = false) = TextView(this).apply {
        text = value
        textSize = sp
        setTextColor(getColor(if (primary) R.color.app_text_primary else R.color.app_text_secondary))
        if (medium) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    val wrap = LinearLayout.LayoutParams.WRAP_CONTENT
    val match = LinearLayout.LayoutParams.MATCH_PARENT
    val db = DynamoDbHelper.get(this)
    val dialog = BottomSheetDialog(this)
    val root = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(20), dp(20), dp(24))
        setBackgroundColor(getColor(R.color.app_card))
    }

    val cover = ImageView(this).apply {
        layoutParams = LinearLayout.LayoutParams(dp(136), dp(136)).apply { marginEnd = dp(16) }
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    val names = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(0, wrap, 1f)
        addView(text(TextFix.line(song.title), 24f, primary = true).apply { typeface = DISPLAY_FACE; maxLines = 3; ellipsize = TextUtils.TruncateAt.END })
        addView(text(TextFix.line(song.artist), 16f, primary = true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END; setPadding(0, dp(4), 0, 0) })
        if (song.album.isNotBlank()) addView(text(TextFix.line(song.album), 14f, primary = false).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END; setPadding(0, dp(2), 0, 0) })
    }
    root.addView(LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; addView(cover); addView(names) })

    // Fixed height from the start, so the sheet does not jump when the figures arrive.
    val placeholder = getString(R.string.trends_placeholder)
    val values = List(3) { text(placeholder, 16f, primary = true).apply { typeface = DISPLAY_FACE } }
    val labels = listOf(R.string.song_plays, R.string.song_first_heard, R.string.song_last_heard)
    root.addView(LinearLayout(this).apply {
        setPadding(0, dp(20), 0, dp(16))
        values.forEachIndexed { i, v ->
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, wrap, if (i == 0) 0.7f else 1f)
                addView(v)
                addView(text(getString(labels[i]), 12f, primary = false))
            })
        }
    })

    // One main action; the other three stand together under it.
    root.addView(MaterialButton(this).apply {
        text = getString(R.string.card_play)
        minHeight = dp(56)
        layoutParams = LinearLayout.LayoutParams(match, wrap)
        setOnClickListener { dialog.dismiss(); onPlay() }
    })
    fun quiet(label: Int) = MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
        text = getString(label)
        minHeight = dp(48)
        setPadding(dp(4), 0, dp(4), 0)
        layoutParams = LinearLayout.LayoutParams(0, wrap, 1f)
    }
    val save = quiet(R.string.song_save).apply { isEnabled = false }
    val love = quiet(R.string.song_love).apply { isEnabled = false }
    val shelfRow = marksRow(Marks.Mark(Marks.TRACK, song.artist, song.title, song.recordingMbid), root, withHeart = false)
    val add = quiet(R.string.pl_add_to).apply {
        setOnClickListener { addToPlaylist(PlaylistTrack(TextFix.line(song.artist), TextFix.line(song.title), TextFix.line(song.album), song.recordingMbid, song.spotifyUri)) }
    }
    root.addView(LinearLayout(this).apply { isBaselineAligned = false; addView(save); addView(love); addView(add) })
    root.addView(shelfRow)
    val details = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(match, wrap) }
    root.addView(details)
    root.addView(MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
        minHeight = dp(48)
        setPadding(0, 0, dp(8), 0)
        setTextColor(getColor(R.color.app_text_secondary))
        layoutParams = LinearLayout.LayoutParams(wrap, wrap).apply { topMargin = dp(12) }
        bindNotMusic(this, root, TrackNormalizer.normalizeArtist(song.artist), TextFix.line(song.artist))
    })
    if (onDelete != null) root.addView(MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
        setText(R.string.del_button)
        minHeight = dp(48)
        setPadding(0, 0, dp(8), 0)
        setTextColor(getColor(R.color.app_text_secondary))
        layoutParams = LinearLayout.LayoutParams(wrap, wrap)
        setOnClickListener { dialog.dismiss(); onDelete() }
    })
    dialog.setContentView(NestedScrollView(this).apply { addView(root) })
    // The figures are normally ready within a few frames, so the sheet usually opens complete. A slow read never holds it back.
    var opened = false
    fun open() { if (!opened && !isFinishing && !isDestroyed) { opened = true; dialog.showExpanded() } }
    lifecycleScope.launch { kotlinx.coroutines.delay(90L); open() }

    val job = lifecycleScope.launch {
        val normArtist = TrackNormalizer.normalizeArtist(song.artist)
        val normTitle = TrackNormalizer.normalizeTitle(song.title)
        val (loaded, marks) = withContext(Dispatchers.IO) {
            Triple(SecurePrefs.getSecret(this@showSongSheet, "discogs_token"), db.isInListeningList(song.artist, song.title), db.songStats(normArtist, normTitle)) to db.songMarks(normArtist, normTitle)
        }
        val (token, saved, stats) = loaded
        bindLove(love, song, normArtist, normTitle, song.recordingMbid.ifBlank { marks.first }, marks.second)
        ArtworkRepository.get(this@showSongSheet).bindArtwork(
            imageView = cover, scope = this, entityType = "album", artist = song.artist,
            albumOrTitle = song.album.ifBlank { song.title }, discogsToken = token,
            hints = ArtHints(song.spotifyUri, song.recordingMbid, song.releaseMbid, albumKnown = song.album.isNotBlank(), track = song.title),
        )
        val zone = ZoneId.systemDefault()
        fun date(ts: Long) = java.time.Instant.ofEpochSecond(ts).atZone(zone).format(java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy", java.util.Locale.US))
        values[0].text = formatPlayCount(stats.count)
        if (stats.count > 0) { values[1].text = date(stats.firstAt); values[2].text = date(stats.lastAt) }

        if (saved) save.text = getString(R.string.ui_saved_2) else {
            save.isEnabled = true
            save.setOnClickListener {
                save.isEnabled = false
                DesignMotion.tick(save)
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        db.addToListeningList(song.artist, song.title, song.album, "History", song.recordingMbid, song.spotifyUri, notes = Marks.TRACK)
                    }
                    save.text = getString(R.string.ui_saved_2)
                }
            }
        }

        if (stats.count == 0) { open(); return@launch }
        dialog.reveal { }
        details.addView(text(getString(R.string.song_recent_plays), 20f, primary = true).apply { typeface = DISPLAY_FACE; isAccessibilityHeading = true; setPadding(0, dp(16), 0, dp(4)) })
        if (stats.bySource.size > 1) {
            details.addView(text(stats.bySource.take(4).joinToString(" \u2022 ") { "${it.first} ${formatPlayCount(it.second)}" }, 12f, primary = false).apply { setPadding(0, 0, 0, dp(4)) })
        }
        val time = android.text.format.DateFormat.getTimeFormat(this@showSongSheet)
        for (p in stats.plays.take(10)) {
            details.addView(LinearLayout(this@showSongSheet).apply {
                setPadding(0, dp(8), 0, dp(8))
                addView(text("${date(p.listenedAt)}, ${time.format(java.util.Date(p.listenedAt * 1000L))}", 14f, primary = true).apply { layoutParams = LinearLayout.LayoutParams(0, wrap, 1f) })
                addView(text(TrendsCalculator.formatPlayerDisplay(p.source, p.spotifyUri), 12f, primary = false))
            })
        }
        open()
    }
    dialog.setOnDismissListener { job.cancel() }
}

/** Love is kept on the phone and, with a MusicBrainz match and an account, sent to the listener's own ListenBrainz page. */
private fun AppCompatActivity.bindLove(button: MaterialButton, song: SongRef, normArtist: String, normTitle: String, mbid: String, lovedNow: Boolean) {
    var loved = lovedNow || Marks.has(this, Marks.HEARTS, Marks.Mark(Marks.TRACK, song.artist, song.title))
    fun draw() { button.text = getString(if (loved) R.string.song_loved else R.string.song_love) }
    draw()
    button.isEnabled = true
    var touched = false
    // The heart may have been given on the ListenBrainz site or in another app.
    lifecycleScope.launch {
        val user = androidx.preference.PreferenceManager.getDefaultSharedPreferences(this@bindLove).getString("verified_username", "").orEmpty()
        val remote = withContext(Dispatchers.IO) {
            val db = DynamoDbHelper.get(this@bindLove)
            HistorySyncManager(this@bindLove, db).isLoved(user, mbid)?.takeIf { it || !Marks.has(this@bindLove, Marks.HEARTS, Marks.Mark(Marks.TRACK, song.artist, song.title)) }
                ?.also { if (it != lovedNow && !touched) db.setLoved(normArtist, normTitle, it) }
        }
        if (remote != null && !touched && !isDestroyed) { loved = remote; draw() }
    }
    button.setOnClickListener {
        touched = true
        loved = !loved
        draw()
        DesignMotion.tick(button)
        val want = loved
        button.isEnabled = false
        heartSong(Marks.Mark(Marks.TRACK, song.artist, song.title, mbid), want) { message ->
            button.isEnabled = true
            android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_SHORT).show()
        }
    }
}
