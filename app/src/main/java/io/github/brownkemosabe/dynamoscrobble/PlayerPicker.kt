package io.github.brownkemosabe.dynamoscrobble

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "Choose your music player": the listener picks an app from Android's own list and its plays are recorded from then on. Known
 * players need no setup. An app picked here may carry any package name.
 */
internal object PlayerChoice {
    enum class Kind { STREAMER, KNOWN, MUSIC_APP, OTHER_APP }

    /** [saysSo]: calls itself a music app. [opensAudio] and [plays]: opens audio files, and can play in the background. */
    fun players(saysSo: Set<String>, opensAudio: Set<String>, plays: Set<String>): Set<String> = saysSo + (opensAudio intersect plays)

    /** What to do with a picked app. [isMusicApp]: it calls itself a music player. */
    fun kind(pkg: String, isMusicApp: Boolean): Kind = when {
        pkg in ScrobbleSource.LOCAL_AUDIO_PLAYERS || LocalPlayers.isLocal(pkg) -> Kind.KNOWN // also a renamed build
        !LocalPlayers.canAdd(pkg) -> Kind.STREAMER
        isMusicApp -> Kind.MUSIC_APP
        else -> Kind.OTHER_APP
    }

    /** Android's list of apps that can open an audio file. It hands the choice back without opening the app. */
    fun systemPicker(title: String): Intent = Intent(Intent.ACTION_PICK_ACTIVITY)
        .putExtra(Intent.EXTRA_INTENT, Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("content://media/external/audio/media/1"), "audio/*"))
        .putExtra(Intent.EXTRA_TITLE, title)
}

private fun Context.appName(pkg: String): String? = runCatching { packageManager.getApplicationInfo(pkg, 0).loadLabel(packageManager).toString().trim().takeIf { it.isNotBlank() } }.getOrNull()

/**
 * Apps that are music players: those that say so, and those that open audio files and also run in the background as a player does.
 * Opening audio files alone is not enough: file managers and office apps do that too.
 */
internal fun Context.musicApps(): Set<String> = runCatching {
    fun activities(i: Intent) = packageManager.queryIntentActivities(i, 0).map { it.activityInfo.packageName }
    val opens = activities(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("content://media/external/audio/media/1"), "audio/*")).toSet()
    val plays = listOf("android.media.browse.MediaBrowserService", "androidx.media3.session.MediaSessionService")
        .flatMap { packageManager.queryIntentServices(Intent(it), 0).map { r -> r.serviceInfo.packageName } } +
        packageManager.queryBroadcastReceivers(Intent(Intent.ACTION_MEDIA_BUTTON), 0).map { it.activityInfo.packageName }
    PlayerChoice.players(activities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MUSIC)).toSet(), opens, plays.toSet()) - packageName
}.getOrDefault(emptySet())

private fun Context.isMusicApp(pkg: String): Boolean = pkg in musicApps()

/** Apps with a media session now that are not recorded yet and could be. */
private fun Context.playingUnknown(): List<String> = runCatching {
    getSystemService(android.media.session.MediaSessionManager::class.java).getActiveSessions(PlaybackNotificationListener.accessComponent(this))
        .filter { it.playbackState?.state == android.media.session.PlaybackState.STATE_PLAYING }
        .map { it.packageName }.distinct().filter { it != packageName && !LocalPlayers.isLocal(it) && LocalPlayers.canAdd(it) }
}.getOrDefault(emptyList())

/** The row's second line in Settings and in the first-run tour. */
internal fun Context.musicPlayersSummary(): String = (LocalPlayers.addedApps() + LocalPlayers.renamedApps()).values.distinct().joinToString(", ").ifBlank { getString(R.string.players_known_work) }

