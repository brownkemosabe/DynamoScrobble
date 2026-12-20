<p align="center"><img src="docs/branding/icon_512.png" width="120" alt="DynamoScrobble icon"></p>

# DynamoScrobble

<p align="center"><a href="https://github.com/brownkemosabe/DynamoScrobble/releases/latest/download/DynamoScrobble.apk"><b>⬇ Download the APK</b></a> &nbsp;·&nbsp; <a href="https://github.com/brownkemosabe/DynamoScrobble/releases/latest">Release notes</a><br>Android 11+ · opens straight from your phone's browser</p>

**Install on your phone in three taps**
1. Tap **Download the APK** above, then open the file when your browser offers it.
2. If Android asks, allow your browser to **install unknown apps**, then tap **Install**.
3. If Google Play Protect warns about an unrecognised developer, tap **More details** then **Install anyway**. The app is open source and not distributed through the Play Store.

**For people who read the liner notes.** DynamoScrobble logs everything you play on Poweramp (and other local players), YouTube Music, TuneIn, Tidal (and optionally Spotify and Apple Music) to your ListenBrainz and Last.fm profiles, then does what a good record-store clerk does: maps your taste, and tells you what to hear next. Similar artists are cross-referenced from ListenBrainz listening data, Last.fm, Music Map and Deezer, so an artist several sources agree on rises to the top. Add a free Discogs token and every album shows how many collectors own or want it, who played on it and who produced it. Today in Music History brings the birthdays, anniversaries and sessions of the day. Free, no ads, no tracking. ("Scrobbling" simply means saving each play to an online profile.)

