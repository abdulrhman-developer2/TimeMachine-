# Time Machine — your phone, rewound

> **العربية:** see [README.ar.md](README.ar.md) for the full Arabic version.

**Time Machine** is a personal, local-only Android app that continuously records your phone's screen, so you can go back to any moment of the last 24 hours — even if a message, a post, or a chat was deleted in the meantime. Instead of restoring the chat, you replay the recording.

- **Always-on recording** — 720p / 15 fps video in 60-second segments, a rolling 24-hour window.
- **Background reliability (1.1.x)** — persistent recording intent, a watchdog and gap log with stop reasons, a high-priority stop alert with one-tap resume, resume prompts after boot/unlock/update, a Quick Settings tile, and a HyperOS setup checklist. If recording stops, it says so instead of failing silently.
- **Visual timeline** — one thumbnail per segment; tap to jump to that exact moment.
- **Instant replay** — jump back 30 seconds, 5 minutes, or 15 minutes, from the app or from a notification.
- **Smart markers** — a mark on the timeline when a notification arrives, when you switch apps, or when a call starts/ends. Tap a marker to jump to that moment.
- **Pin moments** — pin an important moment with a short note; pinned moments never expire and their segment is protected from rotation and from the trash.
- **Search** — search by app name, by time ("22:14", "3 hours ago", "yesterday"), by on-screen text (on-device OCR: Latin via ML Kit, Arabic via Tesseract), by pinned notes, and by notification titles.
- **Trash** — after 24 hours, recordings move to a compressed trash copy kept for 7 days, with restore / permanent delete.
- **10 languages** — on first launch the app asks for your language and the whole app switches to it: العربية، English, Español, Français, Deutsch, Português, Русский, Türkçe, हिन्दी, 中文. You can change it later from Settings.

## Privacy — the whole point

- **Local only.** There is **no internet permission** in this app. Nothing is uploaded, nothing is synced, no account, no analytics.
- **Your phone only.** Recordings live in the app's private storage on your device.
- **Video only, no audio.** No microphone is recorded.
- **You approve every recording session.** Android's screen-capture consent dialog appears each time (unless you pre-grant it once with the ADB command in Setup). There is no code in this app that confirms a system dialog for you — no AccessibilityService, no auto-clicking.
- Protected apps (e.g. banking apps) appear black in recordings, as Android enforces.

## Install

1. Download the latest APK from [**Releases**](../../releases) — currently **`TimeMachine-1.1.3-release.apk`**, the recommended release. The 1.1.0 and 1.1.1 pre-releases are published for history only and have known recording bugs; do not install them.
2. Open it with the Android package installer (not a file manager — an APK is a zip-like file, and some file managers open it as an archive instead of installing it).
3. If Play Protect warns you, tap **More details → Install anyway**. The app is sideloaded outside Google Play, so Play Protect may flag it as unknown. The source is right here — read it.
4. On first launch, pick your language, then follow **Automatic setup**: the ADB pre-grant (optional, one-time), battery-optimisation exemption, autostart (Xiaomi/HyperOS), and the marker permissions (notification access, usage access, phone state).

Release updates install over previous release builds (same release key) and keep recordings. They will not install over the earlier debug builds (different signing key); uninstalling a debug build deletes its recordings.

## Build

Binary OCR files are not committed to this repository. Fetch the Arabic
Tesseract data first (see `tools/tesseract/README.md` for its hash), then
then build with the manual script (the Gradle wrapper script/jar are not committed yet, so `./gradlew` does not exist in a fresh clone):

```bash
mkdir -p app/src/main/assets/tessdata
curl -L -o app/src/main/assets/tessdata/ara.traineddata \
  https://raw.githubusercontent.com/tesseract-ocr/tessdata_fast/main/ara.traineddata
./tools/manual-build.sh
# APK: app/build/outputs/apk/debug/app-debug.apk
```

`tools/manual-build.sh` builds with `aapt2` + `kotlinc` + `d8` + `zipalign` + `apksigner` (needs JDK 17, Android SDK platform 35, build-tools 35.0.0, Kotlin 2.0.x). Opening the project in Android Studio should also work; it will generate its own Gradle wrapper.

## Add a new language

