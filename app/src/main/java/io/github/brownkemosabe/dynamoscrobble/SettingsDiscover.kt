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
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import io.github.brownkemosabe.dynamoscrobble.SettingsActivity.SettingsFragment

// Extension functions of SettingsActivity (split out of the original 2.4k-line class).
// Discover tab: pick cards, filters, Deep Cuts, liner-notes and deep-dive sheets, saved-pick cache, default-app launching.
// Members they use are `internal` in SettingsActivity.kt.

internal fun SettingsActivity.selectDiscoverAllFilterSilently() {
    selectedDiscoverFilter = "All"
    suppressDiscoverChipListener = true
    findViewById<ChipGroup>(R.id.chip_group_discover).check(R.id.chip_disc_all)
    suppressDiscoverChipListener = false
}

/** Fetches (and remembers) the short description shown on a card's detail sheet. */
internal suspend fun SettingsActivity.fetchAboutText(pick: DiscoveryPick, dgToken: String): String {
    val key = AboutCache.key(pick.entityType, pick.artist, pick.title, pick.album)
    AboutCache.get(key)?.let { return it }
    val text = if (ReleaseAbout.wantsArtistBio(pick.entityType)) {
        if (dgToken.isBlank()) "" else withContext(Dispatchers.IO) { discogsClient.fetchArtistBioSnippet(dgToken, pick.artist) }
    } else {
        ReleaseAbout.resolve(pick, discogsClient, dgToken)
    }
    AboutCache.put(key, text)
    return text
}

internal fun SettingsActivity.showLinerNotesSheet(pick: DiscoveryPick) {
    val dgToken = SecurePrefs.getSecret(this, "discogs_token")
    val dialog = BottomSheetDialog(this)
    val root = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(18), dp(20), dp(22))
        setBackgroundColor(getColor(R.color.app_card))
    }
    val topRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = android.view.Gravity.CENTER_VERTICAL
        setPadding(0, 0, 0, dp(10))
    }
    val artView = ImageView(this).apply {
        layoutParams = LinearLayout.LayoutParams(dp(136), dp(136)).apply { marginEnd = dp(16) }
        setBackgroundColor(getColor(R.color.app_card_alt))
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setImageResource(R.drawable.ic_music_note)
    }
    ArtworkRepository.get(this).bindArtwork(
        imageView = artView,
        scope = lifecycleScope,
        entityType = if (pick.entityType == "artist") "artist" else "album",
        artist = HistoryKinds.coverArtist(pick),
        albumOrTitle = pick.album.ifBlank { pick.title },
        directUrl = directCover(pick),
        discogsToken = dgToken,
        hints = coverHints(pick),
    )
    val headCol = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
    }
    val titleTv = TextView(this).apply {
        text = TextFix.line(pick.title)
        setTextColor(getColor(R.color.app_text_primary))
        textSize = 24f
        typeface = DISPLAY_FACE
    }
    // The date comes from the entry itself, never from today's date (a card left open past midnight must not change it).
    val (eventMonth, eventDay) = PickText.monthDayOf(pick.eventDate)
    val subtitle = PickText.sheetSubtitle(
        title = pick.title,
        artist = pick.artist,
        entityType = pick.entityType,
        reason = pick.reason,
        year = pick.year,
        genre = pick.genres.firstOrNull() ?: pick.styles.firstOrNull().orEmpty(),
        month = eventMonth,
        day = eventDay,
    )
    val subtitleTv = TextView(this).apply {
        text = subtitle
        setTextColor(getColor(R.color.app_text_secondary))
        textSize = 14f
        setPadding(0, dp(2), 0, 0)
        visibility = if (subtitle.isBlank()) View.GONE else View.VISIBLE
    }
    headCol.addView(titleTv)
    headCol.addView(subtitleTv)
    topRow.addView(artView)
    topRow.addView(headCol)

    // ABOUT first: full sentences only. "Dive Deeper" opens the rest.
    val detail = PickText.parseDetail(pick.editorialDetail)
    val isHistory = pick.entityType == "history"
    // Saved text can predate the rule "album and track sheets never show the artist's biography". Only trust it for artists,
    // history and Today's Picks (written by this version), or when it is short engine text that a real description replaces.
    val trustSaved = ReleaseAbout.wantsArtistBio(pick.entityType) || pick.lane == "Today's Picks"
    val savedAbout = if (isHistory) PickText.historyText(pick.reason)
    else if (trustSaved || detail.about.length < 120) detail.about else ""
    val aboutTv = TextView(this).apply {
        setTextColor(getColor(R.color.app_text_primary))
        textSize = 14f
        setLineSpacing(dp(2).toFloat(), 1f)
        setPadding(0, dp(4), 0, dp(10))
    }
    fun setAbout(text: String) {
        val full = TextFix.completeSentences(PickText.asSentence(text), 650)
        aboutTv.text = full
        aboutTv.visibility = if (full.isBlank()) View.GONE else View.VISIBLE
    }
    // The text describes the entity on the card. Artist sheets get the artist's profile; album and track sheets get
    // the release's own page or notes, else a plain facts line - never the artist's biography (see ReleaseAbout).
    val factsFallback = ReleaseAbout.factsLine(pick.entityType, pick.artist, pick.year, pick.reason, pick.lane)
    setAbout(savedAbout.ifBlank { if (isHistory || ReleaseAbout.wantsArtistBio(pick.entityType)) "" else factsFallback })
    // Engine lines such as "A soul-jazz release on Blue Note." are short placeholders: a real description replaces them.
    val savedIsPlaceholder = savedAbout.length < 120 && !ReleaseAbout.wantsArtistBio(pick.entityType)
    val aboutKey = AboutCache.key(pick.entityType, pick.artist, pick.title, pick.album)
    if (!isHistory && (savedAbout.isBlank() || savedIsPlaceholder)) {
        val cached = AboutCache.get(aboutKey)
        if (cached != null) setAbout(cached) else {
            // Reserve the space so the sheet does not jump when the text arrives, and fade it in.
            aboutTv.minLines = 3
            lifecycleScope.launch {
                val opened = android.os.SystemClock.uptimeMillis()
                val text = fetchAboutText(pick, dgToken)
                kotlinx.coroutines.delay((SHEET_SETTLE_MS - (android.os.SystemClock.uptimeMillis() - opened)).coerceAtLeast(0L))
                if (dialog.isShowing && !isFinishing && !isDestroyed) dialog.reveal {
                    aboutTv.minLines = 0
                    if (text.isNotBlank()) setAbout(text)
                }
            }
        }
    }

    // Facts: personnel, rating, collector counts, styles.
    val factLines = buildList {
        addAll(detail.facts)
        cleanFormatInfo(pick.formatInfo).takeIf { it.isNotBlank() }?.let { add(it) }
        pick.styles.takeIf { it.isNotEmpty() }?.let { add("Styles: ${it.take(3).joinToString(", ")}") }
    }
    val factsTv = TextView(this).apply {
        text = factLines.joinToString("\n") { TextFix.line(it) }
        setTextColor(getColor(R.color.app_text_secondary))
        textSize = 14f
        setLineSpacing(dp(2).toFloat(), 1f)
        setPadding(0, 0, 0, dp(10))
        visibility = if (factLines.isEmpty()) View.GONE else View.VISIBLE
    }
    // Small footnote: why it was picked. History items explain themselves, so no footnote there.
    val whyText = PickText.scrubSources(TextFix.line(pick.reason))
    val whyTv = TextView(this).apply {
        text = getString(R.string.ui_why_this_pick, whyText)
        setTextColor(getColor(R.color.app_text_secondary))
        textSize = 12f
        setPadding(0, 0, 0, dp(14))
        visibility = if (isHistory || whyText.isBlank()) View.GONE else View.VISIBLE
    }
    val playBtn = MaterialButton(this).apply {
        text = getString(R.string.ui_play_now)
        minHeight = dp(48); minimumHeight = dp(48); layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        }
        setOnClickListener {
            dialog.dismiss()
            playDiscoverPick(pick)
        }
    }
    val listBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
        text = getString(R.string.ui_add_to_listening_list)
        minHeight = dp(48); minimumHeight = dp(48); layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        }
        lifecycleScope.launch {
            val saved = withContext(Dispatchers.IO) { db.isInListeningList(pick.artist, pick.title) }
            if (dialog.isShowing && !isFinishing && !isDestroyed) {
                text = if (saved) getString(R.string.ui_remove_from_listening_list) else getString(R.string.ui_add_to_listening_list)
            }
        }
        setOnClickListener {
            val k = TrackNormalizer.buildKey(pick.artist, pick.title)
            lifecycleScope.launch {
                val nowSaved = withContext(Dispatchers.IO) {
                    val existing = db.getListeningList().firstOrNull {
                        TrackNormalizer.buildKey(it.artist, it.title) == k
                    }
                    if (existing != null) {
                        db.removeFromListeningList(existing.id)
                        false
                    } else {
                        db.addToListeningList(
                            artist = pick.artist,
                            title = pick.title,
                            album = pick.album,
                            sourceHint = pick.reason,
                            recordingMbid = pick.recordingMbid,
                            spotifyUri = pick.spotifyUri,
                            notes = pickKind(pick),
                        )
                        true
                    }
                }
                dialog.dismiss()
                showSavedState(k, nowSaved)
                Toast.makeText(
                    this@showLinerNotesSheet,
                    if (nowSaved) "Saved" else "Removed",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }
    val moreBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
        text = when {
            pick.sourceUrl.isNotBlank() -> "Read the source"
            else -> getString(R.string.ui_dive_deeper_read)
        }
        minHeight = dp(48); minimumHeight = dp(48)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        }
        val idleText = text
        setOnClickListener {
            isEnabled = false
            text = getString(R.string.ui_finding_a_page)
            if (pick.sourceUrl.isNotBlank()) {
                isEnabled = true; text = idleText
                openWebLink(pick.sourceUrl)
                return@setOnClickListener
            }
            lifecycleScope.launch {
                val link = DiveDeeperResolver.artistPage(pick.artist, discogsClient, dgToken)
                isEnabled = true
                text = idleText
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(this@showLinerNotesSheet, getString(R.string.ui_opening_full_article), Toast.LENGTH_SHORT).show()
                    openWebLink(link.url)
                }
            }
        }
    }
    val similarBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
        text = getString(R.string.ui_find_more_like)
        minHeight = dp(48); minimumHeight = dp(48)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(6)
        }
        setOnClickListener {
            dialog.dismiss()
            diveDeeperOnArtist(pick.artist)
        }
    }
    val dismissBtn = MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
        text = "Hide"
        minHeight = dp(48); minimumHeight = dp(48); layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        setOnClickListener {
            dialog.dismiss()
            hidePick(pick)
        }
    }
    root.addView(topRow)
    root.addView(aboutTv)
    // Discogs asks for a credit and a link next to any of its data: artist profiles, Discogs-built picks and Discogs notes.
    val discogsCredit = TextView(this).apply {
        text = DiscogsTerms.CREDIT
        textSize = 12f
        setTextColor(getColor(R.color.app_text_secondary))
        setPadding(0, 0, 0, dp(8))
        setOnClickListener { openWebLink(DiscogsTerms.pageUrl(pick.discogsMasterId, pick.artist)) }
    }
    fun updateCredit() {
        val show = pick.discogsMasterId > 0L || (dgToken.isNotBlank() && ReleaseAbout.wantsArtistBio(pick.entityType)) || ReleaseAbout.fromDiscogs(pick)
        discogsCredit.visibility = if (show) View.VISIBLE else View.GONE
    }
    updateCredit()
    aboutTv.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateCredit() }
    root.addView(discogsCredit)
    root.addView(factsTv)
    root.addView(whyTv)
    root.addView(buttonRow(playBtn, listBtn))
    root.addView(buttonRow(moreBtn, similarBtn))
    // Not for events: "performs at the festival" is nothing to keep on a shelf.
    if (!isHistory) {
        val kind = pickKind(pick)
        var takenFrom = -1
        root.addView(marksRow(Marks.Mark(kind, pick.artist, if (kind == Marks.ALBUM) pick.album.ifBlank { pick.title } else pick.title, pick.recordingMbid), root) { on ->
            // An album or artist just shelved leaves its row at once; Undo puts it back where it was. No new search.
            if (kind != Marks.TRACK) {
                val before = cachedDiscoveryPicks
                if (on) {
                    takenFrom = cachedDiscoveryPicks.indexOf(pick)
                    if (takenFrom >= 0) cachedDiscoveryPicks = cachedDiscoveryPicks - pick
                } else if (takenFrom >= 0) {
                    if (pick !in cachedDiscoveryPicks) cachedDiscoveryPicks = cachedDiscoveryPicks.toMutableList().also { it.add(takenFrom.coerceAtMost(it.size), pick) }
                    takenFrom = -1
                }
                // Kept, so it is still gone after the app is reopened.
                val now = cachedDiscoveryPicks
                if (now !== before) lifecycleScope.launch(Dispatchers.IO) { saveDiscoverPicks(now, stamp = false) }
            }
            // The ticks on the covers follow the button.
            renderDiscoverCards()
        })
    }
    // A saved record is removed from the saved list, not hidden.
    if (pick.lane != TOP_ALBUMS_LANE && pick.lane != "Listening List") root.addView(dismissBtn)
    if (pick.entityType == "artist") {
        // Photos on Wikimedia Commons are free to use with credit: this opens the page that names the photographer and the licence.
        val credit = TextView(this).apply {
            setText(R.string.photo_credit); textSize = 11f; setTextColor(getColor(R.color.app_text_secondary)); visibility = View.GONE
            minHeight = dp(48); gravity = android.view.Gravity.CENTER
        }
        root.addView(credit)
        lifecycleScope.launch {
            kotlinx.coroutines.delay(SHEET_SETTLE_MS)
            repeat(4) {
                val page = withContext(Dispatchers.IO) { ArtworkRepository.get(this@showLinerNotesSheet).photoCredit(pick.artist) }
                if (!dialog.isShowing || isFinishing || isDestroyed) return@launch
                if (page != null) { credit.visibility = View.VISIBLE; credit.setOnClickListener { openWebLink(page) }; return@launch }
                kotlinx.coroutines.delay(1_500L) // the photo may still be on its way
            }
        }
    }
    showScrollableSheet(dialog, root)
}

