package com.example.listenbrainzpoweramp

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

data class AppStatusSnapshot(
    val serviceRunning: Boolean = false,
    val autoSleepMode: String = "Checking...",
    val tokenStatus: String = "Not checked",
    val playbackState: String = "Waiting for Poweramp",
    val currentTrackSummary: String = "None",
    val currentAlbum: String = "",
    val currentMbidSummary: String = "-",
    val lastScrobbleSummary: String = "None yet",
    val queuedCount: Int = 0,
    val recentLogs: List<String> = emptyList(),
)

object ServiceStatusStore {
    private val _state = MutableStateFlow(AppStatusSnapshot())
    val state: StateFlow<AppStatusSnapshot> = _state.asStateFlow()

    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val fileWriter = Executors.newSingleThreadExecutor()
    @Volatile
    private var logFile: File? = null

    fun attachLogFile(file: File) {
        logFile = file
        // Load previous recent logs if process restarted cleanly after auto-sleep
        fileWriter.execute {
            val prev = runCatching {
                if (file.exists()) file.readLines().filter { it.isNotBlank() }.take(50) else emptyList()
            }.getOrDefault(emptyList())
            if (prev.isNotEmpty()) {
                _state.update { cur ->
                    if (cur.recentLogs.isEmpty()) cur.copy(recentLogs = prev) else cur
                }
            }
        }
    }

    fun update(transform: (AppStatusSnapshot) -> AppStatusSnapshot) {
        _state.update(transform)
    }

    fun log(message: String) {
        Log.i("LBPowerampService", message)
        // Internal validation chatter stays in logcat only; users see plain-language activity.
        if (message.startsWith("[QA-") || message.startsWith("[QA ")) return
        val stamp = synchronized(timeFmt) { timeFmt.format(Date()) }
        val line = "[$stamp] $message"
        var snapshotLogs: List<String> = emptyList()
        _state.update { cur ->
            val nextLogs = (listOf(line) + cur.recentLogs).take(50)
            snapshotLogs = nextLogs
            cur.copy(recentLogs = nextLogs)
        }
        val target = logFile
        if (target != null) {
            val text = snapshotLogs.joinToString("\n")
            fileWriter.execute {
                runCatching { target.writeText(text) }
            }
        }
    }
}
