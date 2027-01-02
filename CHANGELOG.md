# Changelog

> **Versioning note:** All builds prior to the first public release follow `0.xxx` pre-1.0 numbering (`v1.0` is reserved for the first public milestone). Prior internal tags (`v3.x`) remain untouched in git history. How a release is made: [docs/RELEASING.md](docs/RELEASING.md). Why things are the way they are: [HISTORY.md](HISTORY.md).

## [0.454] - 2027-01-02 (beta)
### What's New
- None in this update.

### Bug Fixes
- Navigation pills (AMOLED and Liquid Glass) now keep equal horizontal spacing and vertical padding around every icon+label block regardless of which tab is selected.
- Inactive navigation labels match the active label text size (bold and accent colour mark selection instead of shrinking `"Discover"` by 10 px), and pill side insets are removed so spacing spans the full pill width.

## [0.453] - 2027-01-02 (first beta)
### What's New
- Recommended Artists fills up with artists you have never heard, however long your history is.
- Genre Drift and the radios follow where genres really come from. Each card says why, such as "Nu Jazz draws on Jazz and Soul".
- More radios: what you play now and what is next door, in two rows, and Bandcamp pages for your own top genres.
- Covers and artist photos are found by ID, so far fewer are missing or wrong.
- Genres are learned for your whole history, not only for your top artists.
- Add a player from Android's own list. Renamed and modified players are recognised by name.
- A clearer start: a tour with arrows, a step for notification access, help when Android greys it out, and a new How to Use.
- Now says when detection is not connected, and plays made offline are sent without opening the app.

### Bug Fixes
- A song paused for a while after it was recorded is no longer counted twice.
- Songs under two minutes on repeat count every time, as on other scrobblers.
- Plays are kept when the phone's clock is wrong or a server gives an odd answer.
- Only the player controls of your music apps are read. Android 12 and later never hands over messages.
- A slow service no longer removes a row from Discover, and the page stays where you scrolled.
- Top songs show the record you usually play them from.
- Hidden picks stay hidden in radios and Find Similar.
- Streaming and radio apps are together in Settings, and the tabs are evenly spaced.

## [0.452] - 2026-12-29
### What's New
- Built-in Bandcamp scrobbling (`com.bandcamp.android`) is on by default, with a Bandcamp switch under Players & Playback, a Bandcamp filter in History, watched-player status on Now, Trends player attribution, backup support, and Bandcamp search routing in Play.
- Genre sheets, **Radios for you** / Genre Drift, and **Find Similar** / genre focus views include a native tonal **Discover on Bandcamp** chip (`ic_open_in_new`, `8dp` corners) that opens `bandcamp.com/discover/<genre>` in your browser when tapped. The genre follows your live scrobble history and tapped card/genre.

### Bug Fixes
- ListenBrainz onboarding now opens `listenbrainz.org`, explains that your User Token lets DynamoScrobble log listens ("scrobble"), build Trends, and recommend new music, and guides you to create a MetaBrainz account and copy the token from **Settings > User Settings**.
- How to Use, sign-in error messages, and the README setup guide now match `listenbrainz.org` and **Settings > User Settings**.
- Wikipedia cover lookups now follow `query.normalized` and `query.redirects` aliases (fixing redirected artists and albums such as stage-name changes) and pre-warm `thumb.wikimedia.org`.
- Artist photo fallback now shares `FastCovers.isMusicianDescription()` (word-bounded, description-only) so non-musical entries mentioning "band" in body text never match; bumped `ART_RULES_VERSION` to `v4`.
- MusicBrainz `503` retry backoff trimmed from ~9 s to one `1.2 s` retry, with one-time `miss_cleared_v4` reset of stale negative `MISS` cache rows.
- `SelfHostedHistoryParser.parse()` streams JSON arrays lazily as a `Sequence` and catches `Exception` only (fixes `OutOfMemoryError` on 500k-row imports on `512 MB` heaps).

## [0.451] - 2026-12-28
### What's New
- A new look. Album covers and clear type lead every screen: square covers, less clutter, and two colours with a meaning. One marks what is yours, the other what is new to you.
- Opens with your music. Now, Trends and Discover show your last known page at once and bring it up to date in place.
- Records you return to. The albums you played on the most different days, with your longest album sitting. Artist evolution shows how your top artists rise and fall, counted on your phone up to your latest play.
- One Sync for all of Trends. It counts every figure again and asks ListenBrainz afresh. Without a connection, everything your phone knows is still recounted.
- Love and On my shelf. Love a song from Now, a playlist or its page, and it reaches your ListenBrainz profile. Put albums and artists you already have on your shelf. Both have a list on Discover, travel in your backup and gently shape new picks.
- Music only. Podcasts and talk channels stay out of your figures. "Not music" on a song page, or "Is this music?" in Settings, gives you the last word. Your history keeps everything.
- Play where you like. Your own file comes first when you have it, then the apps you use most. No service is preferred, and web search opens a neutral search page.
- Any player, any number. Tick every app you play your own music with, whatever its name.
- Songs played in a row from one album fold into a single line on Now.
- Delete a single play from your phone and from ListenBrainz: press and hold it in History.
- Remove repeated songs from a playlist, with Undo.
- Eight more accent colours, three of them high contrast, and a calmer navigation bar.

### Bug Fixes
- A play that reached your history from two services counts once.
- Album, song and artist counts agree across Trends, and follow every new play, import and change of date.
- Covers for single songs and small labels are found more often. A cover is used only when the names agree.
- A song under two credits, or with and without a note such as "2011 Remaster", appears once in mixes. Live takes and remixes stay separate.
- Hiding a pick removes only its card, with Undo.
- Quick taps on a heart are sent in order.
- Discover shows what it has found when one service is slow, and cards carry the artist's own genre.
- Smoother scrolling on Trends, and taps on cards no longer react to a scroll.

## [0.450] - 2026-12-23
### What's New
- **Playlists**, the last row of Discover: ready-made mixes from your own listening (New to you, Deeper into favourites, Worth another listen, Recent finds, This month in past years). Keep one and it is yours: rename it, drag songs into order, swipe to remove with Undo, search your music to add more.
- Open a playlist from your ListenBrainz account, or from a JSPF, JSON, CSV or M3U file. Save yours as a file, or send it to ListenBrainz as a private playlist and update it later. Nothing is sent until you confirm.
- A short guide shows how to bring a saved playlist into Spotify, Apple Music, YouTube Music, Tidal and others. Skip it if you know how.
- Add any song to a playlist from its page. Turn the top songs of any Trends period into a playlist.
- Genre radios follow your listening: recent plays count most, songs you have not heard come first, and no artist fills the list.
- Recommended Artists focuses on artists you have not played much, drawn from recent and long-time favourites and your own music.
- Discover, its covers and Trends are prepared as soon as the app opens. One request finds the covers of a whole screen, from Wikipedia and ListenBrainz song matching, with Bandcamp for independent releases. Up to 300 MB of covers stay on the phone, adjustable in Settings.
- Trends follows every new play. Dates lets you choose any period. New artists and Genres join the headline figures. Artists, songs and players open on a tap.
- A page for every song, your last 7 days, your streaks, and Love for ListenBrainz.
- Export every play you have recorded (ListenBrainz format or CSV). Large imports are read as a stream.
- Every local music player is recorded under its own name, and setup asks which one you use.
- Album of the Day has a short introduction and the people who made the record.
- Home-screen shortcuts, smoother screen transitions, and sheets that open at full height.
- The app's code, listener and theme carry its own name. The credit to the original plugin stays in NOTICE, the README and the app.