private suspend fun SettingsActivity.withoutHidden(picks: List<DiscoveryPick>): List<DiscoveryPick> {
    val hidden = withContext(Dispatchers.IO) { db.getDismissedPickKeys() }
    return picks.filter { TrackNormalizer.buildKey(it.artist, it.title) !in hidden }
}

/** Hides a pick at once: its card leaves the row and the rest of the page stays as it is. Undo brings it back. */
private fun SettingsActivity.hidePick(pick: DiscoveryPick) {
    val key = TrackNormalizer.buildKey(pick.artist, pick.title)
    fun isIt(p: DiscoveryPick) = TrackNormalizer.buildKey(p.artist, p.title) == key
    val main = cachedDiscoveryPicks.withIndex().filter { isIt(it.value) }
    val focus = discoverFocusPicks.withIndex().filter { isIt(it.value) }
    cachedDiscoveryPicks = cachedDiscoveryPicks.filterNot(::isIt)
    discoverFocusPicks = discoverFocusPicks.filterNot(::isIt)
    // One of Today's Picks is replaced by another, which needs the page drawn again.
    val today = pick.lane == "Today's Picks"
    val dropped = !today && dropCard(key)
    if (dropped) lastDiscoverSig = discoverSignature()
    lifecycleScope.launch {
        withContext(Dispatchers.IO) { db.dismissPick(key); saveDiscoverPicks(cachedDiscoveryPicks, stamp = false) }
        if (!dropped) renderDiscoverCards()
    }
    if (today) return
    fun back(list: List<DiscoveryPick>, gone: List<IndexedValue<DiscoveryPick>>) =
        if (gone.isEmpty() || list.any(::isIt)) list else list.toMutableList().apply { for ((i, p) in gone) add(i.coerceAtMost(size), p) }
    com.google.android.material.snackbar.Snackbar.make(findViewById(android.R.id.content), getString(R.string.pick_hidden, TextFix.line(pick.title)), 5_000)
        .setAnchorView(if (bottomNavPillCard.isShown) bottomNavPillCard else bottomNav)
        .setAction(R.string.pl_undo) {
            cachedDiscoveryPicks = back(cachedDiscoveryPicks, main)
            if (discoverFocusLabel.isNotBlank()) discoverFocusPicks = back(discoverFocusPicks, focus)
            lifecycleScope.launch {
                withContext(Dispatchers.IO) { db.undismissPick(key); saveDiscoverPicks(cachedDiscoveryPicks, stamp = false) }
                renderDiscoverCards()
            }
        }.show()
}

/** Takes one card out of the rows on screen. False when it is not in a row, or was the last one there: then the page is drawn again. */
private fun SettingsActivity.dropCard(key: String): Boolean {
    var found = false
    for (i in 0 until discoverCardsContainer.childCount) {
        val v = discoverCardsContainer.getChildAt(i)
        val rv = v.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rv_crate_carousel) ?: continue
        val row = rv.adapter as? DiscoverCrateAdapter ?: continue
        if (!row.has(key)) continue
        if (row.only(key)) return false
        // Row animations are off so that Save does not flicker. This one change may slide.
        if (DesignMotion.animationsEnabled(this)) {
            rv.itemAnimator = androidx.recyclerview.widget.DefaultItemAnimator().apply { removeDuration = 90L; moveDuration = 180L; supportsChangeAnimations = false }
            rv.postDelayed({ rv.itemAnimator = null }, 600L)
        }
        row.drop(key)
        v.findViewById<TextView>(R.id.tv_crate_section_count)?.text = "${row.itemCount}"
        found = true
    }
    return found
}

/** The status line with the real number of saved records. */
private suspend fun SettingsActivity.showDiscoverStatus() {
    val saved = withContext(Dispatchers.IO) { db.getListeningList().size }
    if (!discoverRefreshing && !isFinishing && !isDestroyed) tvDiscoverStatus.text = discoverStatusText(saved)
}

/** Updates the Save buttons already on screen. Rebuilding the whole tab for one tap made it stutter. */
private fun SettingsActivity.showSavedState(key: String, saved: Boolean) {
    if (selectedDiscoverFilter == "Listening List") { renderDiscoverCards(); return }
    lifecycleScope.launch {
        val total = withContext(Dispatchers.IO) { db.getListeningList().size }
        if (!discoverRefreshing && !isFinishing && !isDestroyed) tvDiscoverStatus.text = discoverStatusText(total)
    }
    for (i in 0 until discoverCardsContainer.childCount) {
        val v = discoverCardsContainer.getChildAt(i)
        val rv = v.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rv_crate_carousel)
        (rv?.adapter as? DiscoverCrateAdapter)?.setSaved(key, saved)
        v.findViewWithTag<MaterialButton>("save|$key")?.text = getString(if (saved) R.string.ui_saved_2 else R.string.ui_save)
    }
}

internal fun SettingsActivity.showSubgenreDeepDiveSheet(genreLabel: String) {
    val nearby = GenreRoots.relatives(genreLabel).map { DriftSuggestion.display(it) }
    val dialog = BottomSheetDialog(this)
    val root = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(18), dp(20), dp(22))
        setBackgroundColor(getColor(R.color.app_card))
    }
    val title = TextView(this).apply {
        text = genreLabel
        setTextColor(getColor(R.color.app_text_primary))
        textSize = 20f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
    }
    val sub = TextView(this).apply {
        text = getString(R.string.ui_dive_deeper_into_landmark_albu, genreLabel)
        setTextColor(getColor(R.color.app_text_secondary))
        textSize = 14f
        setPadding(0, dp(4), 0, dp(12))
    }
    val artistsTv = TextView(this).apply {
        text = getString(R.string.ui_matching_artists_in_your_libra)
        setTextColor(getColor(R.color.app_text_primary))
        textSize = 14f
        setPadding(0, 0, 0, dp(12))
    }
    lifecycleScope.launch {
        val matching = withContext(Dispatchers.IO) {
            val low = genreLabel.lowercase(Locale.US)
            db.getAllArtistTagsMap().values
                .filter { entry -> entry.tags.any { it.contains(low, ignoreCase = true) } }
                .take(5)
                .joinToString(", ") { it.displayArtist }
        }
        if (dialog.isShowing && !isFinishing && !isDestroyed) {
            dialog.reveal { artistsTv.text = if (matching.isNotBlank()) getString(R.string.ui_in_your_library, matching) else getString(R.string.ui_explore_new_territory_in, genreLabel) }
        }
    }
    root.addView(title)
    root.addView(sub)
    root.addView(artistsTv)

    val exploreBtn = MaterialButton(this).apply {
        text = getString(R.string.ui_explore_landmark_albums_tracks)
        minHeight = dp(48); minimumHeight = dp(48); layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        }
        setOnClickListener {
            dialog.dismiss()
            exploreTagInDiscover(genreLabel, genreLabel)
        }
    }
    val readBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
        text = getString(R.string.ui_dive_deeper_read)
        minHeight = dp(48); minimumHeight = dp(48)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        }
        val idleText = text
        setOnClickListener {
            isEnabled = false
            text = getString(R.string.ui_finding_a_page)
            lifecycleScope.launch {
                val link = DiveDeeperResolver.genrePage(genreLabel)
                isEnabled = true
                text = idleText
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(this@showSubgenreDeepDiveSheet, getString(R.string.ui_opening_full_article), Toast.LENGTH_SHORT).show()
                    openWebLink(link.url)
                }
            }
        }
    }
    root.addView(buttonRow(exploreBtn, readBtn))

    BandcampRecs.discoverGenreUrl(genreLabel)?.let { bcUrl ->
        root.addView(bandcampChip(genreLabel, bcUrl, includeGenre = false).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        })
    }

    if (nearby.isNotEmpty()) {
        val nearTitle = TextView(this).apply {
            text = getString(R.string.ui_nearby_styles_on_every_noise)
            setTextColor(getColor(R.color.app_text_secondary))
            textSize = 12f
            setPadding(0, dp(4), 0, dp(6))
        }
        root.addView(nearTitle)
        val chips = ChipGroup(this)
        for (n in nearby) {
            val c = com.google.android.material.chip.Chip(this).apply {
                text = n
                isCheckable = false
                textSize = 12f
                setOnClickListener {
                    dialog.dismiss()
                    exploreTagInDiscover(n, n)
                }
            }
            chips.addView(c)
        }
        root.addView(chips)
    }
    showScrollableSheet(dialog, root)
}

/** Two equal-width buttons side by side, so short actions do not each take a whole row. */
internal fun SettingsActivity.buttonRow(left: View, right: View): LinearLayout =
    LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(8) }
        left.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) }
        right.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(4) }
        addView(left)
        addView(right)
    }

/** Leaves the focus view and shows the normal Discover feed again. Never touches the saved picks. */
internal fun SettingsActivity.exitDiscoverFocus(render: Boolean = true) {
    discoverFocusJob?.cancel()
    discoverFocusPicks = emptyList()
    discoverFocusLabel = ""
    discoverFocusBandcampGenre = ""
    lastRenderedDiscoverFilter = "" // a fresh view starts at the top
    selectDiscoverAllFilterSilently()
    if (render) renderDiscoverCards()
}

/** Shows [picks] as a focus view with a Back button. The main picks stay as they were. */
private fun SettingsActivity.enterDiscoverFocus(label: String, picks: List<DiscoveryPick>, bandcampGenre: String = "") {
    discoverFocusPicks = picks
    discoverFocusLabel = label
    discoverFocusBandcampGenre = bandcampGenre
    lastRenderedDiscoverFilter = ""
    selectDiscoverAllFilterSilently()
    renderDiscoverCards()
    fillGenres(again = true)
}

internal fun SettingsActivity.diveDeeperOnArtist(artist: String) {
    val lbToken = getEffectiveLbToken()
    val seedHint = cachedDiscoveryPicks.firstOrNull {
        ArtistNovelty.key(it.artist) == ArtistNovelty.key(artist) && it.genres.isNotEmpty()
    }?.genres?.firstOrNull { BandcampRecs.discoverGenreUrl(it) != null }.orEmpty()
    selectDiscoverAllFilterSilently()
    bottomNav.selectedItemId = R.id.nav_discover
    // No account needed: similar artists come from public sources; ListenBrainz Radio adds tracks when connected.
    tvDiscoverStatus.text = getString(R.string.ui_diving_deeper_from, artist)
    Toast.makeText(this, "Finding artists like $artist…", Toast.LENGTH_SHORT).show()
    discoverFocusJob?.cancel()
    discoverFocusJob = lifecycleScope.launch {
        val (picks, seedGenre) = withContext(Dispatchers.IO) {
            val known = runCatching { db.getArtistPlayCounts().filterValues { it >= 3 }.keys }.getOrDefault(emptySet())
            val found = withoutHidden(discoveryEngine.generateArtistDeepDivePicks(artist, lbToken, known))
            val tagsMap = runCatching { db.getAllArtistTagsMap() }.getOrDefault(emptyMap())
            val canonGenres = runCatching { DailyPicksStore.canon(this@diveDeeperOnArtist).first.associate { DailyPicker.artistKey(it.name) to it.genre } }.getOrDefault(emptyMap())
            val resolved = CardGenre.of(
                DiscoveryPick(artist = artist, title = artist, album = "", lane = "", reason = ""),
                { k -> tagsMap[k]?.tags },
                canonGenres,
            ).takeIf { BandcampRecs.discoverGenreUrl(it) != null }
                ?: seedHint.takeIf { it.isNotBlank() }
                ?: found.flatMap { it.genres }.firstOrNull { BandcampRecs.discoverGenreUrl(it) != null }.orEmpty()
            found to resolved
        }
        if (isFinishing || isDestroyed) return@launch
        if (picks.isNotEmpty()) {
            enterDiscoverFocus("Similar to $artist", picks, seedGenre)
        } else {
            Toast.makeText(this@diveDeeperOnArtist, getString(R.string.ui_no_additional_matches_for, artist), Toast.LENGTH_SHORT).show()
            showDiscoverStatus()
        }
    }
}

/** Longest wait for the first covers of new picks. */
private const val FIRST_COVERS_MS = 6_000L

private const val RADIO_ROW = "radio_row"
private const val RADIO_NOW = "radio_now"
private const val RADIO_NEAR = "radio_near"
private const val RADIO_BANDCAMP = "radio_bandcamp"

/** Quiet tonal chip matching the app's 8dp control language for external Bandcamp genre links. */
private fun SettingsActivity.bandcampChip(
    genre: String,
    url: String,
    includeGenre: Boolean = true,
): com.google.android.material.chip.Chip =
    com.google.android.material.chip.Chip(this).apply {
        text = if (includeGenre) getString(R.string.bc_explore_genre_for, genre) else getString(R.string.bc_explore_genre)
        contentDescription = "Discover independent $genre music on Bandcamp (opens externally)"
        isCheckable = false
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        textSize = 13f
        setTextColor(getColor(R.color.app_text_primary))
        chipBackgroundColor = android.content.res.ColorStateList.valueOf(getColor(R.color.app_card_alt))
        chipStrokeWidth = 0f
        chipCornerRadius = dp(8).toFloat()
        chipIcon = ContextCompat.getDrawable(context, R.drawable.ic_open_in_new)
        isChipIconVisible = true
        chipIconSize = dp(15).toFloat()
        chipIconTint = android.content.res.ColorStateList.valueOf(getColor(R.color.app_text_secondary))
        iconStartPadding = dp(4).toFloat()
        textStartPadding = dp(4).toFloat()
        setEnsureMinTouchTargetSize(true)
        setOnClickListener { openWebLink(url) }
    }