/** One list of the music players on this phone. Ticked ones are recorded, and any number can be ticked. */
internal fun SettingsActivity.showMusicPlayers(onChanged: () -> Unit = {}) {
    if (!SheetGate.pass()) return
    lifecycleScope.launch {
        // Names, icons and past plays are looked up first, away from the screen, so the tap never freezes it.
        val seen = withContext(Dispatchers.IO) {
            runCatching { LocalPlayers.findRenamed(this@showMusicPlayers) }
            val added = LocalPlayers.addedApps(); val playing = playingUnknown()
            val pkgs = (musicApps() + playing + added.keys).distinct()
            val names = pkgs.mapNotNull { p -> appName(p)?.let { p to it } }.toMap()
            val db = DynamoDbHelper.get(this@showMusicPlayers)
            SeenPlayers(names, names.keys.mapNotNull { p -> runCatching { packageManager.getApplicationIcon(p) }.getOrNull()?.let { p to it } }.toMap(),
                playing, (names.values + added.values).distinct().filterTo(HashSet()) { db.hasPlaysFrom(it) }, playWith().let { p -> if (p.isBlank()) "" else appName(p) ?: p })
        }
        if (!isFinishing && !isDestroyed) drawMusicPlayers(seen, onChanged)
    }
}

/** What the list shows about the players on this phone. [heard]: names with plays in the history. */
private class SeenPlayers(val names: Map<String, String>, val icons: Map<String, android.graphics.drawable.Drawable>, val playing: List<String>, val heard: Set<String>, val opensWith: String)

private fun SettingsActivity.drawMusicPlayers(seen: SeenPlayers, onChanged: () -> Unit) {
    fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    fun changed() { refreshAllSettingsSummaries(); onChanged() }
    val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), 0, dp(24), 0) }
    fun note(text: Int) = list.addView(TextView(this).apply { setText(text); textSize = 14f; setTextColor(getColor(R.color.app_text_secondary)); setPadding(0, dp(4), 0, dp(12)) })
    /** [on] null: always recorded, so there is nothing to tick. */
    fun row(pkg: String, title: String, sub: String, on: Boolean?, flip: (Boolean) -> String = { sub }) = list.addView(LinearLayout(this).apply {
        gravity = android.view.Gravity.CENTER_VERTICAL
        minimumHeight = dp(64)
        seen.icons[pkg]?.let { icon ->
            addView(ImageView(context).apply { setImageDrawable(icon); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(16) })
        }
        val state = TextView(context).apply { text = sub; textSize = 13f; setTextColor(getColor(R.color.app_text_secondary)) }
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(context).apply { text = title; textSize = 16f; setTextColor(getColor(R.color.app_text_primary)) })
            addView(state)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (on != null) {
            val box = com.google.android.material.checkbox.MaterialCheckBox(context).apply { isChecked = on; isClickable = false; isFocusable = false; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
            addView(box)
            isClickable = true
            isFocusable = true
            fun say() = androidx.core.view.ViewCompat.setStateDescription(this, getString(if (box.isChecked) R.string.players_ticked else R.string.players_not_ticked))
            say()
            setOnClickListener { box.isChecked = !box.isChecked; DesignMotion.tick(this); state.text = flip(box.isChecked); say(); changed() }
        }
    })
    note(R.string.players_tick_all)
    val added = LocalPlayers.addedApps()
    val playing = seen.playing
    val found = seen.names.keys
    fun recorded(label: String) = getString(if (label in seen.heard) R.string.players_recorded else R.string.players_waiting)
    for (pkg in found.filter { it in ScrobbleSource.LOCAL_AUDIO_PLAYERS || it in LocalPlayers.renamedApps() }.sortedBy { seen.names[it] }) row(pkg, seen.names.getValue(pkg), getString(R.string.players_always), null)
    val choices = (added.keys + found.filter { it !in ScrobbleSource.LOCAL_AUDIO_PLAYERS && it !in LocalPlayers.renamedApps() && LocalPlayers.canAdd(it) }).distinct()
    val names = choices.associateWith { added[it] ?: seen.names[it] ?: it }
    for (pkg in choices.sortedWith(compareByDescending<String> { it in added }.thenBy { names.getValue(it).lowercase() })) {
        val label = names.getValue(pkg)
        // Two apps under one name are told apart by their package.
        val twin = names.values.count { it.equals(label, true) } > 1 || found.any { it != pkg && it !in choices && seen.names[it].equals(label, true) }
        val title = if (twin && pkg !in label) "$label ($pkg)" else label
        val off = getString(if (pkg in playing) R.string.players_playing else R.string.players_off)
        row(pkg, title, when { pkg !in added -> off; pkg !in seen.names -> getString(R.string.players_missing); else -> recorded(label) }, pkg in added) { on ->
            if (on) { LocalPlayers.add(this, pkg, title); recorded(title) } else { LocalPlayers.remove(this, pkg); off }
        }
    }
    note(R.string.players_streaming_elsewhere)
    // Which player opens the listener's own files is chosen when playing; this takes the choice back.
    if (seen.opensWith.isNotBlank()) list.addView(MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
        text = getString(R.string.players_opens_with, seen.opensWith)
        gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
        setPadding(0, 0, 0, 0)
        setOnClickListener {
            PreferenceManager.getDefaultSharedPreferences(context).edit().putString(PlayPlace.PLAY_WITH, "").apply()
            LocalPlayers.forgetPreferred(context)
            visibility = View.GONE
            changed()
        }
    })
    MaterialAlertDialogBuilder(this).setTitle(R.string.players_title)
        .setView(androidx.core.widget.NestedScrollView(this).apply { addView(list) })
        .setPositiveButton(R.string.pl_done, null)
        .setNeutralButton(R.string.players_other) { _, _ -> pickPlayer(onChanged) }
        .show()
}

