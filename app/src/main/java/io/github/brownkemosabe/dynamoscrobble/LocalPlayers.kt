package io.github.brownkemosabe.dynamoscrobble

import android.content.Context
import android.content.Intent
import androidx.preference.PreferenceManager

/**
 * Apps that play the listener's own files. All of them are recorded under their own name. The list of known players is only a
 * start: whichever music app the listener chooses, in the first-run tour or in Settings, is recognised from then on.
 */
object LocalPlayers {
    const val PREF_CHOSEN = "preferred_local_player_pkg"
    private const val PREF_ADDED = "added_local_players"
    const val UNKNOWN_LABEL = "Local Player"

    /** Music apps that stream. They have their own handling, or none, and are never offered as a player of local files. */
    private val STREAMING = setOf("deezer.android.app", "com.amazon.mp3", "com.soundcloud.android", "com.pandora.android", "com.qobuz.music",
        "com.jio.media.jiobeats", "com.gaana", "com.anghami", "com.google.android.apps.podcasts")

    @Volatile private var added: Map<String, String> = emptyMap()

    /** Known players installed under another package name, as modified builds are. */
    @Volatile private var renamed: Map<String, String> = emptyMap()

    fun isLocal(pkg: String?): Boolean = pkg != null && (pkg in ScrobbleSource.LOCAL_AUDIO_PLAYERS || pkg in added || pkg in renamed)

    fun label(pkg: String?): String = ScrobbleSource.LOCAL_AUDIO_PLAYERS[pkg] ?: added[pkg] ?: renamed[pkg] ?: UNKNOWN_LABEL

    fun renamedApps(): Map<String, String> = renamed

    /**
     * A music app that carries the name of a known player is that player, whatever its package is called: "Poweramp" or "Poweramp Mod".
     * [apps] are music apps by package with their own names.
     */
    internal fun renamedAmong(apps: Map<String, String>): Map<String, String> {
        val known = ScrobbleSource.LOCAL_AUDIO_PLAYERS.values.distinct().sortedByDescending { it.length }
        return apps.filterKeys { canAdd(it) }.mapNotNull { (pkg, name) ->
            val n = name.trim().lowercase(java.util.Locale.US)
            known.firstOrNull { k -> k.lowercase(java.util.Locale.US).let { n == it || n.startsWith("$it ") } }?.let { pkg to it }
        }.toMap()
    }

    /** Looks for renamed players. Asks Android about every music app, so it belongs on a background thread. */
    fun findRenamed(context: Context) {
        renamed = renamedAmong(context.musicApps().mapNotNull { p -> appLabel(context, p)?.let { p to it } }.toMap())
    }

    /** Names plays from local players are stored under. */
    fun labels(): List<String> = (knownLabels() + addedLabels()).distinct()

    /** Added players can have plain names such as "Music", so they must match exactly; "YouTube Music" is not one of them. */
    fun isLocalLabel(source: String): Boolean {
        val s = source.trim().removeSuffix(" (Live)")
        return s.isNotBlank() && (added.values.any { it.equals(s, ignoreCase = true) } ||
            (ScrobbleSource.LOCAL_AUDIO_PLAYERS.values + UNKNOWN_LABEL).any { s.contains(it, ignoreCase = true) })
    }

    fun knownLabels(): List<String> = (ScrobbleSource.LOCAL_AUDIO_PLAYERS.values + UNKNOWN_LABEL).distinct()
    fun addedLabels(): List<String> = added.values.distinct()

    /** Apps whose plays this phone itself records, as opposed to plays that reached ListenBrainz from elsewhere. */
    fun isPhonePlayer(source: String): Boolean {
        val s = source.lowercase(java.util.Locale.US)
        return "youtube" in s || "tunein" in s || "tidal" in s || "bandcamp" in s || isLocalLabel(source)
    }

