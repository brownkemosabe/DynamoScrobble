<p align="center"><img src="docs/branding/icon_512.png" width="120" alt="DynamoScrobble icon"></p>

<h1 align="center">DynamoScrobble</h1>

<p align="center"><a href="https://github.com/brownkemosabe/DynamoScrobble/releases/latest/download/DynamoScrobble.apk"><b>⬇ Download the APK</b></a> &nbsp;·&nbsp; <a href="https://github.com/brownkemosabe/DynamoScrobble/releases/latest">Release notes</a><br>Android 11+ · opens straight from your phone's browser</p>

**Install on your phone in three taps**
1. Tap **Download the APK** above, then open the file when your browser offers it.
2. If Android asks, allow your browser to **install unknown apps**, then tap **Install**.
3. If Google Play Protect warns about an unrecognised developer, tap **More details** then **Install anyway**. The app is open source and not distributed through the Play Store.

I made **DynamoScrobble (Listen Deeper, Discover Further)** so that your listening history, and the recommendations that shape your musical journey, belong completely to you, beholden to no commercial service.

Wherever you play your music (local files, YouTube Music, Spotify, Tidal, TuneIn Radio and more), it uses the power of [ListenBrainz](https://listenbrainz.org) to log your listens and widen your musical palette.

See your trends, get recommendations from your own and adjacent tastes, and catch milestones such as birthdays and album anniversaries in Today in Music History.

Free and open source for life. No ads, no subscription, no big company behind it.

It's still in its alpha stage for Android 11+, and it's completely vibecoded, though with a lot of love.

Cheers - To The Power of Your Music.<br>
Brown Kemosabe

**New to this?** "Scrobbling" means saving each song you play to an online profile that is yours. Listening analysis stays on your phone, and no analytical data is used for advertising, tracking, or profiling.

An independent project developed by **BrownKemosabe**. It will never be commercial. Originally forked from the [ListenBrainz plugin for Poweramp](https://github.com/StratusFearMe21/listenbrainz-poweramp) by Isaac Mills (StratusFearMe21).

Contributors and forks: start with [CONTRIBUTING.md](CONTRIBUTING.md), the project's design decisions and lessons learned in [HISTORY.md](HISTORY.md), the release checklist in [docs/RELEASING.md](docs/RELEASING.md), and what is planned next in [docs/ROADMAP.md](docs/ROADMAP.md).

---

## A Quick Look

The arrows point at the parts worth trying first.

| Now | Trends |
|---|---|
| ![Now: recent plays, hearts and album runs](docs/screenshots/now_tab.png) | ![Trends: plays, top albums and Sync](docs/screenshots/trends_tab.png) |

| Artist evolution | Discover |
|---|---|
| ![Trends: how your top artists rise and fall](docs/screenshots/trends_evolution.png) | ![Discover: today's picks, filters and refresh](docs/screenshots/discover_tab.png) |

| Today in Music History | Playlists and mixes |
|---|---|
| ![Birthdays, album releases and concerts of the day](docs/screenshots/today_in_music_history.png) | ![Ready-made mixes from your listening](docs/screenshots/playlists.png) |

| A recommendation | Song page |
|---|---|
| ![A pick, with why it was chosen, Love and On my shelf](docs/screenshots/pick_page.png) | ![Song page: plays, Love and Save](docs/screenshots/song_page.png) |

| Music players to record | Accent colours |
|---|---|
| ![Tick every player you use](docs/screenshots/players.png) | ![Accent colours, three of them high contrast](docs/screenshots/accents.png) |

### First 5 Minutes
1. **Install the APK** (see Quick Install below). Android may warn about an unknown app: allow install from your file manager or browser.
2. **Create a free MetaBrainz account from [listenbrainz.org](https://listenbrainz.org).** DynamoScrobble uses your User Token to log your listens ("scrobble") to ListenBrainz, build your Trends, and recommend new music.
   - **Connect Spotify to ListenBrainz (recommended):** Open [ListenBrainz Music Services](https://listenbrainz.org/settings/music-services/details/) and link your Spotify account so Spotify plays sync server-side without duplicates.
   - **Copy your User Token:** Open **Settings > User Settings** ([listenbrainz.org/settings/](https://listenbrainz.org/settings/)) and copy your **User Token**.
3. **Follow the in-app walkthrough** (or open **Settings -> Help & Troubleshooting -> How to use** / **Replay guided walkthrough**): tap **Paste Token Now** to save your ListenBrainz User Token. *(Last.fm is optional; Discogs token is optional for deeper genre/style and anniversary data.)*
4. **Allow Notification Access** when asked. This lets DynamoScrobble detect active players and auto-sleep when idle. Keep default Battery Optimization enabled (or set Unrestricted only if your phone kills long tracks).
5. **Play a song** for about half its length. It appears under **Recently played** on the **Now** tab. You can also tap **Listening** on the persistent notification to switch between installed local music players.

Nothing showing up? Check **Settings -> Permissions & Battery**, verify Notification Access is enabled, and confirm your player is switched on under **Settings -> Players**.

---

## Glossary
- **Now**: live playback, active targets, and your latest plays (tap **View all** for full paged history).
- **Trends**: your plays, top albums, artists and songs, **Records you return to**, **Artist evolution**, genres and styles, players, and a listening clock, for any period. **Sync** refreshes the whole page.
- **Discover**: browsable record-store carousels (*Today in Music History*, *Recommended Artists*, *Albums Worth Hearing*, *Because You Listen*, *New Releases*, *Genre Drift*, *Styles, Bridges & Eras*, *Listeners Like You*, *Deep Cuts* and *Playlists*).
- **Loved** and **Your shelf**: the music you hearted, and the albums and artists you already have. Both help shape new picks.
- **Listening List**: artists, albums and tracks you saved to play later, with one-tap **Export CSV** and **Export JSON** (the CSV works with Soundiiz and Tune My Music).

---

## Which players should I switch on?
| Player | Default | Notes |
|---|---|---|
| Your local music player | Always on (no switch) | Poweramp, PlayerPro, Musicolet, Oto, GoneMAD, Pulsar, BlackPlayer, Neutron, Symfonium, foobar2000, Retro Music, Phonograph, Samsung Music and VLC are recognised at once. Any other music app works too: tick it under **Settings -> Players -> Music players to record**. Tick as many as you like. Each player is recorded under its own name. |
| YouTube Music | On | Scrobbles music tracks. Also watches the regular YouTube app (and Morphe/ReVanced builds) and counts a video only when it is music: a Topic or VEVO channel, or a title that says official audio, video or lyrics. A plain "Artist - Song" title counts only when ListenBrainz or MusicBrainz knows the song. Talks, news, comedy, gaming, live streams, shorts and long mixes are ignored. |
| TuneIn Radio | On | Filters station callsigns/ads and scrobbles identified songs after 30s on live radio. |
| Tidal | On | Scrobbles via Tidal (`com.aspiro.tidal`) playback notification and supports Tidal search routing. |
| Spotify | Off | Leave OFF if you linked Spotify to record listens on ListenBrainz or Last.fm, otherwise plays are counted twice. Still provides local live preview. |
| Apple Music | Off | Turn ON to record listens from the Apple Music app. Linking Apple Music in ListenBrainz Music Services is for playback only, so it does not replace this switch. Also shows a live preview when OFF. Play Activity CSV/ZIP import in **Settings -> History & Imports**. |
| Bandcamp | On | Scrobbles music played in the Bandcamp app (`com.bandcamp.android`) via playback notification and supports Bandcamp search routing. Recommendations appear in **On Bandcamp** using open MusicBrainz/ListenBrainz data and your listening history, linking out to official Bandcamp pages without scraping Bandcamp. |

Spotify history: request your "Extended streaming history" from Spotify privacy settings, then import the ZIP or JSON in **Settings -> History & Imports**.

Other apps' history: export a JSON, JSONL or CSV file (artist, title and a time per play) and load it with **Import history file** in **Settings -> History & Imports**. You see a preview before anything is added.

---

## Key Features
- **Scrobbling that rests when nothing plays:** local players (Poweramp, PlayerPro, Musicolet, Oto, GoneMAD, Pulsar, BlackPlayer, Neutron, Symfonium, foobar2000, Retro Music, Samsung Music, VLC), Tidal, YouTube Music, YouTube, TuneIn, Spotify and Apple Music. The app wakes when music starts and sleeps shortly after it stops.
- **Music-only YouTube:** music videos in YouTube and YouTube Morphe are scrobbled; talks, news, gaming and other videos are ignored.
- **Two scrobble destinations:** ListenBrainz and optional Last.fm, with encrypted credential storage, retry queues and Discogs cross-referencing.
- **Today in Music History:** birthdays, anniversaries, premieres, concerts and events for the day, each labelled by type, with the musician's genre and a link to the source page.
- **Today's Picks:** an Artist of the Day and an Album of the Day (with label, players, producer and engineer from Discogs), chosen from the genres and styles in your own listening.
- **Discover:** Recommended Artists, Albums Worth Hearing, Because You Listen, New Releases, Genre Drift, Styles Bridges & Eras, Listeners Like You and Deep Cuts. Find Similar opens a focused view with a Back button.
- **Recommendations from several sources:** similar artists come from ListenBrainz listening data and MusicBrainz credits. Recommended Artists leaves out names you already know well, at any time in your history; other rows put them last. An artist close to several of your favourites ranks higher, and each card says why it was picked.
- **Covers from open sources, a screen at a time:** one request to Wikipedia and one to ListenBrainz cover a whole screen; Spotify's public oEmbed page shows the cover of a matched song. MusicBrainz with the Cover Art Archive, and the Bandcamp page MusicBrainz links, fill in the rest. A cover is used only when the names agree.
- **Discogs, enriched:** with your own free token, cards show how many collectors own or want each album, plus personnel, session notes and rating. Your wantlist and collection feed the recommendations.
- **Trends:** top albums, artists and songs, the records you return to, how your top artists rise and fall, genres and styles, players, a listening clock, your streaks, and a Throwbacks shuffle, for any dates you choose. Figures are counted on your phone and follow each new play.
- **Figures you can trust:** a play that arrives from two services counts once, podcasts and talk stay out, and you decide in doubtful cases. Your history itself is never changed by this.
- **Opens at once:** every tab shows your last known page first and updates in place.
- **Song pages, Love and your shelf:** tap any play for its history on your phone, save it for later, or love it on ListenBrainz. Mark albums and artists you already have, so they are not offered as new.
- **Play where you like:** your own file first, then the apps you use most, then a neutral web search.
- **Yours to change:** delete a single play from your phone and from ListenBrainz, or remove repeated songs from a playlist, with Undo.
- **Playlists you can edit:** ready-made mixes from your listening at the end of Discover. Keep one, rename it, reorder it, add and remove songs. Open playlists from ListenBrainz or a file (JSPF, JSON, CSV, M3U). Save as a file for Soundiiz or Tune My Music, with a short guide to each streaming service, or send to your ListenBrainz account as a private playlist.
- **Genre radios:** they follow what you play this week and start with music you have not heard.
- **History tools:** import a listening-history file, export every play (ListenBrainz format or CSV), export your Listening List (CSV, JSON, JSPF) and keep an encrypted backup of your settings.
- **Guided setup and cache control:** a step-by-step walkthrough for ListenBrainz and Discogs, and an adjustable artwork cache (32 to 300 MB).

---

## Quick Install (Universal no-dpi APK)
1. [Download the latest APK](https://github.com/brownkemosabe/DynamoScrobble/releases/latest/download/DynamoScrobble.apk) (or browse [GitHub Releases](https://github.com/brownkemosabe/DynamoScrobble/releases/latest)) (or `app/build/outputs/apk/debug/app-debug.apk` when building from source).
2. Install on Android 11+ (`io.github.brownkemosabe.dynamoscrobble`).
3. If another scrobbler runs on the same phone, switch off the players it shares with DynamoScrobble so plays are not counted twice.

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
- **Origin:** an independent project by **brownkemosabe**, originally forked from the ListenBrainz plugin for Poweramp by Isaac Mills (2023-2025), GPL-3.0. See [`NOTICE`](NOTICE).
- **ListenBrainz & MusicBrainz (MetaBrainz Foundation):** Core MusicBrainz metadata is **CC0 1.0**; ListenBrainz API is open-source (GPL-2.0 / MetaBrainz). Accessed with a compliant `User-Agent` and <= 1 req/s MusicBrainz rate limit.
- **Cover Art Archive:** Album front covers fetched on demand and cached locally without modification or redistribution; each cover remains copyright its respective rights holder.
- **Discogs API:** Accessed using the user's own personal Discogs token under the Discogs API Terms of Use, with attribution. Used for genres, styles, landmark releases, collector counts, personnel and session notes, and the user's own wantlist and collection (read-only, kept on the phone). Calls stay within Discogs' 60 per minute limit.
- **On This Day music lists (onthisday.com/music):** the day's music events are read from the public page on demand, used only to name the entry, and each card links back to the source page.
- **Wikipedia / Wikimedia REST API (`On This Day` & Summaries):** Article text is **CC BY-SA 4.0** with attribution; thumbnails carry their individual Wikimedia Commons licenses and are fetched on demand.
- **Bandcamp:** Bandcamp scrobbling uses Android media notifications. Bandcamp recommendations are resolved strictly from open MusicBrainz/ListenBrainz data and your own listening on the phone, linking out to official Bandcamp pages without searching or scraping Bandcamp. For album covers, the pre-existing cover fallback reads only an album page linked by MusicBrainz (flagged for review against Bandcamp's Acceptable Use Policy).
- **Last.fm API:** Send-only. It receives scrobbles and now-playing updates when the user supplies their own API key and session. No Last.fm data is read.
- **Spotify oEmbed:** Public cover thumbnails for songs, matched through ListenBrainz or a Spotify link in your own listens. No account or key is used.
- **Every Noise at Once (Glenn McDonald):** The bundled `enao_genres.json` is a small app-specific genre grouping table (78 genres with approximate coordinates) modelled on the idea of the Every Noise map; the app does not contact or scrape `everynoise.com`.
- **AndroidX, Material Components, OkHttp, Kotlin / `kotlinx.coroutines`:** All licensed under **Apache License 2.0**, compatible with GPL-3.0.

---

## Trademarks, Images & Privacy
- DynamoScrobble is an independent project. It is not affiliated with, endorsed by, or sponsored by Spotify, Apple, Tidal, Google/YouTube, TuneIn, Last.fm, Discogs, MetaBrainz/ListenBrainz or Poweramp. All product names are trademarks of their owners and are used only to say which services the app works with.
- Screenshots in this README show third-party album covers and Wikimedia photos fetched on demand by the app, for illustration only. Each remains the property of its rights holder or its Wikimedia Commons licence.
- Privacy: see [`PRIVACY.md`](PRIVACY.md). Security reports: see [`SECURITY.md`](SECURITY.md).
