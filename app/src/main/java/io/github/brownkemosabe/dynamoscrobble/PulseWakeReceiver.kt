package io.github.brownkemosabe.dynamoscrobble

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.preference.PreferenceManager

/**
 * Battery-safe pulse check: uses non-wakeup ELAPSED_REALTIME inexact alarm (~15 min)
 * so it never wakes a sleeping phone, and only starts ForegroundService if music is
 * actively playing right then. The service returns to sleep 15s after playback pauses.
 */
class PulseWakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        if (!prefs.getBoolean("battery_safe_pulse", true)) return
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (am.isMusicActive && !ForegroundService.isRunningNow) {
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, ForegroundService::class.java),
                )
            }.onSuccess {
                ServiceStatusStore.log("Music detected - tracking resumed")
            }.onFailure {
                // Android 12+ can refuse background starts; surface it instead of failing silently.
                ServiceStatusStore.log("Android blocked a background restart (${it.javaClass.simpleName}). Open the app once to resume tracking.")
            }
        }
    }

    companion object {
        private const val REQ_CODE = 2002

        fun schedulePulse(context: Context, enabled: Boolean) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = PendingIntent.getBroadcast(
                context,
                REQ_CODE,
                Intent(context, PulseWakeReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            if (!enabled) {
                am.cancel(pi)
                return
            }
            am.setInexactRepeating(
                AlarmManager.ELAPSED_REALTIME, // Non-wakeup: zero Doze/deep-sleep drain
                SystemClock.elapsedRealtime() + AlarmManager.INTERVAL_FIFTEEN_MINUTES,
                AlarmManager.INTERVAL_FIFTEEN_MINUTES,
                pi,
            )
        }
    }
}
