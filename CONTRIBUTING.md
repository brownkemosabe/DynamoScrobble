# Contributing

Thanks for helping. This applies to people and to AI coding tools alike.

## Read these first
- [HISTORY.md](HISTORY.md): design decisions, lessons learned, features we dropped, and the rules that came from them. Most bugs here were repeats of something in that file.
- [docs/RELEASING.md](docs/RELEASING.md): the build, device and publish checklist. A release is not done until the device gate has passed on a real phone over existing data.
- [docs/ROADMAP.md](docs/ROADMAP.md): what is planned next and why.
- [CHANGELOG.md](CHANGELOG.md): what shipped in each version.
- [PRIVACY.md](PRIVACY.md) and [SECURITY.md](SECURITY.md): what the app may send, store and promise.

## Ground rules
1. **Test on Android, not just the JVM.** Regex, SQLite, Keystore and layout behave differently on a device. Add an on-device test (`app/src/androidTest`) for anything that depends on them.
2. **Never uninstall or clear data on a phone with real data.** Install with `adb install -r -d`. Do not use Gradle's connected-test tasks; they uninstall the app. Use `scripts/device_release_check.sh`.
3. **Say what a number counts.** No stale or zero placeholders while loading.
4. **One place for a secret**, encrypted. A failed read never means delete.
5. **Make schema changes idempotent** and re-check them on open. Treat caches as disposable.
6. **Recommendations explain themselves with a real fact**, or say nothing. Do not generate blurbs at run time, and never infer identity (gender, race, sexuality) from names or photos.
7. **No personal data in the repo**: no tokens, device ids, local paths or listening data.
8. **No AI or tool trailers in commits.**
9. **Temporary views need an exit.** A view such as Find Similar must not overwrite the data behind the normal view, must show a Back button, and must be cleared by Back, Refresh and every filter chip. Test each one.
10. **One tap, one action.** A button does what its label says and nothing else.
11. **Music gating stays offline and cheap.** Decide what counts as music from metadata and length only. Nothing may poll or wake the app while nothing plays.
12. **Arm every "stop" timer at start.** Do not rely on the event that usually ends a state. Test it by starting the service with nothing playing.
13. **Measure list smoothness** with `adb shell dumpsys gfxinfo <package>` while scrolling; do not guess.
14. **Stress-test filters on the whole real data set**, not the one example in the bug report.
15. **No preference may disable the app's core job** (scrobbling from local players).
16. **Record what you learn.** When something goes wrong or you drop an idea, add a short entry to [HISTORY.md](HISTORY.md) with the reason.

## Pull requests
Keep changes small and say how you tested them (which phone, which Android version, what you opened). Update `CHANGELOG.md` and `HISTORY.md` when the change is user-visible or instructive.
