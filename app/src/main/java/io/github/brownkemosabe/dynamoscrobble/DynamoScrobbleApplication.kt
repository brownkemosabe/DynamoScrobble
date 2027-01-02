package io.github.brownkemosabe.dynamoscrobble

import android.app.Application

/**
 * The only owner of startup recovery and of the legacy token migration.
 *
 * Order matters and is deliberate:
 * 1. a surviving restore journal is verified and rolled back (or the gate fails closed);
 * 2. only then is any legacy plaintext token moved into SecurePrefs;
 * 3. only when both succeeded is the gate opened.
 *
 * No credential is read before step 1 finishes, and nothing logs a value.
 */
class DynamoScrobbleApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        LocalPlayers.load(this)
        Thread({ runCatching { LocalPlayers.findRenamed(this) } }, "renamed-players").apply { priority = Thread.MIN_PRIORITY }.start()
        if (StartupGate.needsWork(this)) {
            // Block reads immediately, then finish the Keystore/disk work off the main thread.
            SecurePrefs.blockReads(true)
            Thread({ StartupGate.ensureReady(this) }, "startup-gate").start()
        } else {
            StartupGate.ensureReady(this)
        }
        // Does not read credentials; keeps the analytics cache wiring ready for the Settings card.
        ListenBrainzStats.init(this)
    }
}
