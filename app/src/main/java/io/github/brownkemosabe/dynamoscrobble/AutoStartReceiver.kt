package io.github.brownkemosabe.dynamoscrobble

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.preference.PreferenceManager

class AutoStartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            PulseWakeReceiver.schedulePulse(context, prefs.getBoolean("battery_safe_pulse", true))
            BackgroundJobs.ensureScheduled(context)
            // After an update, check the history against ListenBrainz straight away (new matching rules take effect).
            if (action == Intent.ACTION_MY_PACKAGE_REPLACED) BackgroundJobs.scheduleLbSyncNow(context, delayMs = 30_000L)
        }
    }
}