### Bug Fixes
- YouTube counts a video only when it is music. A plain "Artist - Song" title counts once ListenBrainz or MusicBrainz knows the song.
- A play is stored before anything is looked up, so it is delivered even if the app is stopped.
- Songs on repeat are counted in every player.
- Deep Cuts names two artists as similar only when listening data or genre supports it.
- The account pill opens your ListenBrainz page when a token is saved.
- Accents and symbols are repaired in imported and recorded titles.
- Date ranges follow the local calendar day, including days when the clock changes.

## [0.449] - 2026-12-22
### What's New
- Today in Music History focuses on concerts, album releases, and artist milestones (birthdays and deaths), with clearer subtitle wording.

### Bug Fixes
- Generic stage openings/closings, Broadway runs, and non-release events are filtered out so history cards map to real music entries and covers (`wiki9_`, `otd3_` cache keys).

## [0.448] - 2026-12-22
### What's New
- About, Credits & Licences, and Privacy Policy now match active data sources and clarify that listening analysis stays on-device with no analytical data used for advertising, tracking, or profiling.
- Genre Drift runs all three drift genres concurrently with one pick per artist, keeping the genre radio chips and removing the cover-colour picker.
- `ArtworkRepository.bindArtwork` cancels superseded cover loads on recycled cards so visible cards load first.
- `Find Similar` shows an immediate toast at the tap site and caps radio fallback at 10 s so similar artists appear promptly even if ListenBrainz Radio returns `HTTP 500`.
- `Trends` displays `<1%` for tiny non-zero shares and formats listening hours with thousands separators (`10,339.0h`).

### Bug Fixes
- Album cover lookups no longer feed album titles into ListenBrainz's recording lookup endpoint, and reject compilation releases for non-compilation albums.
- `lookupArtistMbid` caches `KnownNone` only on valid MusicBrainz search responses containing an `"artists"` array; `mbid_store_v1` bumped to `mbid_store_v2` to clear previously poisoned entries.
- `taggedListens` now counts plays with a resolved broad genre instead of any raw tag; `artistsByPlays` filters placeholders before `take(60)`.
- `ListenBrainzStats.samePeriod` matches both `from_ts` and `to_ts`; `SettingsTrendsCharts` scales bars to the visible slice; `SettingsTrendsLb` guards against detached/destroyed views.

## [0.447] - 2026-12-22
### What's New
- Trends shows music by decade, genres through the day and artist evolution from your ListenBrainz account, with the dates they cover.
- Genre Drift has genre radio buttons and cover colours that open matching albums.
- Trends figures pass a quality check before they are shown, say how many plays have a known genre, and load faster.
- Recommended Artists reads "Based on your recent listens".

### Bug Fixes
- Genres follow an artist's top-voted tag.
- Rediscover and throwbacks show older favourites again.
- Failed tag and track lookups are retried later instead of being remembered as empty.
- Covers have more time on slow connections.

## [0.446] - 2026-12-21
### What's New
- Last.fm is now send-only: it receives your scrobbles and nothing is read back. Similar artists, Last.fm tags and Last.fm history sync are gone.
- Discogs use follows its API terms: no Discogs images, a "Data provided by Discogs" link on detail sheets, a non-affiliation notice in Credits, and Discogs genres and styles on saved picks clear after six hours.
- Stored artist tags now come only from MusicBrainz. Older stored tags are cleared once and refill.
- Discover's Builds On row uses MusicBrainz, ListenBrainz and Wikipedia sources.

### Bug Fixes
- Looser track matching now needs a whole shared artist name, so "Bing Crosby" no longer counts for "Crosby, Stills, Nash & Young". Partial matches send the recording id only and are not written to history.
- A cut-short lookup no longer records "no match".

## [0.445] - 2026-12-21
### What's New
- Track matching also recognises tracks tagged with a trailing note such as "(CSN)" and credits shared between a group and its members. These looser matches carry only the recording and artist IDs.
- IDs found at send time or by the weekly check are saved to your history.
- The weekly check samples across artists, and 11 of its first 40 tracks were matched.
- Discover's Deep Cuts section loads sooner (about 30 s to 19 s on the test phone).
- Direct cover downloads have a short time limit, then the next source is tried.

## [0.444] - 2026-12-21
### What's New
- Discover refreshes faster: MusicBrainz artist IDs are remembered across restarts, Discogs answers are kept for six hours, sections run six at a time, and ListenBrainz radio and album notes have time limits.
- Scrobbles from files without music IDs are matched to the nearest MusicBrainz recording before sending. Only an exact artist and title match is used, and answers are kept on the device.
- A weekly check counts recent local tracks that still lack an ID.
- Covers load directly from a known release ID.
- Recommendation sources are ranked Last.fm, MusicBrainz, Discogs, Wikipedia, then ListenBrainz.
- The Genre Drift row has a general subtitle.

### Bug Fixes
- A release ID is attached to a scrobble only when the release name matches the album being played.

## [0.443] - 2026-12-21
### What's New
- The play chooser is compact and offers your installed music apps, YouTube and web search.
- Descriptions on detail sheets are ready sooner.

### Bug Fixes
- Placeholder names such as "Unknown artist" are no longer shown as Artist of the Day, including ones chosen earlier the same day.

## [0.442] - 2026-12-21
### What's New
- Smoother Discover: placeholder cards while it loads, covers fade in over a soft tint, and cards respond to touch. Animations follow Android's "Remove animations" setting.
- Recommendations draw on a ranked set of sources, led by ListenBrainz. Each source is checked against its published terms before it is used.
- Includes everything in 0.441.

### Bug Fixes
- None in this update.

## [0.441] - 2026-12-21
### What's New
- Albums Worth Hearing now follows your latest listening and shows different albums each day.
- Discover refreshes sooner after new listening.
- Covers load faster, with smaller images and fewer requests at once.

### Bug Fixes
- Placeholder names such as "Unknown artist" are no longer chosen as Artist of the Day or used to find recommendations.
- Today in Music History loads faster.

## [0.440] - 2026-12-20
### What's New
- Today in Music History now draws on a music-only day list as well as Wikipedia, so quiet days still show releases, premieres, concerts and events. Up to 12 entries a day.
- Every entry shows its type (Birthday, Death, Anniversary, Premiere, Concert or Event) and every musician card names a genre.
- "Read the source" opens the page behind each entry.

### Bug Fixes
- None in this update.

## [0.439] - 2026-12-20
### What's New
- Local players such as Poweramp now scrobble automatically whenever they play.
- Today in Music History is refined to show music-related entries only.

### Bug Fixes
- Improved relevance filtering in Today in Music History.
- More efficient background activity when playback stops.
- Clearer YouTube settings description.

## [0.438] - 2026-12-19
### What's New
- Find Similar and genre explore now open a focused view with a Back to your picks button.
- YouTube and YouTube Morphe scrobble music videos and skip other videos.

### Bug Fixes
- Smoother Discover scrolling, view changes and loading.
- Improved background efficiency: the app rests when no music is playing.
- More accurate Throwbacks and Radio Catch.

## [0.437] - 2026-12-18
### What's New
- Import a listening-history file (JSON, JSONL or CSV) from another app into Trends, under Settings > History, Imports & Export. You see a preview with skip counts first, and the file stays on this phone.
- Trends gains a Listening activity strip (up to 30 bars, tap a bar for its day) and a bar under each top track scaled to your most-played track.
- Genre Drift: a new Discover row of genres that sit next to or between the ones you play, from the built-in genre map and your own history, with albums to start on.
- Rows say why they exist, naming your own artists.
- Every Discover card names a genre.