1. Copy `app/src/main/res/values/strings.xml` to `app/src/main/res/values-<code>/strings.xml` (e.g. `values-it` for Italian) and translate all 151 strings. Keep every `%1$s` / `%2$d` placeholder.
2. Add the language to `LocaleHelper.SUPPORTED` in `app/src/main/java/com/abdulrhman/timemachine/LocaleHelper.kt` with its native name (e.g. `AppLanguage("it", "Italiano", Locale("it"))`).
3. If the language is right-to-left, it works automatically — the app already supports RTL.
4. Optionally add app-name aliases and "X ago" time patterns for your language in `app/src/main/java/com/abdulrhman/timemachine/storage/Search.kt`.

See [CONTRIBUTING.md](CONTRIBUTING.md).

## Honest limits

- Recording stops when the screen locks or the phone restarts; after boot/unlock a notification offers one-tap resume (fully silent auto-start is impossible for a normal app on Android 15).
- A moment inside the segment still being recorded cannot play yet — the app shows the end of the newest finished segment instead.
- Fast app switches under ~20 s can be missed by the app-change markers (UsageStats is sampled).
- On-screen text search (OCR) reads **Latin/English text (ML Kit) and Arabic text (on-device Tesseract, `ara.traineddata` fast model)**. Arabic accuracy is lower than Latin on small or low-contrast text, and the first full indexing pass is slower (Tesseract takes a few seconds per frame).
- The OCR models are bundled, so the APK is ~23 MB.
- Release builds are release-signed and non-debuggable, without code minification/obfuscation (to avoid risking ML Kit/Tesseract); the app is sideload-only and is not on Google Play.
- 1.1.3 was device-tested by the owner on a Xiaomi 15T / HyperOS. Other devices and Android skins are untested, and aggressive battery managers may still kill recording — the app now alerts instead of stopping silently.

## Changelog

- **1.1.3** — Recommended release. Proactive fixes on top of 1.1.2: a failed pre-swap segment preparation no longer kills a healthy session (rotation retries after 30 s); small valid static-screen segments are kept and playable instead of being quarantined; retention cleanup is serialized; the recording notification chronometer no longer shows the previous session's start. Device-tested by the owner.
- **1.1.2** — Root-cause fix confirmed by on-device diagnostics: one VirtualDisplay per screen-sharing consent, segment rotation/recovery by swapping the recorder surface (`setSurface`), the `setNextOutputFile` path that threw on HyperOS removed, UI recording-state desync fixed.
- **1.1.1** — Pre-release with a known bug, history only: auto-recovery recreated the VirtualDisplay, which Android 14+ forbids, crashing the session. Do not install; use 1.1.3.
- **1.1.0** — Pre-release with a known bug, history only: background-reliability update (watchdog, gap log, stop alert, 60-second segments, Quick Settings tile), but recording stopped in under a minute on Xiaomi/HyperOS. Do not install; use 1.1.3.
- **1.0.0** — First 1.0: UI redesign only, same core features. Deep navy/teal identity with light and dark themes, recording status card with a ring showing the segments that really exist in the last 24 hours, large instant-replay buttons, bottom navigation (Home / Timeline / Search / Settings), filmstrip timeline with color-coded marker filters and cards, search result cards with thumbnails, and a new vector app icon. Installs over 0.2.0 release (same key); will not install over debug builds, and uninstalling deletes recordings. Historical note: at 1.0.0 time the language picker, Arabic OCR, and that exact APK had not yet been confirmed on the owner's real device.
- **0.2.0** — First release-signed, non-debuggable build. Same features as 0.1.6, no minification. It will not install over debug builds; uninstalling a debug build deletes its recordings.
- **0.1.6** — Arabic on-screen text search: on-device Tesseract OCR (`ara.traineddata`, fast model) reads Arabic words from frames and merges them with ML Kit's Latin OCR, so Arabic on screen is now searchable. First indexing pass is slower; Arabic accuracy is lower on small/low-contrast text.
- **0.1.5** — 10 languages, first-launch language picker, language setting, search in all 10 languages (app names + "X ago" time queries), GitHub launch files.
- **0.1.4** — Search by app, time, on-screen text (on-device ML Kit OCR), pinned notes, notification titles.
- **0.1.3** — Smart markers (notifications, app changes, calls) + pinning moments with notes.
- **0.1.2** — Visual timeline with thumbnails + instant replay (−30 s / −5 min / −15 min).
- **0.1.1** — Playback fix (in-progress/empty segments hidden and validated).
- **0.1.0** — First prototype: 24 h rolling recording, compressed trash (7 days), timeline playback.

## License

MIT — see [LICENSE](LICENSE).
