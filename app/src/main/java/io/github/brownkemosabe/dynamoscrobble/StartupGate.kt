package io.github.brownkemosabe.dynamoscrobble

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.preference.PreferenceManager

/** Outcome of one startup step. */
enum class BootPhase { NOT_NEEDED, SUCCEEDED, FAILED }

/**
 * Pure startup decision, unit-tested without Android.
 *
 * Fail closed: the gate opens only when neither the journal recovery nor the legacy token migration failed. A step
 * that had nothing to do is fine; a step that failed stops everything.
 */
object StartupDecision {
    fun gateReady(recovery: BootPhase, legacyMigration: BootPhase): Boolean =
        recovery != BootPhase.FAILED && legacyMigration != BootPhase.FAILED

    fun recoveryRequired(recovery: BootPhase, legacyMigration: BootPhase): Boolean =
        recovery == BootPhase.FAILED || legacyMigration == BootPhase.FAILED
}

/**
 * Startup gate. One process-wide answer to "may anything read a credential yet?".
 *
 * Set only after `DynamoScrobbleApplication.onCreate` has finished the journal recovery and moved any legacy
 * plaintext token into SecurePrefs. While it is false, SecurePrefs returns nothing and scrobbling must not start.
 */
object StartupGate {
    @Volatile
    var isReady: Boolean = false
        private set

    /** Generic state for the UI: a recovery screen is needed. Never carries a value, an identity or a reason detail. */
    @Volatile
    var recoveryRequired: Boolean = false
        private set

    private val bootLock = Any()

    /**
     * Runs (or retries) the startup steps and returns whether the gate is open. Idempotent and safe to call from an
     * Activity if the first attempt failed. No credential is read before the journal recovery has finished.
     */
    fun ensureReady(context: Context): Boolean {
        if (isReady) return true
        synchronized(bootLock) {
            if (isReady) return true
            val appContext = context.applicationContext
            SecurePrefs.blockReads(true)
            val recovery = runRecovery(appContext)
            // Never touch the legacy token until a surviving journal has been dealt with.
            val migration = if (recovery == BootPhase.FAILED) BootPhase.FAILED else LegacyTokenMigration.run(appContext)
            val ready = StartupDecision.gateReady(recovery, migration)
            recoveryRequired = StartupDecision.recoveryRequired(recovery, migration)
            if (ready) {
                // Open reads first; only then is isReady visible, so nobody sees ready and gets "".
                SecurePrefs.blockReads(false)
                isReady = true
                clearRecoveryNotice(appContext)
                // Non-fatal data migration: the old preference is kept unless the SQLite copy verifies.
                SourceCache.migrateDiscoverCache(appContext)
            } else {
                isReady = false
                showRecoveryNotice(appContext)
            }
            return ready
        }
    }

    /** True only once startup finished successfully; callers must refuse to use credentials when it is false. */
    fun requireReady(): Boolean = isReady

    /**
     * Cheap pre-check (no crypto): is there a journal or legacy token that needs the slower secure path?
     * Lets the Application keep the main thread free while the gate finishes on a worker.
     */
    fun needsWork(context: Context): Boolean {
        if (SettingsBackupManager.hasPendingJournal(context)) return true
        val prefs = PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
        return LegacyTokenMigration.LEGACY_KEYS.any { !prefs.getString(it, null).isNullOrBlank() }
    }

    private fun runRecovery(context: Context): BootPhase = try {
        when (SettingsBackupManager.recoverPendingRestore(context)) {
            RecoveryResult.NothingToDo -> BootPhase.NOT_NEEDED
            RecoveryResult.RolledBack -> BootPhase.SUCCEEDED
            RecoveryResult.Committed -> BootPhase.SUCCEEDED
            is RecoveryResult.Failed -> BootPhase.FAILED
        }
    } catch (t: Throwable) {
        BootPhase.FAILED
    }

    // Generic text only. No token, no username, no file name, no exception message.
    private fun showRecoveryNotice(context: Context) {
        try {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Startup", NotificationManager.IMPORTANCE_DEFAULT)
            )
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_music_note)
                .setContentTitle("DynamoScrobble")
                .setContentText("Open the app to finish securing your settings.")
                .setOngoing(true)
                .build()
            manager.notify(NOTICE_ID, notification)
        } catch (t: Throwable) {
            // Notification permission may be denied; the UI state carries the same message.
            Log.i("StartupGate", "recovery notice not shown")
        }
    }

    private fun clearRecoveryNotice(context: Context) {
        try {
            context.getSystemService(NotificationManager::class.java)?.cancel(NOTICE_ID)
        } catch (t: Throwable) {
            Unit
        }
    }

    private const val CHANNEL_ID = "startup_recovery"
    private const val NOTICE_ID = 4331
}

/**
 * Moves the legacy plaintext token out of the default preferences and into SecurePrefs.
 *
 * The plaintext key is removed only after the encrypted write succeeded (commit, not apply). If either half fails the
 * plaintext is left where it was and the gate stays closed: losing a token silently is worse than asking the user.
 */
object LegacyTokenMigration {
    /** Legacy plaintext locations in the default preferences. */
    val LEGACY_KEYS: List<String> = listOf("token", "lb_token")

    const val SECURE_KEY = "lb_token"

    enum class Action { NOTHING, REMOVE_PLAINTEXT_ONLY, MIGRATE_THEN_REMOVE }

    /**
     * Pure decision. When SecurePrefs already holds a token it is kept (it is the newer store) and only the plaintext
     * copy is removed; otherwise the plaintext value is migrated first.
     */
    fun decide(legacy: String?, secureAlreadySet: Boolean): Action = when {
        legacy.isNullOrBlank() -> Action.NOTHING
        secureAlreadySet -> Action.REMOVE_PLAINTEXT_ONLY
        else -> Action.MIGRATE_THEN_REMOVE
    }

    fun run(context: Context): BootPhase {
        val appContext = context.applicationContext
        val prefs = PreferenceManager.getDefaultSharedPreferences(appContext)
        var result = BootPhase.NOT_NEEDED
        for (key in LEGACY_KEYS) {
            val legacy = prefs.getString(key, null) ?: continue
            if (legacy.isBlank()) {
                if (!prefs.edit().remove(key).commit()) result = BootPhase.FAILED
                continue
            }
            val secureSet = SecurePrefs.withReads { SecurePrefs.getSecret(appContext, SECURE_KEY) }.isNotBlank()
            val action = decide(legacy, secureSet)
            val written = when (action) {
                Action.MIGRATE_THEN_REMOVE -> SecurePrefs.putSecretSync(appContext, SECURE_KEY, legacy)
                Action.REMOVE_PLAINTEXT_ONLY -> true
                Action.NOTHING -> true
            }
            if (!written) {
                result = BootPhase.FAILED
                continue
            }
            if (!prefs.edit().remove(key).commit()) {
                result = BootPhase.FAILED
                continue
            }
            if (result != BootPhase.FAILED) result = BootPhase.SUCCEEDED
        }
        return result
    }
}
