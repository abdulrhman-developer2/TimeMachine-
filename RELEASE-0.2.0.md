# Time Machine 0.2.0

First release-signed, non-debuggable build. It has the same features as 0.1.6: a personal, local-only Android app that continuously records your phone screen so you can replay any moment from the last 24 hours, with a visual timeline, instant replay, smart markers, pinned moments, search by app, time, pinned notes, notification titles and on-screen Latin and Arabic text, a compressed 7-day trash, and a first-launch picker for 10 languages.

Privacy: local only, no internet permission, video only, and Android asks for your consent for every recording session. There is no code that confirms a system dialog for you.

## Important upgrade note

0.2.0 uses a new permanent release signing key, so **it will not install over the earlier debug builds**. Uninstalling a debug build deletes its recordings. New users are unaffected, and future release builds will install over 0.2.0.

## Honest limits

- This began as a prototype. The 0.1.5 language picker and 0.1.6 Arabic OCR features have not yet been confirmed on the owner's real device, and this exact release APK has not been device-tested.
- No code minification or obfuscation, to avoid risking ML Kit/Tesseract.
- OCR native libraries are arm64-v8a only. Arabic OCR accuracy is lower on small or low-contrast text, and first indexing is slower.
- Recording stops when the screen locks or the phone restarts; resume needs a tap and your consent.
- Sideload-only and not on Google Play; Play Protect may warn about an unknown sideloaded app.

APK: `TimeMachine-0.2.0-release.apk` (24,433,349 bytes)
SHA-256: `69e596dbfd05097e49edbfd5af6222f6e3a5d5f857efa220cce8bdd761316ac4`
Release certificate SHA-256: `ec5a9d573eff01b532224bf4555b279148d72f5cd2e7e38627e17ee4335ac68f`