### Bug Fixes
- Discover cards no longer leave empty gaps between the title, genre and reason lines.
- Recommended rows no longer repeat one reason on every card (at most 5 picks per source artist).
- Filler lines such as "An essential X pressing" are replaced with real facts (year, record label) or omitted.
- Discover looks up missing genres on refresh.

## [0.436] - 2026-12-18
### What's New
- Discover refreshes when you open it if your picks are over 2 hours old (was 6), so recent plays reach your recommendations sooner. Today's Picks still change at midnight.
- Longer rows: Recommended Artists and Deep Cuts now hold up to 20 cards, and other rows grow when more matches exist. A refresh can take about a minute.

### Bug Fixes
- At most 3 albums or tracks per artist across the whole feed.
- Greatest-hits, best-of and bootleg releases are no longer offered as discoveries. Live albums stay.
- Wantlist picks stay the same all day instead of reshuffling on every refresh.

## [0.435] - 2026-12-18
### What's New
- Find Similar and Explore now say what you are looking at, and Refresh returns to your own picks.
- Trends switches between 7 and 30 days faster.

### Bug Fixes
- Trends clears the old palette wording while a new range loads.
- The Now card reads "Last sent from this phone", so it no longer seems to contradict plays that arrived by sync.
- Saved artists in your Listening Crate show an artist picture and a single title.
- Release check script (`scripts/device_release_check.sh`) runs the on-device tests and a tab smoke test before a release.

## [0.434] - 2026-12-18
### What's New
- A stability update with no new features.

### Bug Fixes
- Discover no longer crashes on phones whose saved data was missing a table. The app repairs it on launch.
- A storage problem can no longer crash Discover or stop the app from opening.
- Trends shows placeholders, not the previous range's numbers, while a new range computes.
- Added on-device regression tests for the database and for text cleaning on Android's own regex engine.

## [0.433] - 2026-12-18
### What's New
- **Export Listening List for ListenBrainz:** save your saved picks as a playlist file that uses MusicBrainz recording IDs. Picks without a match are left out, and the app tells you how many.
- **Backup & Restore:** save your settings and connected account keys as one encrypted file, protected by a passphrase you choose. There is no cloud account, and your history and Listening List stay on this phone.
- **Online account card on Trends:** your online account's totals and top artists sit beside this phone's numbers, never blended into them.
- **200 MB cache option:** choose it under Settings > Permissions, Battery & Cache.
- **What's New and Bug Fixes:** every update now shows both sections, and the one after an upgrade can be reopened from Settings.

### Bug Fixes
- Discover no longer crashes when a pick reason contains a dash or a colon.
- Trends no longer flashes fake zeros while it computes, and keeps the last result on screen.
- Play counts use one comma format and always say plays.
- The Now card no longer contradicts itself between the last scrobble and the queue badge.
- Long setting names wrap instead of truncating, and the navigation pill stays opaque over content.
- The History date scrubber has a full-size touch area, and the How-to text matches the current screens.
- A temporary keystore problem no longer deletes your saved account keys.
- The ListenBrainz token is no longer kept in plain text.

## [0.432] - 2026-12-18
- **Trends and picks follow your real listening:** the app now checks your ListenBrainz history against what it holds. Listens that reached ListenBrainz with past dates (history importers, offline scrobblers) were never pulled in before; they are now. Refresh and Sync re-read the last 30 days, and a full catch-up of older history runs in the background until it matches. Trends and the "already heard" filter now cover your whole history with no row cap.
- **Background sync:** every 6 hours, even when the app is closed.
- **Daily update check:** once a day the app looks for a new version and sends one notification per release. Tap it to install. Switch it off under Settings > Help, Updates & About.
- **Find Similar works for every artist:** it no longer needs an account or a single source. Similar artists come from several sources, new ones first, with tracks added when ListenBrainz is connected.
- **Album and track pop-ups describe the album or track:** they no longer show the artist's biography. If no page describes the release, a short line of release facts is shown.
- **Reasons read cleanly:** "Because you love Jazz: jazz" is now "Because you play a lot of Jazz", and repeated words in reasons are removed, including on saved picks.
- **Discover cards:** every card in a row is the same height, so Play and Save never clip or overlap.
- **Tidying:** dangling dashes in Throwbacks and recent plays removed; a leftover debug line under Discover removed; extra room under the last row so the bottom bar never covers buttons.

## [0.431] - 2026-12-17
- **Album of the Day facts:** with a Discogs token the card now shows the facts that matter: record label, the players (instruments), producer and engineer, and the recording note when Discogs has one. The same details are in the full pick sheet with the rating.

## [0.430] - 2026-12-17
- **Today's Picks (new):** an **Artist of the Day** and an **Album of the Day** at the top of Discover. They follow the genres and styles in your own scrobbles, and some days are an artist or album you already know ("You've played them 12 times. A good day to revisit.") and some are new to you. With little history they come from a bundled list of landmark artists and albums. Same picks all day, new ones at midnight, never repeated within 60 days.
- **Cleaner cards:** the gap under artist names is gone, artist and album descriptions are whole sentences, and "Why this pick" is a small footnote under the description. Source names no longer appear on cards or pop-ups.
- **Today in Music History:** a better mix (performances and releases, not just birthdays), a genre on each card, your own artists first, and plain wording ("Released 47 years ago").
- **Faster, calmer refresh:** a full refresh takes about 25 seconds (was about 60), keeps your scroll position, shows progress, and a failed refresh never replaces good picks. Trends no longer recomputes when nothing changed.
- **Onboarding:** ListenBrainz and Discogs now have a clear 3-step flow (open the site, copy the token, paste it with one tap). Discogs is framed as optional, with a gentle once-a-week nudge on Discover.
- **Recommendations:** artists several services agree on rank first; New Releases hide demos and rough mixes; collector counts read "In 63.4k collections".
- **About and Credits** are restructured into clear sections.

## [0.429] - 2026-12-16
- **Discogs, much richer (needs your free Discogs token, optional):** Discover cards now say how many collectors own or want an album ("Rare" when want clearly outruns own). Albums gain personnel, session notes and the Discogs rating. Your Discogs **wantlist** appears in Albums Worth Hearing and your **collection** seeds Recommended Artists. Setup is a new step in the guided walkthrough, and the Discogs connect sheet explains the benefits.
- **Today in Music History:** tested against 12 real dates. The old filter matched pieces of words, so cyclists, a mountaineer, a volcano and a Texas city appeared. Matching is now whole-word, births and deaths need a musical role, events need a musical anchor, atrocity stories are skipped, and a song's own page is used instead of a city's. Cached days are rebuilt once.
- **Under the hood:** the saved Discover picks carry the new rules version. 67 unit tests.

## [0.428] - 2026-12-16
- **Covers:** ListenBrainz / MusicBrainz / Cover Art Archive are tried first, then Spotify's public oEmbed (when a listen has a Spotify link), then iTunes, Deezer and Discogs; artists also try Wikipedia. Every source must match the artist and album, so wrong covers (for example a different album by the same artist) are rejected, and a source that fails no longer ends the search. Wrong covers saved by older versions are dropped once.
- **Recommendations:** Recommended Artists and Because You Listen now cross-reference ListenBrainz similar artists, Last.fm (if connected), Music Map and Deezer. Artists several sources agree on rank first, cards say which sources agreed, and artists far from the seed on the genre map are dropped. Recommended artists no longer borrow the seed artist's genre tags. Music Map can be switched off in Settings.
- **Today in Music History:** no longer all birthdays; at most two of any one kind in the first picks. The year and name are no longer repeated on the card.
- **Throwbacks:** new **Shuffle** button on the Trends tab.
- **Consistency fixes:** the Listening Palette and Genres card share one definition of your genres; Players states how many plays include player info; shares never show 0% for a non-zero count; "Today: 25 scrobbles" uses real plurals; Spotify shows as "Spotify" everywhere, including View all; Discogs format strings ("Vinyl, LP, Album") are hidden; the duplicate Settings header is renamed General; Now, Trends and Discover have room above the floating pill; one rule removes repeat rows on both Now and View all.
- **Under the hood:** the cover cache and saved Discover picks carry a rules version so a fix is never hidden behind old cached results. 62 unit tests, including tests for these rules and a stress test of the recommendation pipeline.

