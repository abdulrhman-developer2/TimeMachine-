# Privacy Policy — Time Machine

Time Machine is a personal, local-only Android app. Privacy is not a feature
of this app; it is the whole point.

## What the app records

- **Your screen, as video only** (720p, 15 fps), in 10-minute segments,
  kept in a rolling 24-hour window. After 24 hours, segments move to a
  compressed trash copy kept for 7 days, then are deleted. Pinned moments
  are kept until you delete them.
- **No audio.** The microphone is never recorded.
- **Markers**: the time a notification arrived (and its title), the time
  you switched apps, and when a call started/ended — only if you grant
  those permissions in Setup.
- **Search index**: text read from your own screen by on-device OCR
  (ML Kit for Latin script, Tesseract for Arabic), stored only on your phone.

## Where it goes

Nowhere. The app has **no internet permission** — Android itself prevents
it from sending anything anywhere. There is no account, no sync, no
analytics, no ads, and no third-party tracking. Recordings and the search
index live in the app's private storage on your device.

## Your control

- You approve every recording session through Android's own consent dialog.
  The app contains no code that confirms system dialogs for you.
- Protected apps (such as banking apps) appear black in recordings, as
  Android enforces.
- Uninstalling the app deletes all recordings, markers, pins, and the index.
- You can delete any segment, empty the trash, or remove pins at any time
  from inside the app.

## Permissions, and why

| Permission | Why |
|---|---|
| Screen capture (MediaProjection) | The recording itself; you consent each session |
| Notifications | The ongoing recording notice and one-tap resume |
| Notification access (optional) | Smart markers for incoming notifications |
| Usage access (optional) | Smart markers for app switches; search by app |
| Phone state (optional) | Smart markers for calls |
| Battery-optimisation exemption (optional) | So Android does not kill the recording |

## Contact

Open an issue on this repository.