    fun load(context: Context) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val map = decode(prefs.getStringSet(PREF_ADDED, emptySet()).orEmpty()).toMutableMap()
        // A restored backup carries the choice but not the name.
        val chosen = prefs.getString(PREF_CHOSEN, "").orEmpty()
        if (chosen.isNotBlank() && chosen !in map && canAdd(chosen)) appLabel(context, chosen)?.let { map[chosen] = it }
        added = map
    }

    fun choose(context: Context, pkg: String, label: String) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        if (pkg.isNotBlank() && canAdd(pkg)) added = added + (pkg to label)
        prefs.edit().putString(PREF_CHOSEN, pkg).putStringSet(PREF_ADDED, encode(added)).apply()
    }

    /** Records one more player. Any number can be added; which one opens the listener's files is a separate choice. */
    fun add(context: Context, pkg: String, label: String) {
        if (pkg.isBlank() || !canAdd(pkg)) return
        added = added + (pkg to label)
        PreferenceManager.getDefaultSharedPreferences(context).edit().putStringSet(PREF_ADDED, encode(added)).apply()
    }

    /** The apps the listener added, by package, with the names their plays are stored under. */
    fun addedApps(): Map<String, String> = added

    /** Stops recording an added app. Plays already in the history stay. */
    fun remove(context: Context, pkg: String) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        added = added - pkg
        val e = prefs.edit().putStringSet(PREF_ADDED, encode(added))
        if (prefs.getString(PREF_CHOSEN, "") == pkg) e.remove(PREF_CHOSEN)
        if (prefs.getString(PlayPlace.PLAY_WITH, "") == pkg) e.putString(PlayPlace.PLAY_WITH, "")
        e.apply()
    }

    fun forgetPreferred(context: Context) = PreferenceManager.getDefaultSharedPreferences(context).edit().remove(PREF_CHOSEN).apply()

    /** Known players that are installed, then any app that calls itself a music player or is playing now. */
    fun installed(context: Context): List<Pair<String, String>> {
        val out = LinkedHashMap<String, String>()
        fun add(pkg: String, label: String) { if (pkg !in out) out[pkg] = if (out.values.any { it.equals(label, ignoreCase = true) }) "$label ($pkg)" else label }
        for ((pkg, label) in ScrobbleSource.LOCAL_AUDIO_PLAYERS) if (appLabel(context, pkg) != null) add(pkg, label)
        val music = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MUSIC)
        val found = runCatching { context.packageManager.queryIntentActivities(music, 0) }.getOrDefault(emptyList())
        for (pkg in found.map { it.activityInfo.packageName }.distinct()) if (canAdd(pkg)) appLabel(context, pkg)?.let { add(pkg, it) }
        // An app that never calls itself a music player still shows up here once it has played something.
        val sessions = runCatching {
            context.getSystemService(android.media.session.MediaSessionManager::class.java).getActiveSessions(PlaybackNotificationListener.accessComponent(context)).map { it.packageName }
        }.getOrDefault(emptyList())
        for (pkg in sessions.distinct()) if (canAdd(pkg) && pkg != context.packageName) appLabel(context, pkg)?.let { add(pkg, it) }
        return out.toList()
    }

    /** Not one of the apps that already has its own handling. */
    internal fun canAdd(pkg: String): Boolean =
        pkg !in STREAMING && pkg !in ScrobbleSource.LOCAL_AUDIO_PLAYERS && ScrobbleSource.streamingSource(pkg) == null

    internal fun encode(m: Map<String, String>): Set<String> = m.map { "${it.key}|${it.value}" }.toSet()

    internal fun decode(s: Set<String>): Map<String, String> = s.mapNotNull {
        val i = it.indexOf('|')
        if (i <= 0 || i == it.length - 1) null else it.substring(0, i) to it.substring(i + 1)
    }.toMap()

    private fun appLabel(context: Context, pkg: String): String? = runCatching {
        val pm = context.packageManager
        pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString().trim().takeIf { it.isNotBlank() }
    }.getOrNull()
}