/** Android's own list of apps that open music files, as when choosing a default app. Whatever is picked is recorded from then on. */
internal fun SettingsActivity.pickPlayer(onChanged: () -> Unit) {
    onPlayerPicked = { pkg -> takePlayer(pkg, onChanged) }
    runCatching { playerPicker.launch(PlayerChoice.systemPicker(getString(R.string.players_choose))) }.onFailure {
        // No system list on this phone: our own, of the music apps found.
        val found = LocalPlayers.installed(this)
        if (found.isEmpty()) Toast.makeText(this, R.string.players_none, Toast.LENGTH_LONG).show()
        else MaterialAlertDialogBuilder(this).setTitle(R.string.players_choose)
            .setItems(found.map { it.second }.toTypedArray()) { _, i -> takePlayer(found[i].first, onChanged) }.show()
    }
}

/** Adds a picked app, or says why there is nothing to add. */
internal fun SettingsActivity.takePlayer(pkg: String, onChanged: () -> Unit) {
    if (pkg == packageName) return
    val name = appName(pkg) ?: pkg
    fun add() {
        LocalPlayers.add(this, pkg, name)
        Toast.makeText(this, getString(R.string.players_added, name), Toast.LENGTH_LONG).show()
        refreshAllSettingsSummaries(); onChanged(); showMusicPlayers(onChanged)
    }
    when (PlayerChoice.kind(pkg, isMusicApp(pkg))) {
        PlayerChoice.Kind.STREAMER -> MaterialAlertDialogBuilder(this).setMessage(getString(R.string.players_streamer, name)).setPositiveButton(R.string.ui_ok, null).show()
        PlayerChoice.Kind.KNOWN -> { Toast.makeText(this, getString(R.string.players_already, name), Toast.LENGTH_LONG).show(); onChanged() }
        PlayerChoice.Kind.MUSIC_APP -> add()
        PlayerChoice.Kind.OTHER_APP -> MaterialAlertDialogBuilder(this).setTitle(getString(R.string.players_not_music_ask, name)).setMessage(R.string.players_not_music_note)
            .setNegativeButton(android.R.string.cancel, null).setPositiveButton(R.string.players_record) { _, _ -> add() }.show()
    }
}
