# Project history and lessons

A plain record of what went wrong, what we fixed, what we built, and what we chose not to build, and why. It is written for anyone who contributes or forks: developers, tools and AI assistants. Add to it whenever something instructive happens. Keep entries short, factual and free of personal data (no device ids, paths, tokens or listening data).

Newest first inside each section. Version numbers match `CHANGELOG.md`. The release checklist that came out of these lessons is [docs/RELEASING.md](docs/RELEASING.md); contributor rules are in [CONTRIBUTING.md](CONTRIBUTING.md).

---

## 1. The biggest mistakes, and what they taught us

### 1.1 A crash only a real phone could show (v0.432 to v0.433)
- **What happened.** Discover crashed on the first tap. The cause was a regular expression with a character class starting `[:` next to a later `[^:]`. The JVM accepts it. Android's own regex engine (ICU) rejects it with `PatternSyntaxException`.
- **Why it shipped.** All 212 tests ran on the development machine's JVM, which never uses ICU. They passed while the app crashed.
- **Fix.** Move `:` off the first position in the class. Add `DeviceRegressionTest` (runs on a real device) to run the text-cleaning code on Android's engine.
- **Lesson.** A green JVM test run says nothing about Android behaviour: regex, SQLite, Keystore, layout. Anything that touches those needs a test on a device or emulator.

### 1.2 The Discover crash after the "fix" (v0.433)
- **What happened.** A second Discover crash: `no such table: app_state`. A database already stamped as version 8 by an earlier build lacked the table, so the upgrade step never ran for it.
- **Fix.** `onOpen` now creates the table idempotently (and rebuilds the cache table if its schema is unreadable). Discover's save and load can no longer crash on any storage error.
- **Why we missed it.** The release gate tapped one tab once. A single happy-path tap is not a test.
- **Lessons.**
  - Schema creation must be idempotent and repeated on open, not only in `onCreate` and `onUpgrade`. A version number can lie.
  - Test the upgrade path: install the new build over the old one with its data, then open every tab.
  - A schema check must never be able to crash every launch. Treat a cache table as disposable.

### 1.3 Gradle's connected-test command can wipe user data
- `connectedAndroidTest` uninstalls the app after the run. On a phone with real data that deletes the database.
- **Rule.** Install with `adb install -r -d` only. Never uninstall. Run instrumented tests by hand: install the test APK with `-t`, then `adb shell am instrument -w ...`. `scripts/device_release_check.sh` does exactly this.

### 1.4 Numbers that did not add up are bugs, not noise
- Trends was months behind because incremental sync asked only for listens newer than the newest one held. Listens that reached the server with past dates (importers, other scrobblers) were never pulled in. We found it by comparing the local total with the online total.
- Trends showed plausible zeros for 3 to 8 seconds while computing, and later showed the previous range's numbers under a new range chip. **Lesson:** while loading, show a loading state, never a stale or zero value that looks real. Label every number with what it counts.
- Settings summaries showed a cached count that contradicted the live one. Show counts live, or show them with a timestamp.

### 1.5 Secrets
- The ListenBrainz token was also kept in plain preferences next to the encrypted copy. Removed, with a migration. **Lesson:** one place for a secret, encrypted; grep for every old key name when you move one.
- A temporary Keystore failure once deleted saved account keys. Failure to read must never mean "delete".

