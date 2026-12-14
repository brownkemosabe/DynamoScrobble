# listenbrainz-poweramp (v2.1.0)

Android scrobbler for **ListenBrainz** built as a clean, pure-Kotlin rewrite and fork of `StratusFearMe21/listenbrainz-poweramp`, updated for Android 14-17 (API 35+).

## What It Supports
- **Poweramp** (`com.maxmpz.audioplayer`): Reads local audio file tags directly (ID3v2.2/2.3/2.4, MP4/M4A, FLAC, Ogg/Opus) including MusicBrainz IDs (`recording_mbid`, `release_mbid`, `artist_mbids`), with SAF fallback and broadcast-bundle fallback.
- **YouTube Music** (`com.google.android.apps.youtube.music`, `app.morphe.android.apps.youtube.music`, `app.revanced.android.apps.youtube.music`): Scrobbles via `MediaSession` while ignoring regular YouTube and video players.
- **TuneIn Radio** (`radiotime.player`, `tunein.player`): Parses live-stream `"Artist - Title"` metadata, skips station/buffering bumpers, and scrobbles identified songs after 30s of continuous play.
- **Auto-Sleep / Auto-Wake:** When Notification Access is enabled, `PowerampNotificationListener` wakes `ForegroundService` only when an enabled player starts playing and shuts the service down completely 15s after playback pauses or stops.
- **Reliable Scrobbling:** Accurate pause/resume playback accumulation, `AlarmManager` + short `WakeLock` Doze resilience, `validate-token` diagnostics, and an atomic offline queue that flushes in `import` batches once back online.

## Building
Requires JDK 17 and Android SDK (API 35). No Rust/NDK toolchain is required.

```sh
./gradlew testDebugUnitTest assembleDebug
```

Install the resulting APK from `app/build/outputs/apk/debug/app-debug.apk`.