## [0.427] - 2026-12-16
- **Space-saving buttons:** short actions now sit side by side in equal-width pairs instead of one per row. Pick sheet is a 2x2 grid (Play / Save, Dive Deeper / Find Similar) with Hide beneath; genre sheet pairs Explore with Dive Deeper; local pick sheet pairs Play Local with Stream; the guide pairs Get Token with Connect Services. All use 48dp height and 8dp gaps.

## [0.426] - 2026-12-16
- **Cleaner build:** the release APK is now a proper non-debuggable, shrunk build (3.5 MB instead of 15 MB), signed with the same key, so it installs over the current app and keeps your data. Aimed at avoiding the Play Protect "harmful app" block. Not guaranteed: Play Protect gives no reason.
- **Missing covers fixed:** a rate-limited or failed lookup was being remembered as "no cover exists" for 24 hours (this left the saved Listening Crate covers blank). Failed lookups are now retried, iTunes calls are spaced out, and old wrongly-cached misses are cleared once.
- **Dive Deeper:** now opens your default browser directly instead of the Wikipedia app.
- **Wording:** guide and walkthrough text matches the new short button names.

## [0.425] - 2026-12-16
- **Shorter buttons:** action buttons no longer repeat the artist or album name. Pick sheet: **Play**, **+ Save** / **Remove**, **Dive Deeper**, **Find Similar**, **Hide**. Genre sheet: **Explore**, **Dive Deeper**. Setup buttons: **Get Token**, **Get API Key**, **Connect Services**. Local pick sheet: **Play Local**, **Stream**. Cards use **+ Save**; **Sync now** is **Sync**.
- **Faster covers:** covers for the first picks in each row are fetched ahead of scrolling, up to five lookups run at once, and covers fade in instead of popping in.
- **Smoother swiping:** the tab now follows your finger while you swipe between Now, Trends and Discover, springs back if you let go early, and a shorter swipe or flick is enough to switch.

## [0.424] - 2026-12-16
- **Faster images:** covers and photos are now kept as small decoded thumbnails on disk (instant on the second view, no network), downloads and metadata lookups no longer queue behind each other, and the in-memory image cache is about 2.5x larger. "Clear cache" and the cache size limit include the thumbnails.
- **Public-repo hygiene:** the bundled sample library seed was removed (fresh installs start with an empty taste seed; existing installs keep theirs). Privacy text now states the daily update check, the lookup services' view, and the image cache accurately; added PRIVACY.md, SECURITY.md and a trademark note.
- **Portrait only:** the app is locked to portrait (landscape navigation and pills were unreliable).
- **Header icon:** the in-app top-right mark now matches the new launcher icon (it still showed the old note).
- **Terminology:** Trends cards are now simply **Genres** and **Styles** (no more "Standard Genres" / "Specific Styles").

## [0.423] - 2026-12-16
- **Icon:** full vinyl-record backdrop (grooves, sheen, centre label) with a bolder Dynamo bolt on top. Themed (monochrome) icon updated to match.

## [0.422] - 2026-12-16
- **Streaming Services umbrella:** Players settings now has a **Streaming Services** group (Spotify, Apple Music) beside **Local Players & Radio**, with a **ListenBrainz Music Services** shortcut. Guidance now says Spotify can record listens on ListenBrainz (keep it OFF here to avoid duplicates), while Apple Music links there for playback only (keep it ON here).
- **New icon:** record with a gradient rim, plus a proper single-colour themed (monochrome) icon.
- **Listening List:** Export CSV / Export JSON buttons now sit at the end of the list instead of the top.
- **Wording:** plain-language settings text ("cache size" not "LRU"), consistent "Always ask" labels, shorter Spotify import summary.
- **OTA hardening:** update downloads must be HTTPS from a GitHub host (every redirect hop is re-checked), are written to a temporary file, size-checked, then renamed; FileProvider exposes only the update folder.
- **Public-repo hygiene:** fixture tests no longer embed a personal path (set `DYNAMO_TEST_SAMPLES` to run them).

## [0.421] - 2026-12-16
- **Primary -> Secondary Settings Hierarchy:** Reorganized Settings into 6 primary sub-screens (`Accounts & Destinations`, `Players & Playback`, `Appearance & Navigation`, `History, Imports & Export`, `Permissions, Battery & Cache`, `Advanced Track Filters`) plus `Help, Updates & About`.
- **About, Privacy Policy & Onboarding Consent Gate:** Replaced standalone `Credits & Licenses` row with **About** (housing **Privacy Policy**, **Credits & Data Sources**, and **View Source on GitHub**). First-run onboarding now presents a warm welcome message, a **Read Privacy Policy** button, and a required consent checkbox before proceeding.
- **Default Local Music Player Picker:** Deduplicated Poweramp package variants and expanded the picker to list the top 4-5 popular local players (`Poweramp`, `PlayerPro`, `Musicolet`, `Oto Music`, `Pulsar`).
- **API User-Agent & Citation Compliance:** Standardized all 30 network `User-Agent` headers to `DynamoScrobble/0.421 (https://github.com/brownkemosabe/DynamoScrobble)` across MusicBrainz, ListenBrainz, Cover Art Archive, Discogs, Wikipedia, Last.fm, and OTA checks.

