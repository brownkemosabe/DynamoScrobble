# DynamoScrobble

Multi-source Android scrobbler, on-device listening analytics, and lateral music discovery app (forked from `brownkemosabe/listenbrainz-poweramp-brownkemosabe` and `StratusFearMe21/listenbrainz-poweramp`, Android 11–17 / API 30–35+).

---

## Key Features
- **5 Supported Players (independently toggleable):**
  - **Poweramp** (`com.maxmpz.audioplayer`) — reads ID3v2, MP4/M4A, FLAC, and Ogg/Opus tags directly from storage, including `GENRE`, `COMPOSER`, and MusicBrainz IDs (`recording_mbid`, `release_mbid`, `artist_mbids`).
  - **YouTube Music** (`com.google.android.apps.youtube.music`, `app.morphe...`, `app.revanced...`) — scrobbles music tracks while ignoring regular YouTube.
  - **TuneIn Radio** (`radiotime.player`, `tunein.player`) — filters station callsigns/ads and scrobbles identified songs after 30s on live radio.
  - **Spotify** (`com.spotify.music`, default OFF) — leave OFF when Spotify is connected directly to ListenBrainz or Last.fm; still provides instant local `Spotify (Live)` Now Playing & History preview without double-scrobbling. Includes a remote Spotify Connect guard and podcast filter.
  - **Apple Music** (`com.apple.android.music`, default OFF) — MediaSession scrobbling + Play Activity CSV/ZIP import.
- **Dual Scrobble Destinations + Discogs:** Send plays to **ListenBrainz** and **Last.fm** (tokens/keys stored via Android Keystore AES-256-GCM) with retry queues, plus optional **Discogs** token cross-referencing for styles, landmark albums, and liner notes.
- **Auto-Sleep / Auto-Wake:** Shuts down the foreground service 15 seconds after enabled players pause/stop, and wakes automatically on playback without letting stale sticky broadcasts re-scrobble.
- **Live Scrobble History (`Now` tab):** Real-time local + ListenBrainz feed refreshed every 15s and on play events, with cross-source deduplication.
- **Trends Tab (Zero-Lag On-Device SQLite):** Syncs ListenBrainz, Last.fm, Spotify ZIP/JSON, and Apple Music CSV/ZIP into local SQLite for **7D / 30D / 1Y / All-Time** breakdowns, **24h Listening Clock**, **Taste Evolution (7d vs 30d)**, and interactive subgenre exploration.
- **Discover & Listening List Tab:** Surfaces **Pathbreaking**, **Fresh Releases**, **Builds On** (including Sonic Bridges), **Weekly Gems**, and **Crate Dig** picks with 1-tap streamer launch and `+ Save` -> auto-clearing Listening List.

---

## Quick Install (Universal no-dpi APK)
1. Download [`releases/DynamoScrobble-v3.8.1-nodpi-universal.apk`](releases/DynamoScrobble-v3.8.1-nodpi-universal.apk) (or from the latest [GitHub Release](https://github.com/brownkemosabe/DynamoScrobble/releases/latest)).
2. Install on Android 11+ (`io.github.brownkemosabe.dynamoscrobble` installs cleanly alongside `ListenBrainz PowerAmp`).
3. If both apps stay installed on the same phone, disable players on the older app before enabling them here to avoid duplicate phone scrobbles.

---

## Building from Source
Requires **JDK 17** and **Android SDK (API 35)**.

```sh
./gradlew testDebugUnitTest assembleDebug
```

---

## Credits & License (GPL-3.0)
- **Original upstream project:** [`StratusFearMe21/listenbrainz-poweramp`](https://github.com/StratusFearMe21/listenbrainz-poweramp) by **Isaac Mills (`StratusFearMe21`)**.
- **Intermediate fork:** [`brownkemosabe/listenbrainz-poweramp-brownkemosabe`](https://github.com/brownkemosabe/listenbrainz-poweramp-brownkemosabe).
- **License:** Licensed under the **GNU General Public License v3.0 (`GPL-3.0`)** — see [`LICENSE`](LICENSE) and [`NOTICE`](NOTICE).
