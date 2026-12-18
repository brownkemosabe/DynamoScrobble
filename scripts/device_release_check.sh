#!/bin/bash
# Pre-release gate on a connected phone. NEVER uses Gradle's connected tests (they uninstall the app and wipe data).
# Usage: scripts/device_release_check.sh path/to/app.apk path/to/app-androidTest.apk
set -e
P=io.github.brownkemosabe.dynamoscrobble
APK=${1:?app apk}; TEST=${2:?androidTest apk}
adb install -r -d "$APK" | tail -1
adb install -r -t "$TEST" | tail -1
OUT=$(adb shell am instrument -w $P.test/androidx.test.runner.AndroidJUnitRunner)
echo "$OUT" | tail -5
echo "$OUT" | grep -q '^OK (' || { echo "DEVICE TESTS FAILED"; exit 1; }
# Launch, open each tab, fail on any crash.
adb logcat -c
adb shell am force-stop $P
adb shell monkey -p $P -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1; sleep 4
for x in 543 733 350; do adb shell input tap $x 2292; sleep 6; done
if adb logcat -d | grep -E 'FATAL EXCEPTION|ANR in' | grep -q .; then echo "CRASH DURING TAB SMOKE"; exit 1; fi
echo "DEVICE RELEASE CHECK PASSED"
