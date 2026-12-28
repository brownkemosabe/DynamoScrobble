package io.github.brownkemosabe.dynamoscrobble

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One place to play something: the listener's own file, a streaming app, or a plain web search. */
internal sealed interface PlayPlace {
    val label: String
    val key: String
    /** Which player opens it is asked by Android, as when sharing. */
    data class OwnFile(override val label: String, val file: Uri) : PlayPlace { override val key get() = OWN }
    data class App(override val label: String, val pkg: String) : PlayPlace { override val key get() = pkg }
    data class Web(override val label: String) : PlayPlace { override val key get() = WEB }

    companion object {
        const val WEB = "WEB"
        const val OWN = "OWN"
        /** The player the listener's own files open in; empty means ask each time. */
        const val PLAY_WITH = "play_own_files_with"

        /** The listener's own file first, then their apps by how much they use them, then the web. No service is put first by name. */
        fun order(own: List<OwnFile>, apps: List<App>, web: Web, playsBy: Map<String, Int>): List<PlayPlace> =
            own + apps.sortedWith(compareByDescending<App> { playsBy[it.label.substringBefore(" (")] ?: 0 }.thenBy { it.label.lowercase() }) + web
    }
}

private const val PREFERRED = "preferred_streamer_pkg"
private var playJob: kotlinx.coroutines.Job? = null

/** The only way anything in the app is played, whichever screen asks. A remembered choice is used while it is still there. */
internal fun AppCompatActivity.launchTrackWithPreference(artist: String, title: String, album: String, spotifyUri: String, entityType: String = "") {
    if (playJob?.isActive == true) return // a second tap while the first is still being answered
    playJob = lifecycleScope.launch {
        val places = withContext(Dispatchers.IO) { playPlaces(artist, title, album, entityType) }
        if (isFinishing || isDestroyed) return@launch
        val saved = PreferenceManager.getDefaultSharedPreferences(this@launchTrackWithPreference).getString(PREFERRED, "").orEmpty()
        // A chosen player is used for own files while it is still there; a chosen app for everything else.
        val own = places.firstOrNull { it is PlayPlace.OwnFile } as PlayPlace.OwnFile?
        val player = playWith()
        if (own != null && player.isNotBlank() && canRun(player) && openWith(own.file, player)) return@launch
        val chosen = places.firstOrNull { it !is PlayPlace.OwnFile && it.key == saved }
        if (chosen == null) { choosePlace(places, artist, title, album, spotifyUri, entityType); return@launch }
        if (!openPlace(chosen, artist, title, album, spotifyUri, entityType)) {
            Toast.makeText(this@launchTrackWithPreference, getString(R.string.play_did_not_open, chosen.label), Toast.LENGTH_SHORT).show()
            choosePlace(places - chosen, artist, title, album, spotifyUri, entityType)
        }
    }
}

private fun AppCompatActivity.playPlaces(artist: String, title: String, album: String, entityType: String): List<PlayPlace> {
    val wholeArtist = entityType.equals("artist", true) || title.equals(artist, true)
    // An album is not the one song on the phone that shares its name.
    val wholeAlbum = entityType.equals("album", true) && title.equals(album, true)
    val file = if (wholeArtist || wholeAlbum) null else DiscoveryEngine.hasLocalAudioMatch(this, artist, title)
    val own = listOfNotNull(file?.let { PlayPlace.OwnFile(getString(R.string.play_on_phone), it) })
    val apps = DiscoveryEngine.getInstalledStreamers(this).mapNotNull { o -> o.packageName?.let { PlayPlace.App(o.label, it) } }
    return PlayPlace.order(own, apps, PlayPlace.Web(getString(R.string.play_web_search)), runCatching { DynamoDbHelper.get(this).playsByPlayer() }.getOrDefault(emptyMap()))
}

private fun AppCompatActivity.openPlace(p: PlayPlace, artist: String, title: String, album: String, spotifyUri: String, entityType: String): Boolean = when (p) {
    is PlayPlace.OwnFile -> false // opened through Android's chooser, see openChooser
    is PlayPlace.App -> DiscoveryEngine.openInStreamerPackage(this, p.pkg, artist, title, album, spotifyUri, entityType)
    is PlayPlace.Web -> openWebLink("https://duckduckgo.com/?q=" + Uri.encode(DiscoveryEngine.buildPlaySearchQuery(artist, title, album, entityType)))
}

