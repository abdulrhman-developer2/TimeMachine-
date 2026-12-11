# TimeMachine 1.1.1

Bug fix for repeated recording stops on Xiaomi 15T / HyperOS
(records under a minute, screen on, plenty of storage, then
"encoder stopped writing").

- Encoder errors and 60s segment-rotation failures no longer kill
  the session: the recorder + virtual display are rebuilt inside the
  same MediaProjection session, retrying 1280x720, then 960x540,
  then 640x360. The user is alerted only if all configs fail.
- Stall watchdog rebuilt: per-segment tracking, 90s grace after
  start/rotation/recovery/screen-on, no stall while screen is off,
  240s sustained no-growth required, and a stall triggers
  auto-recovery instead of an immediate stop.
- Precise sub-reasons logged (onError codes, rotation exception,
  stall) plus an in-app diagnostics block (last stop, detail,
  segments, free storage, encoder config, recovery attempts),
  tap to share as text.
- Local only, no INTERNET, consent still per session, never
  auto-confirmed. Installs over 1.1.0 keeping recordings.
