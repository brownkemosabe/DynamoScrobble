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

internal fun SettingsActivity.triggerCrateDig() {
    val lbToken = getEffectiveLbToken()
    val dgToken = SecurePrefs.getSecret(this, "discogs_token")
    if (lbToken.isBlank() && dgToken.isBlank()) {
        Toast.makeText(this, getString(R.string.ui_connect_listenbrainz_or_discog), Toast.LENGTH_SHORT).show()
        return
    }
    selectDiscoverAllFilterSilently()
    tvDiscoverStatus.text = getString(R.string.ui_digging_rare_crates_iconic_lab)
    lifecycleScope.launch {
        val picks = withContext(Dispatchers.IO) {
            discoveryEngine.generateCrateDigPicks(lbToken, dgToken)
        }
        if (isFinishing || isDestroyed) return@launch
        if (picks.isNotEmpty()) {
            cachedDiscoveryPicks = picks
        } else {
            Toast.makeText(this@triggerCrateDig, getString(R.string.ui_no_crate_picks_returned_try_ag), Toast.LENGTH_SHORT).show()
        }
        renderDiscoverCards()
    }
}

internal fun SettingsActivity.showLinerNotesSheet(pick: DiscoveryPick) {
    val dgToken = SecurePrefs.getSecret(this, "discogs_token")
    val dialog = BottomSheetDialog(this)
    val root = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(18), dp(20), dp(22))
        setBackgroundColor(getColor(R.color.app_card))
    }
    val titleTv = TextView(this).apply {
        text = pick.title
        setTextColor(getColor(R.color.app_text_primary))
        textSize = 18f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
    }
    val artistTv = TextView(this).apply {
        text = pick.artist + if (pick.album.isNotBlank() && !pick.album.equals(pick.title, true)) " • ${pick.album}" else ""
        setTextColor(getColor(R.color.app_accent))
        textSize = 13f
        setPadding(0, dp(2), 0, dp(8))
    }
    val reasonTv = TextView(this).apply {
        text = getString(R.string.ui_why_this_pick, pick.reason)
        setTextColor(getColor(R.color.app_text_primary))
        textSize = 13f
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
                bioTv.text = if (bio.isNotBlank()) bio else getString(R.string.ui_no_additional_discogs_profile)
            }
        }
    }
    val playBtn = MaterialButton(this).apply {
        text = getString(R.string.ui_play_now)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)).apply {
            bottomMargin = dp(8)
        }
        setOnClickListener {
            dialog.dismiss()
            launchTrackWithPreference(pick.artist, pick.title, pick.album, pick.spotifyUri)
        }
    }
    val listBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
        text = getString(R.string.ui_add_to_listening_list)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)).apply {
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
                    if (nowSaved) "Added to Listening List" else "Removed from Listening List",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }
    val moreBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
        text = getString(R.string.ui_dive_deeper_on, pick.artist)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48))
        setOnClickListener {
            dialog.dismiss()
            diveDeeperOnArtist(pick.artist)
        }
    }
    root.addView(titleTv)
    root.addView(artistTv)
    root.addView(reasonTv)
    root.addView(bioTv)
    root.addView(playBtn)
    root.addView(listBtn)
    root.addView(moreBtn)
    dialog.setContentView(root)
    dialog.show()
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
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(46)).apply {
            bottomMargin = dp(10)
        }
        setOnClickListener {
            dialog.dismiss()
            exploreTagInDiscover(genreLabel, genreLabel)
        }
    }
    root.addView(exploreBtn)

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
    dialog.setContentView(root)
    dialog.show()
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

internal fun SettingsActivity.saveDiscoverPicks(picks: List<DiscoveryPick>) {
    val arr = org.json.JSONArray()
    picks.forEach {
        arr.put(
            org.json.JSONObject()
                .put("a", it.artist).put("t", it.title).put("al", it.album).put("l", it.lane)
                .put("r", it.reason).put("m", it.recordingMbid).put("s", it.spotifyUri)
        )
    }
    PreferenceManager.getDefaultSharedPreferences(this).edit()
        .putString("discover_cache", arr.toString())
        .putLong("discover_cache_at", System.currentTimeMillis())
        .apply()
}

