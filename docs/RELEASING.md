# Releasing DynamoScrobble

The checklist every release follows. It exists because two releases (v0.432 and v0.433) shipped a Discover crash that the old gate missed. The reasons behind each step are in [HISTORY.md](../HISTORY.md).

## 1. Before you build
1. Bump the version in **both** `app/build.gradle` (`versionCode`, `versionName`) and `AppMeta.VERSION_NAME`.
2. Add a `CHANGELOG.md` entry with both `### What's New` and `### Bug Fixes` (write "None in this update." if empty).
3. Update the bundled notes (`BundledUpdateNotes` in `SettingsSheets.kt`) so they match the version.
4. Add to [HISTORY.md](../HISTORY.md): any mistake, fix, feature or abandoned idea from this release, and why.
5. If behaviour that touches data or external services changed, update `PRIVACY.md` and the README.

## 2. Build gate (must pass)
```bash
./gradlew --offline testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest assembleRelease
```
Use JDK 17. Unit tests run on the JVM only, so they cannot catch Android-specific failures (regex engine, SQLite, Keystore, layout).

## 3. Device gate (must pass, on a real phone, over existing data)
```bash
scripts/device_release_check.sh app/build/outputs/apk/debug/app-debug.apk \
  app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
```
It installs over the existing app (no uninstall), runs the on-device tests, then opens Trends, Discover and Now and fails on any crash.

Then install the release build the same way and look at it:
```bash
adb install -r -d app/build/outputs/apk/release/app-release.apk
```
- Open every tab and Settings. Run a Discover refresh to the end.
- Discover focus view: tap a card, Find more like this, then try Back to your picks, the system Back gesture, every filter chip and Refresh. Each must return to your own picks with no "Nothing here yet".
- Play a music video and a non-music video in YouTube (and Morphe if installed). Only the music video may appear in Now and History.
- Compare history totals before and after the install: they must match.
- Optional stress: `adb shell monkey -p <package> -s <seed> --throttle 120 --pct-syskeys 0 --pct-nav 0 --pct-appswitch 0 2000`, then confirm settings and data are unchanged and there is no `FATAL EXCEPTION` in `adb logcat`.

**Never** run `connectedAndroidTest` or uninstall the app on a phone that has real data: Gradle uninstalls the app after connected tests and that deletes the local database. Install with `-r -d` only.

## 4. Commit, push, publish
1. Commit with a plain message. No AI or tool trailer.
2. Copy the exact tested release APK to `releases/DynamoScrobble-vX.Y.Z-debug-signed.apk` (release build signed with the debug key so it installs over existing data; non-debuggable and shrunk). Allow it in `.gitignore`. Keep only the latest APK in `releases/`.
3. Push to `master`.
4. Create the GitHub release, titled `DynamoScrobble vX.Y.Z (alpha)` until 1.0, with the changelog section as notes and **two** assets: the versioned APK and a copy named `DynamoScrobble.apk` (the README download link and the in-app update check use that name).
   Do not tick "pre-release": `/releases/latest`, the README link and the update check skip those.
5. Verify: the downloaded `DynamoScrobble.apk` has the same SHA-256 as the tested APK.

## 5. After
Update [HISTORY.md](../HISTORY.md) if anything surprising happened during the release itself.
