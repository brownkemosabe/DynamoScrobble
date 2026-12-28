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
import androidx.preference.PreferenceManager
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * "Choose your music player": the listener picks an app from Android's own list and its plays are recorded from then on. Known
 * players need no setup. An app picked here may carry any package name.
 */
internal object PlayerChoice {
    enum class Kind { STREAMER, KNOWN, MUSIC_APP, OTHER_APP }

    /** What to do with a picked app. [isMusicApp]: it calls itself a music player. */
    fun kind(pkg: String, isMusicApp: Boolean): Kind = when {
        pkg in ScrobbleSource.LOCAL_AUDIO_PLAYERS || LocalPlayers.isLocal(pkg) -> Kind.KNOWN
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

private fun Context.isMusicApp(pkg: String): Boolean = runCatching {
    packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MUSIC).setPackage(pkg), 0).isNotEmpty()
}.getOrDefault(false)

/** Apps with a media session now that are not recorded yet and could be. */
private fun Context.playingUnknown(): List<String> = runCatching {
    getSystemService(android.media.session.MediaSessionManager::class.java).getActiveSessions(PlaybackNotificationListener.accessComponent(this))
        .filter { it.playbackState?.state == android.media.session.PlaybackState.STATE_PLAYING }
        .map { it.packageName }.distinct().filter { it != packageName && !LocalPlayers.isLocal(it) && LocalPlayers.canAdd(it) }
}.getOrDefault(emptyList())

/** The row's second line in Settings and in the first-run tour. */
internal fun Context.musicPlayersSummary(): String = LocalPlayers.addedApps().values.joinToString(", ").ifBlank { getString(R.string.players_known_work) }

/** The players the listener added, anything unknown that is playing, and the way to add one. */
internal fun SettingsActivity.showMusicPlayers(onChanged: () -> Unit = {}) {
    fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    var dialog: androidx.appcompat.app.AlertDialog? = null
    fun changed() { refreshAllSettingsSummaries(); onChanged() }
    val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(8), dp(24), 0) }
    fun line(pkg: String?, title: String, sub: String, tap: () -> Unit) = list.addView(LinearLayout(this).apply {
        gravity = android.view.Gravity.CENTER_VERTICAL
        minimumHeight = dp(56)
        isClickable = true
        isFocusable = true
        pkg?.let { p -> runCatching { packageManager.getApplicationIcon(p) }.getOrNull() }?.let { icon ->
            addView(ImageView(context).apply { setImageDrawable(icon); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(12) })
        }
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(context).apply { text = title; textSize = 16f; setTextColor(getColor(R.color.app_text_primary)) })
            addView(TextView(context).apply { text = sub; textSize = 13f; setTextColor(getColor(R.color.app_text_secondary)) })
        })
        setOnClickListener { tap() }
    })
    list.addView(TextView(this).apply { text = getString(R.string.players_known_work); textSize = 13f; setTextColor(getColor(R.color.app_text_secondary)); setPadding(0, 0, 0, dp(8)) })
    val added = LocalPlayers.addedApps()
    val db = DynamoDbHelper.get(this)
    for ((pkg, label) in added) {
        // Two apps under one name are told apart by their package.
        val title = if (added.values.count { it.equals(label, true) } > 1) "$label ($pkg)" else label
        val state = when {
            appName(pkg) == null -> R.string.players_missing
            db.hasPlaysFrom(label) -> R.string.players_recorded
            else -> R.string.players_waiting
        }
        line(pkg, title, getString(state)) {
            MaterialAlertDialogBuilder(this).setTitle(getString(R.string.players_remove_ask, label)).setMessage(R.string.players_remove_note)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.players_remove) { _, _ -> LocalPlayers.remove(this, pkg); dialog?.dismiss(); changed(); showMusicPlayers(onChanged) }
                .show()
        }
    }
    for (pkg in playingUnknown()) {
        val name = appName(pkg) ?: continue
        line(pkg, getString(R.string.players_playing_now, name), getString(R.string.players_record_it)) { dialog?.dismiss(); takePlayer(pkg, onChanged) }
    }
    val builder = MaterialAlertDialogBuilder(this).setTitle(R.string.players_choose)
        .setView(androidx.core.widget.NestedScrollView(this).apply { addView(list) })
        .setPositiveButton(R.string.players_add) { _, _ -> pickPlayer(onChanged) }
        .setNegativeButton(R.string.pl_done, null)
    // The app own files open in is chosen when playing; this takes the choice back.
    if (playWith().isNotBlank()) builder.setNeutralButton(R.string.players_ask_again) { _, _ ->
        PreferenceManager.getDefaultSharedPreferences(this).edit().putString(PlayPlace.PLAY_WITH, "").apply()
        LocalPlayers.forgetPreferred(this)
        changed()
    }
    dialog = builder.show()
}

private fun SettingsActivity.pickPlayer(onChanged: () -> Unit) {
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
        LocalPlayers.choose(this, pkg, name)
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
