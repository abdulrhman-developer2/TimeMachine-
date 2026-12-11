# Time Machine 1.0.0

The first 1.0: a UI redesign, with the same core features as 0.2.0. Time Machine is a personal, local-only Android app that continuously records your phone screen so you can replay any moment from the last 24 hours, with a visual timeline, instant replay, smart markers, pinned moments, search by app, time, pinned notes, notification titles and on-screen Latin and Arabic text, a compressed 7-day trash, and a first-launch picker for 10 languages.

## What changed visually

- One deep navy / teal identity, with light and dark themes, rounded cards, and polished buttons, chips and inputs.
- Main screen: recording status clear at a glance, a ring showing the segments that really exist in the last 24 hours (gaps stay gaps — no invented coverage; the segment still recording is red), and large instant-replay buttons (−30 s / −5 min / −15 min).
- Bottom navigation: Home / Timeline / Search / Settings, over the existing screens.
- Filmstrip timeline, color-coded marker filters and marker cards (notifications, apps, calls, pinned).
- Search result cards with a thumbnail of its segment, its time and type.
- Playback, setup, language picker and dialogs share the same theme; new vector app icon. Arabic RTL and all 10 languages preserved.

No new features were added in this release, and data formats and permissions are unchanged.

Privacy: local only, no internet permission, video only, and Android asks for your consent for every recording session. There is no code that confirms a system dialog for you.

## Upgrade note

1.0.0 uses the same permanent release signing key as 0.2.0, so **it installs over the 0.2.0 release**. It will not install over the earlier debug builds, and uninstalling the app deletes its recordings.

## Honest limits

- This is called 1.0.0 for the UI milestone, not because of extended stability testing: the 0.1.5 language picker and 0.1.6 Arabic OCR features have not yet been confirmed on the owner's real device, and this exact APK has not been device-tested.
- No code minification or obfuscation, to avoid risking ML Kit/Tesseract.
- OCR native libraries are arm64-v8a only. Arabic OCR accuracy is lower on small or low-contrast text, and first indexing is slower.
- Recording stops when the screen locks or the phone restarts; resume needs a tap and your consent.
- Sideload-only and not on Google Play; Play Protect may warn about an unknown sideloaded app.

APK: `TimeMachine-1.0.0-release.apk` (24,466,775 bytes)
SHA-256: `211dee59295707bfe45fe376308a6ba9482900dd6389a340665c6f0e232c4dde`
Release certificate SHA-256: `ec5a9d573eff01b532224bf4555b279148d72f5cd2e7e38627e17ee4335ac68f`
