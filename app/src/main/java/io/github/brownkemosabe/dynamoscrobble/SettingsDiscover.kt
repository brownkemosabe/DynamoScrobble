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
        layoutParams = LinearLayout.LayoutParams(dp(84), dp(84)).apply { marginEnd = dp(14) }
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
        directUrl = pick.imageUrl,
        discogsToken = dgToken,
        cornerRadiusDp = if (pick.entityType == "artist") 16 else 10,
        hints = coverHints(pick),
    )
    val headCol = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
    }
    val titleTv = TextView(this).apply {
        text = TextFix.line(pick.title)
        setTextColor(getColor(R.color.app_text_primary))
        textSize = 18f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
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
        textSize = 13f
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
                val text = fetchAboutText(pick, dgToken)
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
        textSize = 13f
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
        text = if (pick.sourceUrl.isNotBlank()) "Read the source" else getString(R.string.ui_dive_deeper_read)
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
            val key = TrackNormalizer.buildKey(pick.artist, pick.title)
            lifecycleScope.launch {
                withContext(Dispatchers.IO) { db.dismissPick(key) }
                cachedDiscoveryPicks = cachedDiscoveryPicks.filterNot {
                    TrackNormalizer.buildKey(it.artist, it.title) == key
                }
                discoverFocusPicks = discoverFocusPicks.filterNot { TrackNormalizer.buildKey(it.artist, it.title) == key }
                saveDiscoverPicks(cachedDiscoveryPicks, stamp = false)
                dialog.dismiss()
                renderDiscoverCards()
            }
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
        setOnClickListener { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(DiscogsTerms.pageUrl(pick.discogsMasterId, pick.artist)))) }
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
    root.addView(dismissBtn)
    showScrollableSheet(dialog, root)
}

/** Updates the Save buttons already on screen. Rebuilding the whole tab for one tap made it stutter. */
private fun SettingsActivity.showSavedState(key: String, saved: Boolean) {
    if (selectedDiscoverFilter == "Listening List") { renderDiscoverCards(); return }
    for (i in 0 until discoverCardsContainer.childCount) {
        val v = discoverCardsContainer.getChildAt(i)
        val rv = v.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rv_crate_carousel)
        (rv?.adapter as? DiscoverCrateAdapter)?.setSaved(key, saved)
        v.findViewWithTag<MaterialButton>("save|$key")?.text = getString(if (saved) R.string.ui_saved_2 else R.string.ui_save)
    }
}

internal fun SettingsActivity.showSubgenreDeepDiveSheet(genreLabel: String) {
    val nearby = tagEngine.findNearbyEnaoGenres(genreLabel, limit = 4)
    val dialog = BottomSheetDialog(this)
    val root = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(18), dp(20), dp(22))
        setBackgroundColor(getColor(R.color.app_card))
    }
    val title = TextView(this).apply {
        text = genreLabel
        setTextColor(getColor(R.color.app_text_primary))
        textSize = 19f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
    }
    val sub = TextView(this).apply {
        text = getString(R.string.ui_dive_deeper_into_landmark_albu, genreLabel)
        setTextColor(getColor(R.color.app_text_secondary))
        textSize = 13f
        setPadding(0, dp(4), 0, dp(12))
    }
    val artistsTv = TextView(this).apply {
        text = getString(R.string.ui_matching_artists_in_your_libra)
        setTextColor(getColor(R.color.app_text_primary))
        textSize = 13f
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
    lastRenderedDiscoverFilter = "" // a fresh view starts at the top
    selectDiscoverAllFilterSilently()
    if (render) renderDiscoverCards()
}

/** Shows [picks] as a focus view with a Back button. The main picks stay as they were. */
private fun SettingsActivity.enterDiscoverFocus(label: String, picks: List<DiscoveryPick>) {
    discoverFocusPicks = picks
    discoverFocusLabel = label
    lastRenderedDiscoverFilter = ""
    selectDiscoverAllFilterSilently()
    renderDiscoverCards()
}

internal fun SettingsActivity.diveDeeperOnArtist(artist: String) {
    val lbToken = getEffectiveLbToken()
    selectDiscoverAllFilterSilently()
    bottomNav.selectedItemId = R.id.nav_discover
    // No account needed: similar artists come from public sources; ListenBrainz Radio adds tracks when connected.
    tvDiscoverStatus.text = getString(R.string.ui_diving_deeper_from, artist)
    Toast.makeText(this, "Finding artists like $artist…", Toast.LENGTH_SHORT).show()
    discoverFocusJob?.cancel()
    discoverFocusJob = lifecycleScope.launch {
        val picks = withContext(Dispatchers.IO) {
            val known = runCatching { db.getArtistPlayCounts().filterValues { it >= 3 }.keys }.getOrDefault(emptySet())
            discoveryEngine.generateArtistDeepDivePicks(artist, lbToken, known)
        }
        if (isFinishing || isDestroyed) return@launch
        if (picks.isNotEmpty()) {
            enterDiscoverFocus("Similar to $artist", picks)
        } else {
            Toast.makeText(this@diveDeeperOnArtist, getString(R.string.ui_no_additional_matches_for, artist), Toast.LENGTH_SHORT).show()
            tvDiscoverStatus.text = discoverStatusText(0)
        }
    }
}

/** Longest wait for the first covers of new picks. */
private const val FIRST_COVERS_MS = 6_000L

private const val RADIO_ROW = "radio_row"