/** Radios in two rows that scroll sideways: what is being played, then what is next door. Drawn empty, then filled by [refreshRadios]. */
internal fun SettingsActivity.addRadios(fallbackGenre: String = "") {
    fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    fun chipRow(name: String) = android.widget.HorizontalScrollView(this).apply {
        isHorizontalScrollBarEnabled = false
        clipToPadding = false
        visibility = View.GONE
        addView(com.google.android.material.chip.ChipGroup(context).apply { tag = name; isSingleLine = true; chipSpacingHorizontal = dp(8) })
    }
    fun label(id: Int, size: Float, strong: Boolean) = TextView(this).apply {
        setText(id)
        textSize = size
        setTextColor(getColor(if (strong) R.color.app_text_primary else R.color.app_text_secondary))
        if (strong) typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL) else setPadding(0, dp(2), 0, dp(4))
    }
    discoverCardsContainer.addView(LinearLayout(this).apply {
        tag = RADIO_ROW
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        addView(label(R.string.radio_title, 16f, true))
        addView(label(R.string.radio_about, 14f, false))
        addView(chipRow(RADIO_NOW))
        addView(chipRow(RADIO_NEAR))
        addView(chipRow(RADIO_BANDCAMP))
        setPadding(0, dp(12), 0, dp(8))
    })
    refreshRadios(fallbackGenre)
}

/** Offers the radios that fit the latest plays. Nothing is redrawn while the choice stays the same. */
internal fun SettingsActivity.refreshRadios(fallbackGenre: String = "") {
    val row = discoverCardsContainer.findViewWithTag<LinearLayout>(RADIO_ROW) ?: return
    // What was shown last stands at once, so a redraw does not open and close a gap in the page.
    if (lastRadioChoices.isNotEmpty()) drawRadios(row, lastRadioChoices, fallbackGenre)
    lifecycleScope.launch {
        val choices = withContext(Dispatchers.IO) { runCatching { discoveryEngine.radioChoices() }.getOrDefault(emptyList()) }
        if (isFinishing || isDestroyed) return@launch
        lastRadioChoices = choices
        drawRadios(row, choices, fallbackGenre)
    }
}

private fun SettingsActivity.drawRadios(row: LinearLayout, choices: List<RadioChoice>, fallbackGenre: String) {
    fun fill(name: String, items: List<Any>, make: (Any) -> View) {
        val group = row.findViewWithTag<com.google.android.material.chip.ChipGroup>(name) ?: return
        val shelf = group.parent as View
        if (shelf.tag == items) return
        shelf.tag = items
        group.removeAllViews()
        items.forEach { group.addView(make(it)) }
        shelf.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
    }
    fun radio(c: RadioChoice) = com.google.android.material.chip.Chip(this@drawRadios).apply {
        text = getString(if (c.near) R.string.radio_near else R.string.radio_now, c.label)
        setOnClickListener {
            val token = getEffectiveLbToken()
            if (token.isBlank()) { openListenBrainzAccount(); return@setOnClickListener }
            val dg = SecurePrefs.getSecret(this@drawRadios, "discogs_token")
            openDriftFocus(getString(R.string.radio_name, c.label), c.label) { discoveryEngine.generateTagRadio(c.tag, token, dg, c.near) }
        }
    }
    val (near, now) = choices.partition { it.near }
    fill(RADIO_NOW, now) { radio(it as RadioChoice) }
    fill(RADIO_NEAR, near) { radio(it as RadioChoice) }
    // The listener's own top genres, each with its own Bandcamp page; the ones next door only when those are fewer than two.
    fill(RADIO_BANDCAMP, BandcampRecs.topGenres(now.map { it.label }, near.map { it.label } + fallbackGenre)) { g ->
        bandcampChip(g as String, BandcampRecs.discoverGenreUrl(g).orEmpty())
    }
    row.visibility = if (choices.isNotEmpty() || fallbackGenre.isNotBlank()) View.VISIBLE else View.GONE
}

private fun SettingsActivity.openDriftFocus(label: String, bandcampGenre: String = "", load: suspend () -> List<DiscoveryPick>) {
    tvDiscoverStatus.text = "Loading $label…"
    // The status line is far above these buttons, so say it where the tap happened too.
    Toast.makeText(this, "Loading $label. This can take half a minute.", Toast.LENGTH_SHORT).show()
    discoverFocusJob?.cancel()
    discoverFocusJob = lifecycleScope.launch {
        val picks = withoutHidden(withContext(Dispatchers.IO) { load() })
        if (isFinishing || isDestroyed) return@launch
        if (picks.isNotEmpty()) enterDiscoverFocus(label, picks, bandcampGenre)
        else {
            Toast.makeText(this@openDriftFocus, getString(R.string.ui_no_matches_for_right_now, label), Toast.LENGTH_SHORT).show()
            showDiscoverStatus()
        }
    }
}

internal fun SettingsActivity.exploreTagInDiscover(tag: String, label: String) {
    val lbToken = getEffectiveLbToken()
    val dgToken = SecurePrefs.getSecret(this, "discogs_token")
    selectDiscoverAllFilterSilently()
    bottomNav.selectedItemId = R.id.nav_discover
    tvDiscoverStatus.text = getString(R.string.ui_exploring_albums_deep_cuts, label)
    discoverFocusJob?.cancel()
    discoverFocusJob = lifecycleScope.launch {
        // The listener's own music in this genre comes first: it needs no account and no network.
        val own = withContext(Dispatchers.IO) { runCatching { db.ownMusicIn(tag) }.getOrDefault(emptyList()) }
        if (isFinishing || isDestroyed) return@launch
        if (own.isNotEmpty()) enterDiscoverFocus(label, own, label)
        val online = lbToken.isNotBlank() || dgToken.isNotBlank()
        val found = if (!online) emptyList() else withContext(Dispatchers.IO) {
            try {
                discoveryEngine.generateIndependentGenrePicks(tag, lbToken, dgToken)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
        }
        if (isFinishing || isDestroyed) return@launch
        val hidden = if (found.isEmpty()) emptySet() else withContext(Dispatchers.IO) { runCatching { db.getDismissedPickKeys() }.getOrDefault(emptySet()) }
        val here = if (own.isNotEmpty() && discoverFocusLabel == label) discoverFocusPicks.map { TrackNormalizer.buildKey(it.artist, it.title) }.toSet() else emptySet()
        val picks = found.filter { TrackNormalizer.buildKey(it.artist, it.title).let { k -> k !in hidden && k !in here } }
        if (isFinishing || isDestroyed) return@launch
        if (picks.isNotEmpty()) {
            // Added below what is already there: nothing hidden comes back and the page stays where it is.
            if (own.isNotEmpty() && discoverFocusLabel == label && discoverFocusPicks.isNotEmpty()) { discoverFocusPicks = discoverFocusPicks + picks; renderDiscoverCards(); fillGenres(again = true) } else enterDiscoverFocus(label, picks, label)
        }
        else if (own.isEmpty()) {
            Toast.makeText(this@exploreTagInDiscover, getString(if (online) R.string.ui_no_matches_for_right_now else R.string.ui_connect_listenbrainz_or_discog_2, label), Toast.LENGTH_SHORT).show()
            showDiscoverStatus()
        }
    }
}

/** Artists and albums the listener already plays in a genre, most played first. */
internal fun DynamoDbHelper.ownMusicIn(tag: String): List<DiscoveryPick> {
    val want = tag.trim().lowercase(Locale.US)
    val inGenre = getAllArtistTagsMap().filterValues { e -> TagEnrichmentEngine.splitGenresAndStyles(e.tags).let { (b, st) -> (b.take(3) + st.take(4)).any { it.lowercase(Locale.US) == want } } }.keys
    if (inGenre.isEmpty()) return emptyList()
    fun played(n: Int) = "You\u2019ve played " + (if (n == 1) "it once" else "it ${formatPlayCount(n)} times")
    val hidden = getDismissedPickKeys()
    val names = getArtistTasteStats(System.currentTimeMillis() / 1000L).associate { it.normArtist to it.displayArtist }
    val artists = getArtistPlayCounts().filterKeys { a -> a in inGenre && names[a]?.let { TextFix.line(it) }?.let { TrackNormalizer.buildKey(it, it) !in hidden } == true }.entries.sortedByDescending { it.value }.take(10)
    val albums = getAlbumHistory().filter { it.normArtist in inGenre && TrendsQa.realName(it.artist) && TrackNormalizer.buildKey(TextFix.line(it.artist), TextFix.line(it.album)) !in hidden }.sortedByDescending { it.plays }.take(10)
    return artists.mapNotNull { (a, n) -> names[a]?.let { DiscoveryPick(artist = TextFix.line(it), title = TextFix.line(it), album = "", lane = "Yours", reason = played(n).replace("it ", "them "), spotifyUri = "", entityType = "artist") } } +
        albums.map { DiscoveryPick(artist = TextFix.line(it.artist), title = TextFix.line(it.album), album = TextFix.line(it.album), lane = "Yours", reason = played(it.plays), spotifyUri = "", entityType = "album") }
}

/** Bump whenever pick generation, tagging or display rules change (15: removed Bandcamp MB lane and page scraping; 14: v0.452 schema; 13: spoken audio never seeds a pick; 12: no Discogs images; 11: genres on musician cards; 10: music-site entries and source links; 9: entry type label on Today in Music History cards; 8: stricter Today in Music History, drops saved picks built by the old filter; 7: plain-English history labels, event dates, new-release dates, daily reasons; 6: genres on history and artist picks, capped birthdays, daily picks; 5: source-free pick text, whole-sentence notes). */
internal const val DISCOVER_CACHE_SCHEMA = 16

/** [stamp] = false keeps the old "generated at" time (hiding one pick must not make old picks look fresh). */
internal fun SettingsActivity.saveDiscoverPicks(picks: List<DiscoveryPick>, stamp: Boolean = true) {
    val arr = org.json.JSONArray()
    picks.forEach {
        arr.put(
            org.json.JSONObject()
                .put("a", it.artist).put("t", it.title).put("al", it.album).put("l", it.lane)
                .put("r", it.reason).put("m", it.recordingMbid).put("s", it.spotifyUri)
                .put("et", it.entityType).put("img", it.imageUrl).put("yr", it.year)
                .put("gs", org.json.JSONArray(it.genres)).put("ss", org.json.JSONArray(it.styles))
                .put("fmt", it.formatInfo).put("ed", it.editorialDetail).put("dm", it.discogsMasterId).put("evd", it.eventDate).put("k", it.kind).put("su", it.sourceUrl)
        )
    }
    val now = System.currentTimeMillis()
    val body = arr.toString()
    // A storage error must never crash Discover; the picks stay in memory and the next refresh retries.
    runCatching { db.putAppState(SourceCache.DISCOVER_PICKS_KEY, body, now / 1000L) }
    val ed = PreferenceManager.getDefaultSharedPreferences(this).edit()
    if (stamp) {
        ed.putInt("discover_cache_schema", DISCOVER_CACHE_SCHEMA)
        ed.putLong("discover_cache_at", now)
        discoverPicksAt = now
    }
    ed.apply()
}

internal fun SettingsActivity.loadSavedDiscoverPicks(): Pair<List<DiscoveryPick>, Long> {
    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    // Picks saved under older rules stay on screen only until new ones arrive: without a date they are always refreshed.
    val outdated = prefs.getInt("discover_cache_schema", 0) != DISCOVER_CACHE_SCHEMA
    val raw = runCatching { db.getAppState(SourceCache.DISCOVER_PICKS_KEY) }.getOrNull()
        ?: prefs.getString("discover_cache", null)
        ?: return emptyList<DiscoveryPick>() to 0L
    val picks = runCatching {
        val arr = org.json.JSONArray(raw)
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            fun readStrArr(key: String): List<String> {
                val ja = o.optJSONArray(key) ?: return emptyList()
                return (0 until ja.length()).mapNotNull { idx -> ja.optString(idx).takeIf { it.isNotBlank() } }
            }
            DiscoveryPick(
                artist = o.optString("a"), title = o.optString("t"), album = o.optString("al"),
                lane = o.optString("l"), reason = o.optString("r"),
                recordingMbid = o.optString("m"), spotifyUri = o.optString("s"),
                entityType = o.optString("et", "track"), imageUrl = o.optString("img"),
                year = o.optString("yr"), genres = readStrArr("gs"), styles = readStrArr("ss"),
                formatInfo = o.optString("fmt"), editorialDetail = o.optString("ed"), discogsMasterId = o.optLong("dm", 0L),
                eventDate = o.optString("evd"), kind = o.optString("k"), sourceUrl = o.optString("su"),
            ).takeIf { it.artist.isNotBlank() && it.title.isNotBlank() }
        }
    }.getOrDefault(emptyList())
    val savedAt = if (outdated) 0L else prefs.getLong("discover_cache_at", 0L)
    val age = System.currentTimeMillis() - savedAt
    return picks.filter { !outdated || it.lane != "Today History" }.map { DiscogsTerms.applyFreshness(it, age) } to savedAt
}

