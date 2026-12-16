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
import com.example.listenbrainzpoweramp.SettingsActivity.SettingsFragment

// Extension functions of SettingsActivity (split out of the original 2.4k-line class).
// Discover tab: pick cards, filters, Deep Cuts, liner-notes and deep-dive sheets, saved-pick cache, default-app launching.
// Members they use are `internal` in SettingsActivity.kt.

internal fun SettingsActivity.selectDiscoverAllFilterSilently() {
    selectedDiscoverFilter = "All"
    suppressDiscoverChipListener = true
    findViewById<ChipGroup>(R.id.chip_group_discover).check(R.id.chip_disc_all)
    suppressDiscoverChipListener = false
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
        artist = pick.artist,
        albumOrTitle = pick.album.ifBlank { pick.title },
        directUrl = pick.imageUrl,
        discogsToken = dgToken,
        cornerRadiusDp = if (pick.entityType == "artist") 16 else 10,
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
    val artistTv = TextView(this).apply {
        text = buildString {
            append(TextFix.line(pick.artist))
            if (pick.album.isNotBlank() && !pick.album.equals(pick.title, true)) append(" • ${TextFix.line(pick.album)}")
            if (pick.year.isNotBlank()) append(" (${pick.year})")
        }
        setTextColor(getColor(R.color.app_accent))
        textSize = 13f
        setPadding(0, dp(2), 0, 0)
    }
    val formatTv = TextView(this).apply {
        val parts = listOfNotNull(
            pick.genres.takeIf { it.isNotEmpty() }?.let { "Genres: ${it.joinToString(", ")}" },
            pick.styles.takeIf { it.isNotEmpty() }?.let { "Styles: ${it.joinToString(", ")}" },
            cleanFormatInfo(pick.formatInfo).takeIf { it.isNotBlank() },
        )
        text = parts.joinToString(" • ")
        setTextColor(getColor(R.color.app_text_secondary))
        textSize = 12f
        setPadding(0, dp(4), 0, 0)
        visibility = if (parts.isEmpty()) View.GONE else View.VISIBLE
    }
    headCol.addView(titleTv)
    headCol.addView(artistTv)
    headCol.addView(formatTv)
    topRow.addView(artView)
    topRow.addView(headCol)

    val reasonTv = TextView(this).apply {
        text = TextFix.clean(pick.editorialDetail).ifBlank { getString(R.string.ui_why_this_pick, TextFix.line(pick.reason)) }
        setTextColor(getColor(R.color.app_text_primary))
        textSize = 14f
        setPadding(0, 0, 0, dp(10))
    }
    val bioTv = TextView(this).apply {
        text = if (dgToken.isNotBlank()) getString(R.string.ui_loading_discogs_liner_notes) else getString(R.string.ui_connect_discogs_for_artist_lin)
        setTextColor(getColor(R.color.app_text_secondary))
        textSize = 12f
        setPadding(0, 0, 0, dp(14))
    }
    if (dgToken.isNotBlank()) {
        lifecycleScope.launch {
            val bio = withContext(Dispatchers.IO) { discogsClient.fetchArtistBioSnippet(dgToken, pick.artist) }
            if (dialog.isShowing && !isFinishing && !isDestroyed) {
                bioTv.text = if (bio.isNotBlank()) TextFix.clean(bio) else getString(R.string.ui_no_additional_discogs_profile)
            }
        }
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
                renderDiscoverCards()
                Toast.makeText(
                    this@showLinerNotesSheet,
                    if (nowSaved) "Saved" else "Removed",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }
    val moreBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
        text = getString(R.string.ui_dive_deeper_read)
        minHeight = dp(48); minimumHeight = dp(48)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        }
        val idleText = text
        setOnClickListener {
            isEnabled = false
            text = getString(R.string.ui_finding_a_page)
            lifecycleScope.launch {
                val link = DiveDeeperResolver.artistPage(pick.artist, discogsClient, dgToken)
                isEnabled = true
                text = idleText
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(this@showLinerNotesSheet, getString(R.string.ui_opening_on, link.label), Toast.LENGTH_SHORT).show()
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
                saveDiscoverPicks(cachedDiscoveryPicks)
                dialog.dismiss()
                renderDiscoverCards()
            }
        }
    }
    root.addView(topRow)
    root.addView(reasonTv)
    root.addView(bioTv)
    root.addView(buttonRow(playBtn, listBtn))
    root.addView(buttonRow(moreBtn, similarBtn))
    root.addView(dismissBtn)
    showScrollableSheet(dialog, root)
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
            artistsTv.text = if (matching.isNotBlank()) getString(R.string.ui_in_your_library, matching) else getString(R.string.ui_explore_new_territory_in, genreLabel)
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
                    Toast.makeText(this@showSubgenreDeepDiveSheet, getString(R.string.ui_opening_on, link.label), Toast.LENGTH_SHORT).show()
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