/** Radio buttons: two genres of the moment and up to three next door. Drawn empty, then filled by [refreshRadios]. */
internal fun SettingsActivity.addRadios() {
    fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    discoverCardsContainer.addView(LinearLayout(this).apply {
        tag = RADIO_ROW
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        addView(TextView(context).apply {
            text = getString(R.string.radio_title)
            textSize = 16f
            setTextColor(getColor(R.color.app_text_primary))
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        })
        addView(TextView(context).apply { text = getString(R.string.radio_about); textSize = 13f; setTextColor(getColor(R.color.app_text_secondary)); setPadding(0, dp(2), 0, dp(4)) })
        addView(com.google.android.material.chip.ChipGroup(context))
        setPadding(0, dp(12), 0, dp(8))
    })
    refreshRadios()
}

/** Offers the radios that fit the latest plays. Nothing is redrawn while the choice stays the same. */
internal fun SettingsActivity.refreshRadios() {
    val row = discoverCardsContainer.findViewWithTag<LinearLayout>(RADIO_ROW) ?: return
    lifecycleScope.launch {
        val choices = withContext(Dispatchers.IO) { runCatching { discoveryEngine.radioChoices() }.getOrDefault(emptyList()) }
        val group = row.getChildAt(2) as com.google.android.material.chip.ChipGroup
        if (isFinishing || isDestroyed || group.tag == choices) return@launch
        group.tag = choices
        group.removeAllViews()
        row.visibility = if (choices.isEmpty()) View.GONE else View.VISIBLE
        for (c in choices) group.addView(com.google.android.material.chip.Chip(this@refreshRadios).apply {
            text = getString(if (c.near) R.string.radio_near else R.string.radio_now, c.label)
            setOnClickListener {
                val token = getEffectiveLbToken()
                if (token.isBlank()) { openListenBrainzAccount(); return@setOnClickListener }
                val dg = SecurePrefs.getSecret(this@refreshRadios, "discogs_token")
                openDriftFocus(getString(R.string.radio_name, c.label)) { discoveryEngine.generateTagRadio(c.tag, token, dg, c.near) }
            }
        })
    }
}

private fun SettingsActivity.openDriftFocus(label: String, load: suspend () -> List<DiscoveryPick>) {
    tvDiscoverStatus.text = "Loading $label…"
    // The status line is far above these buttons, so say it where the tap happened too.
    Toast.makeText(this, "Loading $label. This can take half a minute.", Toast.LENGTH_SHORT).show()
    discoverFocusJob?.cancel()
    discoverFocusJob = lifecycleScope.launch {
        val picks = withContext(Dispatchers.IO) { load() }
        if (isFinishing || isDestroyed) return@launch
        if (picks.isNotEmpty()) enterDiscoverFocus(label, picks)
        else {
            Toast.makeText(this@openDriftFocus, getString(R.string.ui_no_matches_for_right_now, label), Toast.LENGTH_SHORT).show()
            tvDiscoverStatus.text = discoverStatusText(0)
        }
    }
}

internal fun SettingsActivity.exploreTagInDiscover(tag: String, label: String) {
    val lbToken = getEffectiveLbToken()
    val dgToken = SecurePrefs.getSecret(this, "discogs_token")
    selectDiscoverAllFilterSilently()
    bottomNav.selectedItemId = R.id.nav_discover
    if (lbToken.isBlank() && dgToken.isBlank()) {
        Toast.makeText(this, getString(R.string.ui_connect_listenbrainz_or_discog_2, label), Toast.LENGTH_SHORT).show()
        return
    }
    tvDiscoverStatus.text = getString(R.string.ui_exploring_albums_deep_cuts, label)
    discoverFocusJob?.cancel()
    discoverFocusJob = lifecycleScope.launch {
        val picks = withContext(Dispatchers.IO) {
            discoveryEngine.generateIndependentGenrePicks(tag, lbToken, dgToken)
        }
        if (isFinishing || isDestroyed) return@launch
        if (picks.isNotEmpty()) {
            enterDiscoverFocus(label, picks)
        } else {
            Toast.makeText(this@exploreTagInDiscover, getString(R.string.ui_no_matches_for_right_now, label), Toast.LENGTH_SHORT).show()
            tvDiscoverStatus.text = discoverStatusText(0)
        }
    }
}

/** Bump whenever pick generation, tagging or display rules change (12: no Discogs images; 11: genres on musician cards; 10: music-site entries and source links; 9: entry type label on Today in Music History cards; 8: stricter Today in Music History, drops saved picks built by the old filter; 7: plain-English history labels, event dates, new-release dates, daily reasons; 6: genres on history and artist picks, capped birthdays, daily picks; 5: source-free pick text, whole-sentence notes). */
internal const val DISCOVER_CACHE_SCHEMA = 12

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
        .putInt("discover_cache_schema", DISCOVER_CACHE_SCHEMA)
    if (stamp) {
        ed.putLong("discover_cache_at", now)
        discoverPicksAt = now
    }
    ed.apply()
}