/** Opening Discover: show saved picks at once; refresh only if they are from an earlier day or over 2 hours old. */
internal fun SettingsActivity.onDiscoverTabOpened() {
    maybeShowDiscogsBanner()
    discoverOpenJob?.cancel()
    discoverOpenJob = lifecycleScope.launch {
        loadDiscoverPicksIfNeeded()
        if (cachedDiscoveryPicks.isEmpty()) {
            refreshDiscoverPicks(forceNetwork = false)
            return@launch
        }
        val now = System.currentTimeMillis()
        // Yesterday's births and anniversaries must never show.
        if (!discoverCustomPicks && discoverPicksAt > 0L && !PickText.sameDay(discoverPicksAt, now)) {
            cachedDiscoveryPicks = cachedDiscoveryPicks.filter { it.lane != "Today History" }
        }
        val dayStale = discoverRenderedDayKey.isNotEmpty() && discoverRenderedDayKey != DailyPicksStore.todayKey()
        if (discoverCardsContainer.childCount == 0 || discoverSignature() != lastDiscoverSig || dayStale || selectedDiscoverFilter == "Loved" || selectedDiscoverFilter == "Shelf") renderDiscoverCards()
        val since = discoverPicksAt / 1000L
        val newPlays = if (discoverPicksAt > 0L && now - discoverLastAttemptAt > 15L * 60_000L) {
            withContext(Dispatchers.IO) { runCatching { db.historyCountSince(since) }.getOrDefault(0) }
        } else 0
        if (!discoverRefreshing && !discoverCustomPicks && PickText.needsAutoRefresh(discoverPicksAt, now, newPlays = newPlays)) {
            refreshDiscoverPicks(forceNetwork = false)
        } else if (!discoverRefreshing) fillGenres()
    }
}

/**
 * Looks up the own genre of every artist on a card that has none, a few at a time in the order the cards are seen, and redraws when
 * some were found. An artist nothing is known about keeps no genre. [again]: new picks came in, so start over.
 */
internal fun SettingsActivity.fillGenres(again: Boolean = false) {
    if (genreJob?.isActive == true && !again) return
    genreJob?.cancel()
    val shown = coverOrder(discoverFocusPicks) + coverOrder(cachedDiscoveryPicks)
    genreJob = lifecycleScope.launch {
        // Also the cards that are not picks: saved records and the artist of the day.
        val picks = shown + withContext(Dispatchers.IO) {
            val saved = db.getListeningList().take(10).map { DiscoveryPick(artist = it.artist, title = it.title, album = it.album, lane = "Listening List", reason = "") }
            val daily = runCatching { DailyPicksStore.artistPick(DailyPicksStore.ensureToday(this@fillGenres, db, cachedDiscoveryPicks)) }.getOrNull()
            saved + listOfNotNull(daily?.copy(genres = daily.genres.filter { it.isNotBlank() }))
        }
        suspend fun missing(): List<String> = withContext(Dispatchers.IO) {
            val tags = db.getAllArtistTagsMap()
            val canon = DailyPicksStore.canon(this@fillGenres).first.associate { DailyPicker.artistKey(it.name) to it.genre }
            picks.filter { CardGenre.wanted(it) && CardGenre.of(it, { k -> tags[k]?.tags }, canon).isBlank() }.map { CardGenre.artist(it) }.distinct()
        }
        var left = missing()
        val first = left.size
        var batch = 0
        for (some in left.chunked(12)) {
            withContext(Dispatchers.IO) { runCatching { tagEngine.enrichTopArtists(artists = some, maxToFetch = some.size) } }
            if (isFinishing || isDestroyed) return@launch
            left = missing()
            // Drawn after the cards on screen and once more at the end: redrawing after every batch pulls rows from under a finger.
            if (batch++ == 0 && left.size < first) renderDiscoverCards()
        }
        if (batch > 1 && left.size < first) renderDiscoverCards()
    }
}

/**
 * Runs each time the app comes to the front: brings picks, covers and Trends up to date before their tabs are opened. The same
 * age rules apply as when a tab is opened, so coming back after a minute costs nothing.
 */
internal suspend fun SettingsActivity.prepareEverything() {
    if (!PreferenceManager.getDefaultSharedPreferences(this).getBoolean("walkthrough_done_v1", false)) return
    loadDiscoverPicksIfNeeded()
    warmCovers(cachedDiscoveryPicks)
    // The mixes are made now, while the listener is still on another tab, never after a tap.
    val picksNow = cachedDiscoveryPicks
    playlistCoverJob?.cancel()
    playlistCoverJob = lifecycleScope.launch(Dispatchers.IO) {
        val mixes = runCatching { ReadyMixes.upToDate(db, picksNow) }.getOrDefault(emptyList())
        val repo = ArtworkRepository.get(this@prepareEverything)
        val songs = (db.savedPlaylists().map { it.tracks } + mixes.map { it.tracks }).flatMap { it.take(12) }
        // Asked together, so they share requests; the songs on the cards themselves come first.
        for (group in (songs.filterIndexed { i, _ -> i % 12 < 4 } + songs.filterIndexed { i, _ -> i % 12 >= 4 }).chunked(16)) kotlinx.coroutines.coroutineScope {
            for (t in group) launch {
                val name = t.album.ifBlank { t.title }
                runCatching { repo.resolveBitmap(repo.buildCacheKey("album", t.artist, name), "album", t.artist, name, hints = ArtHints(t.spotifyUri, t.recordingMbid, albumKnown = t.album.isNotBlank(), track = t.title)) }
                    .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            }
        }
    }
    if (tabDiscover.visibility == View.VISIBLE) onDiscoverTabOpened()
    else if (!discoverRefreshing && !discoverCustomPicks) {
        val now = System.currentTimeMillis()
        val since = discoverPicksAt / 1000L
        val newPlays = if (discoverPicksAt > 0L) withContext(Dispatchers.IO) { runCatching { db.historyCountSince(since) }.getOrDefault(0) } else 0
        if (now - discoverLastAttemptAt > 15L * 60_000L && PickText.needsAutoRefresh(discoverPicksAt, now, newPlays = newPlays)) refreshDiscoverPicks(forceNetwork = false)
        else if (discoverCardsContainer.childCount == 0 && cachedDiscoveryPicks.isNotEmpty()) renderDiscoverCards()
    }
    if (tabTrends.visibility != View.VISIBLE && lastTrendsRender == null) { kotlinx.coroutines.delay(1_200L); renderTrends() }
    // Last, and a few requests at a time: genres for the artists in the history that have none yet. The background job goes on from there.
    kotlinx.coroutines.delay(4_000L)
    withContext(Dispatchers.IO) { runCatching { GenreFiller(this@prepareEverything, db).run(maxRequests = 4) }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it } }
}

/** The order covers are seen in: the first cards of every row, then the next ones. */
internal fun coverOrder(picks: List<DiscoveryPick>): List<DiscoveryPick> {
    val rows = picks.groupBy { it.lane }.values.toList()
    val longest = rows.maxOfOrNull { it.size } ?: 0
    return (0 until longest step 3).flatMap { from -> rows.flatMap { it.drop(from).take(3) } }
}

/** Gets every cover ready, a few at a time. The next call replaces this one, so old picks never hold up new ones. */
internal fun SettingsActivity.warmCovers(picks: List<DiscoveryPick>) {
    coverJob?.cancel()
    if (picks.isEmpty()) return
    coverJob = lifecycleScope.launch(Dispatchers.IO) { loadCovers(coverOrder(picks)) }
}

private suspend fun SettingsActivity.loadCovers(picks: List<DiscoveryPick>) = kotlinx.coroutines.coroutineScope {
    val repo = ArtworkRepository.get(this@loadCovers)
    val token = SecurePrefs.getSecret(this@loadCovers, "discogs_token")
    val next = java.util.concurrent.atomic.AtomicInteger()
    // Sixteen at once: they share one request, and downloads have their own limit.
    repeat(16) {
        launch {
            while (true) {
                val p = picks.getOrNull(next.getAndIncrement()) ?: break
                val type = if (p.entityType == "artist") "artist" else "album"
                val name = p.album.ifBlank { p.title }
                val by = HistoryKinds.coverArtist(p)
                if (by.isBlank() && p.imageUrl.isBlank()) continue
                runCatching { repo.resolveBitmap(repo.buildCacheKey(type, by, name), type, by, name, directCover(p), token, coverHints(p)) }
                    .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            }
        }
    }
}

/** Reads the saved picks off the main thread. Picks that arrived meanwhile from a refresh are newer and are kept. */
internal suspend fun SettingsActivity.loadDiscoverPicksIfNeeded() {
    if (cachedDiscoveryPicks.isNotEmpty()) return
    val (picks, savedAt) = withContext(Dispatchers.IO) {
        val (saved, at) = loadSavedDiscoverPicks()
        saved.map { it.sanitized() } to at
    }
    if (cachedDiscoveryPicks.isEmpty() && picks.isNotEmpty()) {
        cachedDiscoveryPicks = picks
        discoverPicksAt = savedAt
    }
}

private fun coverHints(p: DiscoveryPick) =
    ArtHints(p.spotifyUri, p.recordingMbid, albumKnown = p.album.isNotBlank() || p.entityType == "album", track = if (p.recordingMbid.isNotBlank() || p.entityType == "track") p.title else "", single = HistoryKinds.isSingle(p), sleeveUrl = p.imageUrl.takeIf(PickSleeves::isSleeve).orEmpty())

private fun directCover(p: DiscoveryPick) = if (PickSleeves.isSleeve(p.imageUrl)) "" else p.imageUrl

internal fun SettingsActivity.discoverSignature(): Int =
    (cachedDiscoveryPicks.hashCode() * 31 + selectedDiscoverFilter.hashCode()) * 31 + db.savedVersion.get().toInt()

/** Status line text: "Updated just now - 86 picks - 2 saved". */
internal fun SettingsActivity.discoverStatusText(savedCount: Int): String =
    if (discoverCustomPicks && discoverFocusLabel.isNotBlank()) {
        "$discoverFocusLabel \u2022 ${discoverFocusPicks.size} picks \u2022 Back returns to your picks"
    } else if (discoverPicksAt > 0L) {
        PickText.updatedStatus(System.currentTimeMillis() - discoverPicksAt, cachedDiscoveryPicks.size) + " \u2022 $savedCount saved"
    } else {
        getString(R.string.ui_picks_saved, cachedDiscoveryPicks.size, savedCount)
    }

/** Busy state: Refresh button disabled with "Refreshing", thin progress bar under the header. */
internal fun SettingsActivity.setDiscoverBusy(busy: Boolean) {
    discoverRefreshing = busy
    val btn = findViewById<MaterialButton>(R.id.btn_discover_refresh)
    btn.isEnabled = !busy
    btn.text = getString(if (busy) R.string.ui_refreshing else R.string.main_refresh)
    findViewById<View>(R.id.progress_discover).visibility = if (busy) View.VISIBLE else View.GONE
}

