package com.example.listenbrainzpoweramp

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

class AutoStartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            try {
                val serviceIntent = Intent(context, ForegroundService::class.java)
                context.startForegroundService(serviceIntent)
            } catch (e: Exception) {
                // Android 15+ restricts certain FGS starts directly from BOOT_COMPLETED
                Log.w("AutoStartReceiver", "Could not auto-start FGS on $action: ${e.message}")
            }
        }
    }
}