## [0.420] - 2026-12-16
- **Broad Player Support & Notification Switcher:** Renamed Poweramp toggle to `Local Music Player (Poweramp, PlayerPro, etc.)`, expanded `MediaSession` / notification listener support to standard local players (PlayerPro, Musicolet, Oto, GoneMAD, Pulsar, BlackPlayer, Neutron, Symfonium, foobar2000, Retro Music, Samsung Music, VLC), added **Tidal** (`com.aspiro.tidal`) scrobbling & search routing, and added a **Listening** action button on the persistent notification launching `LocalPlayerChooserActivity` (`PendingIntent.getActivity`, Android 12+ trampoline-safe).
- **Branding & How-To-Use:** Updated tagline to `"Listen deeper, discover further."` across app strings, onboarding, and README; added direct clickable buttons in **How to Use** to open ListenBrainz User Token settings and ListenBrainz Music Services (Spotify linking).
- **90Hz/120Hz & Low-Animation-Scale Optimization:** Hardware-layered `transitionToPanel` respecting `TRANSITION_ANIMATION_SCALE` (crisp 105ms at `0.5x`, instant at `0x`), shared `RecycledViewPool` (`maxRecycledViews = 24`) with prefetch in Discover, and `setHasFixedSize(true)` in History.
- **Listening List Export (`ListeningListExporter`):** Added **Export CSV** (`title,artist,album,timestamp,mbid`) and **Export JSON** inside the Listening List filter bar and Settings, compatible with Soundiiz, TuneMyMusic, and Playlist Buddy.
- **Discover Upgrades:** Deeper **Today in Music History** (concerts, 5/10/25+ year album milestones, awards, anecdotes across Wikipedia/Discogs/ListenBrainz); **Single-Nest Recommended Artists Carousel** (Play/Save expands one related-artist dropdown directly beneath, strictly capped at 1 layer); **Albums Worth Hearing** now filters by un-scrobbled status; **Deep Cuts** queries from the user's overall taste palette; local-vs-streaming secondary flyout on Discover song Play; fixed duplicated `"Artist Name - Artist Name"` Play search string via `DiscoveryEngine.buildPlaySearchQuery`.
- **Backend Metadata Cross-Verification & LRU Cache:** Added `ArtworkRepository.crossVerifyTrackAlbum` (MusicBrainz + Discogs + Wikipedia 2-source consensus before fetching cover art) and configurable LRU cache ceiling (32–256 MB) + manual **Clear cache** with size readout in Settings.
- **Battery & Guided Walkthrough:** Tightened short wake locks to 12s, and added a 5-step interactive spotlight walkthrough (`SpotlightOverlayView` + `GuidedWalkthrough`) with a Settings sandbox replay trigger.
- **README & Licensing:** Rewrote `README.md` with annotated setup screenshots (`docs/screenshots/`) and a complete GPL-3.0 / API / asset attribution & compliance audit.
- **Compact Detached Navigation Pill & Expanded Appearance:** Replaced the full-width docked nav bar with a compact, space-optimal `244dp x 62dp` detached pill (`16dp` bottom margin, `#14151B` AMOLED surface + `#262A36` rim) and expanded **Appearance & Playback** in Settings with **Navigation bar style** (`Detached Pill`, `Liquid Glass Pill`, `Classic Docked`), **Glass frost intensity**, **Show navigation labels** (compact icon-only toggle), **Accent-tinted glass border**, plus separate **Default streaming app** and **Default local music player** pickers.
- **In-App GitHub Releases OTA Updater (`GitHubOtaUpdater`):** Added MicroG RE-style self-update checking, progress-bar APK download, and `FileProvider` installation directly from `brownkemosabe/DynamoScrobble` GitHub Releases (manual **Settings -> Check for updates** + 24h silent check).

## [0.411] - 2026-12-15
- Dive Deeper now resolves a real page: Wikipedia article (checked to be about a musician) -> Discogs artist page (only if the profile is 120+ readable characters) -> MusicBrainz artist page -> open web search. Genres: Wikipedia, then web search. Toast names the destination.
- Notification Access: plain-language disclosure dialog before Android's settings screen.
- Refresh no longer overwrites good cached picks with an empty result.
- ForegroundService: a refused background start now stops cleanly instead of crashing.
- TextFix keeps ZWJ/ZWNJ (needed for emoji and Persian/Indic text).
- Release signing reads RELEASE_STORE_* from ~/.gradle/gradle.properties; no secrets in repo.
- README: Listening Palette wording. Removed the stale nested repo/ copy; old APKs moved to releases/archive/.

## [0.410] - 2026-12-15
### Pre-1.0 polish from on-phone review
- **Uniform cards:** every carousel card has the same height; Play/Save row pinned. Buttons and sheet actions grow with their text (wrap_content + 48dp minimum) instead of fixed heights.
- **Junk characters fixed:** new `TextFix` cleans mojibake, HTML entities, stray markup and replacement characters on all picks, History, Now, Spotify imports and Discogs bios. Discogs bios resolve `[a123]` artist links and drop sentences that lost a name; text is shortened at word boundaries.
- **Dive Deeper works:** opens a Wikipedia search in the default browser (not an app that claims the link). New "Find more like X" button keeps the in-app lookup. Genre sheet gets a read-about button. Liner and genre sheets scroll and open expanded.
- **More album art:** added Deezer album and Cover Art Archive fallbacks, iTunes song/artist variants; one-time clearing of cached "no art" results.
- **1.5x recommendations:** larger limits across Recommended Artists, Albums, Because You Listen, Deep Cuts, Deep Dive and genre explore.
- **Subtitles describe what to expect** and no longer name data services. Redundant "Artist"/"LP" corner labels removed (year only).
- **Credits & Licenses** in Settings > Help & Troubleshooting.
- **Listening Palette** replaces "How your taste is shifting": qualitative summary of dominant genres and styles, this week vs usual, breadth, rising genres, repeat artists and time of day.
- Tests: new `TextFixTest`. Fixed a triple-pasted `clearNegativeArtworkMisses` from an interrupted earlier edit.

## [0.400] - 2026-12-15
### Review-Guided Upgrade (Record-Store Carousels, Artwork Pipeline, Distinct Styles & Music History)
- **Discover Record-Store Carousels (`SettingsDiscover`, `item_crate_section.xml`, `item_crate_card.xml`):** Replaced the flat vertical recommendation feed with horizontal vinyl/sleeve carousels organized by musical dimension (`Today in Music History`, `Recommended Artists`, `Albums Worth Hearing`, `Because You Listen`, `New Releases`, `Styles, Bridges & Eras`, `Listeners Like You`, `Deep Cuts`, plus pinned `Your Listening Crate`) using a shared `RecycledViewPool` and tap-to-open **Liner Note Sheet** (genres, styles, layered provenance story, Discogs artist bio, Play, Save, Dive Deeper, and Hide).
- **Horizontal Carousel Gesture Guard (`SettingsActivity.isPointInHorizontalScrollable`):** Prevented horizontal tab swipes from hijacking horizontal `RecyclerView` carousel scrolling.
- **Native Zero-Bloat `ArtworkRepository` & Live `MediaMetadata` Covers:** Added bounded `LruCache` + OkHttp 40 MB cache + SQLite DB v6 `artwork_cache` (30d positive TTL, 24h negative `MISS` cache, 2,500-row LRU cap). Live Now Playing captures `MediaMetadata` album art directly from `PowerampNotificationListener`; History and Discover rows load `MediaStore` thumbnails -> iTunes Search album art -> Discogs covers -> Deezer artist portraits (`picture_medium`).
- **Strict Genre vs Style Separation (`TagEnrichmentEngine`, `TrendsCalculator`, DB v6):** Split combined umbrella buckets into canonical Standard Genres (`Rock`, `Alternative`, `Jazz`, `Blues`, `Soul`, `Funk`, `Folk`, `Electronic`, `Ambient`, `Pop`, `Hip-Hop`, `Metal`, `Classical`, `Reggae`, `Indian`, `World`) while keeping **Specific Styles** (`Modal Jazz`, `Post-Bop`, `Progressive Rock`, `Post-Rock`, `Neo-Soul`, `Hindustani`, etc.) in their own isolated chip cloud and card taxonomy.
- **Zero-Key Engines (`DiscoveryEngine`):** Added Deezer `/search/artist` & `/artist/{id}/related`, MusicBrainz `artist-rels` collaborator/sideman bridges, iTunes recent releases (`2024+`), Discogs era queries (`year=1958-1974` / `1970-1998`), and **Today in Music History** (`music_history_events`, combining filtered Wikipedia OnThisDay REST events with deterministic genre/artist milestones).
- **Unified Taste Seeding (`CatalogSeedRepository` & `SpotifyImportParser`):** Bundled `assets/kemosabe_catalog_seed.json` (`162` artists / `538` owned albums) merged with on-device `MediaStore.Audio` library scans and Spotify `Follow.json` / `YourLibrary.json` file imports, automatically excluding already-owned albums from `Albums Worth Hearing`.
- **Listening History Framing (`HistoryActivity`):** Added `46dp` rounded album thumbnails alongside source color badges and elevated `#0D0E12` top bar framing so Android's status bar stays clearly distinct above `#000000` AMOLED rows.

