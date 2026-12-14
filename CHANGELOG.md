# Changelog

## [3.1.0] - 2026-12-14
### Added
- **Default Streamer Chooser:** Replaced hardcoded Spotify button on recommendations and Listening List cards with a **Play** button launching Android's `INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH` chooser (plus web fallback) so any installed music streamer can open the track, artist, or album.
- **Trend-to-Recommendation Provenance:** Every Lateral/For You recommendation computes 30-day Trends (`Pillars`, `Top Artists`) first and surfaces the exact trend driver in its card subtitle.
- **Built-in `/qa` Verification Gate (`DynamoQaGate`):** Validates scrobbles (non-blank metadata, ad/noise blocklist, timestamp bounds, UUID format), verifies recommendation batches (provenance present, canonical dedup, 60-day recent-play filter), and logs sequential UI button actions (`Open Streamer`, `Save to Listening List`) before/after GUI updates. Accessible under **Help & Diagnostics -> Built-in QA audit**.
- **Battery-Safe Pulse Wake (`PulseWakeReceiver`):** Non-wakeup 15-minute `ELAPSED_REALTIME` pulse check (`battery_safe_pulse`, ON by default) wakes `ForegroundService` only if audio is actively playing, and Quick Setup no longer requires disabling Android battery optimization.
- **Standing Log (`STANDING_LOG.md`):** Added iterations-based standing log synced with the repository.

## [3.0.0] - 2026-12-14
### Added
- Forked and rebranded as **DynamoScrobble** (`io.github.brownkemosabe.dynamoscrobble`, universal `no-dpi` APK).
- Dual scrobbling to **ListenBrainz** and **Last.fm** (browser token auth + BYOK API key/secret stored via Android Keystore AES-256-GCM, with Last.fm 14-day cutoff guard).
- **5 Players:** Poweramp (`GENRE`/`COMPOSER`/MBID tag reading), YouTube Music, TuneIn Radio (ad/callsign filter), optional Spotify (with remote Spotify Connect & podcast guards), and optional Apple Music (`0->N` duration backfill).
- Fixed `ScrobbleEngine` repeat-1 replay drops and mid-track attach scrobbling; migrated queue/history/tags/Listening List/Pillars to SQLite WAL (`DynamoDbHelper`).
- **Trends Tab:** Incremental ListenBrainz/Last.fm pull + streaming Spotify ZIP/JSON importer (`JsonReader`) + Every Noise `(x, y)` / Last.fm tag waterfall (`Genre -> Theme -> Custom Pillars`).
- **Discover Tab:** Weekly Exploration/Jams, Lateral neighbors, Rediscover, TuneIn Radio Catch-List, **Listening List**, and local Poweramp file matching.