private fun AppCompatActivity.choosePlace(places: List<PlayPlace>, artist: String, title: String, album: String, spotifyUri: String, entityType: String) {
    fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    val dialog = BottomSheetDialog(this)
    val quiet = getColor(R.color.app_text_secondary)
    val remember = CheckBox(this).apply { text = getString(R.string.ui_remember_as_my_default_music_a); setTextColor(quiet); textSize = 14f; minHeight = dp(48) }
    val chips = ChipGroup(this).apply { chipSpacingHorizontal = dp(8); chipSpacingVertical = 0; setPadding(0, 0, 0, dp(8)) }
    for (p in places) chips.addView(Chip(this).apply {
        text = p.label
        isCheckable = false
        chipMinHeight = dp(40).toFloat()
        textSize = 14f
        contentDescription = getString(R.string.ui_open_in, p.label)
        setOnClickListener {
            val opened = if (p is PlayPlace.OwnFile) openChooser(p.file, remember.isChecked) else openPlace(p, artist, title, album, spotifyUri, entityType)
            if (opened) {
                if (remember.isChecked && p !is PlayPlace.OwnFile) PreferenceManager.getDefaultSharedPreferences(this@choosePlace).edit().putString(PREFERRED, p.key).apply()
                dialog.dismiss()
            } else {
                // The choice stays open: another place may still work.
                Toast.makeText(this@choosePlace, getString(R.string.play_did_not_open, p.label), Toast.LENGTH_SHORT).show()
            }
        }
    })
    showScrollableSheet(dialog, LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(20), dp(20), dp(24))
        setBackgroundColor(getColor(R.color.app_card))
        addView(TextView(context).apply { text = getString(R.string.ui_play, title); typeface = DISPLAY_FACE; textSize = 24f; setTextColor(getColor(R.color.app_text_primary)) })
        if (!artist.equals(title, true)) addView(TextView(context).apply { text = artist; textSize = 14f; setTextColor(quiet) })
        addView(chips.apply { setPadding(0, dp(12), 0, dp(8)) })
        addView(remember)
    })
}

private fun audioView(file: Uri) = Intent(Intent.ACTION_VIEW).setDataAndType(file, "audio/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

/** The chosen player: what was picked here or in Settings. Older installs hold only the Settings choice. */
internal fun Context.playWith(): String = PreferenceManager.getDefaultSharedPreferences(this)
    .let { it.getString(PlayPlace.PLAY_WITH, null) ?: it.getString(LocalPlayers.PREF_CHOSEN, "") }.orEmpty()

private fun Context.canRun(pkg: String) = runCatching { packageManager.getApplicationInfo(pkg, 0).enabled }.getOrDefault(false)

private fun AppCompatActivity.openWith(file: Uri, pkg: String): Boolean =
    runCatching { startActivity(audioView(file).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess

/** Android's own list of players for the file, like sharing. The pick comes back to [ChosenPlayerReceiver]. */
private fun AppCompatActivity.openChooser(file: Uri, remember: Boolean): Boolean = runCatching {
    val told = PendingIntent.getBroadcast(this, 0, Intent(this, ChosenPlayerReceiver::class.java).putExtra(ChosenPlayerReceiver.REMEMBER, remember),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
    val view = audioView(file)
    val mine = packageManager.queryIntentActivities(view, 0).filter { it.activityInfo.packageName == packageName }.map { ComponentName(packageName, it.activityInfo.name) }
    startActivity(Intent.createChooser(view, getString(R.string.play_on_phone_with), told.intentSender)
        .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, mine.toTypedArray()))
}.isSuccess

/** Learns which player was picked: remembers it when asked, and says so when its plays are not recorded. */
class ChosenPlayerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        @Suppress("DEPRECATION")
        val pkg = intent.getParcelableExtra<ComponentName>(Intent.EXTRA_CHOSEN_COMPONENT)?.packageName ?: return
        if (intent.getBooleanExtra(REMEMBER, false)) PreferenceManager.getDefaultSharedPreferences(context).edit().putString(PlayPlace.PLAY_WITH, pkg).apply()
        if (!LocalPlayers.isLocal(pkg) && ScrobbleSource.streamingSource(pkg) == null) {
            val name = runCatching { context.packageManager.getApplicationInfo(pkg, 0).loadLabel(context.packageManager).toString() }.getOrDefault(pkg)
            Toast.makeText(context, context.getString(R.string.play_not_recorded, name), Toast.LENGTH_LONG).show()
        }
    }

    companion object { const val REMEMBER = "remember" }
}