internal fun SettingsActivity.loadSavedDiscoverPicks(): Pair<List<DiscoveryPick>, Long> {
    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    // Picks saved under older generation rules are dropped, so a fix is not hidden behind a stale cache.
    if (prefs.getInt("discover_cache_schema", 0) != DISCOVER_CACHE_SCHEMA) return emptyList<DiscoveryPick>() to 0L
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
    val savedAt = prefs.getLong("discover_cache_at", 0L)
    val age = System.currentTimeMillis() - savedAt
    return picks.map { DiscogsTerms.applyFreshness(it, age) } to savedAt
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
        if (discoverCardsContainer.childCount == 0 || discoverSignature() != lastDiscoverSig || dayStale) renderDiscoverCards()
        val since = discoverPicksAt / 1000L
        val newPlays = if (discoverPicksAt > 0L && now - discoverLastAttemptAt > 15L * 60_000L) {
            withContext(Dispatchers.IO) { runCatching { db.historyCountSince(since) }.getOrDefault(0) }
        } else 0
        if (!discoverRefreshing && !discoverCustomPicks && PickText.needsAutoRefresh(discoverPicksAt, now, newPlays = newPlays)) {
            refreshDiscoverPicks(forceNetwork = false)
        }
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
                runCatching { repo.resolveBitmap(repo.buildCacheKey(type, p.artist, name), type, p.artist, name, p.imageUrl, token, coverHints(p)) }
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
    ArtHints(p.spotifyUri, p.recordingMbid, albumKnown = p.album.isNotBlank() || p.entityType == "album", track = if (p.recordingMbid.isNotBlank() || p.entityType == "track") p.title else "")

internal fun SettingsActivity.discoverSignature(): Int =
    cachedDiscoveryPicks.hashCode() * 31 + selectedDiscoverFilter.hashCode()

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
    val lfmKey = SecurePrefs.getSecret(this, "lfm_api_key")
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
                    cachedDiscoveryPicks = fresh + cachedDiscoveryPicks.filter { it.lane != "Today History" }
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
                return@launch
            }
            // Give genre-less picks a real genre before drawing: look up the artists' tags once (cached for 30 days).
            if (lfmKey.isNotBlank()) {
                withContext(Dispatchers.IO) {
                    kotlinx.coroutines.withTimeoutOrNull(25_000L) {
                        runCatching {
                            val tagsNow = db.getAllArtistTagsMap()
                            val canon = DailyPicksStore.canon(this@refreshDiscoverPicks).first.associate { DailyPicker.artistKey(it.name) to it.genre }
                            val isPerson = { p: DiscoveryPick -> p.entityType == "history" && (p.kind == "Birthday" || p.kind == "Death") }
                            val need = picks.filter { (it.entityType != "history" || isPerson(it)) && it.genres.isEmpty() &&
                                ArtistGenre.resolve(if (isPerson(it)) HistoryKinds.personName(it.artist) else it.artist, { k -> tagsNow[k]?.tags }, canon).isBlank() }
                                .map { if (isPerson(it)) HistoryKinds.personName(it.artist) else it.artist }.distinct().take(30)
                            if (need.isNotEmpty()) tagEngine.enrichTopArtists(artists = need, maxToFetch = 30)
                        }
                    }
                }
            }
            // The old rows stay until the first covers of the new ones are here, so the page changes from full to full.
            withContext(Dispatchers.IO) {
                kotlinx.coroutines.withTimeoutOrNull(FIRST_COVERS_MS) { loadCovers(picks.groupBy { it.lane }.values.flatMap { it.take(3) }) }
            }
            if (isFinishing || isDestroyed) return@launch
            cachedDiscoveryPicks = picks
            warmCovers(picks)
            saveDiscoverPicks(picks, stamp = !deepCutsOnly)
            if (deepCutsOnly && discoverPicksAt <= 0L) discoverPicksAt = System.currentTimeMillis()
            setDiscoverBusy(false)
            renderDiscoverCards()
            // Then give genre-less picks a real genre (MusicBrainz tags, cached 30 days) and redraw if any arrived.
            val filled = withContext(Dispatchers.IO) {
                kotlinx.coroutines.withTimeoutOrNull(25_000L) {
                    runCatching {
                        val tagsNow = db.getAllArtistTagsMap()
                        val canon = DailyPicksStore.canon(this@refreshDiscoverPicks).first.associate { DailyPicker.artistKey(it.name) to it.genre }
                        val isPerson = { p: DiscoveryPick -> p.entityType == "history" && (p.kind == "Birthday" || p.kind == "Death") }
                        val need = picks.filter { (it.entityType != "history" || isPerson(it)) && it.genres.isEmpty() &&
                            ArtistGenre.resolve(if (isPerson(it)) HistoryKinds.personName(it.artist) else it.artist, { k -> tagsNow[k]?.tags }, canon).isBlank() }
                            .map { if (isPerson(it)) HistoryKinds.personName(it.artist) else it.artist }.distinct().take(30)
                        need.isNotEmpty() && tagEngine.enrichTopArtists(artists = need, maxToFetch = 30) > 0
                    }.getOrDefault(false)
                } ?: true // cut short by the time limit: some tags may have landed
            }
            if (filled) renderDiscoverCards()
        } finally {
            if (!isDestroyed && discoverRefreshing) setDiscoverBusy(false)
            // An unexpected failure must not leave the loading placeholder pulsing under a stale status.
            if (!isDestroyed) for (k in discoverCardsContainer.childCount - 1 downTo 0) {
                if (discoverCardsContainer.getChildAt(k).tag == DesignMotion.SKELETON_TAG) discoverCardsContainer.removeViewAt(k)
            }
        }
    }
}