Android 11+ only. Created by **brownkemosabe**, forked from the [listenbrainz-poweramp](https://github.com/StratusFearMe21/listenbrainz-poweramp) plugin by Isaac Mills (`StratusFearMe21`).

Contributors and forks: start with [CONTRIBUTING.md](CONTRIBUTING.md), the project's design decisions and lessons learned in [HISTORY.md](HISTORY.md), the release checklist in [docs/RELEASING.md](docs/RELEASING.md), and what is planned next in [docs/ROADMAP.md](docs/ROADMAP.md).

---

## Visual Setup Guide

| 1. Guided Setup & ListenBrainz Token | 2. Now Tab & Players | 3. Trends |
|---|---|---|
| ![Guided Setup](docs/screenshots/setup_walkthrough.png) | ![Now Tab](docs/screenshots/now_tab.png) | ![Trends Tab](docs/screenshots/trends_tab.png) |

| 4. Discover Carousels | 5. Listening List Export | 6. Streaming Services |
|---|---|---|
| ![Discover Tab](docs/screenshots/discover_tab.png) | ![Listening List Export](docs/screenshots/listening_list_export.png) | ![Streaming Services](docs/screenshots/streaming_services.png) |

### First 5 Minutes
1. **Install the APK** (see Quick Install below). Android may warn about an unknown app: allow install from your file manager or browser.
2. **Create a free ListenBrainz account** at [listenbrainz.org](https://listenbrainz.org).
   - **Connect Spotify to ListenBrainz (recommended):** Open [ListenBrainz Music Services](https://listenbrainz.org/settings/music-services/details/) and link your Spotify account so Spotify plays sync server-side without duplicates.
   - **Copy your User Token:** Open [ListenBrainz Settings](https://listenbrainz.org/settings/) and copy your **User Token**.
3. **Follow the in-app walkthrough** (or open **Settings -> Help & Troubleshooting -> How to use** / **Replay guided walkthrough**): tap **Paste Token Now** to save your ListenBrainz User Token. *(Last.fm is optional; Discogs token is optional for deeper genre/style and anniversary data.)*
4. **Allow Notification Access** when asked. This lets DynamoScrobble detect active players and auto-sleep when idle. Keep default Battery Optimization enabled (or set Unrestricted only if your phone kills long tracks).
5. **Play a song** for about half its length. It appears under **Recently played** on the **Now** tab. You can also tap **Listening** on the persistent notification to switch between installed local music players.

Nothing showing up? Check **Settings -> Permissions & Battery**, verify Notification Access is enabled, and confirm your player is switched on under **Settings -> Players**.

---

## Glossary
- **Now**: live playback, active targets, and your latest plays (tap **View all** for full paged history).
- **Trends**: 24-hour listening clock, **Listening Palette**, separate **Genres** and **Styles**, playback apps, top artists, and top tracks.
- **Discover**: browsable record-store carousels (*Today in Music History*, *Recommended Artists* with single-level related-artist dropdown, *Albums Worth Hearing* filtered by un-scrobbled status, *Because You Listen*, *New Releases*, *Styles, Bridges & Eras*, *Listeners Like You*, and *Deep Cuts*).
- **Listening List**: tracks and albums you saved to play later, with one-tap **Export CSV** and **Export JSON** (formatted for Soundiiz, TuneMyMusic, and Playlist Buddy).

---

## Which players should I switch on?
| Player | Default | Notes |
|---|---|---|
| Local Music Player (Poweramp, PlayerPro, etc.) | Always on (no switch) | Reads Poweramp tags/MBIDs directly and supports PlayerPro, Musicolet, Oto, GoneMAD, Pulsar, BlackPlayer, Neutron, Symfonium, foobar2000, Retro Music, Samsung Music, and VLC via MediaSession. |
| YouTube Music | On | Scrobbles music tracks. Also watches the regular YouTube app (and Morphe/ReVanced builds) and counts a video only when it looks like music: a Topic channel, an "Artist - Song" title, or official audio, video or lyrics. Talks, news, gaming, live streams, shorts and long mixes are ignored. The check runs on the phone from the title and length only. |
| TuneIn Radio | On | Filters station callsigns/ads and scrobbles identified songs after 30s on live radio. |
| Tidal | On | Scrobbles via Tidal (`com.aspiro.tidal`) playback notification and supports Tidal search routing. |
| Spotify | Off | Leave OFF if you linked Spotify to record listens on ListenBrainz or Last.fm, otherwise plays are counted twice. Still provides local live preview. |
| Apple Music | Off | Turn ON to record listens from the Apple Music app. Linking Apple Music in ListenBrainz Music Services is for playback only, so it does not replace this switch. Also shows a live preview when OFF. Play Activity CSV/ZIP import in **Settings -> History & Imports**. |

Spotify history: request your "Extended streaming history" from Spotify privacy settings, then import the ZIP or JSON in **Settings -> History & Imports**.

Other apps' history: export a JSON, JSONL or CSV file (artist, title and a time per play) and load it with **Import history file** in **Settings -> History & Imports**. You see a preview before anything is added.

---

## Key Features (v0.431)
- **Broad Player Support & Notification Switcher:** Umbrella local player support (`Poweramp`, `PlayerPro`, `Musicolet`, `Oto`, `GoneMAD`, `Pulsar`, `BlackPlayer`, `Neutron`, `Symfonium`, `foobar2000`, `Retro Music`, `Samsung Music`, `VLC`), **Tidal**, YouTube Music, TuneIn, Spotify, and Apple Music, plus a **Listening** notification action button to switch local players.
- **Dual Scrobble Destinations + Discogs:** ListenBrainz + optional Last.fm with Android Keystore AES-256-GCM credential storage (`allowBackup=false`), retry queues, and Discogs cross-referencing.
- **Smooth 90Hz/120Hz & Low-Animation-Scale Navigation:** Hardware-layered panel transitions respecting `TRANSITION_ANIMATION_SCALE` (including `0.5x` or `0x`), shared `RecyclerView.RecycledViewPool`, and prefetched horizontal carousels.
- **Discover & Backend Cross-Verification:** Deeper *Today in Music History* (live concerts, 5/10/25+ year album milestones, awards, anecdotes), single-nest *Recommended Artists* dropdown, un-scrobbled *Albums Worth Hearing*, taste-palette *Deep Cuts*, local-vs-streaming playback flyout, clean artist search queries, and backend MusicBrainz/Discogs/Wikipedia cover-art cross-verification.
- **Covers from the best open source first (v0.428):** ListenBrainz and MusicBrainz identifiers resolve the exact release and its Cover Art Archive image first. If that has nothing, the app tries Spotify's public oEmbed (when the listen carries a Spotify link), then iTunes, Deezer and Discogs, and for artists Wikipedia. Every candidate must match the artist and album asked for.
- **Recommendations cross-referenced from several sources (v0.428):** similar artists come from ListenBrainz listening data, Last.fm (if you connect it), Music Map and Deezer. An artist that several sources agree on ranks above one source's top pick, and each card shows which sources agreed. Candidates far from the seed on the app's genre map are dropped.
- **Today's Picks (v0.430):** an Artist of the Day and an Album of the Day (with label, players, producer and engineer from Discogs, v0.431), chosen from the genres and styles in your own scrobbles, some days known and some new, from a bundled list of landmark artists and albums when you are just starting.
- **Guided setup (v0.430):** a 3-step flow for ListenBrainz (required for scrobbling) and an optional one for Discogs.
- **Discogs, enriched (v0.429):** with your own free Discogs token, Discover cards show how many collectors own or want each album, albums gain personnel, session notes and rating, your Discogs wantlist surfaces in *Albums Worth Hearing*, and your collection feeds *Recommended Artists*. Setup is part of the guided walkthrough.
- **Today in Music History, filtered properly (v0.429):** only music items pass (whole-word matching, a musical role for births and deaths); cyclists, climbers and atrocity stories are dropped, and a song's own page is used instead of a city's.
- **Throwbacks Shuffle (v0.428):** the Trends tab can reshuffle your old favourites instead of always showing the same five.
- **Cache Ceiling & Guided Onboarding:** Configurable size-limited artwork/metadata cache ceiling (32–256 MB) with manual **Clear cache** + size readout, and a 6-step interactive spotlight walkthrough with one-tap token setup (including optional Discogs setup) (replayable anytime from Settings).

---

## Quick Install (Universal no-dpi APK)
1. [Download the latest APK](https://github.com/brownkemosabe/DynamoScrobble/releases/latest/download/DynamoScrobble.apk) (or browse [GitHub Releases](https://github.com/brownkemosabe/DynamoScrobble/releases/latest)) (or `app/build/outputs/apk/debug/app-debug.apk` when building from source).
2. Install on Android 11+ (`io.github.brownkemosabe.dynamoscrobble` installs cleanly alongside `ListenBrainz PowerAmp`).
3. If both apps stay installed on the same phone, disable players on the older app before enabling them here to avoid duplicate phone scrobbles.

---

## Building from Source
Requires **JDK 17** and **Android SDK (API 35)**.

```sh
./gradlew testDebugUnitTest assembleDebug
```

---

## Data Sources, APIs & License Compliance (GPL-3.0)
DynamoScrobble is free software licensed under the **GNU General Public License v3.0 (`GPL-3.0`)** — see [`LICENSE`](LICENSE) and [`NOTICE`](NOTICE). If you distribute binaries, you must provide matching source code.

All external metadata, artwork, and third-party libraries are cited in-app under **Settings -> Help & Troubleshooting -> Credits & Licenses**:
- **Upstream & Attribution:** Created by **brownkemosabe**, forked from [`StratusFearMe21/listenbrainz-poweramp`](https://github.com/StratusFearMe21/listenbrainz-poweramp) by Isaac Mills (`StratusFearMe21`), GPL-3.0.
- **ListenBrainz & MusicBrainz (MetaBrainz Foundation):** Core MusicBrainz metadata is **CC0 1.0**; ListenBrainz API is open-source (GPL-2.0 / MetaBrainz). Accessed with a compliant `User-Agent` and <= 1 req/s MusicBrainz rate limit.
- **Cover Art Archive:** Album front covers fetched on demand and cached locally without modification or redistribution; each cover remains copyright its respective rights holder.
- **Discogs API:** Accessed using the user's own personal Discogs token under the Discogs API Terms of Use, with attribution. Used for genres, styles, landmark releases, collector counts, personnel and session notes, and the user's own wantlist and collection (read-only, kept on the phone). Calls stay within Discogs' 60 per minute limit.
- **Wikipedia / Wikimedia REST API (`On This Day` & Summaries):** Article text is **CC BY-SA 4.0** with attribution; thumbnails carry their individual Wikimedia Commons licenses and are fetched on demand.
- **Deezer Public API & iTunes Search API (Apple):** Used on demand for artist portraits, related artists, and album metadata/cover thumbnails under their respective public API terms, never bulk-scraped or redistributed.
- **Last.fm API:** Accessed only when the user supplies their own Last.fm API key & session.
- **Music Map (music-map.com):** No API exists, so the app reads the public page for an artist name only: generic app User-Agent, one request every 3 seconds, 30-day cache, and an off switch in Settings > Accounts & Destinations > Recommendations.
- **Spotify oEmbed:** Public cover thumbnails for tracks that carry a Spotify link in your own listens. No account or key is used.
- **Every Noise at Once (Glenn McDonald):** The bundled `enao_genres.json` is a small app-specific genre grouping table (78 genres with approximate coordinates) modelled on the idea of the Every Noise map; the app does not contact or scrape `everynoise.com`.
- **AndroidX, Material Components, OkHttp, Kotlin / `kotlinx.coroutines`:** All licensed under **Apache License 2.0**, compatible with GPL-3.0.

---

## Trademarks, Images & Privacy
- DynamoScrobble is an independent project. It is not affiliated with, endorsed by, or sponsored by Spotify, Apple, Tidal, Google/YouTube, TuneIn, Last.fm, Discogs, MetaBrainz/ListenBrainz or Poweramp. All product names are trademarks of their owners and are used only to say which services the app works with.
- Screenshots in this README show third-party album covers and Wikimedia photos fetched on demand by the app, for illustration only. Each remains the property of its rights holder or its Wikimedia Commons licence.
- Privacy: see [`PRIVACY.md`](PRIVACY.md). Security reports: see [`SECURITY.md`](SECURITY.md).