internal fun SettingsActivity.loadSavedDiscoverPicks(): Pair<List<DiscoveryPick>, Long> {
    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    val raw = prefs.getString("discover_cache", null) ?: return emptyList<DiscoveryPick>() to 0L
    val picks = runCatching {
        val arr = org.json.JSONArray(raw)
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            DiscoveryPick(
                artist = o.optString("a"), title = o.optString("t"), album = o.optString("al"),
                lane = o.optString("l"), reason = o.optString("r"),
                recordingMbid = o.optString("m"), spotifyUri = o.optString("s"),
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

    tvDiscoverStatus.text = getString(R.string.ui_updating_picks)
    val hadPicks = cachedDiscoveryPicks.isNotEmpty()
    if (!hadPicks) {
        discoverCardsContainer.removeAllViews()
        addEmptyDiscoverNote(getString(R.string.ui_finding_music_based_on_what_yo))
    }
    lifecycleScope.launch {
        val result = withContext(Dispatchers.IO) {
            kotlinx.coroutines.withTimeoutOrNull(75_000L) {
                runCatching {
                    val p = discoveryEngine.generatePicks(
                        lbUsername = lbUser,
                        lbToken = lbToken,
                        lastFmApiKey = if (forceNetwork || lbToken.isNotBlank()) lfmKey else "",
                        discogsToken = dgToken,
                    )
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
        cachedDiscoveryPicks = picks
        saveDiscoverPicks(picks)
        tvDiscoverStatus.text = getString(R.string.ui_new_picks_saved, picks.size, listSize)
        renderDiscoverCards()
    }
}

internal fun SettingsActivity.renderDiscoverCards() {
    renderDiscoverJob?.cancel()
    renderDiscoverJob = lifecycleScope.launch {
        val savedList = withContext(Dispatchers.IO) { db.getListeningList() }
        if (isFinishing || isDestroyed) return@launch
        val savedByKey = savedList.associateBy { TrackNormalizer.buildKey(it.artist, it.title) }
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
            return@launch
        }

        val filtered = if (selectedDiscoverFilter == "All") {
            // Mix the categories so the first screen shows variety, not 8 picks from one lane.
            val groups = cachedDiscoveryPicks.groupBy { it.lane }.values.map { it.toMutableList() }
            val mixed = ArrayList<DiscoveryPick>(cachedDiscoveryPicks.size)
            while (groups.any { it.isNotEmpty() }) {
                for (g in groups) if (g.isNotEmpty()) mixed.add(g.removeAt(0))
            }
            mixed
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
            card.findViewById<TextView>(R.id.tv_pick_reason).text = pick.reason
            card.findViewById<TextView>(R.id.tv_pick_title).text = pick.title
            card.findViewById<TextView>(R.id.tv_pick_artist).text = pick.artist
            card.setOnClickListener { showLinerNotesSheet(pick) }

            card.findViewById<MaterialButton>(R.id.btn_open_streamer).setOnClickListener {
                launchTrackWithPreference(pick.artist, pick.title, pick.album, pick.spotifyUri)
            }
            bindLocalButton(card.findViewById(R.id.btn_open_local), pick.artist, pick.title)

            val key = TrackNormalizer.buildKey(pick.artist, pick.title)
            val btnList = card.findViewById<MaterialButton>(R.id.btn_toggle_list)
            var isSaved = key in savedByKey
            btnList.text = if (isSaved) getString(R.string.ui_saved_2) else getString(R.string.ui_save)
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
                    isSaved = nowSaved
                    DynamoQaGate.verifyButtonAction(
                        if (nowSaved) "Save to Listening List" else "Remove from Listening List",
                        true,
                        "${pick.artist} - ${pick.title}",
                    )
                    btnList.text = if (nowSaved) getString(R.string.ui_saved_2) else getString(R.string.ui_save)
                    tvDiscoverStatus.text = getString(R.string.ui_new_picks_saved, cachedDiscoveryPicks.size, totalSaved)
                    Toast.makeText(
                        this@renderDiscoverCards,
                        if (nowSaved) "Saved to Listening List" else "Removed from Listening List",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
            discoverCardsContainer.addView(card)
        }
    }
}

internal fun SettingsActivity.bindLaneBadge(tv: TextView, lane: String) {
    val (label, bgColor) = when (lane) {
        "Pathbreaking" -> "Something Different" to 0xFF3E271E.toInt()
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
        saved.isBlank() -> "Ask"
        saved == "WEB" -> "Web"
        else -> DiscoveryEngine.getInstalledStreamers(this).firstOrNull { it.packageName == saved }?.label ?: "Ask"
    }
    return label
}

internal fun SettingsActivity.launchTrackWithPreference(artist: String, title: String, album: String, spotifyUri: String) {
    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    val saved = prefs.getString("preferred_streamer_pkg", "").orEmpty()
    if (saved.isBlank()) {
        showStreamerChooserSheet(artist, title, album, spotifyUri)
    } else {
        val targetPkg = if (saved == "WEB") null else saved
        val ok = DiscoveryEngine.openInStreamerPackage(this, targetPkg, artist, title, album, spotifyUri)
        DynamoQaGate.verifyButtonAction("Open Streamer", ok, "$artist - $title")
    }
}

internal fun SettingsActivity.showStreamerChooserSheet(artist: String, title: String, album: String, spotifyUri: String) {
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
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)).apply {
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
                    this@showStreamerChooserSheet, opt.packageName, artist, title, album, spotifyUri
                )
                DynamoQaGate.verifyButtonAction("Open Streamer (${opt.label})", ok, "$artist - $title")
            }
        }
        root.addView(btn)
    }
    root.addView(rememberBox)
    dialog.setContentView(root)
    dialog.show()
}

internal fun SettingsActivity.showDefaultStreamerPicker() {
    val options = DiscoveryEngine.getInstalledStreamers(this)
    val labels = (listOf("Always ask me") + options.map { it.label }).toTypedArray()
    AlertDialog.Builder(this)
        .setTitle(getString(R.string.ui_default_music_app))
        .setItems(labels) { _, which ->
            val value = if (which == 0) "" else (options[which - 1].packageName ?: "WEB")
            PreferenceManager.getDefaultSharedPreferences(this)
                .edit().putString("preferred_streamer_pkg", value).apply()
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