internal fun SettingsActivity.refreshDiscoverPicks(forceNetwork: Boolean) {
    if (discoverRefreshing) return
    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    val lbUser = prefs.getString("verified_username", "").orEmpty().trim()
    val lbToken = getEffectiveLbToken()
    val dgToken = SecurePrefs.getSecret(this, "discogs_token")

    discoverLastAttemptAt = System.currentTimeMillis()
    val deepCutsOnly = (selectedDiscoverFilter == "Deep Cuts")
    val hadPicks = cachedDiscoveryPicks.isNotEmpty()
    val startNow = System.currentTimeMillis()
    val dayChanged = hadPicks && !discoverCustomPicks && discoverPicksAt > 0L && !PickText.sameDay(discoverPicksAt, startNow)
    // The "custom picks" flag (a deep dive or tag explore on screen) is cleared only once a refresh succeeds, below.
    setDiscoverBusy(true)
    tvDiscoverStatus.text = if (deepCutsOnly) getString(R.string.ui_digging_deep_cuts) else getString(R.string.ui_updating_picks)
    if (!hadPicks) {
        discoverCardsContainer.removeAllViews()
        discoverCardsContainer.addView(DesignMotion.skeleton(this))
        addEmptyDiscoverNote(getString(R.string.ui_finding_music_based_on_what_yo))
    } else if (dayChanged) {
        // Drop the date-bound lane at once; today's replaces it below. The other cards stay on screen.
        cachedDiscoveryPicks = cachedDiscoveryPicks.filter { it.lane != "Today History" }
        renderDiscoverCards()
    }
    lifecycleScope.launch {
        try {
            if (dayChanged) {
                val fresh = withContext(Dispatchers.IO) {
                    kotlinx.coroutines.withTimeoutOrNull(20_000L) {
                        runCatching { discoveryEngine.generateTodayHistoryPicks() }.getOrNull()
                    }
                }.orEmpty()
                if (isFinishing || isDestroyed) return@launch
                if (fresh.isNotEmpty()) {
                    cachedDiscoveryPicks = withoutHidden(fresh) + cachedDiscoveryPicks.filter { it.lane != "Today History" }
                    renderDiscoverCards()
                }
            }
            // Picks are built from the local copy of the listening history, so bring it up to date first: new listens,
            // plus the last 30 days re-read (catches listens that arrived on ListenBrainz with past dates). Bounded, so a
            // slow network never blocks the picks; a full history check continues in the background job.
            if (lbUser.isNotBlank()) {
                withContext(Dispatchers.IO) {
                    kotlinx.coroutines.withTimeoutOrNull(15_000L) {
                        runCatching {
                            syncManager.syncListenBrainz(lbUser, lbToken, maxPages = 3, fullBackfill = false)
                            syncManager.syncRecentWindow(lbUser, lbToken, maxPages = 2)
                        }
                    }
                }
                BackgroundJobs.scheduleLbSyncNow(this@refreshDiscoverPicks)
            }
            val result = withContext(Dispatchers.IO) {
                kotlinx.coroutines.withTimeoutOrNull(75_000L) {
                    runCatching {
                        val p = if (deepCutsOnly) {
                            val freshDeep = discoveryEngine.generateDeepCutPicks(lbToken, dgToken)
                            if (freshDeep.isNotEmpty()) {
                                cachedDiscoveryPicks.filter { it.lane != "Deep Cuts" } + freshDeep
                            } else {
                                cachedDiscoveryPicks
                            }
                        } else {
                            discoveryEngine.generatePicks(
                                lbUsername = lbUser,
                                lbToken = lbToken,
                                discogsToken = dgToken,
                            )
                        }
                        p to db.getListeningList().size
                    }.getOrNull()
                }
            }
            if (isFinishing || isDestroyed) return@launch
            val picks = result?.first.orEmpty()
            // A failed or partial refresh (nothing outside the date lane, or under half the previous picks) never replaces good picks.
            val failed = result == null || picks.isEmpty() ||
                (hadPicks && !deepCutsOnly && RefreshPolicy.isFailure(picks, cachedDiscoveryPicks))
            if (failed) {
                if (cachedDiscoveryPicks.isNotEmpty()) { // read now: saved picks may have loaded since the refresh began
                    val whenText = if (discoverPicksAt > 0L) {
                        android.text.format.DateFormat.getTimeFormat(this@refreshDiscoverPicks).format(java.util.Date(discoverPicksAt))
                    } else getString(R.string.ui_earlier)
                    tvDiscoverStatus.text = getString(R.string.ui_refresh_failed_showing, whenText)
                } else {
                    tvDiscoverStatus.text = getString(R.string.ui_couldn_t_refresh_picks)
                    discoverCardsContainer.removeAllViews()
                    addEmptyDiscoverNote(getString(R.string.ui_we_couldn_t_reach_the_music_se))
                }
                fillGenres() // the picks still on screen keep getting theirs
                return@launch
            }
            // The old rows stay until the first covers of the new ones are here, so the page changes from full to full.
            withContext(Dispatchers.IO) {
                kotlinx.coroutines.withTimeoutOrNull(FIRST_COVERS_MS) { loadCovers(picks.groupBy { it.lane }.values.flatMap { it.take(3) }) }
            }
            if (isFinishing || isDestroyed) return@launch
            // Read again: a pick hidden while this search ran stays hidden.
            val shown = withoutHidden(if (deepCutsOnly) picks else RefreshPolicy.keepRows(picks, keepable(lbUser)))
            PreferenceManager.getDefaultSharedPreferences(this@refreshDiscoverPicks).edit().putString(PICKS_USER, lbUser).apply()
            cachedDiscoveryPicks = shown
            warmCovers(shown)
            saveDiscoverPicks(shown, stamp = !deepCutsOnly)
            if (deepCutsOnly && discoverPicksAt <= 0L) discoverPicksAt = System.currentTimeMillis()
            setDiscoverBusy(false)
            renderDiscoverCards()
            fillGenres(again = true)
        } finally {
            if (!isDestroyed && discoverRefreshing) setDiscoverBusy(false)
            // An unexpected failure must not leave the loading placeholder pulsing under a stale status.
            if (!isDestroyed) for (k in discoverCardsContainer.childCount - 1 downTo 0) {
                if (discoverCardsContainer.getChildAt(k).tag == DesignMotion.SKELETON_TAG) discoverCardsContainer.removeViewAt(k)
            }
        }
    }
}

private const val PICKS_USER = "discover_picks_user"

/** Old cards that may stand in for a row that did not arrive: no Discogs data, which may be shown for six hours only, and nothing made for another account. */
private fun SettingsActivity.keepable(user: String): List<DiscoveryPick> {
    val sameUser = user.isNotBlank() && PreferenceManager.getDefaultSharedPreferences(this).getString(PICKS_USER, "") == user
    return cachedDiscoveryPicks.filter { it.discogsMasterId <= 0L && (sameUser || it.lane !in setOf("Weekly Gems", "Listeners Like You")) }
}