internal fun SettingsActivity.renderDiscoverCards() {
    renderDiscoverJob?.cancel()
    // The focus view only exists on "All". Any other filter means the user went back to the normal feed.
    if (discoverCustomPicks && selectedDiscoverFilter != "All") { discoverFocusPicks = emptyList(); discoverFocusLabel = "" }
    // Remember where the user is (vertical position and each carousel's position) so a rebuild does not jump to the top.
    val sameFilter = lastRenderedDiscoverFilter == selectedDiscoverFilter
    val keepY = if (sameFilter) tabDiscover.scrollY else 0
    val carouselStates = HashMap<String, android.os.Parcelable>()
    if (sameFilter) {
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
                // Every card names a genre: the artist's own tags, then the bundled list, then the pick's styles, then the genre of
                // the artist it was recommended from ("Fans of X" / "Similar to X"), which is the neighbourhood it belongs to.
                ArtistGenre.resolve(if (p.entityType == "history") HistoryKinds.personName(p.artist) else p.artist, { k -> tagsMap[k]?.tags }, canonGenres)
                    .ifBlank { GenreVocab.fromTags(p.styles) }
                    .ifBlank {
                        val seed = Regex("^(?:Fans of|Similar to) (.+)$").find(p.reason.trim())?.groupValues?.get(1).orEmpty()
                        if (seed.isBlank()) "" else ArtistGenre.resolve(seed, { k -> tagsMap[k]?.tags }, canonGenres)
                    }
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
        discoverCardsContainer.removeAllViews()

        if (selectedDiscoverFilter == "Listening List") {
            if (savedList.isEmpty()) {
                addEmptyDiscoverNote(getString(R.string.ui_your_listening_list_is_empty_t))
                return@launch
            }
            for (item in savedList) {
                val card = layoutInflater.inflate(R.layout.item_discovery_card, discoverCardsContainer, false)
                bindLaneBadge(card.findViewById(R.id.tv_pick_lane), "Listening List")
                card.findViewById<TextView>(R.id.tv_pick_reason).text = PickText.scrubSources(item.sourceHint).ifBlank { getString(R.string.ui_saved) }
                card.findViewById<TextView>(R.id.tv_pick_title).text = item.title
                card.findViewById<TextView>(R.id.tv_pick_artist).text = item.artist
                artRepo.bindArtwork(
                    imageView = card.findViewById(R.id.iv_pick_art),
                    scope = lifecycleScope,
                    entityType = "album",
                    artist = item.artist,
                    albumOrTitle = item.album.ifBlank { item.title },
                    discogsToken = dgToken,
                    cornerRadiusDp = 10,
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
            if (cachedDiscoveryPicks.isEmpty() && savedList.isEmpty()) {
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
                onCardPlay: (DiscoveryPick) -> Unit,
                onCardSave: (DiscoveryPick, Boolean) -> Unit,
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
                    items = items,
                    savedKeys = savedByKey.keys,
                    artRepo = artRepo,
                    scope = lifecycleScope,
                    discogsToken = dgToken,
                    genreOf = genreOf,
                    showReason = showReason,
                    onTapCard = { showLinerNotesSheet(it) },
                    onPlay = onCardPlay,
                    onToggleSave = { pick, onUpdated ->
                        val k = TrackNormalizer.buildKey(pick.artist, pick.title)
                        lifecycleScope.launch {
                            val (nowSaved, totalSaved) = withContext(Dispatchers.IO) {
                                val existing = db.getListeningList().firstOrNull {
                                    TrackNormalizer.buildKey(it.artist, it.title) == k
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
                                        spotifyUri = pick.spotifyUri,
                                    )
                                    db.isInListeningList(pick.artist, pick.title)
                                }
                                savedFlag to db.getListeningList().size
                            }
                            onUpdated(nowSaved)
                            tvDiscoverStatus.text = discoverStatusText(totalSaved)
                            onCardSave(pick, nowSaved)
                        }
                    },
                )
                rv.adapter = crateAdapter
            }

            suspend fun addCarousel(title: String, subtitle: String, items: List<DiscoveryPick>) {
                if (items.isEmpty()) return
                val sec = layoutInflater.inflate(R.layout.item_crate_section, discoverCardsContainer, false)
                sec.findViewById<View>(R.id.view_crate_accent).setBackgroundColor(accent)
                sec.findViewById<TextView>(R.id.tv_crate_section_title).text = title
                sec.findViewById<TextView>(R.id.tv_crate_section_sub).text = subtitle
                sec.findViewById<TextView>(R.id.tv_crate_section_count).text = "${items.size}"
                val rv = sec.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rv_crate_carousel)
                // Descriptions for the first few cards load quietly one after another, so their sheets open with text.
                val aboutItems = items.filter { it.entityType != "history" && PickText.parseDetail(it.editorialDetail).about.length < 120 }.take(3)
                if (aboutItems.isNotEmpty()) lifecycleScope.launch {
                    for (p in aboutItems) { if (isFinishing || isDestroyed) break; runCatching { fetchAboutText(p, dgToken) } }
                }
                items.take(6).forEach { p -> // the first screenful loads at once; the rest load as the row is scrolled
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
                    onCardPlay = { playDiscoverPick(it) },
                    onCardSave = { _, _ -> },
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

            addTodaysPicks(dailySel, artRepo, dgToken, savedByKey.keys, accent)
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
            addCarousel("Because You Listen", seedSubtitle(byLane["Builds On"].orEmpty(), "Because you played %s lately", "Artists and tracks like what you played lately"), byLane["Builds On"].orEmpty())
            addCarousel("New Releases", "New releases from artists you play or follow", byLane["Fresh"].orEmpty())
            addCarousel("Genre Drift", driftSubtitle(byLane["Genre Drift"].orEmpty()), byLane["Genre Drift"].orEmpty())
            addRadios()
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
            card.findViewById<TextView>(R.id.tv_pick_artist).text = if (pick.entityType == "history") {
                // Type, genre and year ("Birthday • Soul & R&B • 1939"); the name is already the title.
                listOf(pick.kind, pick.genres.firstOrNull().orEmpty().ifBlank { genreOf(pick) }, pick.year).filter { it.isNotBlank() }.joinToString(" • ")
            } else buildString {
                append(pick.artist)
                if (pick.year.isNotBlank()) append(" • ${pick.year}")
                if (pick.styles.isNotEmpty()) append(" • ${pick.styles.take(2).joinToString(", ")}")
            }
            artRepo.bindArtwork(
                imageView = card.findViewById(R.id.iv_pick_art),
                scope = lifecycleScope,
                entityType = if (pick.entityType == "artist") "artist" else "album",
                artist = HistoryKinds.coverArtist(pick),
                albumOrTitle = pick.album.ifBlank { pick.title },
                directUrl = pick.imageUrl,
                discogsToken = dgToken,
                cornerRadiusDp = if (pick.entityType == "artist") 16 else 10,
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
                                spotifyUri = pick.spotifyUri,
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
        // Always restore visibility, even when a newer render cancelled this one.
        discoverCardsContainer.post {
            discoverCardsContainer.animate().alpha(1f).translationY(0f).setDuration(180)
                .setInterpolator(androidx.interpolator.view.animation.FastOutSlowInInterpolator()).start()
        }
        if (cause == null) tabDiscover.post { tabDiscover.scrollTo(0, keepY) }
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
) {
    if (sel == null) return
    val sec = layoutInflater.inflate(R.layout.item_crate_section, discoverCardsContainer, false)
    sec.findViewById<View>(R.id.view_crate_accent).setBackgroundColor(accent)
    sec.findViewById<TextView>(R.id.tv_crate_section_title).text = getString(R.string.ui_todays_picks)
    sec.findViewById<TextView>(R.id.tv_crate_section_sub).text = getString(R.string.ui_todays_picks_sub)
    sec.findViewById<View>(R.id.tv_crate_section_count).visibility = View.GONE
    sec.findViewById<View>(R.id.rv_crate_carousel).visibility = View.GONE
    discoverCardsContainer.addView(sec)

    val row = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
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
        (card.layoutParams as LinearLayout.LayoutParams).apply { if (first) marginEnd = dp(5) else marginStart = dp(5) }
        card.findViewById<TextView>(R.id.tv_daily_kicker).text = kicker
        card.findViewById<TextView>(R.id.tv_daily_title).text = TextFix.line(pick.title)
        val metaTv = card.findViewById<TextView>(R.id.tv_daily_meta)
        val meta = metaOf(pick, sel)
        metaTv.text = meta
        metaTv.visibility = if (meta.isBlank()) View.GONE else View.VISIBLE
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
            cornerRadiusDp = if (pick.entityType == "artist") 16 else 10,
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
                            recordingMbid = p.recordingMbid, spotifyUri = p.spotifyUri,
                        )
                        true
                    }
                }
                btnSave.text = if (nowSaved) getString(R.string.ui_saved_2) else getString(R.string.ui_save)
                Toast.makeText(this@addTodaysPicks, if (nowSaved) "Saved" else "Removed", Toast.LENGTH_SHORT).show()
            }
        }
        row.addView(card)
    }

    bindCard(
        kicker = getString(R.string.ui_artist_of_the_day),
        pickOf = { DailyPicksStore.artistPick(it) },
        metaOf = { _, s -> listOf(s.artist.genre, s.artist.decade).filter { it.isNotBlank() }.joinToString(" \u2022 ") },
        blurbOf = { DailyPicker.cardBlurb(it.artist.blurb) },
        first = true,
    )
    bindCard(
        kicker = getString(R.string.ui_album_of_the_day),
        pickOf = { DailyPicksStore.albumPick(it) },
        metaOf = { p, s -> listOf(p.artist, if (s.album.year > 0) s.album.year.toString() else "", s.album.genre).filter { it.isNotBlank() }.joinToString(" \u2022 ") },
        blurbOf = { DailyPicker.albumCardText(it.album.blurb, it.album.facts) },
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

private const val SAVE_ONLY = "save"

private class DiscoverCrateAdapter(
    private val context: android.content.Context,
    private val cleanFormatInfoText: (String) -> String,
    private val items: List<DiscoveryPick>,
    savedKeys: Set<String>,
    private val artRepo: ArtworkRepository,
    private val scope: kotlinx.coroutines.CoroutineScope,
    private val discogsToken: String,
    private val genreOf: (DiscoveryPick) -> String,
    private val showReason: Boolean,
    private val onTapCard: (DiscoveryPick) -> Unit,
    private val onPlay: (DiscoveryPick) -> Unit,
    private val onToggleSave: (DiscoveryPick, (Boolean) -> Unit) -> Unit,
) : androidx.recyclerview.widget.RecyclerView.Adapter<DiscoverCrateAdapter.VH>() {

    private val localSaved = savedKeys.toMutableSet()

    data class CardTexts(val title: String, val artist: String, val meta: String)
    data class LineSpec(val title: Int, val artist: Int, val meta: Int, val blockPx: Int)

    private val texts = java.util.IdentityHashMap<DiscoveryPick, CardTexts>(items.size)
    private val allArtists = items.all { it.entityType == "artist" }

    /** Flips one card's Save button, without redrawing its cover. */
    fun setSaved(key: String, saved: Boolean) {
        if (saved) localSaved.add(key) else localSaved.remove(key)
        items.forEachIndexed { i, p -> if (TrackNormalizer.buildKey(p.artist, p.title) == key) notifyItemChanged(i, SAVE_ONLY) }
    }

    override fun onBindViewHolder(holder: VH, position: Int, payloads: MutableList<Any>) {
        if (payloads.isEmpty() || payloads.any { it != SAVE_ONLY }) { onBindViewHolder(holder, position); return }
        val p = items[position]
        holder.btnSave.text = if (TrackNormalizer.buildKey(p.artist, p.title) in localSaved) "Saved" else "Save"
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
        if (pick.entityType == "history") {
            PickText.historyCardGenre(genre).takeIf { it.isNotBlank() }?.let { lines.add(it) }
            PickText.historyBlurb(pick.reason, pick.title).takeIf { it.isNotBlank() }?.let { lines.add(it) }
        } else {
            // For an artist the genre already sits under the name, so only the finer styles follow.
            val taxLine = ((if (isArtist) emptyList() else listOf(genre).filter { it.isNotBlank() }) + pick.styles.take(2)).distinct().joinToString(" \u2022 ")
            if (taxLine.isNotBlank()) lines.add(taxLine)
            cleanFormatInfoText(pick.formatInfo).takeIf { it.isNotBlank() }?.let { lines.add(it) }
            if (showReason && (lines.isEmpty() || isArtist)) lines.add(PickText.scrubSources(pick.reason))
        }
        return CardTexts(title, artistLine, lines.joinToString("\n") { TextFix.line(it) })
    }

    /**
     * Lines each text block needs across the whole carousel, measured at the card's real text width and font sizes.
     * Computed once, before any card is drawn, so the carousel's height is right from the first frame.
     */
    private val spec: LineSpec by lazy {
        val res = context.resources
        val widthPx = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_DIP, 144f, res.displayMetrics).toInt()
        fun paint(sp: Float, medium: Boolean) = android.text.TextPaint(android.text.TextPaint.ANTI_ALIAS_FLAG).apply {
            textSize = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, sp, res.displayMetrics)
            typeface = if (medium) android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL) else android.graphics.Typeface.DEFAULT
        }
        val pTitle = paint(14f, true)
        val pArtist = paint(13f, false)
        val pMeta = paint(11f, false)
        fun count(text: String, p: android.text.TextPaint, max: Int): Int {
            if (text.isBlank()) return 0
            return CardLines.measure(text, max) { t, mx ->
                android.text.StaticLayout.Builder.obtain(t, 0, t.length, p, widthPx)
                    .setMaxLines(mx).setEllipsize(android.text.TextUtils.TruncateAt.END).setIncludePad(true).build().lineCount
            }
        }
        // Artist rows only carry a short reason, so they reserve at most two meta lines; album rows keep three for the facts.
        val metaMax = if (allArtists) 2 else 3
        var t = 0; var a = 0; var m = 0
        for (pick in items) {
            val x = cardTexts(pick)
            t = maxOf(t, count(x.title, pTitle, 2))
            a = maxOf(a, count(x.artist, pArtist, 2))
            m = maxOf(m, count(x.meta, pMeta, metaMax))
        }
        fun lineH(p: android.text.TextPaint): Int { val fm = p.fontMetricsInt; return fm.bottom - fm.top + fm.leading }
        val margins = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_DIP, 7f, res.displayMetrics).toInt()
        LineSpec(t, a, m, t * lineH(pTitle) + a * lineH(pArtist) + m * lineH(pMeta) + margins + (if (a + m > 0) margins else 0))
    }

    class VH(view: View) : androidx.recyclerview.widget.RecyclerView.ViewHolder(view) {
        val content: View = view.findViewById(R.id.crate_content)
        val art: ImageView = view.findViewById(R.id.iv_crate_art)
        val badge: TextView = view.findViewById(R.id.tv_crate_badge)
        val title: TextView = view.findViewById(R.id.tv_crate_title)
        val artist: TextView = view.findViewById(R.id.tv_crate_artist)
        val meta: TextView = view.findViewById(R.id.tv_crate_meta)
        val textBlock: View = view.findViewById(R.id.crate_text_block)
        val btnPlay: MaterialButton = view.findViewById(R.id.btn_crate_play)
        val btnSave: MaterialButton = view.findViewById(R.id.btn_crate_save)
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
            directUrl = pick.imageUrl,
            discogsToken = discogsToken,
            cornerRadiusDp = if (isArtist) 16 else 10,
            hints = coverHints(pick),
        )
        // Badge only carries new information (a year). The section title already says "Artists", "Albums", etc.
        // History cards say what kind of entry they are ("1956 \u2022 Birthday"); other cards carry only a year.
        val badgeLabel = when {
            pick.entityType == "artist" -> ""
            pick.entityType == "history" -> listOf(pick.year.trim(), pick.kind).filter { it.isNotBlank() }.joinToString(" \u2022 ")
            else -> pick.year.trim()
        }
        holder.badge.text = badgeLabel
        holder.badge.visibility = if (badgeLabel.isBlank()) View.GONE else View.VISIBLE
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
        holder.textBlock.minimumHeight = spec.blockPx

        val key = TrackNormalizer.buildKey(pick.artist, pick.title)
        holder.btnSave.text = if (key in localSaved) "Saved" else "Save"
        DesignMotion.resetPress(holder.itemView); DesignMotion.resetPress(holder.btnPlay); DesignMotion.resetPress(holder.btnSave)
        DesignMotion.pressFeedback(holder.itemView, 0.98f)
        DesignMotion.pressFeedback(holder.btnPlay, 0.96f)
        DesignMotion.pressFeedback(holder.btnSave, 0.96f)
        holder.itemView.setOnClickListener { onTapCard(pick) }
        holder.btnPlay.setOnClickListener { onPlay(pick) }
        holder.btnSave.setOnClickListener {
            onToggleSave(pick) { nowSaved ->
                if (nowSaved) localSaved.add(key) else localSaved.remove(key)
                holder.btnSave.text = if (nowSaved) "Saved" else "Save"
            }
        }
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

