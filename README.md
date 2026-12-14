# ListenBrainz Scrobbler for Poweramp (+ YouTube Music & TuneIn Radio)

A lightweight, pure-Kotlin Android scrobbler for **ListenBrainz** (rewritten from `StratusFearMe21/listenbrainz-poweramp` for Android 11–17 / API 30–35+).

It reads rich file tags and MusicBrainz IDs directly from your local music files, ignores video/non-music apps (including regular YouTube and MX Player), and automatically goes silent/off when playback stops.

---

## Key Features
- **Poweramp (`com.maxmpz.audioplayer`):** Reads ID3v2 (v2.2/v2.3/v2.4), MP4/M4A, FLAC, and Ogg/Opus tags directly from storage - including `recording_mbid`, `release_mbid`, and `artist_mbids` - with SAF folder fallback and broadcast fallback.
- **YouTube Music (`com.google.android.apps.youtube.music`, `app.morphe.android.apps.youtube.music`, `app.revanced.android.apps.youtube.music`):** Scrobbles via `MediaSession` and cleans `- Topic` artist suffixes. Regular YouTube and video apps are ignored.
- **TuneIn Radio (`radiotime.player`, `tunein.player`):** Splits `"Artist - Title"` stream metadata, filters out station bumpers and buffering states, and scrobbles identified songs after 30 seconds of continuous playback.
- **Auto-Sleep / Auto-Wake:** When Notification Access is enabled, the service shuts down (`stopSelf`, zero persistent notification) 15 seconds after all supported players pause or stop, and wakes automatically as soon as playback starts again.
- **Offline Queue & Diagnostics:** Queues listens atomically on disk when offline and flushes them in `import` batches once connected. Includes a live status card, token verification, and recent event log inside Settings.

---

## Quick Install (APK)
1. Download the universal (`no-dpi`) APK from either:
   - [`releases/ListenBrainzPowerAmp-v2.1.0-nodpi-universal.apk`](releases/ListenBrainzPowerAmp-v2.1.0-nodpi-universal.apk), or
   - the **Releases** page (`v2.1.0`).
2. Open the `.apk` on your Android phone (Android 11 or newer) and allow **Install unknown apps** if prompted.

---

## 60-Second Setup
1. **Enter your ListenBrainz token:**
   - Copy your User Token from [listenbrainz.org/settings](https://listenbrainz.org/settings/).
   - Open **ListenBrainz PowerAmp**, tap **ListenBrainz Token**, paste it, and tap **Verify Token & Flush Offline Queue**. The Live Status card should show `Connected as <your-username>`.
2. **Grant storage & notification permissions:**
   - Allow **Music and audio** access (so Poweramp can read embedded MBIDs directly from files) and **Notifications**.
3. **Enable Auto-Sleep & Player Listeners:**
   - Tap **Auto-sleep & Player Listeners (Notification Access)** and toggle **ListenBrainz PowerAmp** ON.
   - This lets the app auto-sleep when idle and enables YouTube Music and TuneIn Radio scrobbling.
4. **Disable Battery Optimization:**
   - Tap **Battery optimization** and set it to **Unrestricted** so Android does not kill active scrobble timers when the screen is off.
5. **Choose your players & keep skip filters OFF:**
   - Toggle **Poweramp**, **YouTube Music**, and **TuneIn Radio** under **Enabled Players**.
   - Leave **Strict Poweramp Skip Filters** OFF unless you specifically want to skip scrobbling local tracks that do not have MusicBrainz IDs (MBIDs are always sent automatically whenever present).

---

## When Tracks Are Scrobbled
- **Standard tracks (> 40s):** Scrobbled after **half the track duration** or **4 minutes**, whichever comes first.
- **Short tracks (10s–40s):** Scrobbled 1 second before the end.
- **Live radio streams (TuneIn):** Scrobbled after **30 seconds** of continuous playback on an identified song.
- **Now Playing:** Sent as soon as playback begins.

---

## Building from Source
Requires **JDK 17** and **Android SDK (API 35)**. No Rust or NDK toolchain is needed.

```sh
./gradlew testDebugUnitTest assembleDebug
```

The built APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

---

## Credits & License (GPL-3.0)
- **Original work:** Created by **Isaac Mills** ([`StratusFearMe21/listenbrainz-poweramp`](https://github.com/StratusFearMe21/listenbrainz-poweramp), 2023–2025).
- **Modifications (2026-12-14, `brownkemosabe`):** Rewritten in pure Kotlin for Android 11–17 (`targetSdk 35`) with fixed SAF path resolution, ID3v2/MP4/FLAC/Ogg tag & MBID parsing, non-blocking ListenBrainz client & offline queue, Doze-resilient scrobble timing, auto-sleep/auto-wake via `NotificationListenerService`, and YouTube Music + TuneIn Radio support. See [`NOTICE`](NOTICE) for the full change summary.
- **License:** Licensed under the **GNU General Public License v3.0 (GPL-3.0)** - see [`LICENSE`](LICENSE). In accordance with GPL-3.0, if you share the compiled `.apk` externally, include a copy of `LICENSE` and make the corresponding source code available under GPL-3.0.