internal fun SettingsActivity.renderDiscoverCards() {
    renderDiscoverJob?.cancel()
    // The focus view only exists on "All". Any other filter means the user went back to the normal feed.
    if (discoverCustomPicks && selectedDiscoverFilter != "All") { discoverFocusPicks = emptyList(); discoverFocusLabel = ""; discoverFocusBandcampGenre = "" }
    // Remember where the user is (vertical position and each carousel's position) so a rebuild does not jump to the top.
    val sameFilter = lastRenderedDiscoverFilter == selectedDiscoverFilter
    var keepY = 0
    val carouselStates = HashMap<String, android.os.Parcelable>()
    // Read at the moment the old cards go: the listener may have scrolled on while the new ones were being prepared.
    fun rememberPlace() {
        if (!sameFilter) return
        keepY = tabDiscover.scrollY
        for (i in 0 until discoverCardsContainer.childCount) {
            val v = discoverCardsContainer.getChildAt(i)
            val rv = v.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rv_crate_carousel) ?: continue
            val title = v.findViewById<TextView>(R.id.tv_crate_section_title)?.text?.toString() ?: continue
            rv.layoutManager?.onSaveInstanceState()?.let { carouselStates[title] = it }
        }
    }
    lastRenderedDiscoverFilter = selectedDiscoverFilter
    // A different view (filter chip, focus view, back) fades in; the same view re-rendering in place does not blink.
    if (!sameFilter) {
        discoverCardsContainer.animate().cancel()
        discoverCardsContainer.alpha = 0f
        if (DesignMotion.animationsEnabled(this)) discoverCardsContainer.translationY = dp(8).toFloat()
    }
    discoverRenderedDayKey = DailyPicksStore.todayKey()
    val job = lifecycleScope.launch {
        val (savedList, seedSummary, dailySel, genreOf) = withContext(Dispatchers.IO) {
            val saved = db.getListeningList()
            val txt = ""
            // Today's picks come from storage (instant). A new day, or a hidden pick, chooses again from local data only.
            val daily = if (selectedDiscoverFilter == "All" && discoverFocusPicks.isEmpty()) {
                runCatching { DailyPicksStore.ensureToday(this@renderDiscoverCards, db, cachedDiscoveryPicks) }.getOrNull()
            } else null
            // Genre line for artist and recommendation cards that carry none: the artist's own tags, then the bundled list.
            val tagsMap = db.getAllArtistTagsMap()
            val canonGenres = DailyPicksStore.canon(this@renderDiscoverCards).first.associate { DailyPicker.artistKey(it.name) to it.genre }
            val resolver: (DiscoveryPick) -> String = { p ->
                CardGenre.of(p, { k -> tagsMap[k]?.tags }, canonGenres)
            }
            DiscoverRenderData(saved, txt, daily, resolver)
        }
        if (isFinishing || isDestroyed) return@launch
        val savedByKey = savedList.associateBy { TrackNormalizer.buildKey(it.artist, it.title) }
        val dgToken = withContext(Dispatchers.IO) { SecurePrefs.getSecret(this@renderDiscoverCards, "discogs_token") }
        if (isFinishing || isDestroyed) return@launch
        val artRepo = ArtworkRepository.get(this@renderDiscoverCards)
        if (!discoverRefreshing) tvDiscoverStatus.text = discoverStatusText(savedList.size)
        lastDiscoverSig = discoverSignature()
        rememberPlace()
        discoverCardsContainer.removeAllViews()
        if (!sameFilter) tabDiscover.scrollTo(0, 0)

        if (selectedDiscoverFilter == "Loved") { addMarkList(Marks.HEARTS); return@launch }
        if (selectedDiscoverFilter == "Shelf") { addMarkList(Marks.SHELF); return@launch }

        if (selectedDiscoverFilter == "Listening List") {
            if (savedList.isEmpty()) {
                addEmptyDiscoverNote(getString(R.string.ui_your_listening_list_is_empty_t))
                return@launch
            }
            val byKind = savedList.groupBy { savedKind(it) }
            var heading = ""
            for (item in listOf(Marks.ARTIST, Marks.ALBUM, Marks.TRACK).flatMap { byKind[it].orEmpty() }) {
                if (savedKind(item) != heading) {
                    heading = savedKind(item)
                    val title = when (heading) { Marks.ARTIST -> R.string.disc_chip_artists; Marks.ALBUM -> R.string.disc_chip_albums; else -> R.string.disc_chip_tracks }
                    discoverCardsContainer.addView(groupHeading(getString(title), byKind.getValue(heading).size))
                }
                val card = layoutInflater.inflate(R.layout.item_discovery_card, discoverCardsContainer, false)
                bindLaneBadge(card.findViewById(R.id.tv_pick_lane), "Listening List")
                card.findViewById<TextView>(R.id.tv_pick_reason).text = PickText.scrubSources(item.sourceHint).ifBlank { getString(R.string.ui_saved) }
                card.findViewById<TextView>(R.id.tv_pick_title).text = item.title
                val artistTv = card.findViewById<TextView>(R.id.tv_pick_artist)
                if (item.artist.trim().equals(item.title.trim(), ignoreCase = true)) {
                    val g = genreOf(DiscoveryPick(artist = item.artist, title = item.title, album = item.album, lane = "Listening List", reason = "", entityType = "artist"))
                    artistTv.text = g
                    artistTv.visibility = if (g.isBlank()) View.GONE else View.VISIBLE
                } else {
                    artistTv.text = item.artist
                    artistTv.visibility = if (item.artist.isBlank()) View.GONE else View.VISIBLE
                }
                artRepo.bindArtwork(
                    imageView = card.findViewById(R.id.iv_pick_art),
                    scope = lifecycleScope,
                    entityType = "album",
                    artist = item.artist,
                    albumOrTitle = item.album.ifBlank { item.title },
                    discogsToken = dgToken,
                    hints = ArtHints(item.spotifyUri, item.recordingMbid, albumKnown = item.album.isNotBlank(), track = item.title),
                )
                card.findViewById<MaterialButton>(R.id.btn_open_streamer).setOnClickListener {
                    launchTrackWithPreference(item.artist, item.title, item.album, item.spotifyUri)
                }
                bindLocalButton(card.findViewById(R.id.btn_open_local), item.artist, item.title)
                val btnToggle = card.findViewById<MaterialButton>(R.id.btn_toggle_list)
                btnToggle.text = getString(R.string.ui_remove)
                btnToggle.setOnClickListener {
                    lifecycleScope.launch {
                        withContext(Dispatchers.IO) { db.removeFromListeningList(item.id) }
                        renderDiscoverCards()
                    }
                }
                discoverCardsContainer.addView(card)
            }
            val exportBar = LinearLayout(this@renderDiscoverCards).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(10); bottomMargin = dp(96) }
            }
            val btnCsv = MaterialButton(this@renderDiscoverCards, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "Export CSV"
                minHeight = dp(48); minimumHeight = dp(48)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) }
                setOnClickListener { launchExportListeningListCsv() }
            }
            val btnJson = MaterialButton(this@renderDiscoverCards, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "Export JSON"
                minHeight = dp(48); minimumHeight = dp(48)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(6) }
                setOnClickListener { launchExportListeningListJson() }
            }
            exportBar.addView(btnCsv)
            exportBar.addView(btnJson)
            discoverCardsContainer.addView(exportBar)
            return@launch
        }

        // Record-Store Carousel Mode on "All": organized horizontally like Discogs crates
        if (selectedDiscoverFilter == "All") {
            if (discoverFocusPicks.isEmpty() && cachedDiscoveryPicks.isEmpty() && savedList.isEmpty()) {
                addEmptyDiscoverNote(getString(R.string.ui_nothing_here_yet_tap_refresh_o))
                return@launch
            }
            val sharedPool = androidx.recyclerview.widget.RecyclerView.RecycledViewPool().apply {
                setMaxRecycledViews(0, 24)
            }
            val accent = currentAccentColor()

            fun bindCrateRecycler(
                rv: androidx.recyclerview.widget.RecyclerView,
                items: List<DiscoveryPick>,
                showReason: Boolean = true,
            ) {
                val lm = androidx.recyclerview.widget.LinearLayoutManager(
                    this@renderDiscoverCards,
                    androidx.recyclerview.widget.LinearLayoutManager.HORIZONTAL,
                    false,
                ).apply {
                    initialPrefetchItemCount = 4
                    recycleChildrenOnDetach = true
                }
                rv.layoutManager = lm
                // Not fixed size: the carousel must re-measure if a card's height changes (font scale, late text).
                rv.setHasFixedSize(false)
                rv.setItemViewCacheSize(6)
                rv.itemAnimator = null // no change animations: Save/Saved flips must not flicker or shift neighbours
                rv.overScrollMode = View.OVER_SCROLL_NEVER
                rv.isNestedScrollingEnabled = false
                rv.setRecycledViewPool(sharedPool)
                val crateAdapter = DiscoverCrateAdapter(
                    context = this@renderDiscoverCards,
                    cleanFormatInfoText = { cleanFormatInfo(it) },
                    picks = items,
                    savedKeys = savedByKey.keys,
                    artRepo = artRepo,
                    scope = lifecycleScope,
                    discogsToken = dgToken,
                    genreOf = genreOf,
                    showReason = showReason,
                    onTapCard = { showLinerNotesSheet(it) },
                )
                rv.adapter = crateAdapter
            }

            var carouselIdx = 0
            suspend fun addCarousel(title: String, subtitle: String, items: List<DiscoveryPick>) {
                if (items.isEmpty()) return
                val prefetchCount = if (carouselIdx < 3) 6 else 2 // prioritize visible top rows before flooding cover gates
                carouselIdx++
                val sec = layoutInflater.inflate(R.layout.item_crate_section, discoverCardsContainer, false)
                sec.findViewById<TextView>(R.id.tv_crate_section_title).text = title
                sec.findViewById<TextView>(R.id.tv_crate_section_sub).text = subtitle
                sec.findViewById<TextView>(R.id.tv_crate_section_count).text = "${items.size}"
                val rv = sec.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rv_crate_carousel)
                // Descriptions for the first few cards load quietly one after another, so their sheets open with text.
                val aboutItems = items.filter { it.entityType != "history" && PickText.parseDetail(it.editorialDetail).about.length < 120 }.take(3)
                if (aboutItems.isNotEmpty()) lifecycleScope.launch {
                    for (p in aboutItems) { if (isFinishing || isDestroyed) break; runCatching { fetchAboutText(p, dgToken) } }
                }
                items.take(prefetchCount).forEach { p -> // first screenful loads at once; lower rows load lazily on scroll
                    artRepo.prefetch(
                        scope = lifecycleScope,
                        entityType = if (p.entityType == "artist") "artist" else "album",
                        artist = p.artist,
                        albumOrTitle = p.album.ifBlank { p.title },
                        directUrl = p.imageUrl,
                        discogsToken = dgToken,
                        hints = coverHints(p),
                    )
                }

                // One reason shared by every card of a lane (or one that just repeats the section subtitle) is said once, in the
                // sheet footnote, not on every card.
                val reasons = items.map { PickText.scrubSources(TextFix.line(it.reason)) }.filter { it.isNotBlank() }
                val showReason = !(reasons.distinct().size == 1 && reasons.size > 1) &&
                    reasons.none { it.equals(subtitle, ignoreCase = true) }
                bindCrateRecycler(
                    rv = rv,
                    items = items,
                    showReason = showReason,
                )
                carouselStates[title]?.let { rv.layoutManager?.onRestoreInstanceState(it) }
                discoverCardsContainer.addView(sec)
                // A fresh view builds one carousel per frame instead of all at once, so the tab never freezes while rows inflate.
                // A re-render in place (same filter, scroll position kept) stays instant so the scroll restore does not jump.
                if (keepY == 0) kotlinx.coroutines.delay(16)
            }

            // Focus view (Find Similar / explore): a Back button, then only the results. No Today's Picks, no other lanes:
            // a short list renders at once and the rest of Discover is one tap away, never hidden behind a long carousel stack.
            if (discoverFocusPicks.isNotEmpty()) {
                val focus = discoverFocusPicks
                val header = LinearLayout(this@renderDiscoverCards).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(4), dp(4), dp(4), dp(10))
                }
                header.addView(TextView(this@renderDiscoverCards).apply {
                    text = discoverFocusLabel
                    setTextColor(accent)
                    textSize = 16f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                })
                header.addView(MaterialButton(this@renderDiscoverCards, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    text = "\u2190 Back to your picks"
                    minHeight = dp(48); minimumHeight = dp(48)
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) }
                    setOnClickListener { exitDiscoverFocus() }
                })
                BandcampRecs.discoverGenreUrl(discoverFocusBandcampGenre)?.let { bcUrl ->
                    header.addView(bandcampChip(discoverFocusBandcampGenre, bcUrl, includeGenre = true).apply {
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) }
                    })
                }
                discoverCardsContainer.addView(header)
                val artists = focus.filter { it.entityType == "artist" }
                val albums = focus.filter { it.entityType == "album" }
                val tracks = focus.filter { it.entityType != "artist" && it.entityType != "album" }
                addCarousel("Artists in this neighbourhood", "Where to go next", artists)
                addCarousel("Albums to start on", "Full records, not single tracks", albums)
                addCarousel("Tracks to try", "Pressed play from the same neighbourhood", tracks)
                discoverCardsContainer.addView(android.widget.Space(this@renderDiscoverCards).apply {
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(96))
                })
                return@launch
            }

            addTodaysPicks(dailySel, artRepo, dgToken, savedByKey.keys, accent, genreOf)
            if (keepY == 0) kotlinx.coroutines.delay(16) // let the first cards appear before building the carousels below

            if (savedList.isNotEmpty()) {
                val savedPicks = savedList.take(10).map { s ->
                    DiscoveryPick(
                        artist = s.artist,
                        title = s.title,
                        album = s.album,
                        lane = "Listening List",
                        reason = PickText.scrubSources(s.sourceHint).ifBlank { "Saved to your crate" },
                        recordingMbid = s.recordingMbid,
                        spotifyUri = s.spotifyUri,
                        // A saved artist (title is the artist's own name) is shown and cover-searched as an artist.
                        entityType = if (s.artist.trim().equals(s.title.trim(), ignoreCase = true)) "artist" else "album",
                    )
                }
                addCarousel("Your Listening Crate", "Saved records ready to spin", savedPicks)
            }

            val byLane = cachedDiscoveryPicks.groupBy { it.lane }
            addCarousel("Today in Music History", "Concerts, album releases and artist milestones", byLane["Today History"].orEmpty())
            addCarousel("Recommended Artists", "New to you, drawn from recent and long-time favourites and your own music", byLane["Recommended Artists"].orEmpty())
            addCarousel("Albums Worth Hearing", "Recommended albums you haven't scrobbled yet", byLane["Albums Worth Hearing"].orEmpty())
            addCarousel("Because You Listen", seedSubtitle(byLane["Builds On"].orEmpty(), "Artists and tracks close to what you play"), byLane["Builds On"].orEmpty())
            addCarousel("New Releases", if (PreferenceManager.getDefaultSharedPreferences(this@renderDiscoverCards).getString("verified_username", "").isNullOrBlank()) "Just out, from all kinds of music"
                else "New releases from artists you play or follow", byLane["Fresh"].orEmpty())
            val driftPicks = byLane["Genre Drift"].orEmpty()
            addCarousel("Genre Drift", driftSubtitle(driftPicks), driftPicks)
            addRadios(driftPicks.flatMap { it.genres }.firstOrNull { BandcampRecs.discoverGenreUrl(it) != null }.orEmpty())
            addCarousel("Styles, Bridges & Eras", "Nearby styles and decades to explore", byLane["Pathbreaking"].orEmpty())
            addCarousel(
                "Listeners Like You",
                "Picks from listeners with similar taste",
                (byLane["Listeners Like You"].orEmpty() + byLane["Weekly Gems"].orEmpty()),
            )
            addCarousel("Deep Cuts", "Lesser-known tracks from artists within your taste palette", byLane["Deep Cuts"].orEmpty())

            addPlaylistRow()

            // Room under the last carousel so the floating navigation bar never covers its buttons.
            discoverCardsContainer.addView(android.widget.Space(this@renderDiscoverCards).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(24))
            })
            return@launch
        }

        val filtered = if (selectedDiscoverFilter == "Listeners Like You") {
            cachedDiscoveryPicks.filter { it.lane == "Listeners Like You" || it.lane == "Weekly Gems" }
        } else {
            cachedDiscoveryPicks.filter { it.lane == selectedDiscoverFilter || (selectedDiscoverFilter == "Pathbreaking" && it.lane == "Genre Drift") }
        }
        if (filtered.isEmpty()) {
            addEmptyDiscoverNote(getString(R.string.ui_nothing_here_yet_tap_refresh_o))
            return@launch
        }

        for (pick in filtered) {
            val card = layoutInflater.inflate(R.layout.item_discovery_card, discoverCardsContainer, false)
            bindLaneBadge(card.findViewById(R.id.tv_pick_lane), pick.lane)
            if (selectedDiscoverFilter != "All") card.findViewById<View>(R.id.tv_pick_lane).visibility = View.GONE
            card.findViewById<TextView>(R.id.tv_pick_reason).text = PickText.scrubSources(TextFix.line(pick.reason))
            card.findViewById<TextView>(R.id.tv_pick_title).text = pick.title
            val artistTv = card.findViewById<TextView>(R.id.tv_pick_artist)
            artistTv.text = when {
                pick.entityType == "history" -> {
                    // Type, genre and year ("Birthday • Soul & R&B • 1939"); the name is already the title.
                    listOf(pick.kind, pick.genres.firstOrNull().orEmpty().ifBlank { genreOf(pick) }, pick.year).filter { it.isNotBlank() }.joinToString(" • ")
                }
                pick.entityType == "artist" && pick.artist.trim().equals(pick.title.trim(), ignoreCase = true) -> {
                    // Show genre/styles instead of repeating the artist's own name under the title.
                    listOfNotNull(
                        pick.genres.firstOrNull().orEmpty().ifBlank { genreOf(pick) }.takeIf { it.isNotBlank() },
                        pick.styles.take(2).joinToString(", ").takeIf { it.isNotBlank() },
                    ).distinct().joinToString(" • ")
                }
                else -> buildString {
                    append(pick.artist)
                    if (pick.year.isNotBlank()) append(" • ${pick.year}")
                    if (pick.styles.isNotEmpty()) append(" • ${pick.styles.take(2).joinToString(", ")}")
                }
            }
            artistTv.visibility = if (artistTv.text.isBlank()) View.GONE else View.VISIBLE
            artRepo.bindArtwork(
                imageView = card.findViewById(R.id.iv_pick_art),
                scope = lifecycleScope,
                entityType = if (pick.entityType == "artist") "artist" else "album",
                artist = HistoryKinds.coverArtist(pick),
                albumOrTitle = pick.album.ifBlank { pick.title },
                directUrl = directCover(pick),
                discogsToken = dgToken,
                hints = coverHints(pick),
            )
            card.setOnClickListener { showLinerNotesSheet(pick) }

            card.findViewById<MaterialButton>(R.id.btn_open_streamer).setOnClickListener {
                playDiscoverPick(pick)
            }
            bindLocalButton(card.findViewById(R.id.btn_open_local), pick.artist, pick.title)

            val key = TrackNormalizer.buildKey(pick.artist, pick.title)
            val btnList = card.findViewById<MaterialButton>(R.id.btn_toggle_list)
            btnList.text = if (key in savedByKey) getString(R.string.ui_saved_2) else getString(R.string.ui_save)
            btnList.setOnClickListener {
                lifecycleScope.launch {
                    val (nowSaved, totalSaved) = withContext(Dispatchers.IO) {
                        val existing = db.getListeningList().firstOrNull {
                            TrackNormalizer.buildKey(it.artist, it.title) == key
                        }
                        val savedFlag = if (existing != null) {
                            db.removeFromListeningList(existing.id)
                            false
                        } else {
                            db.addToListeningList(
                                artist = pick.artist,
                                title = pick.title,
                                album = pick.album,
                                sourceHint = pick.reason,
                                recordingMbid = pick.recordingMbid,
                                spotifyUri = pick.spotifyUri, notes = pickKind(pick),
                            )
                            db.isInListeningList(pick.artist, pick.title)
                        }
                        savedFlag to db.getListeningList().size
                    }
                    DynamoQaGate.verifyButtonAction(
                        if (nowSaved) "Save" else "Remove",
                        true,
                        "${pick.artist} - ${pick.title}",
                    )
                    btnList.text = if (nowSaved) getString(R.string.ui_saved_2) else getString(R.string.ui_save)
                    tvDiscoverStatus.text = discoverStatusText(totalSaved)
                    Toast.makeText(
                        this@renderDiscoverCards,
                        if (nowSaved) "Saved" else "Removed",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
            discoverCardsContainer.addView(card)
        }
    }
    renderDiscoverJob = job
    job.invokeOnCompletion { cause ->
        // Always restore visibility when this job is the latest render, respecting system animation settings.
        discoverCardsContainer.post {
            if (renderDiscoverJob !== job) return@post
            if (!DesignMotion.animationsEnabled(this@renderDiscoverCards)) {
                discoverCardsContainer.animate().cancel()
                discoverCardsContainer.alpha = 1f
                discoverCardsContainer.translationY = 0f
            } else {
                discoverCardsContainer.animate().alpha(1f).translationY(0f).setDuration(180)
                    .setInterpolator(androidx.interpolator.view.animation.FastOutSlowInInterpolator()).start()
            }
        }
        if (cause == null && renderDiscoverJob === job && keepY > 0) tabDiscover.post { tabDiscover.scrollTo(0, keepY) }
    }
}


private data class DiscoverRenderData(
    val saved: List<ListeningListItem>,
    val seedSummary: String,
    val daily: DailySelection?,
    val genreOf: (DiscoveryPick) -> String,
)

/** Top-of-Discover section: Artist of the Day and Album of the Day side by side. Reads stored data only; never waits on the network. */
private fun SettingsActivity.addTodaysPicks(
    sel: DailySelection?,
    artRepo: ArtworkRepository,
    dgToken: String,
    savedKeys: Set<String>,
    accent: Int,
    genreOf: (DiscoveryPick) -> String,
) {
    if (sel == null) return
    val sec = layoutInflater.inflate(R.layout.item_crate_section, discoverCardsContainer, false)
    sec.findViewById<TextView>(R.id.tv_crate_section_title).text = getString(R.string.ui_todays_picks)
    sec.findViewById<TextView>(R.id.tv_crate_section_sub).text = getString(R.string.ui_todays_picks_sub)
    sec.findViewById<View>(R.id.tv_crate_section_count).visibility = View.GONE
    sec.findViewById<View>(R.id.rv_crate_carousel).visibility = View.GONE
    discoverCardsContainer.addView(sec)

    val row = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
    }
    // Views that receive the descriptions when they arrive. Replaced on every render, so a re-render never leaves the
    // enrichment writing into views that are no longer on screen.
    val blurbViews = HashMap<String, TextView>()
    dailyBlurbViews = blurbViews

    fun bindCard(
        kicker: String,
        pickOf: (DailySelection) -> DiscoveryPick,
        metaOf: (DiscoveryPick, DailySelection) -> String,
        blurbOf: (DailySelection) -> String,
        first: Boolean,
    ) {
        val pick = pickOf(sel)
        val card = layoutInflater.inflate(R.layout.item_daily_card, row, false)
        DesignMotion.pressFeedback(card, 0.98f)
        if (!first) (card.layoutParams as LinearLayout.LayoutParams).topMargin = dp(12)
        card.findViewById<TextView>(R.id.tv_daily_kicker).text = kicker
        card.findViewById<TextView>(R.id.tv_daily_title).text = TextFix.line(pick.title)
        val metaTv = card.findViewById<TextView>(R.id.tv_daily_meta)
        val meta = metaOf(pick, sel)
        metaTv.text = meta
        metaTv.visibility = if (meta.isBlank()) View.GONE else View.VISIBLE
        card.findViewById<TextView>(R.id.tv_daily_reason).apply {
            text = PickText.scrubSources(pick.reason)
            visibility = if (text.isBlank()) View.GONE else View.VISIBLE
            if (pick.reason.startsWith("New to you")) setTextColor(currentNewColor())
        }
        val blurbTv = card.findViewById<TextView>(R.id.tv_daily_blurb)
        // Whole sentences within the card budget, or no text at all (never half a sentence, never filler).
        blurbTv.text = blurbOf(sel)
        blurbTv.visibility = if (blurbTv.text.isBlank()) View.GONE else View.VISIBLE
        blurbViews[kicker] = blurbTv
        artRepo.bindArtwork(
            imageView = card.findViewById(R.id.iv_daily_art),
            scope = lifecycleScope,
            entityType = if (pick.entityType == "artist") "artist" else "album",
            artist = pick.artist,
            albumOrTitle = pick.album.ifBlank { pick.title },
            discogsToken = dgToken,
            hints = coverHints(pick),
        )
        // The sheet and Play always use the latest stored pick (descriptions arrive after the card is drawn).
        fun latest(): DiscoveryPick = DailyPicksStore.peekToday(this)?.let(pickOf) ?: pick
        card.setOnClickListener { showLinerNotesSheet(latest()) }
        card.findViewById<MaterialButton>(R.id.btn_daily_play).setOnClickListener { playDiscoverPick(latest()) }
        val key = TrackNormalizer.buildKey(pick.artist, pick.title)
        val btnSave = card.findViewById<MaterialButton>(R.id.btn_daily_save)
        btnSave.tag = "save|$key"
        btnSave.text = if (key in savedKeys) getString(R.string.ui_saved_2) else getString(R.string.ui_save)
        btnSave.setOnClickListener {
            val p = latest()
            lifecycleScope.launch {
                val nowSaved = withContext(Dispatchers.IO) {
                    val existing = db.getListeningList().firstOrNull { TrackNormalizer.buildKey(it.artist, it.title) == key }
                    if (existing != null) {
                        db.removeFromListeningList(existing.id)
                        false
                    } else {
                        db.addToListeningList(
                            artist = p.artist, title = p.title, album = p.album, sourceHint = p.reason,
                            recordingMbid = p.recordingMbid, spotifyUri = p.spotifyUri, notes = pickKind(p),
                        )
                        true
                    }
                }
                showSavedState(key, nowSaved)
                Toast.makeText(this@addTodaysPicks, if (nowSaved) "Saved" else "Removed", Toast.LENGTH_SHORT).show()
            }
        }
        row.addView(card)
    }

    bindCard(
        kicker = getString(R.string.ui_album_of_the_day),
        pickOf = { DailyPicksStore.albumPick(it) },
        metaOf = { p, s -> listOf(p.artist, if (s.album.year > 0) s.album.year.toString() else "", s.album.genre).filter { it.isNotBlank() }.joinToString(" \u2022 ") },
        blurbOf = { DailyPicker.albumCardText(it.album.blurb, it.album.facts) },
        first = true,
    )
    bindCard(
        kicker = getString(R.string.ui_artist_of_the_day),
        pickOf = { DailyPicksStore.artistPick(it) },
        metaOf = { p, s -> listOf(s.artist.genre.ifBlank { genreOf(p) }, s.artist.decade).filter { it.isNotBlank() }.joinToString(" \u2022 ") },
        blurbOf = { DailyPicker.cardBlurb(it.artist.blurb) },
        first = false,
    )
    discoverCardsContainer.addView(row)

    // Descriptions arrive after the cards are on screen and fill in place; no rebuild, no scroll jump. A render that happens
    // meanwhile replaces dailyBlurbViews, and the fill below always writes into the current views. A run that hangs does not
    // block the next one for more than 90 seconds.
    val nowMs = System.currentTimeMillis()
    val running = dailyEnrichStartedAt > 0L && nowMs - dailyEnrichStartedAt < 90_000L
    val needsFacts = "Personnel:" !in sel.album.facts && sel.enrichTries < 3
    if ((sel.artist.blurb.isBlank() || sel.album.blurb.isBlank() || needsFacts) && !running) {
        dailyEnrichStartedAt = nowMs
        lifecycleScope.launch {
            try {
                val updated = kotlinx.coroutines.withTimeoutOrNull(60_000L) {
                    DailyPicksStore.enrich(this@addTodaysPicks, discogsClient, dgToken)
                }
                if (updated != null && !isFinishing && !isDestroyed) {
                    fun fill(kicker: String, blurb: String) {
                        val tv = dailyBlurbViews[kicker]?.takeIf { it.isAttachedToWindow } ?: return
                        tv.text = blurb
                        tv.visibility = if (tv.text.isBlank()) View.GONE else View.VISIBLE
                    }
                    fill(getString(R.string.ui_artist_of_the_day), DailyPicker.cardBlurb(updated.artist.blurb))
                    fill(getString(R.string.ui_album_of_the_day), DailyPicker.albumCardText(updated.album.blurb, updated.album.facts))
                }
            } finally {
                dailyEnrichStartedAt = 0L
            }
        }
    }
}