internal fun SettingsActivity.playDiscoverPick(pick: DiscoveryPick) {
    val isArtistOnly = pick.entityType.equals("artist", ignoreCase = true) ||
        pick.title.equals(pick.artist, ignoreCase = true)
    if (isArtistOnly) {
        launchTrackWithPreference(pick.artist, pick.title, pick.album, pick.spotifyUri, pick.entityType)
        return
    }
    lifecycleScope.launch {
        val localUri = withContext(Dispatchers.IO) {
            DiscoveryEngine.hasLocalAudioMatch(this@playDiscoverPick, pick.artist, pick.title)
        }
        if (isFinishing || isDestroyed) return@launch
        if (localUri == null) {
            launchTrackWithPreference(pick.artist, pick.title, pick.album, pick.spotifyUri, pick.entityType)
            return@launch
        }
        showLocalOrStreamingFlyout(pick, localUri)
    }
}

internal fun SettingsActivity.showLocalOrStreamingFlyout(pick: DiscoveryPick, localUri: Uri) {
    val dialog = BottomSheetDialog(this)
    val root = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(18), dp(20), dp(22))
        setBackgroundColor(getColor(R.color.app_card))
    }
    root.addView(TextView(this).apply {
        text = TextFix.line(pick.title)
        setTextColor(getColor(R.color.app_text_primary))
        textSize = 17f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
    })
    root.addView(TextView(this).apply {
        text = "${TextFix.line(pick.artist)} • Found in your local library"
        setTextColor(getColor(R.color.app_text_secondary))
        textSize = 13f
        setPadding(0, dp(2), 0, dp(14))
    })
    val playLocalBtn = MaterialButton(this).apply {
        text = "Play Local"
        minHeight = dp(48); minimumHeight = dp(48)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        }
        setOnClickListener {
            dialog.dismiss()
            val preferredLocal = PreferenceManager.getDefaultSharedPreferences(this@showLocalOrStreamingFlyout)
                .getString("preferred_local_player_pkg", "").orEmpty().trim()
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(localUri, "audio/*")
                if (preferredLocal.isNotBlank()) setPackage(preferredLocal)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val launchIntent = if (preferredLocal.isNotBlank()) intent else Intent.createChooser(intent, "Play locally with")
            val ok = runCatching { startActivity(launchIntent); true }.getOrDefault(false)
            if (!ok) {
                val fallback = Intent.createChooser(
                    Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(localUri, "audio/*")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    },
                    "Play locally with",
                )
                runCatching { startActivity(fallback) }.onFailure {
                    Toast.makeText(this@showLocalOrStreamingFlyout, "No local player found", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
    val streamBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
        text = "Stream"
        minHeight = dp(48); minimumHeight = dp(48)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        setOnClickListener {
            dialog.dismiss()
            launchTrackWithPreference(pick.artist, pick.title, pick.album, pick.spotifyUri, pick.entityType)
        }
    }
    root.addView(buttonRow(playLocalBtn, streamBtn))
    showScrollableSheet(dialog, root)
}

internal fun SettingsActivity.launchTrackWithPreference(
    artist: String,
    title: String,
    album: String,
    spotifyUri: String,
    entityType: String = "",
) {
    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    val saved = prefs.getString("preferred_streamer_pkg", "").orEmpty()
    if (saved.isBlank()) {
        showStreamerChooserSheet(artist, title, album, spotifyUri, entityType)
    } else {
        val targetPkg = if (saved == "WEB") null else saved
        val ok = DiscoveryEngine.openInStreamerPackage(this, targetPkg, artist, title, album, spotifyUri, entityType)
        DynamoQaGate.verifyButtonAction("Open Streamer", ok, DiscoveryEngine.buildPlaySearchQuery(artist, title, album, entityType))
    }
}

internal fun SettingsActivity.showStreamerChooserSheet(
    artist: String,
    title: String,
    album: String,
    spotifyUri: String,
    entityType: String = "",
) {
    val options = DiscoveryEngine.getInstalledStreamers(this)
    val dialog = BottomSheetDialog(this)
    val root = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(18), dp(20), dp(22))
        setBackgroundColor(getColor(R.color.app_card))
    }
    val heading = TextView(this).apply {
        text = getString(R.string.ui_play, title)
        setTextColor(getColor(R.color.app_text_primary))
        textSize = 17f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
    }
    val sub = TextView(this).apply {
        text = artist
        setTextColor(getColor(R.color.app_text_secondary))
        textSize = 13f
        setPadding(0, dp(2), 0, dp(12))
    }
    val rememberBox = android.widget.CheckBox(this).apply {
        text = getString(R.string.ui_remember_as_my_default_music_a)
        setTextColor(getColor(R.color.app_text_secondary))
        textSize = 13f
    }
    root.addView(heading)
    root.addView(sub)
    // Compact chips, wrapping onto a second line when needed: the listener's streamers, regular YouTube, then web search.
    val chips = com.google.android.material.chip.ChipGroup(this).apply {
        isSingleLine = false
        chipSpacingHorizontal = dp(8)
        chipSpacingVertical = dp(4)
        setPadding(0, 0, 0, dp(8))
    }
    for (opt in options) {
        val chip = com.google.android.material.chip.Chip(this).apply {
            text = opt.label
            isCheckable = false
            chipMinHeight = dp(40).toFloat()
            textSize = 14f
            contentDescription = getString(R.string.ui_open_in, opt.label)
            setOnClickListener {
                if (rememberBox.isChecked) {
                    val value = opt.packageName ?: "WEB"
                    PreferenceManager.getDefaultSharedPreferences(this@showStreamerChooserSheet)
                        .edit().putString("preferred_streamer_pkg", value).apply()
                }
                dialog.dismiss()
                val ok = DiscoveryEngine.openInStreamerPackage(
                    this@showStreamerChooserSheet, opt.packageName, artist, title, album, spotifyUri, entityType
                )
                DynamoQaGate.verifyButtonAction("Open Streamer (${opt.label})", ok, DiscoveryEngine.buildPlaySearchQuery(artist, title, album, entityType))
            }
        }
        chips.addView(chip)
    }
    root.addView(chips)
    root.addView(rememberBox)
    showScrollableSheet(dialog, root)
}

