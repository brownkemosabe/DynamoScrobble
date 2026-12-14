# ListenBrainz Scrobbler for Poweramp (+ YouTube Music & TuneIn Radio)

A lightweight, pure-Kotlin Android scrobbler for **ListenBrainz** (rewritten from `StratusFearMe21/listenbrainz-poweramp` for Android 11–17 / API 30–35+).

It reads rich file tags and MusicBrainz IDs directly from your local music files, ignores video/non-music apps (including regular YouTube and MX Player), and automatically goes silent/off when playback stops.

---

## Key Features
- **Poweramp (`com.maxmpz.audioplayer`):** Reads ID3v2 (v2.2/v2.3/v2.4), MP4/M4A, FLAC, and Ogg/Opus tags directly from storage - including `recording_mbid`, `release_mbid`, and `artist_mbids` - with SAF folder fallback and broadcast fallback.
- **YouTube Music (`com.google.android.apps.youtube.music`, `app.morphe.android.apps.youtube.music`, `app.revanced.android.apps.youtube.music`):** Scrobbles via `MediaSession` and cleans `- Topic` artist suffixes. Regular YouTube and video apps are ignored.
- **TuneIn Radio (`radiotime.player`, `tunein.player`):** Splits `"Artist - Title"` stream metadata, filters out station bumpers and buffering states, and scrobbles identified songs after 30 seconds of continuous playback.
- **Auto-Sleep / Auto-Wake:** When Notification Access is enabled, the service shuts down (`stopSelf`, zero persistent notification) 15 seconds after all supported players pause or stop, and wakes automatically as soon as playback starts again.
- **Offline Queue & Clean Material 3 UI:** Queues listens atomically on disk when offline and flushes them in `import` batches once connected. Includes a clean Now Playing / account status card, a guided 3-step **Quick Setup** checklist, an in-app **How to Use** guide, one-tap link to [listenbrainz.org/settings](https://listenbrainz.org/settings/), and an on-demand **Activity Log** sheet.

---

## Quick Install (APK)
1. Download the universal (`no-dpi`) APK (`v2.2.0`) from either:
   - [`releases/ListenBrainzPowerAmp-v2.2.0-nodpi-universal.apk`](releases/ListenBrainzPowerAmp-v2.2.0-nodpi-universal.apk), or
   - the **Releases** page (`v2.2.0`).
2. Open the `.apk` on your Android phone (Android 11 or newer) and allow **Install unknown apps** if prompted.

---

## 60-Second Setup
1. **Connect ListenBrainz:**
   - Open **ListenBrainz PowerAmp** and tap **Connect** (or **ListenBrainz account token**).
   - Tap **Open listenbrainz.org/settings**, log in, copy your User Token, paste it, and tap **Save & Verify**.
2. **Grant Auto-Wake & Player Access:**
   - Tap **Enable** in Quick Setup (or **Auto-sleep & player listeners**) and toggle **ListenBrainz PowerAmp** ON.
   - This lets the app sleep automatically when idle and enables YouTube Music and TuneIn Radio scrobbling.
3. **Allow Audio & Battery Permissions:**
   - Allow **Music and audio** + **Notifications** and set **Background battery usage** to **Unrestricted** so Android does not pause scrobbling mid-track.
4. **Choose your players & keep advanced filters OFF:**
   - Toggle **Poweramp**, **YouTube Music**, and **TuneIn Radio** under **Players**.
   - Leave **Advanced Track Filters** OFF unless you specifically want to skip tracks missing Album tags or MusicBrainz IDs (MBIDs are always sent automatically whenever present).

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