## [0.390] - 2026-12-15
### Refactored & Added (Review-Guided Architecture & Full History Ledger)
- **Singular Settings Screen (Top-Right Gear):** Moved every preference, account setup, player toggle, appearance/accent theme selector, default music app picker, History & Imports row, permissions, How to Use, Playback & Sync Activity, and Advanced Track Filters into one unified **Settings** section opened via the top-right gear icon (`btn_open_settings`), retiring the overflow `⋮` menu and separating `Now`, `Trends`, and `Discover` cleanly.
- **Full-Screen Exhaustive History (`HistoryActivity`):** Replacing the 50-item BottomSheet, **Recently played -> View all** now opens a full-screen `RecyclerView` paged in 300-row SQLite keyset batches (`listened_at < ? OR (listened_at = ? AND id < ?)`) across your entire scrobble history until exhausted, with a persistent right-edge scrollbar, interactive `MMM yyyy` date scrubber, text search, and source filter chips.
- **Symmetrical `History & Imports`:** Paired `Sync ListenBrainz history` and `Sync full ListenBrainz history` with `Sync Last.fm history` (rate-limit/HTTP 429 safe with persisted timestamp cursor), and paired `Import Spotify history` with `Import Apple Music history`.
- **Discover `Deep Cuts` Mode + Single `Refresh`:** Replaced the clashing top `Deep Cuts` button (`btn_crate_dig`) with a `Deep Cuts` filter chip backed by your own SQLite 1-3 play long-tail archive plus classic labels, leaving `Refresh` as the single non-destructive refresh action scoped to the active mode.
- **Horizontal Tab Swiping (`SettingsActivity`):** Added smooth directional swipe gestures across **Now <-> Trends <-> Discover** while preserving horizontal chip-bar scrolling and Settings navigation isolation.

- **Now Tab Focus (`SettingsNow`):** Moved Settings out to its own top-right gear destination; added Today's Session pulse (`Today: X scrobbles`, active destinations & watched players, 1-tap `Activity`) and expanded `Recently played` to 8 items + unlimited `View all`.
- **Distinct Genres & Accurate Players (`TrendsCalculator` / `DynamoDbHelper` v4):** Split `Jazz, Soul & Blues` into distinct `Jazz`, `Soul`, and `Blues` groups (DB v4 migrates existing pillars cleanly); excluded non-player cache labels (`ListenBrainz`, `Last.fm`) from `Players` while attributing rows carrying `spotify_uri` / `origin_url` to their real playback app.

## [3.8.6] - 2026-12-15
### Changed
- **Genres stay plain:** Trends "Your Music Mix" shows only real genre groups (Rock & Alt, Jazz, Soul & Blues, Electronic & Ambient, Acoustic & Singer-Songwriter, Indian & World, Pop & Hip-Hop). Mood labels such as "High-Energy & Anthemic" and Every Noise cluster names no longer appear. Discover's "Because you love ..." reason also uses these names.
- Taste-shift text says "more upbeat / more mellow" instead of "higher energy / calmer and more atmospheric".

## [3.8.5] - 2026-12-15
### Changed (code health; no behaviour change intended)
- **Strings:** all layout text and Activity UI strings moved to `strings.xml` (format arguments typed, lint clean).
- **SettingsActivity split** from ~2.4k to ~630 lines; Now, Trends, Discover and sheet/menu code now lives in `SettingsNow.kt`, `SettingsTrends.kt`, `SettingsDiscover.kt`, `SettingsSheets.kt`.
- **How to Use** rewritten in plain language (no "Pillars/Themes/Lateral neighbors").
- **Discogs** artist names no longer show `*` or `(2)` markers.

## [3.8.4] - 2026-12-15
### Fixed / Changed
- **Discover accuracy:** a Discogs style search now keeps only releases focused on that style, so crossover albums (e.g. Graceland as "afrobeat") no longer appear.
- **History database v3:** unique index on (source, artist, title, time) blocks exact duplicate rows; existing duplicates are removed during upgrade. A newer database no longer crashes an older build.
- **Touch targets:** every button is at least 48dp.
- **Smaller app:** release builds shrink code and resources (R8). New `r8check` build type for device-testing the shrinker.
- **Discover cards:** removed the redundant "Apps" button; Play asks which app when no default is set.
- **Default music app** moved out of the Discover header into the ⋮ menu ("Default music app: <name>"). Discover's header is now just Deep Cuts and Refresh.

## [3.8.3] - 2026-12-15
### Changed (Trends and Discover)
- **Discover categories use familiar names:** Something Different, New Releases, Because You Listen, Weekly Picks, Listeners Like You, Deep Cuts. Reasons read as plain sentences ("Because you listen to X", "Played by listeners with a taste like yours").
- **New source - ListenBrainz collaborative filtering:** recommendations from listeners with similar taste, limited to tracks you have not heard.
- **Discover loads instantly:** last picks are cached and shown on open, refreshed quietly when older than 30 minutes. First load shows a status line instead of a blank screen; 75s timeout with a retry message. "All" view mixes categories.
- **Trends:** "How your taste is shifting" is written in plain language. Range chips lead; Sync is a small action beside the cache status. Import Spotify moved out of Trends (menu only).
- **Discover header:** status line on its own row; Deep Cuts / App / Refresh are equal 48dp buttons.

## [3.8.2] - 2026-12-15
### Fixed (review + QA)
- **Scrobble timestamp (`ScrobbleEngine`):** `listened_at` is now the time playback started, not the time the scrobble threshold was reached. Fixes history ordering and cross-source dedup.
- **Repeat scrobbles after auto-sleep (`ForegroundService`):** a track re-attached after the service restarts is no longer scrobbled a second time (last-scrobbled key persists across sleep). Probable cause of the triple Nickelback entries.
- **30-second rule:** tracks of 30s or less are no longer scrobbled.
- **Cross-source scrobble timers:** generation counters are unique across state machines, so one player's timer cannot fire another's.
- **Title/artist normalisation (`TrackNormalizer`):** "feat/ft/with" stripping no longer truncates words such as "Daft Punk", "Lift Me Up", "Drift Away".
- **Last.fm errors:** permanent errors (invalid params, bad signature) are no longer retried forever; temporary ones (11, 16, 29, 429, 5xx) are. A bad row no longer drops its whole 50-item batch.
- **ListenBrainz history sync:** 429/5xx no longer advances the sync cursor (older history was silently skipped); `Retry-After` is surfaced. Usernames are URL-encoded.
- **Importers:** Spotify JSON with wrong-typed fields no longer truncates the import; an unbalanced quote in Apple Music CSV no longer swallows the rest of the file; extra Apple timestamp formats accepted.
- **Credentials:** secrets are never stored in plaintext (fail closed); legacy `PLAIN:` entries migrate to encrypted storage; a reset Keystore prompts re-entry. Backup/transfer rules now exclude credentials and the history database.
- **Network:** `callTimeout`/`writeTimeout` on all HTTP clients.
- **UI:** friendlier copy (no raw server messages, no "LB" jargon, no internal QA lines in the activity log), Back returns to Now, selected tab survives rotation, animations respect the system "remove animations" setting, insets handle cutouts and keyboard, background-restart failures are logged in plain language.
- **Repo:** older APKs untracked (history keeps them; latest stays in `releases/`), CI workflow template in `docs/ci-workflow.yml.txt` (copy to `.github/workflows/ci.yml`; needs a token with `workflow` scope), README rewritten with a first-5-minutes guide and glossary.

