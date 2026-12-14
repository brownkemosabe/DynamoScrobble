package com.example.listenbrainzpoweramp

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.widget.TextView
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager
import kotlinx.coroutines.launch

class SettingsActivity : AppCompatActivity() {

    private lateinit var permissionLauncher: ActivityResultLauncher<Array<String>>
    private lateinit var statusTextView: TextView
    private lateinit var logTextView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.settings_activity)

        val root = findViewById<android.view.View>(R.id.root_container)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        statusTextView = findViewById(R.id.status_summary)
        logTextView = findViewById(R.id.recent_logs)

        if (savedInstanceState == null) {
            supportFragmentManager
                .beginTransaction()
                .replace(R.id.settings, SettingsFragment())
                .commit()
        }

        permissionLauncher =
            registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
                startScrobblerServiceIfNeeded()
            }

        requestNeededPermissions()
        startScrobblerServiceIfNeeded()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                ServiceStatusStore.state.collect { s ->
                    statusTextView.text = buildString {
                        appendLine("Service: ${if (s.serviceRunning) "Running" else "Silent / Off"} | ${s.autoSleepMode}")
                        appendLine("Playback: ${s.playbackState} | ListenBrainz: ${s.tokenStatus}")
                        appendLine("Now Playing: ${s.currentTrackSummary}")
                        appendLine("Tags/MBIDs: ${s.currentMbidSummary}")
                        appendLine("Last Scrobble: ${s.lastScrobbleSummary}")
                        append("Offline Queue: ${s.queuedCount}")
                    }
                    logTextView.text = if (s.recentLogs.isEmpty()) {
                        "Idle. Will auto-wake as soon as Poweramp plays."
                    } else {
                        s.recentLogs.take(15).joinToString("\n")
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val autoWakeEnabled = PowerampNotificationListener.isEnabled(this)
        ServiceStatusStore.update {
            it.copy(
                autoSleepMode = if (autoWakeEnabled) {
                    "Auto-sleep ON (stops when Poweramp pauses)"
                } else {
                    "Always-on (enable Auto-Wake below)"
                }
            )
        }
    }

    private fun requestNeededPermissions() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.READ_MEDIA_AUDIO)
            }
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }

        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun startScrobblerServiceIfNeeded() {
        val autoWakeEnabled = PowerampNotificationListener.isEnabled(this)
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        // If auto-sleep is enabled and music isn't playing, still start briefly on Settings open
        // so user can validate token and flush queue; it auto-sleeps after 15s if idle.
        if (!autoWakeEnabled || am.isMusicActive || !ForegroundService.isRunningNow) {
            val serviceIntent = Intent(applicationContext, ForegroundService::class.java)
            runCatching {
                ContextCompat.startForegroundService(applicationContext, serviceIntent)
            }
        }
    }

    class SettingsFragment : PreferenceFragmentCompat() {
        private lateinit var documentTreeOpener: ActivityResultLauncher<Uri?>

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            setPreferencesFromResource(R.xml.root_preferences, rootKey)

            documentTreeOpener =
                registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
                    uri?.let { root ->
                        runCatching {
                            requireContext().contentResolver.takePersistableUriPermission(
                                root, Intent.FLAG_GRANT_READ_URI_PERMISSION
                            )
                            Log.v("SettingsFragment", "Granted tree URI: $root")
                            ServiceStatusStore.log("Granted music folder: $root")
                        }.onFailure {
                            ServiceStatusStore.log("Folder permission could not persist: ${it.message}")
                        }
                    }
                }

            findPreference<Preference>("dirperm")?.setOnPreferenceClickListener {
                runCatching { documentTreeOpener.launch(null) }
                true
            }

            findPreference<Preference>("verify_flush")?.setOnPreferenceClickListener {
                val intent = Intent(requireContext(), ForegroundService::class.java).apply {
                    action = ForegroundService.ACTION_FLUSH_AND_VALIDATE
                }
                runCatching { ContextCompat.startForegroundService(requireContext(), intent) }
                true
            }

            findPreference<Preference>("auto_wake")?.setOnPreferenceClickListener {
                runCatching {
                    startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                }
                true
            }

            findPreference<Preference>("battery_opt")?.setOnPreferenceClickListener {
                val pm = requireContext().getSystemService(POWER_SERVICE) as PowerManager
                if (pm.isIgnoringBatteryOptimizations(requireContext().packageName)) {
                    AlertDialog.Builder(requireContext())
                        .setTitle("Battery Optimization")
                        .setMessage("Battery optimization is already disabled for ListenBrainz PowerAmp.")
                        .setPositiveButton("OK", null)
                        .show()
                } else {
                    runCatching {
                        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                            data = Uri.parse("package:${requireContext().packageName}")
                        }
                        startActivity(intent)
                    }
                }
                true
            }

            val prefs = PreferenceManager.getDefaultSharedPreferences(requireContext())
            findPreference<Preference>("token")?.summaryProvider =
                Preference.SummaryProvider<androidx.preference.EditTextPreference> { pref ->
                    val v = pref.text.orEmpty().trim()
                    if (v.isEmpty()) "Tap to enter your ListenBrainz User Token" else "Token set (${v.take(6)}...)"
                }
            if (prefs.getString("token", "").isNullOrBlank()) {
                ServiceStatusStore.update { it.copy(tokenStatus = "Enter your ListenBrainz User Token below") }
            }
        }

        override fun onResume() {
            super.onResume()
            val enabled = PowerampNotificationListener.isEnabled(requireContext())
            findPreference<Preference>("auto_wake")?.summary = if (enabled) {
                "Enabled - service sleeps automatically when Poweramp stops and wakes when it plays"
            } else {
                "Tap to grant Notification Access (Poweramp only) for automatic sleep/wake"
            }
        }
    }
}