internal fun SettingsActivity.diveDeeperOnArtist(artist: String) {
    val lbToken = getEffectiveLbToken()
    selectDiscoverAllFilterSilently()
    bottomNav.selectedItemId = R.id.nav_discover
    if (lbToken.isBlank()) {
        Toast.makeText(this, getString(R.string.ui_connect_listenbrainz_to_dive_d, artist), Toast.LENGTH_SHORT).show()
        return
    }
    tvDiscoverStatus.text = getString(R.string.ui_diving_deeper_from, artist)
    lifecycleScope.launch {
        val picks = withContext(Dispatchers.IO) {
            discoveryEngine.generateArtistDeepDivePicks(artist, lbToken)
        }
        if (isFinishing || isDestroyed) return@launch
        if (picks.isNotEmpty()) {
            cachedDiscoveryPicks = picks
        } else {
            Toast.makeText(this@diveDeeperOnArtist, getString(R.string.ui_no_additional_matches_for, artist), Toast.LENGTH_SHORT).show()
        }
        renderDiscoverCards()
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
    lifecycleScope.launch {
        val picks = withContext(Dispatchers.IO) {
            discoveryEngine.generateIndependentGenrePicks(tag, lbToken, dgToken)
        }
        if (isFinishing || isDestroyed) return@launch
        if (picks.isNotEmpty()) {
            cachedDiscoveryPicks = picks
        } else {
            Toast.makeText(this@exploreTagInDiscover, getString(R.string.ui_no_matches_for_right_now, label), Toast.LENGTH_SHORT).show()
        }
        renderDiscoverCards()
    }
}

/** Bump whenever pick generation, tagging or display rules change (4: Discogs community stats, wantlist and liner notes). */
internal const val DISCOVER_CACHE_SCHEMA = 4

internal fun SettingsActivity.saveDiscoverPicks(picks: List<DiscoveryPick>) {
    val arr = org.json.JSONArray()
    picks.forEach {
        arr.put(
            org.json.JSONObject()
                .put("a", it.artist).put("t", it.title).put("al", it.album).put("l", it.lane)
                .put("r", it.reason).put("m", it.recordingMbid).put("s", it.spotifyUri)
                .put("et", it.entityType).put("img", it.imageUrl).put("yr", it.year)
                .put("gs", org.json.JSONArray(it.genres)).put("ss", org.json.JSONArray(it.styles))
                .put("fmt", it.formatInfo).put("ed", it.editorialDetail).put("dm", it.discogsMasterId)
        )
    }
    PreferenceManager.getDefaultSharedPreferences(this).edit()
        .putString("discover_cache", arr.toString())
        .putInt("discover_cache_schema", DISCOVER_CACHE_SCHEMA)
        .putLong("discover_cache_at", System.currentTimeMillis())
        .apply()
}

internal fun SettingsActivity.loadSavedDiscoverPicks(): Pair<List<DiscoveryPick>, Long> {
    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    // Picks saved under older generation rules are dropped, so a fix is not hidden behind a stale cache.
    if (prefs.getInt("discover_cache_schema", 0) != DISCOVER_CACHE_SCHEMA) return emptyList<DiscoveryPick>() to 0L
    val raw = prefs.getString("discover_cache", null) ?: return emptyList<DiscoveryPick>() to 0L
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
            ).takeIf { it.artist.isNotBlank() && it.title.isNotBlank() }
        }
    }.getOrDefault(emptyList())
    return picks to prefs.getLong("discover_cache_at", 0L)
}

