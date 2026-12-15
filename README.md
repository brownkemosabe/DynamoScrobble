# DynamoScrobble

**Your listening, tracked.** DynamoScrobble logs what you play on Poweramp, YouTube Music, TuneIn (and optionally Spotify and Apple Music) to your ListenBrainz and Last.fm profiles, then shows your listening trends and suggests new music based on what you already love. "Scrobbling" simply means saving each play to an online profile.

Android 11+ only. Forked from `brownkemosabe/listenbrainz-poweramp-brownkemosabe` and `StratusFearMe21/listenbrainz-poweramp` (see Credits).

## First 5 minutes
1. Install the APK (see Quick Install). Android may warn about an unknown app: allow install from your file manager or browser.
2. Create a free account at [listenbrainz.org](https://listenbrainz.org). Open Settings there and copy your **User Token**.
3. In DynamoScrobble, tap **Connect ListenBrainz** and paste the token. (Last.fm is optional and needs a free API key from last.fm/api/account/create.)
4. Allow **Notification access** when asked. This is how the app sees which song is playing. Also allow it to ignore battery optimisation so your phone does not stop it.
5. Play a song for about half its length. It appears under **Recently played** on the **Now** tab.

Nothing showing up? Check notification access, battery optimisation, and that the right player is switched on in Settings.

## Glossary
- **Now**: what is playing and your latest plays.
- **Trends**: your top artists, genres and listening hours.
- **Discover**: music you have not played yet. *Pathbreaking* = a big step away from your usual taste. *Builds On* = close to what you already like. *Crate Dig* = rare finds. *Weekly Gems* = ListenBrainz picks.
- **Listening List**: songs you saved to play later. They clear themselves once you play them.

## Which players should I switch on?
| Player | Default | Notes |
|---|---|---|
| Poweramp, YouTube Music, TuneIn | On | Plays are sent to ListenBrainz and Last.fm. |
| Spotify | Off | Leave off if Spotify is already connected to ListenBrainz or Last.fm, otherwise plays are counted twice. You still see a live preview. |
| Apple Music | Off | Scrobbling works. To bring in old history, import your Apple Play Activity CSV/ZIP from the menu. |

Spotify history: request your "Extended streaming history" from Spotify privacy settings (it can take days to arrive), then import the ZIP or JSON from the menu.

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
- **License:** Licensed under the **GNU General Public License v3.0 (`GPL-3.0`)**. If you share the APK, you must also offer the matching source code (a link to this repository or a zip of the source). — see [`LICENSE`](LICENSE) and [`NOTICE`](NOTICE).