private class DiscoverCrateAdapter(
    private val context: android.content.Context,
    private val cleanFormatInfoText: (String) -> String,
    picks: List<DiscoveryPick>,
    savedKeys: Set<String>,
    private val artRepo: ArtworkRepository,
    private val scope: kotlinx.coroutines.CoroutineScope,
    private val discogsToken: String,
    private val genreOf: (DiscoveryPick) -> String,
    private val showReason: Boolean,
    private val onTapCard: (DiscoveryPick) -> Unit,
) : androidx.recyclerview.widget.RecyclerView.Adapter<DiscoverCrateAdapter.VH>() {

    private val items = picks.toMutableList()
    private val localSaved = savedKeys.toMutableSet()
    private val shelved = Marks.shelfKeys(context)

    private fun isKey(p: DiscoveryPick, key: String) = TrackNormalizer.buildKey(p.artist, p.title) == key
    fun has(key: String) = items.any { isKey(it, key) }
    fun only(key: String) = items.all { isKey(it, key) }
    fun drop(key: String) { for (i in items.indices.reversed()) if (isKey(items[i], key)) { items.removeAt(i); notifyItemRemoved(i) } }
    private var rowHasSaved = false

    init { rowHasSaved = anySaved() }

    data class CardTexts(val title: String, val artist: String, val meta: String)
    data class LineSpec(val blockPx: Int, val savedPx: Int)

    private val texts = java.util.IdentityHashMap<DiscoveryPick, CardTexts>(items.size)
    private val allArtists = items.all { it.entityType == "artist" }

    /** Flips one card's Save button, without redrawing its cover. */
    @android.annotation.SuppressLint("NotifyDataSetChanged")
    fun setSaved(key: String, saved: Boolean) {
        if (saved) localSaved.add(key) else localSaved.remove(key)
        val had = rowHasSaved
        rowHasSaved = anySaved()
        if (had != rowHasSaved) notifyDataSetChanged()
        else items.forEachIndexed { i, p -> if (TrackNormalizer.buildKey(p.artist, p.title) == key) notifyItemChanged(i) }
    }

    /** The three text blocks of one card, worked out once. Used to bind the card and to measure the carousel before it is drawn. */
    private fun cardTexts(pick: DiscoveryPick): CardTexts = texts.getOrPut(pick) { buildTexts(pick) }

    private fun buildTexts(pick: DiscoveryPick): CardTexts {
        val isArtist = pick.entityType == "artist"
        val title = TextFix.line(pick.title)
        // Genre for artist and recommendation cards: the pick's own, else the artist's tags, else the bundled list, else nothing.
        val genre = pick.genres.firstOrNull().orEmpty().ifBlank { genreOf(pick) }
        val artistLine = when {
            isArtist -> genre
            TextFix.line(pick.artist).equals(TextFix.line(pick.title), ignoreCase = true) -> ""
            else -> TextFix.line(pick.artist)
        }
        val lines = mutableListOf<String>()
        // The year, and for history what kind of entry it is. The section title already says "Artists" or "Albums".
        if (!isArtist) listOf(pick.year.trim(), pick.kind.takeIf { pick.entityType == "history" }.orEmpty()).filter { it.isNotBlank() }.joinToString(" \u2022 ").takeIf { it.isNotBlank() }?.let { lines.add(it) }
        if (pick.lane == "Genre Drift") {
            lines.add(PickText.scrubSources(pick.reason)) // why this genre is here matters more than how many people own the record
        } else if (pick.entityType == "history") {
            PickText.historyCardGenre(genre).takeIf { it.isNotBlank() }?.let { lines.add(it) }
            PickText.historyBlurb(pick.reason, pick.title).takeIf { it.isNotBlank() }?.let { lines.add(it) }
        } else {
            // For an artist the genre already sits under the name, so only the finer styles follow.
            val taxLine = ((if (isArtist) emptyList() else listOf(genre).filter { it.isNotBlank() }) + pick.styles.take(2)).distinct().joinToString(" \u2022 ")
            if (taxLine.isNotBlank()) lines.add(taxLine)
            cleanFormatInfoText(pick.formatInfo).takeIf { it.isNotBlank() }?.let { lines.add(it) }
            if (showReason && (lines.size <= (if (pick.year.isBlank()) 0 else 1) || isArtist)) lines.add(PickText.scrubSources(pick.reason))
        }
        return CardTexts(title, artistLine, lines.joinToString("\n") { TextFix.line(it) })
    }

    /**
     * Lines each text block needs across the whole carousel, measured at the card's real text width and font sizes.
     * Computed once, before any card is drawn, so the carousel's height is right from the first frame.
     */
    private val spec: LineSpec by lazy {
        val res = context.resources
        val widthPx = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_DIP, 136f, res.displayMetrics).toInt()
        fun paint(sp: Float, medium: Boolean) = android.text.TextPaint(android.text.TextPaint.ANTI_ALIAS_FLAG).apply {
            textSize = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, sp, res.displayMetrics)
            typeface = if (medium) android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL) else android.graphics.Typeface.DEFAULT
        }
        val pTitle = paint(14f, true)
        val pArtist = paint(14f, false)
        val pMeta = paint(12f, false)
        fun count(text: String, p: android.text.TextPaint, max: Int): Int {
            if (text.isBlank()) return 0
            return CardLines.measure(text, max) { t, mx ->
                android.text.StaticLayout.Builder.obtain(t, 0, t.length, p, widthPx)
                    .setMaxLines(mx).setEllipsize(android.text.TextUtils.TruncateAt.END).setIncludePad(true).build().lineCount
            }
        }
        // Artist rows only carry a short reason, so they reserve at most two meta lines; album rows keep three for the facts.
        val metaMax = if (allArtists) 2 else 3
        fun lineH(p: android.text.TextPaint): Int { val fm = p.fontMetricsInt; return fm.bottom - fm.top + fm.leading }
        fun px(dp: Float) = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_DIP, dp, res.displayMetrics).toInt()
        // The tallest card decides. Adding up the most lines of each kind would leave a gap no card fills.
        val block = items.maxOfOrNull { pick ->
            val x = cardTexts(pick)
            val a = count(x.artist, pArtist, 2); val m = count(x.meta, pMeta, metaMax)
            px(8f) + count(x.title, pTitle, 2) * lineH(pTitle) + (if (a > 0) px(2f) + a * lineH(pArtist) else 0) + (if (m > 0) px(4f) + m * lineH(pMeta) else 0)
        } ?: 0
        LineSpec(block, lineH(pMeta))
    }

    /** Room for the Saved mark is kept only in a row that has one. */
    private fun anySaved() = items.any { TrackNormalizer.buildKey(it.artist, it.title) in localSaved }

    class VH(view: View) : androidx.recyclerview.widget.RecyclerView.ViewHolder(view) {
        val art: ImageView = view.findViewById(R.id.iv_crate_art)
        val title: TextView = view.findViewById(R.id.tv_crate_title)
        val artist: TextView = view.findViewById(R.id.tv_crate_artist)
        val meta: TextView = view.findViewById(R.id.tv_crate_meta)
        val textBlock: View = view.findViewById(R.id.crate_text_block)
        val saved: View = view.findViewById(R.id.tv_crate_saved)
        val tick: View = view.findViewById(R.id.iv_crate_tick)
    }

    override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): VH {
        val v = android.view.LayoutInflater.from(parent.context).inflate(R.layout.item_crate_card, parent, false)
        return VH(v)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val pick = items[position]
        val isArtist = pick.entityType == "artist"
        artRepo.bindArtwork(
            imageView = holder.art,
            scope = scope,
            entityType = if (isArtist) "artist" else "album",
            artist = HistoryKinds.coverArtist(pick),
            albumOrTitle = pick.album.ifBlank { pick.title },
            directUrl = directCover(pick),
            discogsToken = discogsToken,
            hints = coverHints(pick),
        )
        holder.tick.visibility = if (Marks.onShelf(shelved, pick.artist, pick.title, pick.album, pick.entityType)) View.VISIBLE else View.GONE
        val texts = cardTexts(pick)
        holder.title.text = texts.title
        holder.title.minLines = 1
        holder.artist.text = texts.artist
        // Blank lines are hidden, not reserved: text sits right under the title. Every card in a carousel still gets the same
        // block height (minHeight), so cards match and Play/Save never clip; the spare height falls above the buttons.
        holder.artist.minLines = 1
        holder.artist.visibility = if (texts.artist.isBlank()) View.GONE else View.VISIBLE
        holder.meta.text = texts.meta
        holder.meta.minLines = 1
        holder.meta.maxLines = if (allArtists) 2 else 3
        holder.meta.visibility = if (texts.meta.isBlank()) View.GONE else View.VISIBLE
        holder.textBlock.minimumHeight = spec.blockPx + (if (rowHasSaved && TrackNormalizer.buildKey(pick.artist, pick.title) !in localSaved) spec.savedPx else 0)

        val key = TrackNormalizer.buildKey(pick.artist, pick.title)
        holder.saved.visibility = if (key in localSaved) View.VISIBLE else View.GONE
        DesignMotion.resetPress(holder.itemView)
        DesignMotion.pressFeedback(holder.itemView, 0.98f)
        holder.itemView.setOnClickListener { onTapCard(pick) }
    }
}