internal fun SettingsActivity.refreshDiscoverPicks(forceNetwork: Boolean) {
    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    val lbUser = prefs.getString("verified_username", "").orEmpty().trim()
    val lbToken = getEffectiveLbToken()
    val lfmKey = SecurePrefs.getSecret(this, "lfm_api_key")
    val dgToken = SecurePrefs.getSecret(this, "discogs_token")

    val deepCutsOnly = (selectedDiscoverFilter == "Deep Cuts")
    tvDiscoverStatus.text = if (deepCutsOnly) getString(R.string.ui_digging_deep_cuts) else getString(R.string.ui_updating_picks)
    val hadPicks = cachedDiscoveryPicks.isNotEmpty()
    if (!hadPicks) {
        discoverCardsContainer.removeAllViews()
        addEmptyDiscoverNote(getString(R.string.ui_finding_music_based_on_what_yo))
    }
    lifecycleScope.launch {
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
                            lastFmApiKey = if (forceNetwork || lbToken.isNotBlank()) lfmKey else "",
                            discogsToken = dgToken,
                        )
                    }
                    p to db.getListeningList().size
                }.getOrNull()
            }
        }
        if (result == null) {
            tvDiscoverStatus.text = getString(R.string.ui_couldn_t_refresh_picks)
            if (hadPicks) return@launch
            discoverCardsContainer.removeAllViews()
            addEmptyDiscoverNote(getString(R.string.ui_we_couldn_t_reach_the_music_se))
            return@launch
        }
        val (picks, listSize) = result
        if (picks.isEmpty() && hadPicks) {
            // Never replace good cached picks with an empty result (offline or rate-limited refresh).
            tvDiscoverStatus.text = getString(R.string.ui_couldn_t_refresh_picks)
            return@launch
        }
        cachedDiscoveryPicks = picks
        saveDiscoverPicks(picks)
        tvDiscoverStatus.text = getString(R.string.ui_new_picks_saved, picks.size, listSize)
        renderDiscoverCards()
    }
}

