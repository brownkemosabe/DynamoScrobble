# Growing out of the original plugin

DynamoScrobble began as a fork of the ListenBrainz plugin for Poweramp by Isaac Mills (GPL-3.0). This page tracks what is still tied to it.

## Where it stands
Counted with `git blame` on v0.449: about 33,300 lines are ours. 1,219 are from the plugin.
- 709 of those are `lbp_native/` (Rust). The app does not build or load it.
- 126 are Kotlin: `ForegroundService` 77, `SettingsActivity` 40, `AutoStartReceiver` 9.
- The rest are layouts, build files and resources.

## Step 1 - own name (done in v0.450)
- Code lives in `io.github.brownkemosabe.dynamoscrobble`. Theme, project name and log tags follow.
- The listener is `PlaybackNotificationListener`: it watches every player, not just Poweramp.

Two old names stay on purpose, because Android remembers them from earlier installs. `UpgradeNamesTest` guards both.
- `com.example.listenbrainzpoweramp.PowerampNotificationListener`: Notification access is granted to this exact name.
- `com.example.listenbrainzpoweramp.SettingsActivity`: the launcher alias, so home-screen icons survive an update.

## Step 2 - own code
1. Remove `lbp_native/`.
2. Move the Poweramp broadcast handling out of `ForegroundService` into its own source, beside the other players.
3. Rewrite the remaining plugin lines while doing so.

## Step 3 - own footing
1. History that works fully without an online account. ListenBrainz and Last.fm become optional places to send plays.
2. Full history export and import in open formats.
3. Own release signing key, at 1.0. Android will not update across keys, so this needs a backup-and-restore path first.

## What does not change
The licence stays GPL-3.0 and the credit to Isaac Mills stays in `NOTICE`, the README and the app. Rewriting code does not
remove the project's origin, and the git history keeps the original commits.