internal fun SettingsActivity.bindLaneBadge(tv: TextView, lane: String) {
    val (label, bgColor) = when (lane) {
        "Today History" -> "Today in History" to 0xFF3A2D1A.toInt()
        "Recommended Artists" -> "Recommended Artist" to 0xFF1F2D3D.toInt()
        "Albums Worth Hearing" -> "Album Pick" to 0xFF2B2740.toInt()
        "Deep Cuts" -> "Deep Cuts" to 0xFF33261E.toInt()
        "Pathbreaking" -> "Styles & Eras" to 0xFF3E271E.toInt()
        "Genre Drift" -> "Genre Drift" to 0xFF2A2B3F.toInt()
        "Fresh" -> "New Releases" to 0xFF1E3329.toInt()
        "Builds On" -> "Because You Listen" to 0xFF1F2D3D.toInt()
        "Weekly Gems" -> "Weekly Picks" to 0xFF2E223A.toInt()
        "Listeners Like You" -> "Listeners Like You" to 0xFF2A3A2E.toInt()
        else -> lane to 0xFF2A2F42.toInt()
    }
    tv.text = label
    tv.backgroundTintList = android.content.res.ColorStateList.valueOf(bgColor)
}

internal fun SettingsActivity.bindLocalButton(btnLocal: MaterialButton, artist: String, title: String) {
    lifecycleScope.launch {
        val localUri = withContext(Dispatchers.IO) {
            DiscoveryEngine.hasLocalAudioMatch(this@bindLocalButton, artist, title)
        }
        if (localUri != null) {
            btnLocal.visibility = View.VISIBLE
            btnLocal.setOnClickListener {
                runCatching {
                    val playIntent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(localUri, "audio/*")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(playIntent)
                }.onFailure {
                    Toast.makeText(this@bindLocalButton, getString(R.string.ui_no_local_audio_player_found), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
}

internal fun SettingsActivity.defaultStreamerLabel(): String {
    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    val saved = prefs.getString("preferred_streamer_pkg", "").orEmpty()
    val label = when {
        saved.isBlank() -> "Always ask"
        saved == "WEB" -> "Web"
        else -> DiscoveryEngine.getInstalledStreamers(this).firstOrNull { it.packageName == saved }?.label ?: "Always ask"
    }
    return label
}

internal fun SettingsActivity.playDiscoverPick(pick: DiscoveryPick) = launchTrackWithPreference(pick.artist, pick.title, pick.album, pick.spotifyUri, pick.entityType)

internal fun SettingsActivity.showDefaultStreamerPicker() {
    val options = DiscoveryEngine.getInstalledStreamers(this)
    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    val saved = prefs.getString("preferred_streamer_pkg", "").orEmpty()
    val current = if (saved.isBlank()) 0 else options.indexOfFirst { (it.packageName ?: "WEB") == saved } + 1
    showChoice("Default streaming app", listOf("Always ask me") + options.map { it.label }, current) { which ->
        prefs.edit().putString("preferred_streamer_pkg", if (which == 0) "" else options[which - 1].packageName ?: "WEB").apply()
        (supportFragmentManager.findFragmentById(R.id.settings) as? SettingsFragment)?.refreshDynamicSummaries()
    }
}

internal fun SettingsActivity.addEmptyDiscoverNote(msg: String) {
    val tv = TextView(this).apply {
        text = msg
        setTextColor(ContextCompat.getColor(this@addEmptyDiscoverNote, R.color.app_text_secondary))
        textSize = 14f
        setPadding(dp(8), dp(16), dp(8), dp(24))
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    discoverCardsContainer.addView(tv)
}

internal fun SettingsActivity.accentOverlayStyleFor(key: String): Int = Accents.of(key).style

private fun SettingsActivity.accent() = Accents.of(PreferenceManager.getDefaultSharedPreferences(this).getString("accent_theme", "amber"))

/** The second tone: only what is new to the listener. Always beside a word, never on its own. */
internal fun SettingsActivity.currentNewColor(): Int = accent().fresh

internal fun SettingsActivity.currentAccentColor(): Int = accent().main


/** Opens an open-access page in the phone's default browser. Never throws. */
/** Opens [url] in the default browser. Returns false (after a toast) when no browser could handle it. */
internal fun android.app.Activity.openWebLink(url: String): Boolean {
    val uri = Uri.parse(url)
    // Route to the phone's DEFAULT BROWSER (not an installed app that claims the link, e.g. the Wikipedia app).
    // Ask Android which app is the default browser and target it directly: link-capture by an installed app
    // (e.g. Wikipedia) can still win over the browser selector on some phones.
    val defaultBrowserPkg = runCatching {
        val probe = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.example.com")).addCategory(Intent.CATEGORY_BROWSABLE)
        packageManager.resolveActivity(probe, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
    }.getOrNull()?.takeIf { it.isNotBlank() && it != "android" }
    val browserIntent = if (defaultBrowserPkg != null) {
        Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE).setPackage(defaultBrowserPkg)
    } else {
        Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_BROWSER).apply { data = uri }
    }
    return try {
        startActivity(browserIntent)
        true
    } catch (e: android.content.ActivityNotFoundException) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
            true
        } catch (e2: android.content.ActivityNotFoundException) {
            Toast.makeText(this, getString(R.string.ui_no_browser_found), Toast.LENGTH_SHORT).show()
            false
        }
    }
}

/** Credits & Licences: services, artwork, libraries and the licence, in separate sections. */
internal fun SettingsActivity.showCreditsSheet() {
    val dialog = BottomSheetDialog(this)
    val accent = currentAccentColor()
    val cardAlt = getColor(R.color.app_card_alt)
    val stroke = getColor(R.color.app_stroke)
    val textPrimary = getColor(R.color.app_text_primary)
    val textSecondary = getColor(R.color.app_text_secondary)

    fun roundedCard() = android.graphics.drawable.GradientDrawable().apply {
        setColor(cardAlt)
        cornerRadius = dp(14).toFloat()
        setStroke(dp(1), stroke)
    }

    val root = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(20), dp(20), dp(26))
        setBackgroundColor(getColor(R.color.app_card))
    }
    fun heading(t: String) = TextView(this).apply {
        text = t.uppercase(Locale.US)
        setTextColor(accent)
        textSize = 11.5f
        letterSpacing = 0.08f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        setPadding(dp(4), dp(18), dp(4), dp(8))
    }
    fun body(t: String) = TextView(this).apply {
        text = t
        setTextColor(textSecondary)
        textSize = 13.5f
        setLineSpacing(dp(2).toFloat(), 1.2f)
        background = roundedCard()
        setPadding(dp(16), dp(12), dp(16), dp(12))
    }
    fun insetDivider() = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
            marginStart = dp(16); marginEnd = dp(16)
        }
        setBackgroundColor(stroke)
    }
    fun creditRow(r: CreditsData.Row) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(11), dp(16), dp(11))
        addView(TextView(context).apply {
            text = r.name
            setTextColor(textPrimary)
            textSize = 14f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        if (r.provides.isNotBlank()) {
            addView(TextView(context).apply {
                text = r.provides
                setTextColor(textSecondary)
                textSize = 12.5f
                setLineSpacing(dp(1).toFloat(), 1.15f)
                setPadding(0, dp(2), 0, 0)
            })
        }
        if (r.terms.isNotBlank()) {
            addView(TextView(context).apply {
                text = r.terms
                setTextColor(textSecondary)
                textSize = 11.5f
                alpha = 0.85f
                setPadding(0, dp(3), 0, 0)
            })
        }
    }
    fun groupCard(rows: List<CreditsData.Row>) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = roundedCard()
        rows.forEachIndexed { idx, r ->
            if (idx > 0) addView(insetDivider())
            addView(creditRow(r))
        }
    }
    root.addView(TextView(this).apply {
        text = getString(R.string.credits_title)
        setTextColor(textPrimary)
        textSize = 20f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        setPadding(0, 0, 0, dp(2))
    })
    root.addView(TextView(this).apply {
        text = "Open data, services, and open-source libraries"
        setTextColor(textSecondary)
        textSize = 13f
    })
    root.addView(heading(getString(R.string.credits_h_data)))
    root.addView(groupCard(CreditsData.SERVICES))
    root.addView(heading(getString(R.string.credits_h_art)))
    root.addView(body(CreditsData.ARTWORK))
    root.addView(heading(getString(R.string.credits_h_libs)))
    root.addView(groupCard(CreditsData.LIBRARIES))
    root.addView(heading(getString(R.string.credits_h_licence)))
    root.addView(body(CreditsData.LICENCE))
    val full = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
        text = getString(R.string.credits_open_source)
        minHeight = dp(48); minimumHeight = dp(48)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(18) }
        setOnClickListener { openWebLink(AppMeta.REPO_URL) }
    }
    root.addView(full)
    showScrollableSheet(dialog, root)
}


/** Prominent disclosure before sending the user to Android's Notification Access screen. */
internal fun SettingsActivity.openNotificationAccessWithDisclosure() {
    AlertDialog.Builder(this)
        .setTitle(getString(R.string.ui_notif_access_title))
        .setMessage(getString(R.string.ui_notif_access_body))
        .setPositiveButton(getString(R.string.ui_continue)) { _, _ ->
            runCatching { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }.onFailure {
                Toast.makeText(this, getString(R.string.ui_open_notification_access_in_an), Toast.LENGTH_SHORT).show()
            }
        }
        .setNegativeButton(android.R.string.cancel, null)
        // Android 13 and later block this switch for apps that were not installed from a store, and say so only after a tap.
        .apply { if (Build.VERSION.SDK_INT >= 33) setNeutralButton(R.string.ui_notif_access_blocked) { _, _ -> showBlockedAccessHelp() } }
        .show()
}

private fun SettingsActivity.showBlockedAccessHelp() {
    AlertDialog.Builder(this)
        .setTitle(R.string.ui_notif_blocked_title)
        .setMessage(R.string.ui_notif_blocked_body)
        .setPositiveButton(R.string.ui_notif_blocked_open) { _, _ ->
            runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.fromParts("package", packageName, null))) }
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
}


/** Discogs format strings ("Vinyl, LP, Album") are noise on a card; keep only edition notes worth reading. */
internal fun cleanFormatInfo(raw: String): String {
    val noise = setOf("vinyl", "lp", "album", "cd", "file", "mp3", "flac", "wav", "7\"", "10\"", "12\"", "stereo", "mono", "cassette", "digital")
    return raw.split(",").map { it.trim() }
        .filter { it.isNotBlank() && it.lowercase(java.util.Locale.US) !in noise }
        .distinct().joinToString(" • ")
}


/**
 * Says why a row exists, and only what is true of every card in it: "Because you played A lately and play a lot of Rock".
 * [fallback] when a card has another reason, or there are too many to name.
 */
internal fun seedSubtitle(items: List<DiscoveryPick>, fallback: String): String {
    val artists = LinkedHashSet<String>(); val genres = LinkedHashSet<String>()
    for (p in items) {
        val r = p.reason.trim()
        val artist = SEED_ARTIST.find(r)?.groupValues?.get(1)?.trim().orEmpty()
        val genre = SEED_GENRE.firstNotNullOfOrNull { it.find(r) }?.groupValues?.get(1)?.trim().orEmpty()
        when { artist.isNotEmpty() -> artists.add(artist); genre.isNotEmpty() -> genres.add(genre); else -> return fallback }
    }
    if (artists.size + genres.size !in 1..4) return fallback
    fun names(l: Collection<String>) = l.toList().let { if (it.size < 2) it.joinToString() else it.dropLast(1).joinToString(", ") + " and " + it.last() }
    return "Because you " + listOfNotNull(
        artists.takeIf { it.isNotEmpty() }?.let { "played ${names(it)} lately" },
        genres.takeIf { it.isNotEmpty() }?.let { "play a lot of ${names(it)}" },
    ).joinToString(" and ")
}
private val SEED_ARTIST = Regex("^(?:Fans of|Similar to) (.+)$")
private val SEED_GENRE = listOf(Regex("^Because you play a lot of (.+)$"), Regex("^From the .+ side of your (.+) listening$"))


/** The Genre Drift row spans several genres, so its subtitle is general; each card still carries its own reason. */
internal fun driftSubtitle(@Suppress("UNUSED_PARAMETER") items: List<DiscoveryPick>): String =
    "Just so your taste expands based on the natural evolution of genres!"
