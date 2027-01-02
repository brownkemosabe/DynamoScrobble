package io.github.brownkemosabe.dynamoscrobble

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
    val playbackState: String = "Waiting for music",
    val currentTrackSummary: String = "None",
    val currentAlbum: String = "",
    val currentMbidSummary: String = "-",
    val lastScrobbleSummary: String = "None yet",
    val queuedCount: Int = 0,
    val recentLogs: List<String> = emptyList(),
    /** Android has connected the notification listener, so players can be seen. */
    val listenerConnected: Boolean = false,
    /** The app was open for [ListenerLink.WAIT_MS] and the listener still had not connected. */
    val listenerWaitedOut: Boolean = false,
)

/** Access can be granted while Android has not connected the listener, and then nothing is detected. */
internal object ListenerLink {
    const val WAIT_MS = 10_000L

    fun connected() = ServiceStatusStore.update { it.copy(listenerConnected = true, listenerWaitedOut = false) }

    fun disconnected() {
        if (ServiceStatusStore.state.value.listenerConnected) ServiceStatusStore.log("Android disconnected player detection")
        ServiceStatusStore.update { it.copy(listenerConnected = false) }
    }

    /** The wait is over. A listener that connected in the last moment wins. */
    fun waitedOut() = ServiceStatusStore.update { it.copy(listenerWaitedOut = !it.listenerConnected) }

    /** Say so only when access is granted: without it, setup already asks for it. */
    fun missing(s: AppStatusSnapshot, accessGranted: Boolean): Boolean = accessGranted && !s.listenerConnected && s.listenerWaitedOut
}

/** ListenBrainz is asked about the token once a day, not at every start of the service. */
internal object TokenCheck {
    const val EVERY_MS = 86_400_000L

    /** Tells one token from another without keeping a second copy of the secret. */
    fun tag(token: String): Int = token.trim().hashCode()

    fun accepted(status: String): Boolean = status.startsWith("Connected as ", ignoreCase = true)

    fun due(token: String, savedTag: Int, savedStatus: String, savedAtMs: Long, nowMs: Long): Boolean =
        savedTag != tag(token) || !accepted(savedStatus) || nowMs - savedAtMs !in 0L until EVERY_MS
}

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
        Log.i("DynamoService", message)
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