## [3.8.1] - 2026-12-15
### Fixed & Polished (No Phantom Sticky Re-Scrobbles & Front-Facing Labels)
- **Eliminated Phantom Sticky Re-Scrobbles (`ForegroundService`):** Initial sticky `ACTION_TRACK_CHANGED` broadcasts no longer use `AudioManager.isMusicActive` to infer Poweramp playback when another app (Spotify, YouTube, etc.) is playing audio, and stale paused/stopped sticky tracks return early before altering state.
- **No Stale Local Player Banner (`SettingsActivity`):** Suppresses stale ListenBrainz `/playing-now` echoes for local players (`Poweramp`, `YouTube Music`, `TuneIn Radio`) when local playback state shows that player is stopped/inactive.
- **Front-Facing Menu & Settings Labels:** Removed `Built-in QA Audit` from user-facing menus/Settings (kept silent backend validation) and polished overflow menu + Settings labels (`Import Spotify History`, `Import Apple Music History`, `Sync Full Listening History`, `Appearance & Accent Color`, `Playback & Sync Activity`, `How to Use`).

## [3.8.0] - 2026-12-15
### Added & Improved (`⋮` Overflow, Real-Time Scrobble History, AMOLED Accent Themes & Discover Focus)
- **Top-Right 3-Dots Menu (`btn_more_menu`):** Consolidated header utilities and imports into a single clean `⋮` menu (`Import Spotify ZIP/JSON`, `Import Apple Music CSV/ZIP`, `Full ListenBrainz Backfill`, `Theme & Accent Colour`, `Activity Log`, `Built-in QA Audit`, `How to Use`).
- **Apple Music Play Activity Importer (`AppleMusicImportParser`):** Added RFC 4180 CSV/ZIP importer stripping UTF-8 BOM, filtering `PLAY_END` events (`>= 30s`), and falling back to `Container Artist Name`.
- **Real-Time Live Scrobble History (`Now` tab):** Displays your latest 6 scrobbles (including **Instant Local Spotify Live Preview** via `Spotify (Live)` whenever direct Spotify scrobbling is OFF, plus real-time ListenBrainz sync every 15s and on resume without double-scrobbling), `Sync now`, `View all` (50 plays), and duration-aware cross-source deduplication (`DynamoDbHelper`).
- **AMOLED Black + 5 Accent Themes:** Switched dark surfaces to true OLED black (`#000000` bg, `#0A0B0E` cards, `#242834` 1dp strokes) with 5 selectable `ThemeOverlay` accents (`Amber`, `Emerald`, `Cyan`, `Crimson`, `Violet`).
- **Focused Discover Tab:** Removed manual Album Goals from Discover; recommendations keep `+ Save` / `Saved ✓` + Liner Notes `+ Add to Listening List`, and `listening_list` auto-clears matching tracks when scrobbled.

## [3.7.0] - 2026-12-14
### Added (Sonic Bridges & 1-Tap Suggested Album Goals)
- **Sonic Bridges (`DiscoveryEngine.generatePicks`):** Computes the Every Noise `(x, y)` midpoint between your top distinct-genre artists (`Artist A × Artist B -> Bridge Genre`) and pulls bridging tracks into **Builds On**.
- **1-Tap Suggest Album Goals (`btn_suggest_album_goals`):** Queries Discogs landmark albums across your top genre and frontier genre and adds up to 3 albums directly to your **Album Goals** shelf.
- **Trajectory Classification (`TrendsCalculator.computeEvolution`):** Labels your 7d vs 30d sonic shift as `Focused`, `Evolving`, or `Big Shift`.

## [3.6.0] - 2026-12-14
### Added (Album Goals)
- **Album Goals Shelf (`discover_album_goals_container` & `DynamoDbHelper` DB v2):** Opening **Discover** now surfaces your **Album Goals** right at the top with live track-completion progress bars (`heardTracks / targetTracks` auto-counted from `scrobble_history`), 1-tap **Play**, **✓ / Remove**, `+ Add Goal` dialog, and **Set Album Goal** directly from any Discover card's Liner Notes sheet.

## [3.5.0] - 2026-12-14
### Added (Taste Evolution, Sonic Extrapolation, Crate Digging & Liner Notes)
- **Taste Evolution & Sonic Extrapolation (`TrendsCalculator.computeEvolution` & `TagEnrichmentEngine.findExtrapolatedGenre`):** Tracks your 7-day vs 30-day Every Noise `(x, y)` acoustic/energy shift, rising genres, and surging artists in **Trends**, and extrapolates the next unexplored genre along your taste vector in **Discover**.
- **Crate Dig Mode (`btn_crate_dig`):** One-tap serendipity digger pulling rare cuts (`mode=hard`) + Discogs landmark releases by style (`Spiritual Jazz`, `Modal Jazz`, `Afrobeat`, `Krautrock`, `Dub`, `Bossa Nova`, `Desert Blues`) and iconic record labels (`Blue Note`, `Impulse!`, `ECM Records`, `Prestige`, `Warp Records`, `4AD`, `Strut`).
- **Liner Notes Sheet (`showLinerNotesSheet`):** Tapping any Discover card opens its full rationale, BBCode-cleaned Discogs artist profile/liner notes (`fetchArtistBioSnippet`), `Play Now`, and `Dive Deeper on <Artist>`.
- **Expanded Subgenre Atlas & Strict `/qa` Fixes:** Added 20 aficionado subgenres (`spiritual jazz`, `modal jazz`, `soul jazz`, `post-bop`, `cool jazz`, `bebop`, `afrobeat`, `bossa nova`, `krautrock`, `dub`, `desert blues`, `qawwali`, `ghazal`, `dream pop`, `math rock`, `jungle`, `breakbeat`, `minimalism`), fixed `computeEvolution` null-coordinate guard, `findNearbyEnaoGenres` zero-distance exclusion, `generateCrateDigPicks` label-reason precedence, `hasLocalAudioMatch` remaster/wildcard matching, and job-cancelled UI rendering.

## [3.4.0] - 2026-12-14
### Added (Aficionado Deep-Dive & Discogs Landmark Albums)
- **Subgenre Deep-Dive Sheet:** Tapping any **Top Genres & Styles** chip in **Trends** opens an interactive lineage sheet showing matching artists in your library, nearby Every Noise styles (`TagEnrichmentEngine.findNearbyEnaoGenres`), and 1-tap deep exploration.
- **Discogs Landmark Album Recommendations:** Added `DiscogsClient.searchLandmarkReleasesByStyle` (`/database/search?type=master&sort=have`) to surface canonical, landmark albums with release year and label rationale in **Discover**.
- **Auto-Classification of Active Artists:** Trends now prioritizes active 30-day artists first and auto-enriches untagged top artists once per session so `Your Music Mix` fills in with real Discogs/MusicBrainz styles instead of `Unclassified`.
- **Live Saved Count Sync:** `+ Save` / `Saved ✓` now updates `tv_discover_status` immediately.