### 1.6 Layout: reserving space per line creates gaps
- To make carousel cards equal height, every text line was reserved for the tallest card. A card with no genre then showed a hole between its title and its reason, and the same row looked uneven.
- **Fix.** Reserve one block height per carousel, pack the text at the top, hide blank lines, and let the spare height fall above the buttons. And give every card a real genre (own tags, bundled list, styles, the recommending artist's genre) so lines are not blank in the first place.
- **Lesson.** Equal heights are a layout problem; do not solve them by inventing blank content.

### 1.7 Process mistakes (tools and agents)
- **Agents tapping the wrong app.** An automated phone tester kept sending taps after another app took the foreground. Every phone tap now goes through a guard that aborts unless this app is in front.
- **Random-input testing flips settings.** A monkey run once toggled preferences and started a real backfill. Limit it to this package, no system keys, and compare settings before and after.
- **Stalled helpers.** A delegated agent produced no files for many minutes. If a helper has shown nothing in a few minutes, stop it and do the work directly.
- **Unverified probing.** A few quick calls to a small public service got us rate-limited. Probe once, record what you learned, and stop.
- **Commit hygiene.** Commits carry no AI trailer (the contributor list once showed a tool name). Internal notes stay out of the public repo.
- **Local-only notes.** A standing log with device ids and paths is kept out of git. This file is the public counterpart: lessons only.

### 1.8 What an independent review caught before release (v0.437)
- **Import duplicated synced plays.** The first import design skipped only rows identical to earlier imports, so importing an export of already-synced history would have counted every play twice. Now a play is skipped when the same artist and title exist within 3 seconds from any source.
- **One absurd timestamp could crash Trends on every launch.** A 19-digit nanosecond value became a date billions of years away; sizing a chart array from that span overflowed. Now timestamps are normalised (seconds, milliseconds, microseconds, nanoseconds), anything outside 2000 to tomorrow is rejected, and chart sizing uses 64-bit maths and refuses impossible spans.
- **Cap file size while reading, not before.** Some storage providers report no length, so a size check can be skipped. Count bytes as you read.
- **Do not re-ask for the same empty answer.** An artist with no tags was looked up again on every refresh; empty results are now remembered for a week.
- **Define "already known" from your own listening**, not from every tag the app ever fetched, or the exploration feature slowly starves itself.
- **Lesson.** Ask a reviewer who did not write the code to try to break it, before release. These were all found by reading, not by running.

### 1.9 Reviewing recommendations, and testing on a personal phone (v0.437)
- **Independent reviewers help, and they must be labelled.** Three reviewers written in the style of well-known music critics each found different gaps (junk risk at larger row sizes, whose music a canon leaves out, filler instead of facts). They are style emulations, never quotes. Ask each for a bounded list with file, effort and risk.
- **Compare with a competitor using real listener data.** Putting another service's shelf next to the listener's own history showed what to copy (one coherent facet, lineage) and what we already do better (explaining why).
- **A phone is a personal device.** A notification can cover the screen, and another app can take the foreground. Guard every tap, never tap in other apps or notifications, and do not run two `uiautomator dump` commands at once (they collide and print crash traces that are not the app's).
- **A helper that writes nothing for ten minutes has stalled.** Stop it and write the code yourself; a small, well-understood piece is faster than waiting.
- **Check the data before you tune a feature.** The genre map had no "neoclassical", so the example that motivated Genre Drift could not have worked. Add the missing data, and test the example.

### 1.10 The Find Similar dead end, and fixes that fit one phone (v0.435 to v0.438)
- **What happened.** Find Similar replaced the main picks with its own list and a flag. Filter chips then filtered that list by lane and showed "Nothing here yet", and the only way back was Refresh. The v0.435 fix only added a label. Separately, a nested carousel under Recommended Artists opened on Play and Save, launched another app at once, and re-rendered the whole feed.
- **Root cause.** One list served two jobs (the feed and a temporary view), and the temporary view had no exit of its own.
- **Fix.** A temporary view now has its own state and a Back button. The feed is never overwritten. Back, Refresh, the system Back gesture and every chip clear the temporary view. Only results are drawn, so it is quick.
- **Rules that came out of it.**
  - A temporary view never overwrites the data behind the normal view.
  - Every temporary view needs a visible exit on screen, and every system exit (Back, tabs, chips, Refresh) must reach it.
  - A tap must do one thing. Play plays; it does not also expand a list.
  - Test every filter after entering a temporary view, not only the happy path.
- **Playback gating.** The notification listener already stayed silent when nothing played (the service shuts down 15 s after the last player pauses). It did not read regular YouTube or Morphe at all, so music videos there were missed. It now classifies by text and length only (no network): music signals in, talk, news, gaming, live and very long items out. A non-music item after a song also stops the song.
- **A battery rule with a hole.** "Stop when nothing plays" was implemented as "stop 15 s after a pause event". A service started any other way (queue flush, a wake with no track event) never saw a pause and ran indefinitely; we saw it running with nothing playing. Rule: a timer that ends a state must be armed when the state begins, not only by the event that usually ends it. A song already playing at start gets up to 30 s extra for its track event.
- **Smoothness.** On a real phone (A142P, scrolling Discover) frames were median 11 ms, 90th percentile 19 ms, 4.5% janky, with rare spikes from drawing every row in one frame. Rows now draw one per frame on a fresh view, views fade in, and carousel change animations are off. Measure with `dumpsys gfxinfo` before and after any list change.
- **ICU check, found late.** The new music-gate regexes were first tested only on the JVM, which is exactly the gap in 1.1. An on-device test (`youtubeMusicGateRunsOnAndroidIcu`) now runs them, with hostile input, on Android. Lesson: when a change adds a regex, the on-device test is part of the change, not an afterthought.
- **Release-APK gate (v0.438):** reinstalling the release build over itself left the local history total unchanged (151,341 plays before and after), and a full Discover refresh finished in about 35 s with no crash. A real-video test in Morphe YouTube also passed: a music upload was scrobbled with the artist read from its title, a tech-review video was ignored (not shown in Now or history) and paused the previous song, and the service went back to sleep within 20 s of pausing.
- **Verified on the device:** Find Similar from Album of the Day, then each exit (filter chip, Back button, system Back, Refresh) returns to the untouched picks.
- **Throwbacks and Radio Catch.** A 30,000-row cap and a plain row count made both lists less accurate than Trends. Both now read the whole history in SQL and count plays in 3-minute slots.
- **Not verified here.** This build could not be compiled on the machine that wrote it (no JDK 17). The device gate in docs/RELEASING.md is still required before release.

### 1.11 Non-music in Today in Music History, and a switch that defeated the app (v0.439)
- **What happened.** Boeing 707 and 757 appeared as music history. The filter matched the word "single" in the page description "single-aisle airliner". A stress test of the real filter over all 366 Wikipedia On This Day feeds then found about 15 more: war, a massacre, a tornado, TV premieres, politicians, "a band of warriors", "single county borough", "Song dynasty".
- **Root cause.** Plain words that are also ordinary English were treated as proof of music, and any linked page could vouch for an entry.
- **Fix.** Strong music wording passes on its own. Weak words (single, band, song, opera) pass only when nothing marks a non-music subject (war, government, accident, TV and similar). A page can vouch for an entry only if the entry names it and the person is not mainly an actor, politician or similar. Mass-casualty and crash wording is treated as sensitive. The corpus test is in the repo (`HistoryRelevanceTest.corpusStress`, runs when `OTD_CORPUS_DIR` points at the feeds).
- **Lesson.** Do not stop at the example in the screenshot. Run the rule over the whole real data set and read what passes.
- **A fix that did not reach the screen.** After the filter fix, the phone still showed the old entries: saved entries were reused for 24 hours and carried the same version marker. Rule: every cache of derived data carries a version of the rules that produced it, and any change to those rules bumps it (`HistoryKinds.CURRENT_PREFIX`, `DISCOVER_CACHE_SCHEMA`). Verify a fix on the device screen, not only in tests.
- **Music-only source (0.440).** Wikipedia had no music events at all for 20 December, only births and deaths, so a strict filter correctly left a lane of birthdays. A music-only day list (onthisday.com/music) now fills that gap. Lesson: a feed can be clean and still empty; check coverage, not only precision.
- **Guessing a cover is worse than none.** Music-site events carry no artist, so a cover search by title matched an unrelated album ("Internationale"). Entries without an image of their own now keep a plain placeholder. Screenshots for the README are taken with covers loaded and the status bar cropped.
- **Next:** more music-only sources (thisdayinmusic.com, onthisday.com/music, thecurrent.org, MusicBrainz) are planned as the primary source for this feature, with Wikipedia as corroboration; see docs/ROADMAP.md.
- **A setting that could silently disable the core job.** The Now tab said it was watching only "YT Music, Tidal": the "Local Music Player" switch was off, so Poweramp, the main source, was ignored with no warning. A switch that can turn the core job off is a bug, not a feature. The switch is removed; local players always scrobble. Rule: never gate the app's primary function behind a preference that can be flipped by accident.
- **Pause spam.** Players repeat "not playing" callbacks. Each one woke the service and wrote a log line. A stop is now reported once per play.

### 1.34 Equal icon centres with symmetric side padding on navigation pills (v0.454)
- **Equal text gaps force unequal icon gaps.** On a 3-tab pill (`"Now"`, `"Trends"`, `"Discover"`), equalising clear gaps between label edges made the `Trends` -> `Discover` icon interval 30 px wider than `Now` -> `Trends`, which looked uneven to the eye. Using equal 3-slot icon centres (`translationX = 0f`) with symmetric `8dp` left/right padding (`setPaddingRelative`) and `4dp` top / `14dp` bottom padding on both AMOLED and Liquid Glass pills keeps icon centres equidistant (`115 | 192 | 191 | 116 px`), eliminates overlapping touch boxes, and centres the icon+label blocks vertically (`25 px` top / `26 px` bottom).

### 1.33 The first beta: find the rule, not the example (v0.453)
- **A map of sound is not a family tree.** Genre Drift said "Qawwali sits between Folk and Jazz" because a small hand-made chart put the three close together. Every such sentence now comes from the origins each genre's own Wikipedia page states (`GenreRoots`), checked link by link. Lesson: a figure that is fine for sorting can be false as a sentence.
- **Exclude first, then cut.** Recommended Artists kept the twelve closest names and then removed everyone already heard. On a long history one card was left. Turning the two steps round gave 24.
- **Ask by ID, in bulk.** Genres were searched one artist a second by name, so only a quarter of all plays had one. The recordings a listener played already name the exact artist: one request answers for fifty. It also tells apart artists who share a name ("America" found no neighbours, then sixteen).
- **Settle the cover before showing the card.** Tracks were chosen first and their covers hunted for afterwards, which also let bootlegs through. A radio track now arrives with the sleeve and genre of its own recording, and recordings on releases without a sleeve go last.
- **One cache key, one meaning.** A song without an album, a single, an artist photo standing in, and a picture with its own address all shared the album's key and overwrote each other. Each has its own now. A wrong sleeve saved by an old rule is cleared once, not for thirty days.
- **A song paused after it was recorded was recorded again**, because the service sleeps after 15 seconds and forgot. The pause is now remembered. A play is earned by time listened, so the place it resumes from proves nothing.
- **The tour never mentioned the one permission the app needs**, nor that Android 13 and later greys it out for apps from outside a store. Walk through the first run as a stranger before every release.
- **Read only what is needed.** The listener kept every notification a music app posted. It now reads the player alone, three lines of it, and conversations are refused at system level.
- **Equal slots do not look equal.** The tabs are spaced by the room between icon and name together.
- **One call a second means the whole app.** ListenBrainz look-ups share one gate. Sending plays never waits for it.
- **Do not edit files while lint reads them.** It reported four errors that did not exist.

### 1.32 Bandcamp compliance, Android deep-link check and broken login link (v0.452)
- **What happened.** Step 1 of ListenBrainz onboarding opened `listenbrainz.org/login`, which returns 404 after MetaBrainz moved authentication to the main site flow, and did not state why the User Token is needed. On Bandcamp (`com.bandcamp.android` 3.3.6), `ACTION_VIEW` for `bandcamp.com/search` returned no matching activity, and querying broad MusicBrainz genre tags without a date filter returned pre-2008 acts with no Bandcamp links (0 cards on device).
- **Fix.** Step 1 now opens `listenbrainz.org`, explains that the User Token lets DynamoScrobble scrobble listens, build Trends, and recommend new music, and guides users to **Settings > User Settings**. Play routing targets `com.bandcamp.android` via `MEDIA_PLAY_FROM_SEARCH` (with `ACTION_SEARCH` fallback). Bandcamp recommendations stay strictly on open CC0 MusicBrainz/ListenBrainz data (never scraping Bandcamp), prioritise specific styles and post-2008 artists (`begin:[2008 TO *]`, falling back if empty), preserve `On Bandcamp` cards through `DynamoQaGate` per-lane dedupe, and map compound genre labels (`Soul & R&B`, `Film & Stage`) to real Bandcamp slugs and MusicBrainz tags.
- **Flagged, not changed.** The pre-existing `lookupBandcamp` cover fallback (`ArtworkRepository.kt` / `FastCovers.kt`) reads HTML from MusicBrainz-linked Bandcamp album pages; flagged for owner review against Bandcamp's Acceptable Use Policy.

### 1.28 One play, two dates (v0.451)
- **What happened.** An account held each Spotify play twice: once from the streaming link, dated when the song ended, and once from an import, dated when it began. The import carries no length, so the copy was recognised only when the other one came second.
- **Fix.** `PlayCopies` pairs them: the same moment, a start and an end one song apart, or a paused song with nothing else played in between. One play stands for one copy only, so a song heard twice stays two. Copies leave the figures and lists; the history keeps both. On one history of 151,000 plays, 1.5% were copies.
- **Hiding and deleting must share one rule.** The review before the release found that deleting a play would have brought its hidden copy back. Delete now takes every row the pairing rule joins.
- **Lesson.** Services disagree on what "played at" means. Compare start with end before calling two rows different.

### 1.29 A button must do all it says (v0.451)
- Sync fetched new plays but left parts of the page on copies up to an hour old, and a first fix only looked as if it worked: the shorter lifetime it passed was never read. A reviewer who did not write it found that. Test the promise ("every part is newer than the tap"), not the call.
- A chart taken from a server follows the server's calendar. Artist evolution covered the last finished week and looked frozen. It is now counted on the phone.
- An empty first screen is a choice. The last known page is kept and shown at once, marked as updating.

### 1.30 Measure before and after, and say when nothing changed (v0.451)
- Building less, a shorter animation and a baseline profile were each tried on a slow page and measured. None helped clearly, so none was kept for that reason.
- Equal spacing on paper is not equal spacing to the eye. Three layouts of the navigation bar were tried; the first one won, centred and without the shape behind the chosen icon.

### 1.31 Small traps on release day (v0.451)
- Release notes are shown inside older versions as plain text, so bold markers would appear as asterisks. Write the notes plain.
- In a fork, `gh` may answer for the original project. Name the repository in every release command.
- Screenshots can catch a private notification. Look at each one before it goes anywhere.
- A failed unit test stops the build, and the phone then runs yesterday's app. Check the time of the build before trusting a phone test.

### 1.21 Slow covers were slow doors (v0.451)
- **What happened.** Some covers took 12 to 26 s, or never came. It looked like a queue in the app.
- **Root cause.** MusicBrainz, ListenBrainz and the Cover Art Archive share one address. On the day measured it took 4 to 11 s to open a connection, from a computer too, and then answered in under half a second. The app had 13 separate network clients, opened many connections at once, gave up after 4 s and threw the half-open connection away.
- **Fix.** One shared set of connections, opened one at a time per server, left to finish, and opened when the app starts. Attempts that never connect are repeated.
- **Measured with an empty cache.** Single songs 0 of 12 before, 12 of 12 after, in 7 to 21 s because the server was slow. Small labels 5 of 8 before; 8 of 8, 8 of 8, 5 of 8 and 8 of 8 in four later runs. Albums stay under two seconds.
- **Lesson.** A time that is always the same is usually a timeout. Test the server on its own before changing the queue.

### 1.23 One credit that joined two artists (v0.451)
- **What happened.** Playlists could hold one song twice under two credits. The first rule for "the same song" passed its tests, then joined different artists on a real history: a joint credit matched each of them, and the chain made them one.
- **Fix.** Credits with the same names are one song. A shorter credit joins a longer one only when everything around it agrees.
- **Measured.** 43,016 songs, 1,729 repeats found, no joined pair that fails the rule on its own.
- **Lesson.** A rule that joins things needs a test with three items, and a look at what it joins on real data.

### 1.24 Saved figures need one stamp (v0.451)
- **What happened.** Leaving an artist out changed no play, so parts that remembered only the play count kept old figures: mixes, Throwbacks, and the saved cards after a backup was restored.
- **Fix.** They all follow `historyVersion`.
- **Lesson.** Anything that changes a figure must move the one stamp every saved figure is checked against.

### 1.25 One slow part held up the whole (v0.451)
- **What happened.** Discover was empty after an update: one search took 70 s, the refresh passed its 75 s limit, and everything the other searches had found was thrown away. Trends counted its figures in 0.2 s and drew them 2 to 4 s later, because it waited for Throwbacks, its last section.
- **Fix.** Each search ends at 45 s and hands over what it has. Older picks stay until new ones arrive. Trends draws first and adds Throwbacks after.
- **Lesson.** Tests and reviews missed both. They showed on a phone, on a day when a service was slow. Time what the listener sees, not only the count.

### 1.26 A subtitle that spoke for half its row (v0.451)
- **What happened.** "Because you played A lately" stood over cards that were there for a genre. The owner saw it.
- **Rule.** A heading says only what is true of every card under it.

### 1.27 Show what will be deleted before asking (v0.451)
- **What the review found.** A first version matched listens by time after the listener had said yes. It could have taken a real second play, or missed a copy stamped at the end of the song.
- **Rule.** Anything that cannot be undone is looked up first and named in the question. A listen as close to another play on the phone belongs to that play.

### 1.22 Every figure counted twice (v0.451)
- **Rule.** Each figure has a definition and is counted a second, separate way on a real history. It must match exactly.
- **How.** `MetricsRecountDeviceTest` writes the app's figures to a private file; `scripts/recount` counts them again from the plays. 125 checks over five ranges, no differences. Both files hold listening data: delete them afterwards.
- **Listening time is partly an estimate.** Plays without a stored length count as 3.5 minutes. The screen does not say so yet.
- **A panel that would have been empty.** Albums returned to in a week exist in 34 of 52 weeks. Songs fill the other 18, so the panel is never blank.

### 1.20 A look of its own (v0.451)
- **What was wrong.** Every group sat in the same outlined card, text came in twelve sizes, and one album played through showed the same cover eight times. Nothing led.
- **Change.** Type, space and covers carry the page. Covers are square and uncropped. One accent colour marks what is live, chosen or first.
- **Covers stay small.** Files are 250 px. The layout was made to fit them (136 dp at most), so there is no second, larger download.
- **Top albums** come out of the same pass as the other Trends figures. Editions of one album count together.
- **One type scale:** 12, 14, 16, 20, 24, 28 and one 64 for the lead figure. Contrast was computed, not judged by eye: two colours failed and were changed.
- **Measured on one phone (settled, two runs, same swipes).** Trends: 56 to 59 janky frames against 97. Discover: 74 to 79 against 78, so no real change; its cause is not found. All Time takes about 2.6 s against 2.4 s, the cost of top albums.
- **The first good number was luck.** One run gave 1.8% janky frames; repeats gave about 3%. Repeat a measurement before quoting it.
- **A release id is not proof of an album.** An imported play can carry the id of another release that holds the same song. Joining albums by id alone split one album and could join two, so the title must agree too. A second reviewer found this in the fix for the first finding.
- **A fast path needs an equality test.** The quicker title clean-up was compared with the full rules over thousands of combinations, which caught one slip.

### 1.19 Two cards that came last (v0.451)
- **What happened.** Last 7 days and All time appeared 2.6 to 6.9 s after the rest of Trends.
- **Root cause.** They started only after the report, throwbacks and new-artist count, then waited for each other, and nothing was kept across a restart.
- **Fix.** They start beside the report, load apart, and open from saved figures. A saved copy is labelled as updating until it is confirmed. Streaks and week figures from an earlier day are not shown.
- **Redraws.** Each section remembers what it was drawn from and is skipped when that is unchanged. Changed ones are drawn one per frame.
- **Lesson.** When drawing is spread over frames, a draw can be cut short. Mark the page unfinished first, or half of one range can pass for another.
- **Checked on a phone.** After a restart Trends opens complete, with no gap and no jump. When a play has been added, All time still takes about 3 s to work out, with the last figures shown and labelled.

### 1.18 Making it quick, honest and the listener's own (v0.450)
- **Slow covers were a queueing problem.** Each cover asked MusicBrainz for its own ID, one per second. Asking for a screenful in one request changed the wait far more than any drawing work. On one phone, 24 uncached albums went from 62.9 s (22 found) to 8.0 s (24 found).
- **Then the slow part was the archive itself.** The Cover Art Archive hands each image to a different server, and every one needs a new connection: 2 to 4 s. Wikipedia names 16 album covers in one request and its short description ("1969 studio album by Pharoah Sanders") proves whose album it is. ListenBrainz knows which Spotify track a song is, and that track's public page shows its cover. Both run at once and the first right answer wins. On one phone with an empty cache: 40 of 44 covers in under two seconds, 44 of 44 right by eye. The rest come from MusicBrainz in 4 to 10 s.
- **The first answer is not always the best one.** Streaming catalogues file a song under a collection. When no album is named, the original album gets a moment longer to answer.
- **Read the terms again before leaning on a source.** Apple allows its artwork only beside a store badge, so iTunes is no longer used. Bandcamp asks robots to leave its search alone, so only an album page that MusicBrainz links is read. Discogs images stay out: six hours is too short to keep a cover.
- **A server can show the wrong certificate.** ListenBrainz did, for some connections. The app refuses such a connection and opens another. It never accepts it.
- **Prepare before the tap, not after.** The first playlist menu built each mix when it was tapped. On a 150,000-play history that took seconds, and the owner had moved on. Mixes are now made and stored when the app opens, and a card opens a finished list.
- **A big button is not a feature.** Playlists first sat behind one large button that opened a menu. It is now a row like every other row, with the songs readable on the card.
- **If it cannot be edited, it is a radio.** A playlist needs rename, reorder, add, remove and undo, and it must still be there after a restart.
- **Built for one listener.** The code named one local player for everybody, starter tastes leaned one way, and a catalogue file served one person. Test with a listener who has another player and another taste.
- **Hyphens.** Genre keys with a hyphen (post-rock) never matched the stored tag, so those radios were always empty. Look the tag up; do not rebuild it from a key.
- **A lookup is not a gate for storage.** A play was matched to an ID before it was stored. If Android stopped the app in between, the play was gone. Store first, then look up.
- **A headline is not a song.** "Name - Topic" in a video title looks like "Artist - Song". A plain title now needs proof that the song exists. No answer from the lookup is not a "no": the play waits.
- **Compare like with like.** The first check of a date range against ListenBrainz looked wrong because the server held the same play twice, from two importers. Count both sides the same way before calling a figure wrong.
- **Names Android remembers.** A listener's class name carries the user's permission, and an activity alias carries the home-screen icon. Rename everything else; guard those two with a test.
- **Updating a list on a server.** Add the new songs first, then remove the old ones. A failure half way leaves too much, never nothing.

### 1.17 Root-cause fixes from real-device QA (v0.448)
- **Album art mismatch.** `lookupListenBrainzCover` passed album titles into ListenBrainz's `/1/metadata/lookup/?recording_name=...` endpoint, which matched a single or greatest-hits track instead of the album (*Superfly (O.S.T.)* showed *The Very Best of Curtis Mayfield*). Album lookups now skip the recording endpoint entirely, and both `/1/metadata/lookup/` and `coverFromLbRelease` reject compilation release names (`greatest hits`, `very best`, `best of`, `anthology`) for non-compilation albums.
- **Poisoned empty artist IDs in `Find Similar`.** `lookupArtistMbid` cached `KnownNone` (`""`) whenever `body.isNotBlank()`, including error or non-search JSON bodies. It now caches `KnownNone` only when the parsed JSON contains an `"artists"` array, and `mbid_store_v1` was bumped to `mbid_store_v2` so poisoned entries clear automatically.
- **Slow/failing radio blocking `Find Similar`.** When ListenBrainz `/1/explore/lb-radio` answered `HTTP 500`, the `easy`/`medium`/`hard` loop blocked `radio.await()` for up to 3 × 40 s before showing similar artists that had already returned from `labs.api.listenbrainz.org`. The loop is now capped at `10 s` total, with an immediate `"Finding artists like…"` toast at the tap site.
- **Misleading percentage floor & formatting.** Non-zero shares rounded up to `1%`, making `1` play of `151,517` look identical to `1,829`. `TrendsCalculator.formatShare` now prints `<1%` when `count * 100 < total`; `ui_1fh` uses `%,.1fh` (`10,339.0h`).
- **Trends genre coverage overcount.** `taggedListens` counted any raw non-empty tag instead of a resolved broad genre (`broadGenres.isNotEmpty()`). Fixed, and `artistsByPlays` filters placeholders before `take(60)`.
- **Recycled cover cancellation & Genre Drift.** `ArtworkRepository.bindArtwork` now cancels the previous coroutine `Job` per `ImageView` on rebind (`WeakHashMap`), freeing `lookupGate`/`downloadGate` for visible cards. `Genre Drift` runs all 3 drift genres concurrently and caps each at `1` pick per artist (`Diversify.byBucket`).
- **Hue Sound removed.** The cover-colour picker was removed from Genre Drift (`SettingsDiscover.kt`), `DiscoveryEngine.kt`, `HueSoundTest.kt`, `PRIVACY.md`, and `strings.xml`.
- **Policy & privacy parity.** Removed stale `Deezer`, `Music Map`, `"cover-colour lookups"`, and `"zero analytics"` claims from `PRIVACY.md`, `strings.xml`, `CreditsData.kt`, and `README.md`; added `iTunes Search`, `Cover Art Archive`, `ListenBrainz Labs`, and `Spotify oEmbed` to `SourcePolicy.kt` as `NOT_STATED` without gating live features.
- **Measured on release APK (`A142P`, 151,517 plays).** Trends: 7 Days `36 ms`, 30 Days `40 ms`, 1 Year `217 ms`, All Time `1.9 s`. Discover refresh wall time: `7.8 s` across 9 active lanes (`fresh` 0.8 s, `listeners-like-you` 0.9 s, `recommended` 1.5 s, `weekly-gems` 2.2 s, `genre-drift` 6.2 s, `deep-cuts` 7.8 s, `builds-on` 7.8 s). `gfxinfo` over `8,860` frames: `0.77%` janky, median `8 ms`, p90 `15 ms`.
- **Lesson.** Do not run blind `monkey` on a personal phone: a tap on a link or Back gesture leaves the app. Use `topResumedActivity`-guarded `uiautomator` checks instead.

### 1.16 Check the figure, not just the code (v0.447)
- **Wrong genres.** The first genre group in a fixed order won, so artists were filed away from their top-voted tag. The vote order now decides, on whole words.
- **A query that never returned rows.** Android binds query arguments as text, so comparing `COUNT(*)` with one is always false. Use `CAST(? AS INTEGER)`.
- **Tags that are not genres.** MusicBrainz tags include notes such as a year plus an event. Filter them.
- **Server ranges are not ours.** ListenBrainz "month" and "year" are calendar periods and may not be computed at all: show their dates, or say there is nothing yet.
- **Buttons that depended on perishable data.** The six-hour Discogs rule cleared the genre a button was built from. Keep what the app chose itself.
- **One timeout for two jobs.** A background radio lane can give up after 15 s; a tapped button cannot.
- **Lesson.** Independent review plus a look at real figures on a phone found what passing tests did not.
- **A guess is not a cause.** Missing radio buttons were first blamed on a locked token. The real cause was in the saved data. Read the data before naming a cause.
- **Silent failures.** A button that fails far below the status line looks dead. Say "loading" and "nothing found" where the tap happened.

### 1.15 Where Discover's time went (v0.444)
- **Measured on the phone.** A refresh took 35-46 s. Frame rendering was fine; the time was queueing on two shared limits: MusicBrainz (1 request/s) and Discogs (1 request/s), used by several sections and by cover lookups. Artist-ID lookups were forgotten at each restart, so the "recommended" section took 13 s; with them remembered it takes about 2 s.
- **Changes.** Persistent MusicBrainz ID store (own preferences file, excluded from backup); Discogs response memo (6 h); six sections at once; ListenBrainz radio side by side (two at a time, 15 s cap); album notes capped at 6 s. A warm refresh went from about 46 s to about 28 s. The slowest section is still deep-cuts.
- **Scrobble matching.** Before sending, a scrobble with no recording ID is looked up (ListenBrainz metadata lookup, exact artist and title only, 4 s hard limit). The release ID is used only if its name matches the album played. Weekly check counts unmatched tracks; it does not edit history.
- **Source order.** ListenBrainz is the sync home; recommendation weights now rank Last.fm, MusicBrainz, Discogs, Wikipedia, then ListenBrainz.
- **Known gap.** IDs found at send time are not yet written back to local history, so the weekly count can include them.

### 1.14 A fix that missed the saved copy (v0.443)
- **Unknown artist survived the v0.441 fix.** Today's picks are saved and reused until midnight, so a selection made before the update kept the placeholder. Fix: a saved selection that names a placeholder is discarded and chosen again, and the picker's inputs are filtered too. Lesson: when a rule changes what may be chosen, saved choices made under the old rule need the same check.
- **Play chooser.** It listed every installed streamer as a full-width button. It is now a row of small chips (installed music apps, regular YouTube, web search).
- **Late descriptions.** Detail sheets fetched their text on open. The first cards of each row now fetch quietly, results are remembered for the session, and the sheet reserves space and fades the text in.
- **Speed.** No measurable change was reported after 0.441/0.442. Each Discover section now logs how long it took, so the slow part can be read from the log instead of guessed.

### 1.13 Source policy and motion (v0.442)
- **Which services may feed recommendations.** `SourcePolicy` lists each source with the result of reading its published terms (Dec 2026): ListenBrainz, MusicBrainz and Wikipedia verified; Last.fm and Discogs run on the listener's own key (their pages could not be read in review); Deezer restricted (its terms bar local copies of metadata and need approved access); Music Map has no published terms, so it is off until its operator confirms. Only verified or own-key sources are used, and the consensus ranking ignores the rest. Lesson: a source needs a recorded terms status before it earns a weight.
- **Loading and motion.** Placeholder cards while Discover has nothing to show, a soft per-card tint behind covers that are still loading, a small rise when a view changes, and touch feedback on cards and buttons. All of it stops when Android's animation setting is off. Tab switches, cover fade-in and filter fades already existed and are unchanged.
- **Not verified on a phone yet.**

### 1.12 Stale rows, a placeholder artist and slow covers (v0.441)
- **Unknown artist as Artist of the Day.** Players write "Unknown artist" (or "<unknown>", "Various Artists") when a file has no tag. Those plays were counted as an artist, so the daily picker chose it from the listener's own history. New users with untagged files would hit this sooner. Fix: one rule (`TrackNormalizer.isPlaceholderArtist`) excludes such names from the picker and from recommendation seeds. Lesson: a name from the data is not an entity until it passes a sanity check; filter at the shared data layer, not per screen.
- **Albums Worth Hearing never changed.** The row asked Discogs for page 1 of the most-owned albums of a style, in a fixed order, so the same albums came back whatever was played. Fix: read a different page each day, lead with the last week's style, remember what was shown (14 days) and show unseen albums first, with a fallback to page 1 for small styles. Discover also refreshes after 20 or more new plays (at least 15 minutes after the last refresh), not only after 2 hours. Lesson: if an upstream ordering is fixed, freshness has to come from our side.
- **Slow Today in Music History.** My genre lookups ran one per second inside the refresh, and the two day lists were fetched one after the other. Fix: fetch both lists together, and look genres up in the background after the lane is drawn (saved with the entry). Lesson: never put a rate-limited call on the path the user is waiting for.
- **Slow covers.** Each row asked for 20 covers at once, queuing behind each other and the 1-per-second MusicBrainz limit. Fix: ask for the first 6 per row, the rest load as the row scrolls; the Cover Art Archive size is 250 px, not 500. Covers were already saved on disk as WebP thumbnails after the first load. Network replies have a size limit and an overall time limit.
- **Not verified on a phone yet.** Built and tested on the desktop only; the phone test is pending.

---

## 2. Features we built, and why

| Version | Feature | Why |
|---|---|---|
| 0.453 | Documented genre roots, broad radios, covers and genres by ID, Android's own list to add a player, a tour with arrows | Say only what is true, work for any library and any player, and never leave a new listener stuck. |
| 0.452 | Bandcamp scrobbling, open-data Bandcamp recommendations, ListenBrainz setup URL fix | Support Bandcamp listeners without scraping Bandcamp, and fix the 404 onboarding link. |
| 0.451 | Love, On my shelf, records you return to, artist evolution | Let the listener teach the app, and show devotion as well as volume. |
| 0.451 | One rule for copies and for what is music, one Sync, last known page first | A figure is only useful when it is right, current and there when you look. |
| 0.451 | Any player by tick list, own files first, neutral web search | No single service should be needed. |
| 0.450 | Playlists you can edit, ready-made mixes, playlists from ListenBrainz and files | People should be able to make something from their own history, and take it elsewhere. |
| 0.450 | Song pages, week, streaks, Love, full export, custom dates | Figures are more useful when each one opens to the plays behind it. |
| 0.450 | Radios and artists that follow recent listening | Suggestions should move when the listener does, and lead with names not yet played. |
| 0.449 | Today in Music History restricted to concerts, album releases, and artist milestones | Removes generic stage/Broadway events that had no artist or image, fixing cover sourcing at the root (`wiki9_`, `otd3_`). |
| 0.448 | Cover-art mismatch fix, `Find Similar` reliability, `<1%` shares, privacy/credits parity, Hue Sound removed | Fix root causes seen on real hardware and tighten source/privacy claims. |
| 0.446 | Terms review: Last.fm send-only, Discogs credit and limits | Be compliant with the terms of the services we use. |
| 0.445 | Partial ID matching, history write-back, faster Deep Cuts | Exact-only matching missed tagged and group-credit tracks. |
| 0.444 | Faster Discover, ID matching at send, direct covers, source re-ranking | Measured the slow part and fixed it; matched local scrobbles. |
| 0.443 | Compact play chooser, YouTube option, saved-pick placeholder check | Fix what the first phone test showed. |
| 0.442 | Ranked, terms-checked sources; loading placeholders and touch feedback | Recommendations from sources we can defend, and a Discover that feels responsive. |
| 0.441 | Rotating Albums row, earlier refresh, faster covers | Fresh picks from fresh listening, and a quick first screen. |
| 0.440 | Entry type label on Today in Music History cards | Readers should see at a glance whether an entry is a birthday, anniversary, death or event. |
| 0.439 | Stricter Today in Music History; local players always on | Real-data stress test; the core job must not depend on a switch. |
| 0.438 | Focused Find Similar view with a Back button | Temporary views must never replace the feed or trap the user. |
| 0.438 | YouTube and Morphe music-video gate | Scrobble music videos, ignore everything else, with no battery cost. |
| 0.437 | Import a listening-history file (JSON, JSONL, CSV) | Let people bring history from other apps. Preview first; nothing uploaded; skips anything already synced. |
| 0.437 | Listening activity strip and top-track bars on Trends | Make trends readable at a glance; bars scaled to the most-played track so differences show. |
| 0.437 | Genre Drift row | Show genres that sit next to or between the ones you play (for example post-rock between progressive rock and neoclassical). Uses the bundled genre map and your own history, no account. |
| 0.437 | Rows explain themselves | "New artists close to A, B and C" names your own artists, like a record-store clerk would. |
| 0.436 | Fresher, longer rows | Refresh after 2 h, not 6; rows up to 20 cards; cap of 3 picks per artist; no compilations or bootlegs as "discoveries". |
| 0.433 | Encrypted settings and keys backup, JSPF playlist export, online-account card on Trends, update notes | Open formats and user-held passphrases over accounts. Local numbers and online numbers are shown side by side, never blended. |
| 0.432 | Whole-history sync; daily update check | Trends and "already heard" must cover everything. |
| 0.430 | Today's Picks (Artist and Album of the Day) | Driven by the genres and styles in your own listening, not by specific artists. |

---

## 3. Features we abandoned or deferred, and why

- **Libre.fm as a third scrobble destination (v0.437, dropped).** The API looked Last.fm-compatible, but it could not be verified without an account, probing got us rate-limited, and shipping an unverified write path to a new service was not worth the risk. Revisit with a real test account and a verified auth flow. Everything else in that plan (import, charts) shipped.
- **Floating mini-player, FAB, grid/list toggle (rejected).** The app has no playback engine and no "create" action. Copying another app's controls would have meant fake controls.
- **Listening maps, "first spin" cards and home-screen widgets (not built, v0.450).** Seen in another scrobbler. Maps need location, which this app never asks for. The others add little for their upkeep.
- **Artwork-derived dynamic colour and glass blur (rejected).** Conflicts with the black theme and five fixed accents, and costs frame time.
- **Switching the release signing key (deferred).** Releases are signed with the debug key so they install over existing data. A real key means a one-time uninstall, which wipes data. Do it only before 1.0 and only with a backup path.
- **Recommendation ideas deferred (planned, not built):** see [docs/ROADMAP.md](docs/ROADMAP.md) for the ranked list and the reasoning (top-up of short rows, obscurity ladder, listening-arc ordering, richer credits, canon as a seed, country and scene spread, Hide signals, a lineage row). Each must respect source rate limits and keep a refresh near a minute.

---

## 4. Rules we now follow

1. Test on a real device before release: upgrade over the previous build with its data, open every tab, run the on-device tests (`scripts/device_release_check.sh`).
2. Never uninstall; install with `adb install -r -d`.
3. A number on screen must say what it counts, and must never be a stale or zero placeholder.
4. Schema changes are idempotent and re-checked on open. A cache can always be rebuilt.
5. No secret in two places. No "delete" on a read failure.
6. Recommendations explain themselves with a real fact, or say nothing. No filler adjectives, no run-time generated blurbs (they invent facts).
7. Never infer identity (gender, race, sexuality) from names or photos; use public metadata only.
8. Raise limits in steps and measure refresh time and external call counts.
9. Guard every automated tap with a foreground check. Stop helpers that show no output.
10. Keep personal data, paths and device ids out of git. Keep this file honest: record mistakes as plainly as wins.
11. Trends figures pass a quality check before they reach any screen, and an independent reviewer checks changes to them before release.
12. Read a service's terms before saying anything about compliance. Last.fm is send-only; Discogs data follows the six-hour rule.
13. Listing text is short and uniform, and true for the period it names.
14. Release notes describe what is new and fixed, without reference to past errors. Commits carry no AI or tool trailer.
15. Every section has a purpose and every tap gives something of value. The app favours no single streaming service, and ListenBrainz is the open home for plays from all of them.
16. One play counts once, is credited to where it was heard, and is never lost. Test each build with more than one kind of player.
17. Figures follow the history as it changes, are recounted on start, and match a second, separate count. Music only: spoken audio stays out of them.
