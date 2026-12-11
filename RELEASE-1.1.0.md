# TimeMachine 1.1.0 — background reliability

- Persistent desired-recording state, session heartbeat, and a visible
  recording-gap log (when recording stopped and why).
- Loud high-priority stop alert with one-tap resume; in-app resume banner.
- Boot / unlock / app-update resume prompt when recording was wanted.
- Watchdog: encoder errors, stalled writing, storage-full guard, and a
  15-minute JobScheduler health check if the process was killed.
- 60-second segments (a sudden kill loses at most about a minute),
  orphan segment quarantine on restart.
- Quick Settings tile, recording notification chronometer.
- Setup checklist: battery exemption, HyperOS autostart/unrestricted,
  notifications, full-screen alert permission, lock-in-recents, QS tile.
- No auto-confirmation of the MediaProjection consent dialog and no
  AccessibilityService. Consent is still per session unless the user
  pre-grants PROJECT_MEDIA via ADB himself.
- Local only, no INTERNET permission. Same release signing key as 1.0.0.