## [3.3.0] - 2026-12-14
### Added & Improved (Visual GUI, Streamer Chooser & Recommendations)
- **Visual Trends Dashboard:** Replaced plain-text summaries with a 2×2 KPI stat grid (`Plays`, `Listening Time`, `Unique Artists`, `Peak Hour`), a 24-hour Listening Clock bar chart (`TrendsCalculator.hourlyCounts`), color-coded **Your Music Mix** proportion bars, tappable **Top Genres & Styles** chip cloud, multi-color **Players** stacked bar + legend, ranked **Top Artists** bars, and 1-tap Play **Top Tracks**.
- **In-App Streamer Chooser & Default Player:** Replaced unreliable `MEDIA_PLAY_FROM_SEARCH` choosers with `DiscoveryEngine.getInstalledStreamers` + `showStreamerChooserSheet` supporting `Spotify` (`spotify:search:` / `spotify:track:`), `YouTube Music` (including Morphe/ReVanced), `Apple Music`, `Poweramp` (`v3.proxima` & classic), and `Web Search`, plus an `App: Ask / <Player>` header selector.
- **Frontier Discover Feed (`Pathbreaking`, `What's New`, `Builds On`, `Weekly Gems`):** Separated personal-history replays (`Throwbacks & Radio Catch`) into **Trends**, while **Discover** now surfaces only new, never-played music: Every Noise frontier genre leaps (`Pathbreaking`), global/user Fresh Releases (`Fresh`), evolutionary picks building on your Theme/Discogs style/top artist (`Builds On`), and ListenBrainz `Weekly Gems`, with a flicker-free `+ Save` / `Saved ✓` toggle.
- **Swarm QA Button Hardening:** Added `.onFailure` Toasts/fallbacks on intent launches, live `tv_discover_status` count updates, and novice-friendly status pill labels (`Scrobbling`, `Listening (Ready)`, `Ready`, `Setup needed`).

## [3.2.1] - 2026-12-14
### Fixed (Stress-Test Audit)
- **Discogs Enrichment & ENAO Mapping:** Added `artist=`/`release_title=` scoped Discogs search, HTTP `429` handling without poisoning the 30-day cache, automatic Discogs upgrade for previously cached artists, compound-tag splitting (`Folk, World, & Country`, `Funk / Soul`, `Synth-pop`, `Hip Hop`), word-boundary `findEnaoCoord` matching, and 13 additional ENAO genres.
- **Recommendations (`DiscoveryEngine`):** Wired 30-day top genres & Discogs tags into Lateral trend drivers, moved Fresh Releases outside the non-Last.fm `else if` branch with album-aware `MEDIA_PLAY_FROM_SEARCH` extras, deduplicated TuneIn Catch-List before `.take(6)`, added cold-start fallback to historical rows when 30-day rows are empty, and made the `+ List` / `Saved ✓` button toggle cleanly.
- **History Sync & Trends:** Fixed `HistorySyncManager` `lb_last_synced_ts` cursor advance when `maxPages` stops early, increased default sync depth to 10 pages, triggered tag enrichment after Spotify ZIP imports, and fixed `TrendsCalculator` genre-memoization key collision.

## [3.2.0] - 2026-12-14
### Added
- **Discogs API Cross-Referencing (`DiscogsClient`):** Connects an optional Discogs personal access token (`Now -> Destinations & Accounts -> Discogs account`) to verify identity (`/oauth/identity`) and cross-reference release genres & styles (`/database/search?type=release`) inside `TagEnrichmentEngine` alongside MusicBrainz and Last.fm tags.
- **Custom Music Glyph & Adaptive Launcher Icon:** Replaced the default launcher icon with a deep-slate circular backdrop, warm-amber Dynamo orbital arc, and beamed double-note glyph (`ic_launcher_background`, `ic_launcher_foreground`, `ic_dynamo_glyph`).

### Fixed (Bug Hunt & Stress Test)
- **Scrobble Engine & QA Gate:** Fixed mid-track attach past threshold, enforced `DynamoQaGate.verifyScrobble(payload)` inside `onScrobbleCheckTick` before marking `scrobbled = true`, and guarded `extSize` integer overflow in `AudioTagReader.parseId3v2`.
- **Metadata & Normalization:** Fixed case-insensitive `^the\s+` stripping, preserved `"&"` in band names (`primaryArtist` splits only on `;`), narrowed TuneIn `^live` noise regex so real songs like `"Live Forever"` are not dropped, and fixed case-insensitive station-hint matching.
- **Concurrency, Persistence & Boot:** Added `flushMutex` in `ListenBrainzClient` and `lastFmFlushMutex` in `ForegroundService`, wrote `db.insertHistoryBatch` synchronously under `NonCancellable` before network launch, used `FLAG_NO_CREATE` in `cancelAlarm()` with `alarmGen > 0L` guard, and routed `AutoStartReceiver` `BOOT_COMPLETED` through `PulseWakeReceiver.schedulePulse(...)` for Android 15 compatibility.
- **Trends, Discovery & UI:** Decoupled `lb_last_synced_ts` from Spotify imports, added `Instant`/`OffsetDateTime` + `runCatching` guards in `SpotifyImportParser`, memoized per-artist `(enao, pillar, theme)` in `TrendsCalculator`, switched lateral Last.fm picks to `getArtistTopTracks`, added `MEDIA_PLAY_FROM_SEARCH` `<queries>` + `resolveActivity` check, added `executeCancellable` in `HistorySyncManager`/`DiscoveryEngine`, and moved `SettingsActivity` DB calls off the UI thread with lifecycle-safe `BottomSheetDialog.dismiss()`.

## [3.1.0] - 2026-12-14
### Added
- **Default Streamer Chooser:** Replaced hardcoded Spotify button on recommendations and Listening List cards with a **Play** button launching Android's `INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH` chooser (plus web fallback) so any installed music streamer can open the track, artist, or album.
- **Trend-to-Recommendation Provenance:** Every Lateral/For You recommendation computes 30-day Trends (`Pillars`, `Top Artists`) first and surfaces the exact trend driver in its card subtitle.
- **Built-in `/qa` Verification Gate (`DynamoQaGate`):** Validates scrobbles (non-blank metadata, ad/noise blocklist, timestamp bounds, UUID format), verifies recommendation batches (provenance present, canonical dedup, 60-day recent-play filter), and logs sequential UI button actions (`Open Streamer`, `Save to Listening List`) before/after GUI updates. Accessible under **Help & Diagnostics -> Built-in QA audit**.
- **Battery-Safe Pulse Wake (`PulseWakeReceiver`):** Non-wakeup 15-minute `ELAPSED_REALTIME` pulse check (`battery_safe_pulse`, ON by default) wakes `ForegroundService` only if audio is actively playing, and Quick Setup no longer requires disabling Android battery optimization.

## [3.0.0] - 2026-12-14
### Added
- Forked and rebranded as **DynamoScrobble** (`io.github.brownkemosabe.dynamoscrobble`, universal `no-dpi` APK).
- Dual scrobbling to **ListenBrainz** and **Last.fm** (browser token auth + BYOK API key/secret stored via Android Keystore AES-256-GCM, with Last.fm 14-day cutoff guard).
- **5 Players:** Poweramp (`GENRE`/`COMPOSER`/MBID tag reading), YouTube Music, TuneIn Radio (ad/callsign filter), optional Spotify (with remote Spotify Connect & podcast guards), and optional Apple Music (`0->N` duration backfill).
- Fixed `ScrobbleEngine` repeat-1 replay drops and mid-track attach scrobbling; migrated queue/history/tags/Listening List/Pillars to SQLite WAL (`DynamoDbHelper`).
- **Trends Tab:** Incremental ListenBrainz/Last.fm pull + streaming Spotify ZIP/JSON importer (`JsonReader`) + Every Noise `(x, y)` / Last.fm tag waterfall (`Genre -> Theme -> Custom Pillars`).
- **Discover Tab:** Weekly Exploration/Jams, Lateral neighbors, Rediscover, TuneIn Radio Catch-List, **Listening List**, and local Poweramp file matching.
