package io.github.brownkemosabe.dynamoscrobble

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.preference.PreferenceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Work that must happen even when the app is not open, on Android's own job scheduler (no extra library):
 * - LB_SYNC (every 6 h, and one-off chunks while a reconcile is running): sends plays that still wait for ListenBrainz, pulls new ListenBrainz listens, re-reads the
 *   last 30 days, and walks the whole history when ListenBrainz holds listens the phone lacks (see [LbReconcilePolicy]).
 * - OTA_CHECK (once a day): checks GitHub Releases and posts one notification per new version.
 * Both need a network and survive reboots.
 */
class BackgroundJobs : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = ConcurrentHashMap<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        val job = when (params.jobId) {
            JOB_LB_SYNC, JOB_LB_SYNC_NOW -> scope.launch {
                val more = runCatching { runLbSync(applicationContext) }.getOrDefault(false)
                // "more to do" uses the system's own reschedule with backoff; rescheduling the running id would stop it.
                jobFinished(params, more)
            }
            JOB_OTA_CHECK -> scope.launch {
                runCatching { runOtaCheck(applicationContext) }
                jobFinished(params, false)
            }
            else -> return false
        }
        running[params.jobId] = job
        job.invokeOnCompletion { running.remove(params.jobId) }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running.remove(params.jobId)?.cancel()
        // The reconcile cursor is saved after every page, so a stopped run resumes where it was.
        return params.jobId != JOB_OTA_CHECK
    }

    companion object {
        const val JOB_LB_SYNC = 4101
        const val JOB_LB_SYNC_NOW = 4102
        const val JOB_OTA_CHECK = 4201
        const val CHANNEL_UPDATES = "app_updates"
        const val EXTRA_SHOW_UPDATE = "show_update"
        const val KEY_OTA_NOTIFIED_TAG = "ota_notified_tag"
        const val KEY_OTA_DAILY = "ota_daily_check"
        private const val NOTIF_UPDATE = 7301

        /** Android stops a job after about 10 minutes; stay well inside it. */
        private const val JOB_BUDGET_MS = 8L * 60_000L

        private fun scheduler(ctx: Context) = ctx.getSystemService(JobScheduler::class.java)

        private fun component(ctx: Context) = ComponentName(ctx, BackgroundJobs::class.java)

        /** Idempotent: an existing periodic job keeps its timer. One left by an older build under another class name is replaced. */
        fun ensureScheduled(ctx: Context) {
            val js = scheduler(ctx) ?: return
            if (js.getPendingJob(JOB_LB_SYNC)?.service != component(ctx)) {
                js.schedule(
                    JobInfo.Builder(JOB_LB_SYNC, component(ctx))
                        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                        .setPeriodic(6L * 3_600_000L, 60L * 60_000L)
                        .setPersisted(true)
                        .build(),
                )
                // A periodic job's first run can be hours away; the schedule was missing (fresh install, force stop),
                // so check the history against ListenBrainz now as well.
                scheduleLbSyncNow(ctx, delayMs = 20_000L)
            }
            val otaOn = PreferenceManager.getDefaultSharedPreferences(ctx).getBoolean(KEY_OTA_DAILY, true)
            if (!otaOn) {
                js.cancel(JOB_OTA_CHECK)
            } else if (js.getPendingJob(JOB_OTA_CHECK)?.service != component(ctx)) {
                js.schedule(
                    JobInfo.Builder(JOB_OTA_CHECK, component(ctx))
                        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                        .setPeriodic(24L * 3_600_000L, 4L * 3_600_000L)
                        .setPersisted(true)
                        .build(),
                )
            }
        }

        /** Runs (or continues) a ListenBrainz sync soon, in the background, so it finishes even if the app is closed. */
        fun scheduleLbSyncNow(ctx: Context, delayMs: Long = 0L) {
            val js = scheduler(ctx) ?: return
            js.schedule(
                JobInfo.Builder(JOB_LB_SYNC_NOW, component(ctx))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setMinimumLatency(delayMs)
                    .setPersisted(true)
                    .build(),
            )
        }

        /** True when a reconcile is still under way and another chunk should run. */
        suspend fun runLbSync(ctx: Context): Boolean {
            val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
            runCatching { sendWaitingPlays(ctx) }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            // Needs no account: genres for the artists in the history that have none yet.
            if (StartupGate.requireReady() && ctx.getSystemService(android.os.PowerManager::class.java)?.isPowerSaveMode != true) runCatching { GenreFiller(ctx, DynamoDbHelper.get(ctx)).run(maxRequests = 20) }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            val user = prefs.getString("verified_username", "").orEmpty().trim()
            if (user.isBlank()) return false
            if (!StartupGate.requireReady()) return false
            val token = SecurePrefs.getSecret(ctx, "lb_token").trim()
            val db = DynamoDbHelper.get(ctx)
            val sync = HistorySyncManager(ctx, db)
            val deadline = System.currentTimeMillis() + JOB_BUDGET_MS
            val inc = sync.syncListenBrainz(user, token, maxPages = 10, fullBackfill = false)
            val win = sync.syncRecentWindow(user, token)
            val rec = sync.reconcileStep(user, token, maxPages = 400, deadlineMs = deadline)
            val added = inc.inserted + win.inserted + rec.inserted
            if (added > 0) ServiceStatusStore.log("Background sync: +$added listens from ListenBrainz")
            if (rec.message.isNotBlank() && (rec.inserted > 0 || !rec.done)) ServiceStatusStore.log(rec.message)
            prefs.edit().putLong("last_bg_lb_sync_ms", System.currentTimeMillis()).apply()
            return !rec.done
        }

        /** Plays made without a connection leave with this job, even when no music is played again. */
        private suspend fun sendWaitingPlays(ctx: Context) {
            if (!PreferenceManager.getDefaultSharedPreferences(ctx).getBoolean("enable_listenbrainz", true)) return
            if (!StartupGate.requireReady()) return
            val token = SecurePrefs.getSecret(ctx, "lb_token").trim()
            if (token.isBlank()) return
            val db = DynamoDbHelper.get(ctx)
            val client = ListenBrainzClient(java.io.File(ctx.filesDir, "scrobble_queue"), onTimeCorrected = db::correctPlayTime)
            if (!client.hasWaiting()) return
            val sent = client.flushQueue(token)
            if (sent > 0) ServiceStatusStore.log("Background sync: sent $sent waiting plays to ListenBrainz")
            ServiceStatusStore.update { it.copy(queuedCount = client.queuedCount() + db.pendingCount("LASTFM")) }
        }

        fun runOtaCheck(ctx: Context) {
            val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
            if (!prefs.getBoolean(KEY_OTA_DAILY, true)) return
            val rel = GitHubOtaUpdater.fetchLatestRelease().getOrNull() ?: return
            prefs.edit().putLong("last_ota_check_ms", System.currentTimeMillis()).apply()
            val current = GitHubOtaUpdater.currentVersionName(ctx)
            if (!OtaNotifyPolicy.shouldNotify(rel.tagName, current, prefs.getString(KEY_OTA_NOTIFIED_TAG, "").orEmpty())) return
            if (!NotificationManagerCompat.from(ctx).areNotificationsEnabled()) return
            if (android.os.Build.VERSION.SDK_INT >= 33 &&
                androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.POST_NOTIFICATIONS) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
            ) return
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL_UPDATES, "App updates", NotificationManager.IMPORTANCE_DEFAULT))
            val open = PendingIntent.getActivity(
                ctx, NOTIF_UPDATE,
                Intent(ctx, SettingsActivity::class.java).putExtra(EXTRA_SHOW_UPDATE, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val n = NotificationCompat.Builder(ctx, CHANNEL_UPDATES)
                .setSmallIcon(R.drawable.ic_dynamo_glyph)
                .setContentTitle("DynamoScrobble ${rel.tagName} is available")
                .setContentText("Tap to see what is new and install it.")
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            runCatching { NotificationManagerCompat.from(ctx).notify(NOTIF_UPDATE, n) }
                .onSuccess { prefs.edit().putString(KEY_OTA_NOTIFIED_TAG, rel.tagName).apply() }
        }
    }
}

/** One notification per new version: never for the installed or an older one, never twice for the same tag. */
object OtaNotifyPolicy {
    fun shouldNotify(remoteTag: String, installed: String, alreadyNotifiedTag: String): Boolean =
        remoteTag.isNotBlank() && GitHubOtaUpdater.isNewerVersion(remoteTag, installed) &&
            !remoteTag.equals(alreadyNotifiedTag, ignoreCase = true)
}