internal fun SettingsActivity.renderDiscoverCards() {
    renderDiscoverJob?.cancel()
    renderDiscoverJob = lifecycleScope.launch {
        val (savedList, seedSummary) = withContext(Dispatchers.IO) {
            val saved = db.getListeningList()
            val seeds = db.getAllSeedArtists()
            val driveCnt = seeds.count { "DRIVE" in it.sourceMask }
            val localCnt = seeds.count { "LOCAL" in it.sourceMask }
            val spCnt = seeds.count { "SPOTIFY" in it.sourceMask }
            val txt = buildString {
                append("Taste seeds: $driveCnt Drive artists")
                if (localCnt > 0) append(" • $localCnt local folder")
                if (spCnt > 0) append(" • $spCnt Spotify followed")
            }
            saved to txt
        }
        if (isFinishing || isDestroyed) return@launch
        val savedByKey = savedList.associateBy { TrackNormalizer.buildKey(it.artist, it.title) }
        val dgToken = SecurePrefs.getSecret(this@renderDiscoverCards, "discogs_token")
        val artRepo = ArtworkRepository.get(this@renderDiscoverCards)
        tvDiscoverStatus.text = getString(R.string.ui_picks_saved, cachedDiscoveryPicks.size, savedList.size)
        discoverCardsContainer.removeAllViews()

        if (selectedDiscoverFilter == "Listening List") {
            if (savedList.isEmpty()) {
                addEmptyDiscoverNote(getString(R.string.ui_your_listening_list_is_empty_t))
                return@launch
            }
            for (item in savedList) {
                val card = layoutInflater.inflate(R.layout.item_discovery_card, discoverCardsContainer, false)
                bindLaneBadge(card.findViewById(R.id.tv_pick_lane), "Listening List")
                card.findViewById<TextView>(R.id.tv_pick_reason).text = item.sourceHint.ifBlank { getString(R.string.ui_saved) }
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
                rv.setHasFixedSize(true)
                rv.setItemViewCacheSize(6)
                rv.isNestedScrollingEnabled = false
                rv.setRecycledViewPool(sharedPool)
                rv.adapter = DiscoverCrateAdapter(
                    items = items,
                    savedKeys = savedByKey.keys,
                    artRepo = artRepo,
                    scope = lifecycleScope,
                    discogsToken = dgToken,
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
                            tvDiscoverStatus.text = getString(R.string.ui_new_picks_saved, cachedDiscoveryPicks.size, totalSaved)
                            onCardSave(pick, nowSaved)
                        }
                    },
                )
            }

            fun addCarousel(title: String, subtitle: String, items: List<DiscoveryPick>, isRecommendedArtists: Boolean = false) {
                if (items.isEmpty()) return
                val sec = layoutInflater.inflate(R.layout.item_crate_section, discoverCardsContainer, false)
                sec.findViewById<View>(R.id.view_crate_accent).setBackgroundColor(accent)
                sec.findViewById<TextView>(R.id.tv_crate_section_title).text = title
                sec.findViewById<TextView>(R.id.tv_crate_section_sub).text = subtitle
                sec.findViewById<TextView>(R.id.tv_crate_section_count).text = "${items.size}"
                val rv = sec.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rv_crate_carousel)
                items.take(8).forEach { p ->
                    artRepo.prefetch(
                        scope = lifecycleScope,
                        entityType = if (p.entityType == "artist") "artist" else "album",
                        artist = p.artist,
                        albumOrTitle = p.album.ifBlank { p.title },
                        directUrl = p.imageUrl,
                        discogsToken = dgToken,
                        hints = ArtHints(p.spotifyUri, p.recordingMbid),
                    )
                }

                if (!isRecommendedArtists) {
                    bindCrateRecycler(
                        rv = rv,
                        items = items,
                        onCardPlay = { playDiscoverPick(it) },
                        onCardSave = { _, _ -> },
                    )
                    discoverCardsContainer.addView(sec)
                    return
                }

                // Single-nest container directly beneath Recommended Artists (capped strictly at 1 layer)
                val nestedWrap = LinearLayout(this@renderDiscoverCards).apply {
                    orientation = LinearLayout.VERTICAL
                    visibility = View.GONE
                    setPadding(dp(8), dp(6), dp(8), dp(10))
                }
                fun expandSingleNest(seedPick: DiscoveryPick) {
                    nestedWrap.removeAllViews()
                    nestedWrap.visibility = View.VISIBLE
                    val header = LinearLayout(this@renderDiscoverCards).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = android.view.Gravity.CENTER_VERTICAL
                        setPadding(dp(4), dp(2), dp(4), dp(6))
                    }
                    val titleTv = TextView(this@renderDiscoverCards).apply {
                        text = "Related to ${seedPick.artist}"
                        setTextColor(accent)
                        textSize = 13f
                        setTypeface(typeface, android.graphics.Typeface.BOLD)
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    val closeBtn = MaterialButton(this@renderDiscoverCards, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                        text = "Close"
                        minHeight = dp(48); minimumHeight = dp(48)
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                        setOnClickListener {
                            nestedWrap.removeAllViews()
                            nestedWrap.visibility = View.GONE
                        }
                    }
                    header.addView(titleTv)
                    header.addView(closeBtn)
                    nestedWrap.addView(header)

                    val loadingTv = TextView(this@renderDiscoverCards).apply {
                        text = "Finding related artists..."
                        setTextColor(getColor(R.color.app_text_secondary))
                        textSize = 12f
                        setPadding(dp(4), dp(4), dp(4), dp(8))
                    }
                    nestedWrap.addView(loadingTv)

                    lifecycleScope.launch nestedLaunch@{
                        val related = withContext(Dispatchers.IO) {
                            discoveryEngine.fetchRelatedArtistsQuick(seedPick.artist)
                        }
                        if (isFinishing || isDestroyed || nestedWrap.visibility != View.VISIBLE) return@nestedLaunch
                        nestedWrap.removeView(loadingTv)
                        if (related.isEmpty()) {
                            nestedWrap.addView(TextView(this@renderDiscoverCards).apply {
                                text = "No additional related artists found for ${seedPick.artist}."
                                setTextColor(getColor(R.color.app_text_secondary))
                                textSize = 12f
                                setPadding(dp(4), dp(4), dp(4), dp(8))
                            })
                            return@nestedLaunch
                        }
                        val nestedRv = androidx.recyclerview.widget.RecyclerView(this@renderDiscoverCards).apply {
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                            )
                        }
                        // Hard constraint: secondary dropdown never spawns a 2nd nested layer
                        bindCrateRecycler(
                            rv = nestedRv,
                            items = related,
                            onCardPlay = { child -> playDiscoverPick(child) },
                            onCardSave = { _, _ -> },
                        )
                        nestedWrap.addView(nestedRv)
                    }
                }

                bindCrateRecycler(
                    rv = rv,
                    items = items,
                    onCardPlay = { pick ->
                        expandSingleNest(pick)
                        playDiscoverPick(pick)
                    },
                    onCardSave = { pick, nowSaved ->
                        if (nowSaved) expandSingleNest(pick)
                    },
                )
                discoverCardsContainer.addView(sec)
                discoverCardsContainer.addView(nestedWrap)
            }

            if (savedList.isNotEmpty()) {
                val savedPicks = savedList.take(10).map { s ->
                    DiscoveryPick(
                        artist = s.artist,
                        title = s.title,
                        album = s.album,
                        lane = "Listening List",
                        reason = s.sourceHint.ifBlank { "Saved to your crate" },
                        recordingMbid = s.recordingMbid,
                        spotifyUri = s.spotifyUri,
                        entityType = "album",
                    )
                }
                addCarousel("Your Listening Crate", "Saved records ready to spin", savedPicks)
            }

            val byLane = cachedDiscoveryPicks.groupBy { it.lane }
            addCarousel("Today in Music History", "Concerts, release anniversaries, awards and anecdotes", byLane["Today History"].orEmpty())
            addCarousel("Recommended Artists", "New artists close to your favourites", byLane["Recommended Artists"].orEmpty(), isRecommendedArtists = true)
            addCarousel("Albums Worth Hearing", "Recommended albums you haven't scrobbled yet", byLane["Albums Worth Hearing"].orEmpty())
            addCarousel("Because You Listen", "Artists and tracks like what you played lately", byLane["Builds On"].orEmpty())
            addCarousel("New Releases", "New releases from artists you play or follow", byLane["Fresh"].orEmpty())
            addCarousel("Styles, Bridges & Eras", "Nearby styles and decades to explore", byLane["Pathbreaking"].orEmpty())
            addCarousel(
                "Listeners Like You",
                "Picks from listeners with similar taste",
                (byLane["Listeners Like You"].orEmpty() + byLane["Weekly Gems"].orEmpty()),
            )
            addCarousel("Deep Cuts", "Lesser-known tracks from artists within your taste palette", byLane["Deep Cuts"].orEmpty())

            discoverCardsContainer.addView(
                TextView(this@renderDiscoverCards).apply {
                    text = seedSummary
                    setTextColor(getColor(R.color.app_text_secondary))
                    textSize = 12f
                    setPadding(dp(4), dp(16), dp(4), dp(8))
                }
            )
            return@launch
        }

        val filtered = if (selectedDiscoverFilter == "Listeners Like You") {
            cachedDiscoveryPicks.filter { it.lane == "Listeners Like You" || it.lane == "Weekly Gems" }
        } else {
            cachedDiscoveryPicks.filter { it.lane == selectedDiscoverFilter }
        }
        if (filtered.isEmpty()) {
            addEmptyDiscoverNote(getString(R.string.ui_nothing_here_yet_tap_refresh_o))
            return@launch
        }

        for (pick in filtered) {
            val card = layoutInflater.inflate(R.layout.item_discovery_card, discoverCardsContainer, false)
            bindLaneBadge(card.findViewById(R.id.tv_pick_lane), pick.lane)
            if (selectedDiscoverFilter != "All") card.findViewById<View>(R.id.tv_pick_lane).visibility = View.GONE
            card.findViewById<TextView>(R.id.tv_pick_reason).text = TextFix.line(pick.reason)
            card.findViewById<TextView>(R.id.tv_pick_title).text = pick.title
            card.findViewById<TextView>(R.id.tv_pick_artist).text = buildString {
                append(pick.artist)
                if (pick.year.isNotBlank()) append(" • ${pick.year}")
                if (pick.styles.isNotEmpty()) append(" • ${pick.styles.take(2).joinToString(", ")}")
            }
            artRepo.bindArtwork(
                imageView = card.findViewById(R.id.iv_pick_art),
                scope = lifecycleScope,
                entityType = if (pick.entityType == "artist") "artist" else "album",
                artist = pick.artist,
                albumOrTitle = pick.album.ifBlank { pick.title },
                directUrl = pick.imageUrl,
                discogsToken = dgToken,
                cornerRadiusDp = if (pick.entityType == "artist") 16 else 10,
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
                    tvDiscoverStatus.text = getString(R.string.ui_new_picks_saved, cachedDiscoveryPicks.size, totalSaved)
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
}

private class DiscoverCrateAdapter(
    private val items: List<DiscoveryPick>,
    savedKeys: Set<String>,
    private val artRepo: ArtworkRepository,
    private val scope: kotlinx.coroutines.CoroutineScope,
    private val discogsToken: String,
    private val onTapCard: (DiscoveryPick) -> Unit,
    private val onPlay: (DiscoveryPick) -> Unit,
    private val onToggleSave: (DiscoveryPick, (Boolean) -> Unit) -> Unit,
) : androidx.recyclerview.widget.RecyclerView.Adapter<DiscoverCrateAdapter.VH>() {

    private val localSaved = savedKeys.toMutableSet()

    class VH(view: View) : androidx.recyclerview.widget.RecyclerView.ViewHolder(view) {
        val art: ImageView = view.findViewById(R.id.iv_crate_art)
        val badge: TextView = view.findViewById(R.id.tv_crate_badge)
        val title: TextView = view.findViewById(R.id.tv_crate_title)
        val artist: TextView = view.findViewById(R.id.tv_crate_artist)
        val meta: TextView = view.findViewById(R.id.tv_crate_meta)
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
            artist = pick.artist,
            albumOrTitle = pick.album.ifBlank { pick.title },
            directUrl = pick.imageUrl,
            discogsToken = discogsToken,
            cornerRadiusDp = if (isArtist) 16 else 10,
            hints = ArtHints(pick.spotifyUri, pick.recordingMbid),
        )
        // Badge only carries new information (a year). The section title already says "Artists", "Albums", etc.
        val badgeLabel = if (pick.entityType == "artist") "" else pick.year.trim()
        holder.badge.text = badgeLabel
        holder.badge.visibility = if (badgeLabel.isBlank()) View.GONE else View.VISIBLE
        holder.title.text = TextFix.line(pick.title)
        holder.artist.text = when {
            isArtist -> pick.genres.firstOrNull() ?: "Artist"
            pick.entityType == "history" && TextFix.line(pick.artist).equals(TextFix.line(pick.title), ignoreCase = true) -> ""
            else -> TextFix.line(pick.artist)
        }

        val lines = mutableListOf<String>()
        val taxLine = (pick.genres.take(1) + pick.styles.take(2)).distinct().joinToString(" • ")
        if (taxLine.isNotBlank()) lines.add(taxLine)
        cleanFormatInfo(pick.formatInfo).takeIf { it.isNotBlank() }?.let { lines.add(it) }
        if (lines.isEmpty() || isArtist || pick.entityType == "history") {
            // The year already shows as a badge on the photo; do not repeat it in the text.
            lines.add(if (pick.entityType == "history") pick.reason.replace(Regex("^\\d{4}\\s*[•-]\\s*"), "") else pick.reason)
        }
        holder.meta.text = lines.joinToString("\n") { TextFix.line(it) }

        val key = TrackNormalizer.buildKey(pick.artist, pick.title)
        holder.btnSave.text = if (key in localSaved) "Saved" else "Save"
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
    for (opt in options) {
        val btn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = getString(R.string.ui_open_in, opt.label)
            minHeight = dp(48); minimumHeight = dp(48); layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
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
        root.addView(btn)
    }
    root.addView(rememberBox)
    showScrollableSheet(dialog, root)
}

internal fun SettingsActivity.defaultLocalPlayerLabel(): String {
    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    val saved = prefs.getString("preferred_local_player_pkg", "").orEmpty()
    if (saved.isBlank()) return "Always ask (Android chooser)"
    return DiscoveryEngine.getInstalledLocalPlayers(this).firstOrNull { it.packageName == saved }?.label
        ?: "Always ask (Android chooser)"
}

internal fun SettingsActivity.showDefaultLocalPlayerPicker() {
    val options = DiscoveryEngine.getInstalledLocalPlayers(this)
    val labels = (listOf("Always ask (Android chooser)") + options.map { it.label }).toTypedArray()
    AlertDialog.Builder(this)
        .setTitle("Default local music player")
        .setItems(labels) { _, which ->
            val value = if (which == 0) "" else (options[which - 1].packageName ?: "")
            PreferenceManager.getDefaultSharedPreferences(this)
                .edit().putString("preferred_local_player_pkg", value).apply()
            refreshAllSettingsSummaries()
        }
        .show()
}

internal fun SettingsActivity.showDefaultStreamerPicker() {
    val options = DiscoveryEngine.getInstalledStreamers(this)
    val labels = (listOf("Always ask me") + options.map { it.label }).toTypedArray()
    AlertDialog.Builder(this)
        .setTitle("Default streaming app")
        .setItems(labels) { _, which ->
            val value = if (which == 0) "" else (options[which - 1].packageName ?: "WEB")
            PreferenceManager.getDefaultSharedPreferences(this)
                .edit().putString("preferred_streamer_pkg", value).apply()
            (supportFragmentManager.findFragmentById(R.id.settings) as? SettingsFragment)?.refreshDynamicSummaries()
        }
        .show()
}

internal fun SettingsActivity.addEmptyDiscoverNote(msg: String) {
    val tv = TextView(this).apply {
        text = msg
        setTextColor(ContextCompat.getColor(this@addEmptyDiscoverNote, R.color.app_text_secondary))
        textSize = 14f
        setPadding(8, 24, 8, 24)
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
internal fun SettingsActivity.openWebLink(url: String) {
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
    try {
        startActivity(browserIntent)
    } catch (e: android.content.ActivityNotFoundException) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (e2: android.content.ActivityNotFoundException) {
            Toast.makeText(this, getString(R.string.ui_no_browser_found), Toast.LENGTH_SHORT).show()
        }
    }
}

/** Bottom sheet that scrolls, opens fully expanded and never clips buttons on small screens or large fonts. */
internal fun SettingsActivity.showScrollableSheet(dialog: BottomSheetDialog, content: View) {
    val scroll = NestedScrollView(this).apply {
        isFillViewport = false
        addView(content, android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
    }
    dialog.setContentView(scroll)
    dialog.setOnShowListener {
        dialog.behavior.skipCollapsed = true
        dialog.behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
    }
    dialog.show()
}


/** Credits & Licenses: everything this app uses, forks, or is informed by. */
internal fun SettingsActivity.showCreditsSheet() {
    val dialog = BottomSheetDialog(this)
    val root = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(18), dp(20), dp(24))
        setBackgroundColor(getColor(R.color.app_card))
    }
    fun heading(t: String) = TextView(this).apply {
        text = t
        setTextColor(getColor(R.color.app_accent))
        textSize = 13f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        setPadding(0, dp(16), 0, dp(4))
    }
    fun body(t: String) = TextView(this).apply {
        text = t
        setTextColor(getColor(R.color.app_text_primary))
        textSize = 13f
        setLineSpacing(0f, 1.15f)
    }
    root.addView(TextView(this).apply {
        text = getString(R.string.credits_title)
        setTextColor(getColor(R.color.app_text_primary))
        textSize = 20f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
    })
    val sections = listOf(
        R.string.credits_h_app to R.string.credits_b_app,
        R.string.credits_h_data to R.string.credits_b_data,
        R.string.credits_h_art to R.string.credits_b_art,
        R.string.credits_h_libs to R.string.credits_b_libs,
        R.string.credits_h_design to R.string.credits_b_design,
    )
    for ((h, b) in sections) {
        root.addView(heading(getString(h)))
        root.addView(body(getString(b)))
    }
    val full = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
        text = getString(R.string.credits_open_source)
        minHeight = dp(48); minimumHeight = dp(48)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(18) }
        setOnClickListener { openWebLink("https://github.com/brownkemosabe/DynamoScrobble") }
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