internal fun SettingsActivity.defaultLocalPlayerLabel(): String {
    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    val saved = prefs.getString("preferred_local_player_pkg", "").orEmpty()
    if (saved.isBlank()) return getString(R.string.local_player_ask)
    return DiscoveryEngine.getInstalledLocalPlayers(this).firstOrNull { it.packageName == saved }?.label
        ?: getString(R.string.local_player_ask)
}

internal fun SettingsActivity.showDefaultLocalPlayerPicker(onChosen: () -> Unit = {}) {
    val options = LocalPlayers.installed(this)
    val saved = PreferenceManager.getDefaultSharedPreferences(this).getString(LocalPlayers.PREF_CHOSEN, "").orEmpty()
    val current = if (saved.isBlank()) 0 else options.indexOfFirst { it.first == saved } + 1
    showChoice(getString(R.string.local_player_title), listOf(getString(R.string.local_player_ask)) + options.map { it.second }, current) { which ->
        val (pkg, label) = if (which == 0) "" to "" else options[which - 1]
        LocalPlayers.choose(this, pkg, label)
        refreshAllSettingsSummaries()
        onChosen()
    }
}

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

internal fun SettingsActivity.accentOverlayStyleFor(key: String): Int = when (key) {
    "emerald" -> R.style.ThemeOverlay_Dynamo_Emerald
    "cyan" -> R.style.ThemeOverlay_Dynamo_Cyan
    "crimson" -> R.style.ThemeOverlay_Dynamo_Crimson
    "violet" -> R.style.ThemeOverlay_Dynamo_Violet
    else -> R.style.ThemeOverlay_Dynamo_Amber
}

