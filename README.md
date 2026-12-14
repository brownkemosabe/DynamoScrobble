# DynamoScrobble

Multi-source Android scrobbler, on-device listening analytics, and lateral music discovery app (forked from `brownkemosabe/listenbrainz-poweramp-brownkemosabe` and `StratusFearMe21/listenbrainz-poweramp`, Android 11–17 / API 30–35+).

---

## Key Features
- **5 Supported Players (independently toggleable):**
  - **Poweramp** (`com.maxmpz.audioplayer`) — reads ID3v2, MP4/M4A, FLAC, and Ogg/Opus tags directly from storage, including `GENRE`, `COMPOSER`, and MusicBrainz IDs (`recording_mbid`, `release_mbid`, `artist_mbids`).
  - **YouTube Music** (`com.google.android.apps.youtube.music`, `app.morphe...`, `app.revanced...`) — scrobbles music tracks while ignoring regular YouTube.
  - **TuneIn Radio** (`radiotime.player`, `tunein.player`) — filters station callsigns/ads and scrobbles identified songs after 30s on live radio.
  - **Spotify** (`com.spotify.music`, default OFF) — includes a remote Spotify Connect guard and podcast filter; leave OFF if Spotify is directly connected to Last.fm or ListenBrainz.
  - **Apple Music** (`com.apple.android.music`, default OFF) — MediaSession scrobbling with duration stabilization and album suffix cleanup.
- **Dual Scrobble Destinations:** Send plays simultaneously to **ListenBrainz** and **Last.fm** (browser token auth + BYOK API key/secret stored via Android Keystore AES-256-GCM) with independent retry queues and Last.fm's 14-day cutoff guard.
- **Auto-Sleep / Auto-Wake:** Shuts down the foreground service 15 seconds after all enabled players pause/stop, and wakes automatically when playback starts.
- **Trends Tab (Zero-Lag On-Device SQLite):** Syncs raw ListenBrainz scrobbles (`count=1000`), optional Last.fm recent tracks, and **Spotify Streaming History ZIP/JSON** (`JsonReader` streaming parser) into local SQLite for instant **7D / 30D / 1Y / All-Time** breakdowns across **Genres**, **Themes**, **Custom Pillars**, **Players**, and **Top Artists/Tracks**.
- **Discover & Listening List Tab:** Combines ListenBrainz **Weekly Exploration / Jams**, **Lateral Neighbors** (Last.fm similarity + Every Noise `(x, y)` genre clusters), **Rediscover** gems (untouched 90+ days), and **TuneIn Radio** discoveries — with 1-tap **Open in Spotify**, **YT Music**, **Local Poweramp** playback, and a saved **Listening List**.

---

## Quick Install (Universal no-dpi APK)
1. Download [`releases/DynamoScrobble-v3.0.0-nodpi-universal.apk`](releases/DynamoScrobble-v3.0.0-nodpi-universal.apk) (or from the **v3.0.0** Release).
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
