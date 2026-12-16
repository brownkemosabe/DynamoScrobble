package com.example.listenbrainzpoweramp

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

/**
 * Lightweight flyout chooser launched directly from the persistent notification's
 * "Listening" action (uses PendingIntent.getActivity to comply with Android 12+ trampoline rules).
 */
class LocalPlayerChooserActivity : AppCompatActivity() {

    private data class PlayerEntry(val label: String, val packageName: String)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val entries = resolveInstalledPlayers()
        if (entries.isEmpty()) {
            openSystemMusicChooser()
            return
        }

        val labels = (entries.map { it.label } + "More players (system chooser)...").toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Switch local music player")
            .setItems(labels) { _, which ->
                if (which < entries.size) {
                    val pkg = entries[which].packageName
                    val launch = packageManager.getLaunchIntentForPackage(pkg)?.apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    if (launch != null) {
                        runCatching { startActivity(launch) }.onFailure {
                            Toast.makeText(this, "Could not open ${entries[which].label}", Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        Toast.makeText(this, "${entries[which].label} cannot be launched", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    openSystemMusicChooser()
                }
                finish()
            }
            .setNegativeButton("Cancel") { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun resolveInstalledPlayers(): List<PlayerEntry> {
        val pm = packageManager
        val out = linkedMapOf<String, PlayerEntry>()

        // 1. Known local players in preferred order
        for ((pkg, label) in ScrobbleSource.LOCAL_AUDIO_PLAYERS) {
            if (pm.getLaunchIntentForPackage(pkg) != null && !out.containsKey(pkg)) {
                out[pkg] = PlayerEntry(label, pkg)
            }
        }

        // 2. Any other installed app advertising CATEGORY_APP_MUSIC (excluding DynamoScrobble itself)
        val musicIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MUSIC)
        val resolved = runCatching {
            pm.queryIntentActivities(musicIntent, PackageManager.MATCH_DEFAULT_ONLY)
        }.getOrDefault(emptyList())
        for (ri in resolved) {
            val pkg = ri.activityInfo?.packageName ?: continue
            if (pkg == packageName || out.containsKey(pkg)) continue
            val label = runCatching { ri.loadLabel(pm).toString() }.getOrDefault(pkg)
            out[pkg] = PlayerEntry(label, pkg)
        }
        return out.values.toList()
    }

    private fun openSystemMusicChooser() {
        val base = Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_MUSIC).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val chooser = Intent.createChooser(base, "Choose a music player").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { startActivity(chooser) }.onFailure {
            Toast.makeText(this, "No music player found on this device", Toast.LENGTH_SHORT).show()
        }
        finish()
    }
}