internal fun SettingsActivity.currentAccentColor(): Int {
    val key = PreferenceManager.getDefaultSharedPreferences(this).getString("accent_theme", "amber").orEmpty()
    return when (key) {
        "emerald" -> 0xFF1DB954.toInt()
        "cyan" -> 0xFF38BDF8.toInt()
        "crimson" -> 0xFFFB7185.toInt()
        "violet" -> 0xFFA78BFA.toInt()
        else -> 0xFFF0834B.toInt()
    }
}


/** Opens an open-access page in the phone's default browser. Never throws. */
/** Opens [url] in the default browser. Returns false (after a toast) when no browser could handle it. */
internal fun SettingsActivity.openWebLink(url: String): Boolean {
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
    val root = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(18), dp(20), dp(24))
        setBackgroundColor(getColor(R.color.app_card))
    }
    fun heading(t: String) = TextView(this).apply {
        text = t.uppercase(Locale.US)
        setTextColor(getColor(R.color.app_accent))
        textSize = 12f
        letterSpacing = 0.08f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        setPadding(0, dp(20), 0, dp(6))
    }
    fun body(t: String) = TextView(this).apply {
        text = t
        setTextColor(getColor(R.color.app_text_primary))
        textSize = 13f
        setLineSpacing(0f, 1.15f)
    }
    /** "Name" in bold, then what it provides and its terms, on one bullet row. */
    fun row(r: CreditsData.Row) = TextView(this).apply {
        val sb = android.text.SpannableStringBuilder("\u2022  ")
        val start = sb.length
        sb.append(r.name)
        sb.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), start, sb.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (r.provides.isNotBlank()) sb.append(" \u2013 ").append(r.provides)
        if (r.terms.isNotBlank()) sb.append(" \u2013 ").append(r.terms)
        text = sb
        setTextColor(getColor(R.color.app_text_primary))
        textSize = 13f
        setLineSpacing(0f, 1.15f)
        setPadding(0, 0, 0, dp(8))
    }
    root.addView(TextView(this).apply {
        text = getString(R.string.credits_title)
        setTextColor(getColor(R.color.app_text_primary))
        textSize = 20f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
    })
    root.addView(heading(getString(R.string.credits_h_data)))
    CreditsData.SERVICES.forEach { root.addView(row(it)) }
    root.addView(heading(getString(R.string.credits_h_art)))
    root.addView(body(CreditsData.ARTWORK))
    root.addView(heading(getString(R.string.credits_h_libs)))
    CreditsData.LIBRARIES.forEach { root.addView(row(it)) }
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
 * Says why a row exists: the artists most picks in it came from ("Fans of X", "Similar to X"), e.g. "New artists close to A, B and C".
 * Falls back to [fallback] when the picks do not name their source artist.
 */
internal fun seedSubtitle(items: List<DiscoveryPick>, template: String, fallback: String): String {
    val rx = Regex("^(?:Fans of|Similar to) (.+)$")
    val counts = LinkedHashMap<String, Int>()
    for (p in items) rx.find(p.reason.trim())?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }?.let { counts[it] = (counts[it] ?: 0) + 1 }
    val top = counts.entries.sortedByDescending { it.value }.take(3).map { it.key }
    if (top.isEmpty()) return fallback
    val names = when (top.size) { 1 -> top[0]; 2 -> "${top[0]} and ${top[1]}"; else -> "${top[0]}, ${top[1]} and ${top[2]}" }
    return template.format(names)
}


/** The Genre Drift row spans several genres, so its subtitle is general; each card still carries its own reason. */
internal fun driftSubtitle(@Suppress("UNUSED_PARAMETER") items: List<DiscoveryPick>): String =
    "Just so your taste expands based on the natural evolution of genres!"
