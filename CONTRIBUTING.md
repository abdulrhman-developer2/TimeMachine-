# Contributing to Time Machine

Thanks for helping! This is a small, privacy-first project: everything runs on the user's own phone, with no internet permission, no account, and no data collection. Please keep it that way.

## Ground rules

- **No network, ever.** Do not add an internet permission, analytics, crash reporting, or any code that sends data anywhere.
- **No silent consent.** Never add code that confirms, clicks, or dismisses a system dialog (including the screen-capture consent dialog) on the user's behalf. No AccessibilityService for that purpose.
- **Local only.** Recordings, markers, pins, and the OCR index stay in the app's private storage.
- **Keep it small and readable.** One focused change per pull request, with a short description of what changed and how you tested it.

## How to contribute

1. Fork the repo and create a branch from `main`.
2. Build with `./gradlew assembleDebug` (or `tools/manual-build.sh` if Gradle cannot run) and install the APK on a real device.
3. Test on a real device: start recording, check the timeline, replay, markers, pins, search, and trash. Note in your PR what you tested and what you could not test.
4. Open a pull request in English (Arabic is welcome too).

## Adding a new language (translations welcome!)

1. Copy `app/src/main/res/values/strings.xml` to `app/src/main/res/values-<code>/strings.xml` (e.g. `values-it` for Italian) and translate **all** strings. Keep every `%1$s` / `%2$d` placeholder exactly as it is.
2. Add the language to `LocaleHelper.SUPPORTED` in `app/src/main/java/com/abdulrhman/timemachine/LocaleHelper.kt`, with its native name (e.g. `AppLanguage("it", "Italiano", Locale("it"))`).
3. Right-to-left languages work automatically — the app already supports RTL.
4. Optionally, add app-name aliases and "X ago" time patterns for your language in `app/src/main/java/com/abdulrhman/timemachine/storage/Search.kt`, and a note in the README changelog.

## Reporting bugs

Open an issue with: app version, phone model + Android version, what you did, what happened, and what you expected. Screenshots of the exact message help a lot. Never include your recordings or personal data.
