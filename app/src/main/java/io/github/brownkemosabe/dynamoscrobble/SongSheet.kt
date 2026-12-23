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
internal fun AppCompatActivity.showSongSheet(song: SongRef, onPlay: () -> Unit) {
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
        layoutParams = LinearLayout.LayoutParams(dp(112), dp(112)).apply { marginEnd = dp(16) }
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    val names = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(0, wrap, 1f)
        addView(text(TextFix.line(song.title), 20f, primary = true, medium = true).apply { maxLines = 3; ellipsize = TextUtils.TruncateAt.END })
        addView(text(TextFix.line(song.artist), 15f, primary = true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END; setPadding(0, dp(4), 0, 0) })
        if (song.album.isNotBlank()) addView(text(TextFix.line(song.album), 13f, primary = false).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END; setPadding(0, dp(2), 0, 0) })
    }
    root.addView(LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; addView(cover); addView(names) })

    // Fixed height from the start, so the sheet does not jump when the figures arrive.
    val placeholder = getString(R.string.trends_placeholder)
    val values = List(3) { text(placeholder, 17f, primary = true, medium = true) }
    val labels = listOf(R.string.song_plays, R.string.song_first_heard, R.string.song_last_heard)
    root.addView(LinearLayout(this).apply {
        setPadding(0, dp(18), 0, dp(14))
        values.forEachIndexed { i, v ->
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, wrap, if (i == 0) 0.7f else 1f)
                addView(v)
                addView(text(getString(labels[i]), 12f, primary = false))
            })
        }
    })

    val save = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
        text = getString(R.string.song_save)
        minHeight = dp(48)
        layoutParams = LinearLayout.LayoutParams(0, wrap, 1f)
        isEnabled = false
    }
    root.addView(LinearLayout(this).apply {
        addView(MaterialButton(context).apply {
            text = getString(R.string.card_play)
            minHeight = dp(48)
            layoutParams = LinearLayout.LayoutParams(0, wrap, 1f).apply { marginEnd = dp(10) }
            setOnClickListener { dialog.dismiss(); onPlay() }
        })
        addView(save)
    })
    val details = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(match, wrap) }
    root.addView(details)
    val love = MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
        text = getString(R.string.song_love)
        minHeight = dp(48)
        isEnabled = false
        layoutParams = LinearLayout.LayoutParams(match, wrap)
    }
    root.addView(love, root.indexOfChild(details))
    root.addView(MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
        text = getString(R.string.pl_add_to)
        minHeight = dp(48)
        layoutParams = LinearLayout.LayoutParams(match, wrap)
        setOnClickListener { addToPlaylist(PlaylistTrack(TextFix.line(song.artist), TextFix.line(song.title), TextFix.line(song.album), song.recordingMbid, song.spotifyUri)) }
    }, root.indexOfChild(details))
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
        bindLove(love, normArtist, normTitle, song.recordingMbid.ifBlank { marks.first }, marks.second)
        ArtworkRepository.get(this@showSongSheet).bindArtwork(
            imageView = cover, scope = this, entityType = "album", artist = song.artist,
            albumOrTitle = song.album.ifBlank { song.title }, discogsToken = token, cornerRadiusDp = 12,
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
                        db.addToListeningList(song.artist, song.title, song.album, "History", song.recordingMbid, song.spotifyUri)
                    }
                    save.text = getString(R.string.ui_saved_2)
                }
            }
        }

        if (stats.count == 0) { open(); return@launch }
        dialog.reveal { }
        details.addView(text(getString(R.string.song_recent_plays), 14f, primary = true, medium = true).apply { setPadding(0, dp(18), 0, dp(4)) })
        if (stats.bySource.size > 1) {
            details.addView(text(stats.bySource.take(4).joinToString(" \u2022 ") { "${it.first} ${formatPlayCount(it.second)}" }, 12f, primary = false).apply { setPadding(0, 0, 0, dp(4)) })
        }
        val time = android.text.format.DateFormat.getTimeFormat(this@showSongSheet)
        for (p in stats.plays.take(10)) {
            details.addView(LinearLayout(this@showSongSheet).apply {
                setPadding(0, dp(6), 0, dp(6))
                addView(text("${date(p.listenedAt)}, ${time.format(java.util.Date(p.listenedAt * 1000L))}", 13f, primary = true).apply { layoutParams = LinearLayout.LayoutParams(0, wrap, 1f) })
                addView(text(TrendsCalculator.formatPlayerDisplay(p.source, p.spotifyUri), 12f, primary = false))
            })
        }
        open()
    }
    dialog.setOnDismissListener { job.cancel() }
}

/** Love is kept on the phone and, with a MusicBrainz match and an account, sent to the listener's own ListenBrainz page. */
private fun AppCompatActivity.bindLove(button: MaterialButton, normArtist: String, normTitle: String, mbid: String, lovedNow: Boolean) {
    var loved = lovedNow
    fun draw() { button.text = getString(if (loved) R.string.song_loved else R.string.song_love) }
    draw()
    button.isEnabled = true
    var touched = false
    // The heart may have been given on the ListenBrainz site or in another app.
    lifecycleScope.launch {
        val user = androidx.preference.PreferenceManager.getDefaultSharedPreferences(this@bindLove).getString("verified_username", "").orEmpty()
        val remote = withContext(Dispatchers.IO) {
            val db = DynamoDbHelper.get(this@bindLove)
            HistorySyncManager(this@bindLove, db).isLoved(user, mbid)?.also { if (it != lovedNow && !touched) db.setLoved(normArtist, normTitle, it) }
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
        lifecycleScope.launch {
            val message: Int = withContext(Dispatchers.IO) {
                DynamoDbHelper.get(this@bindLove).setLoved(normArtist, normTitle, want)
                val on = androidx.preference.PreferenceManager.getDefaultSharedPreferences(this@bindLove).getBoolean("enable_listenbrainz", true)
                val token = if (on) SecurePrefs.getSecret(this@bindLove, "lb_token") else ""
                when {
                    token.isBlank() -> R.string.love_phone_only
                    mbid.isBlank() -> R.string.love_no_match
                    else -> {
                        val client = ListenBrainzClient(java.io.File(filesDir, "love_unused"))
                        if (client.submitFeedback(token, mbid, if (want) 1 else 0) is SubmitResult.Success) R.string.love_sent else R.string.love_failed
                    }
                }
            }
            if (isFinishing || isDestroyed) return@launch
            button.isEnabled = true
            android.widget.Toast.makeText(this@bindLove, message, android.widget.Toast.LENGTH_SHORT).show()
        }
    }
}
