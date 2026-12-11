package com.abdulrhman.timemachine

import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.DisplayMetrics
import android.view.WindowManager
import com.abdulrhman.timemachine.storage.ActiveFiles
import com.abdulrhman.timemachine.storage.Marker
import com.abdulrhman.timemachine.storage.MarkerStore
import com.abdulrhman.timemachine.storage.MarkerType
import com.abdulrhman.timemachine.storage.RecordingStore
import java.io.File

/**
 * Foreground service that owns the MediaProjection capture session.
 *
 * Hard platform facts (Android 14/15, verified Dec 2026):
 * - Consent is per session and single-use: the Intent in [projectionData]
 *   works once. After a reboot, a process death, the user stopping the
 *   share, or the screen locking (Android 15 QPR1), capture CANNOT resume
 *   silently — unless the PROJECT_MEDIA app-op was pre-granted via ADB
 *   (see Prefs / SetupActivity), in which case createScreenCaptureIntent
 *   returns RESULT_OK immediately with no dialog.
 * - A mediaProjection foreground service CANNOT be started from
 *   BOOT_COMPLETED on API 35. BootReceiver therefore only posts a
 *   "tap to resume recording" notification (with a full-screen intent).
 * - While recording, Android shows a persistent notification and (API 35+)
 *   a status-bar chip the user can tap to stop the session at any time.
 * - The service holds a partial wake lock so Doze does not pause the
 *   encoder while the screen is off; recording still stops if the
 *   projection itself is revoked.
 *
 * Video only — no audio track is recorded, by design (privacy + storage).
 *
 * 0.1.1 playback fix: the service now tracks exactly which file it is
 * writing ([writingFile]), registered in ActiveFiles, so the
 * timeline never offers them as playable: an MP4 file has no finalized
 * header until the recorder switches away from it or stops, so playing
 * it always failed with "cannot play this video". On stop, the empty
 * pending file is deleted instead of being left in the timeline.
 * Segment file names also use strictly increasing millisecond timestamps,
 * so the current and next files can never share a name (in 0.1.0 they
 * had only second precision and could collide, truncating the segment
 * being recorded on rotation).
 */
class RecordingService : Service() {

    // 0.1.5: the recording notification and marker titles follow the
    // user's chosen language, not just the device language.
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(LocaleHelper.wrapCurrent(base))
    }

    companion object {
        const val ACTION_START = "com.abdulrhman.timemachine.ACTION_START"
        const val ACTION_STOP = "com.abdulrhman.timemachine.ACTION_STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"
        const val CHANNEL_ID = "recording"
        const val NOTIFICATION_ID = 1

        /** One-shot consent from MainActivity. Null after reboot/process death. */
        var projectionData: Intent? = null
        var projectionResultCode: Int = 0

        @Volatile
        var isRecording: Boolean = false
            private set
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var recorder: MediaRecorder? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var writingFile: File? = null
    private val handler = Handler(Looper.getMainLooper())

    // 0.1.3 smart markers: foreground-app changes + call start/end.
    private var lastForegroundPackage: String? = null
    private var appWatcherRunning = false
    private var telephonyManager: TelephonyManager? = null
    private var callListener: TelephonyCallback? = null
    private var inCall = false
    private val appWatcher = object : Runnable {
        override fun run() {
            if (!isRecording) {
                appWatcherRunning = false
                return
            }
            pollForegroundApp()
            handler.postDelayed(this, 20_000)
        }
    }

    @Volatile
    private var stopping = false
    private var sessionStartedElapsed = 0L
    // 1.1.1: per-segment stall detection with grace periods (see
    // StallDetector). A stall now triggers in-session auto-recovery,
    // not an immediate session kill + user alert.
    private val stallDetector = StallDetector()
    @Volatile
    private var swapping = false
    // 1.1.2: set when the system stops the projection (possibly while a
    // swap is in flight) and when an unexpected stop was already handled,
    // so state can never desync or double-alert.
    @Volatile
    private var sessionDead = false
    @Volatile
    private var stopHandled = false
    private var vdWidth = 0
    private var vdHeight = 0

    /**
     * 1.1.2 segment rotation by timer + surface swap. The old path
     * (setMaxDuration + setNextOutputFile) threw on HyperOS at the first
     * 60s boundary (diagnostics: "recovery rotate ..."), and the 1.1.1
     * recovery then recreated the VirtualDisplay, which Android 14+
     * forbids per consent token (SecurityException: non-current
     * MediaProjection). Now the VirtualDisplay is created exactly once
     * per projection and rotation/recovery only swap its surface.
     */
    private val segmentTimer = object : Runnable {
        override fun run() {
            if (!isRecording || stopping || sessionDead) return
            if (swapRecorder("rotate", activeConfigIndex, isRecovery = false)) {
                Thread { RecordingStore.applyRetention(this@RecordingService) }.start()
            } else if (!sessionDead && lastSwapKeptOldRecorder) {
                // 1.1.3: rotation failed BEFORE the surface swap (e.g. the
                // second encoder instance could not start while the old
                // one is still running). The old recorder still holds the
                // VirtualDisplay surface and is still recording, so killing
                // the whole session here — the 1.1.2 behaviour — turns a
                // failed 60s boundary into a total stop. Keep the current
                // segment growing and retry rotation in 30s. If the old
                // recorder is actually dead, its onError / the watchdog
                // stall path still ends the session with an alert.
                isRecording = true
                RecordingHealth.recordErrorDetail(
                    this@RecordingService,
                    "rotate failed; current segment kept, retry in 30s",
                )
                scheduleSegmentTimer(30_000)
            } else if (!sessionDead) {
                handleUnexpectedStop(RecordingHealth.REASON_ENCODER_STALL)
            } else {
                handleUnexpectedStop(RecordingHealth.REASON_PROJECTION_STOPPED)
            }
        }
    }

    private fun scheduleSegmentTimer(delayMs: Long = RecordingStore.SEGMENT_MS) {
        handler.removeCallbacks(segmentTimer)
        handler.postDelayed(segmentTimer, delayMs)
    }

    /** 1.1.3: true when the last swap failed before setSurface, i.e. the
     * previous recorder still owns the surface and is still recording. */
    @Volatile
    private var lastSwapKeptOldRecorder = false
    private var densityDpi = 320

    private data class EncoderConfig(val width: Int, val height: Int, val fps: Int, val bitrate: Int) {
        override fun toString() = "${width}x$height@${fps}fps ${bitrate / 1000}kbps"
    }

    private val encoderConfigs = listOf(
        EncoderConfig(RecordingStore.RECORD_WIDTH, RecordingStore.RECORD_HEIGHT, RecordingStore.RECORD_FPS, RecordingStore.RECORD_BITRATE),
        EncoderConfig(960, 540, 15, 600_000),
        EncoderConfig(640, 360, 10, 400_000),
    )
    private var activeConfigIndex = 0

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            // User stopped sharing / screen locked / token revoked.
            if (stopping) return
            sessionDead = true
            isRecording = false
            // If a swap is in flight it will observe sessionDead, abort,
            // and its caller handles the stop exactly once.
            if (!swapping) {
                handleUnexpectedStop(RecordingHealth.REASON_PROJECTION_STOPPED)
            }
        }
    }

    /**
     * 1.1.0 watchdog: heartbeat every 30s so process death is detectable,
     * notification refresh, storage guard, and a stall check (the file
     * being written must keep growing while the screen is on).
     */
    private val watchdog = object : Runnable {
        override fun run() {
            if (!isRecording) return
            RecordingHealth.heartbeat(this@RecordingService)
            val free = RecordingStore.freeSpaceBytes(this@RecordingService)
            if (free < 200L * 1024 * 1024) {
                Thread { RecordingStore.applyRetention(this@RecordingService) }.start()
                if (free < 80L * 1024 * 1024) {
                    handleUnexpectedStop(RecordingHealth.REASON_STORAGE_FULL)
                    return
                }
            }
            val size = writingFile?.length() ?: -1L
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            val stalled = stallDetector.sample(
                SystemClock.elapsedRealtime(),
                writingFile?.absolutePath,
                size,
                pm.isInteractive,
            )
            if (stalled && !swapping) {
                RecordingHealth.recordErrorDetail(this@RecordingService, "stall: no file growth, size=$size")
                if (!attemptEncoderRecovery("stall")) {
                    handleUnexpectedStop(RecordingHealth.REASON_ENCODER_STALL)
                    return
                }
            }
            handler.postDelayed(this, 30_000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                // Deliberate stop: recording is no longer wanted.
                RecordingHealth.setDesired(this, false)
                RecordingHealth.recordGap(this, RecordingHealth.REASON_USER_STOP)
                stopRecordingInternal()
                RecordingAlerts.cancel(this)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                @Suppress("DEPRECATION")
                val data = intent.getParcelableExtra<Intent>(EXTRA_DATA)
                if (resultCode == 0 || data == null) {
                    handleUnexpectedStop(RecordingHealth.REASON_START_FAILED)
                    return START_NOT_STICKY
                }
                if (!startForegroundWithNotification()) {
                    handleUnexpectedStop(RecordingHealth.REASON_START_FAILED)
                    return START_NOT_STICKY
                }
                stopHandled = false
                sessionDead = false
                stopping = false
                projectionResultCode = resultCode
                projectionData = data
                val started = try {
                    startRecording(resultCode, data)
                } catch (_: Throwable) {
                    false
                }
                if (!started) {
                    handleUnexpectedStop(RecordingHealth.REASON_START_FAILED)
                    return START_NOT_STICKY
                }
                return START_STICKY
            }
            else -> {
                // 1.1.0: system restarted the service after process death
                // (null intent). The old code fell through and kept a
                // "recording" foreground notification up while recording
                // NOTHING — the worst kind of silent failure. The consent
                // token is gone, so log the gap, alert loudly, and stop.
                if (!isRecording) {
                    if (RecordingHealth.desired(this)) {
                        handleUnexpectedStop(RecordingHealth.REASON_PROCESS_RESTARTED)
                    } else {
                        stopSelf()
                    }
                    return START_NOT_STICKY
                }
                return START_STICKY
            }
        }
    }

    /** Log + announce an unexpected stop, then shut the service down. */
    private fun handleUnexpectedStop(reason: String) {
        if (stopHandled) return
        stopHandled = true
        isRecording = false
        val wasDesired = RecordingHealth.desired(this)
        RecordingHealth.recordGap(this, reason)
        stopRecordingInternal()
        if (wasDesired && Prefs.autoResume(this)) {
            RecordingAlerts.postStopped(this, reason, force = true)
        }
        stopSelf()
    }

    private fun startForegroundWithNotification(): Boolean {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel),
            NotificationManager.IMPORTANCE_LOW,
        )
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(channel)
        // Framework startForeground with the mediaProjection type (API 29+).
        return try {
            startForeground(
                NOTIFICATION_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun buildNotification(): Notification {
        val stopIntent = Intent(this, RecordingService::class.java).apply { action = ACTION_STOP }
        val stopPending = PendingIntent.getService(
            this, 0, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val openIntent = Intent(this, MainActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.recording_notification_title))
            .setContentText(getString(R.string.recording_notification_text))
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(openPending)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setWhen(
                RecordingHealth.sessionStartedAt(this)
                    .takeIf { it > 0 } ?: System.currentTimeMillis(),
            )
            .setShowWhen(true)
            .setUsesChronometer(true)
            .addAction(android.R.drawable.ic_media_pause, getString(R.string.stop), stopPending)
            // 0.1.2: instant replay from the notification itself. The tap
            // opens MainActivity, which jumps straight to playback from
            // that many seconds ago — no need to open the app first.
            .addAction(
                android.R.drawable.ic_media_rew,
                getString(R.string.replay_30),
                replayPending(30),
            )
            .addAction(
                android.R.drawable.ic_media_rew,
                getString(R.string.replay_5),
                replayPending(5 * 60),
            )
            .build()
    }

    /** PendingIntent that opens MainActivity straight into instant replay. */
    private fun replayPending(seconds: Int): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_REPLAY_SECONDS, seconds)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            this, 1000 + seconds, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun startRecording(resultCode: Int, data: Intent): Boolean {
        if (isRecording) return true
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = manager.getMediaProjection(resultCode, data) ?: return false
        mediaProjection = projection
        projection.registerCallback(projectionCallback, handler)

        val metrics = DisplayMetrics()
        (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
        densityDpi = metrics.densityDpi

        val first = RecordingStore.newSegmentFile(this)
        writingFile = first
        ActiveFiles.markActive(first)
        activeConfigIndex = 0
        val config = encoderConfigs[0]
        try {
            val rec = createRecorder(first, config)
            recorder = rec
            attachRecorderListeners(rec)
            rec.prepare()
            // 1.1.2: the ONE VirtualDisplay for this consent token.
            // Android 14+ throws SecurityException ("Cannot create
            // VirtualDisplay with non-current MediaProjection") on any
            // second creation, so rotation and encoder recovery below
            // NEVER recreate it — they only call setSurface()/resize().
            virtualDisplay = projection.createVirtualDisplay(
                "TimeMachine",
                config.width,
                config.height,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                rec.surface,
                null,
                handler,
            ) ?: throw IllegalStateException("createVirtualDisplay returned null")
            vdWidth = config.width
            vdHeight = config.height
            rec.start()
        } catch (t: Throwable) {
            RecordingHealth.recordErrorDetail(this, "start failed: $t")
            stopRecordingInternal()
            return false
        }
        isRecording = true
        stopping = false
        sessionStartedElapsed = SystemClock.elapsedRealtime()
        stallDetector.reset(sessionStartedElapsed, first.absolutePath)
        RecordingHealth.setEncoderConfig(this, config.toString())
        RecordingHealth.markSessionStarted(this)
        // 1.1.3: the foreground notification was built BEFORE
        // markSessionStarted, so its chronometer base was the PREVIOUS
        // session's start (or now, on first run) and nothing ever
        // refreshed it. Re-post it now that the start time is recorded.
        runCatching {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .notify(NOTIFICATION_ID, buildNotification())
        }
        RecordingAlerts.cancel(this)
        handler.removeCallbacks(watchdog)
        handler.postDelayed(watchdog, 30_000)
        scheduleSegmentTimer()

        // 0.1.3: start the smart-marker watchers (app changes + calls).
        startMarkerWatchers()

        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TimeMachine:recording")
            .also {
                it.setReferenceCounted(false)
                it.acquire(24L * 60 * 60 * 1000)
            }
        return true
    }

    private fun attachRecorderListeners(rec: MediaRecorder) {
        rec.setOnErrorListener { _, what, extra ->
            // Ignore errors from a recorder already swapped out, and any
            // error raised while a swap/stop is already handling things.
            if (rec !== recorder || stopping || swapping || sessionDead) return@setOnErrorListener
            RecordingHealth.recordErrorDetail(this, "onError what=$what extra=$extra")
            handler.post {
                if (rec === recorder && !stopping && !sessionDead &&
                    !attemptEncoderRecovery("onError $what/$extra")
                ) {
                    handleUnexpectedStop(
                        if (sessionDead) RecordingHealth.REASON_PROJECTION_STOPPED
                        else RecordingHealth.REASON_ENCODER_STALL,
                    )
                }
            }
        }
        // No max-duration/max-filesize info handling: rotation is driven
        // by segmentTimer + surface swap (1.1.2), not by the recorder.
    }

    /** Encoder recovery = surface swap on the same VirtualDisplay. */
    private fun attemptEncoderRecovery(cause: String): Boolean =
        swapRecorder(cause, activeConfigIndex, isRecovery = true)

    /**
     * 1.1.2 unified rotation + recovery: prepare and start a fresh
     * MediaRecorder for a new segment file, point the existing
     * VirtualDisplay at its surface (resizing the display first if a
     * fallback config changes resolution), then finalize the old
     * recorder. The VirtualDisplay and MediaProjection are never
     * recreated. Tries progressively lighter configs; returns false
     * only if every config failed, in which case the caller stops
     * cleanly and alerts for one-tap resume with fresh consent.
     */
    private fun swapRecorder(cause: String, fromIndex: Int, isRecovery: Boolean): Boolean {
        lastSwapKeptOldRecorder = false
        val vd = virtualDisplay ?: return false
        if (stopping || swapping || sessionDead) return false
        swapping = true
        try {
            for (index in fromIndex until encoderConfigs.size) {
                if (sessionDead || stopping) break
                val config = encoderConfigs[index]
                val newFile = RecordingStore.newSegmentFile(this)
                var newRec: MediaRecorder? = null
                try {
                    newRec = createRecorder(newFile, config)
                    attachRecorderListeners(newRec)
                    newRec.prepare()
                    // Start first so the encoder is running when frames
                    // arrive; the old recorder keeps the surface until
                    // the swap instant, so the gap is a few frames.
                    newRec.start()
                    if (config.width != vdWidth || config.height != vdHeight) {
                        vd.resize(config.width, config.height, densityDpi)
                        vdWidth = config.width
                        vdHeight = config.height
                    }
                    vd.setSurface(newRec.surface)
                    // Swap committed: finalize the old segment.
                    val oldRec = recorder
                    val oldFile = writingFile
                    recorder = newRec
                    writingFile = newFile
                    ActiveFiles.markActive(newFile)
                    activeConfigIndex = index
                    runCatching { oldRec?.stop() }
                    runCatching { oldRec?.reset() }
                    runCatching { oldRec?.release() }
                    ActiveFiles.markDone(oldFile)
                    isRecording = true
                    // 1.1.3: post-commit bookkeeping must never throw into
                    // the catch below — the surface is already swapped, so
                    // treating this as a failed attempt would release the
                    // NEW recorder while the VirtualDisplay points at it.
                    runCatching {
                        stallDetector.reset(SystemClock.elapsedRealtime(), newFile.absolutePath)
                        RecordingHealth.setEncoderConfig(this, config.toString())
                        RecordingHealth.heartbeat(this)
                        scheduleSegmentTimer()
                        if (isRecovery) {
                            RecordingHealth.recordRecovery(this, true, config.toString())
                            RecordingHealth.recordGap(this, RecordingHealth.REASON_ENCODER_RECOVERED)
                        }
                    }
                    return true
                } catch (t: Throwable) {
                    RecordingHealth.recordErrorDetail(
                        this, "swap $cause config $config failed: $t",
                    )
                    // 1.1.3: stop before reset (the recorder was started),
                    // and always delete the attempt's file: it was never
                    // committed, so it can only be an unfinalized partial
                    // that would otherwise sit in the timeline as a
                    // skipped/unplayable segment (the old code deleted it
                    // only when it was exactly 0 bytes).
                    runCatching { newRec?.stop() }
                    runCatching { newRec?.reset() }
                    runCatching { newRec?.release() }
                    runCatching { newFile.delete() }
                    // Old recorder may still hold the surface if we failed
                    // before setSurface; loop tries the next config.
                }
            }
            if (isRecovery) {
                RecordingHealth.recordRecovery(
                    this, false, encoderConfigs[activeConfigIndex].toString(),
                )
            }
            // Every attempt failed before setSurface (post-commit code
            // cannot throw into the catch), so the previous recorder —
            // if one exists — still owns the surface. A plain rotation
            // may keep it recording; a recovery may not, because the old
            // recorder is the thing that stalled/errored.
            lastSwapKeptOldRecorder =
                !isRecovery && recorder != null && writingFile != null &&
                    !sessionDead && !stopping
            isRecording = false
            return false
        } finally {
            swapping = false
        }
    }

    private fun createRecorder(file: File, config: EncoderConfig): MediaRecorder {
        val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(this) else MediaRecorder()
        rec.apply {
            setVideoSource(MediaRecorder.VideoSource.SURFACE)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            setVideoSize(config.width, config.height)
            setVideoFrameRate(config.fps)
            setVideoEncodingBitRate(config.bitrate)
            // 1.1.2: no setMaxDuration/setMaxFileSize/setNextOutputFile.
            // That rotation path threw on HyperOS at the 60s boundary;
            // segmentTimer + surface swap owns rotation now.
            setOutputFile(file.absolutePath)
        }
        return rec
    }

    /**
     * 0.1.3 smart markers, part 1 — foreground-app changes.
     *
     * Polled every 20s from UsageStatsManager while recording. This
     * needs the user to grant "Usage access" in Settings (SetupActivity
     * step 4). Without it, checkOp returns MODE_ERRORED and the poller
     * simply never starts — no crash, no marker. The launcher itself
     * is ignored (going home is not a "moment"), as is this app.
     *
     * Honest limit: UsageStats is a sampled history, not a live event —
     * a switch that lasts under ~20s can be missed, and the marker time
     * is the poll time, not the exact switch second.
     */
    private fun startMarkerWatchers() {
        lastForegroundPackage = null
        if (!appWatcherRunning) {
            appWatcherRunning = true
            handler.post(appWatcher)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE)
                == PackageManager.PERMISSION_GRANTED
            ) {
                val tm = getSystemService(TELEPHONY_SERVICE) as TelephonyManager
                val listener = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(state: Int) {
                        when (state) {
                            TelephonyManager.CALL_STATE_OFFHOOK -> {
                                if (!inCall && isRecording) {
                                    inCall = true
                                    MarkerStore.add(
                                        this@RecordingService,
                                        Marker(
                                            id = "m_${System.currentTimeMillis()}_call",
                                            timeMillis = System.currentTimeMillis(),
                                            type = MarkerType.CALL_START,
                                            appPackage = "",
                                            appName = "",
                                            title = getString(R.string.marker_call_title),
                                            detail = getString(R.string.marker_call_started),
                                        ),
                                    )
                                }
                            }
                            TelephonyManager.CALL_STATE_IDLE -> {
                                if (inCall) {
                                    inCall = false
                                    if (isRecording) {
                                        MarkerStore.add(
                                            this@RecordingService,
                                            Marker(
                                                id = "m_${System.currentTimeMillis()}_callend",
                                                timeMillis = System.currentTimeMillis(),
                                                type = MarkerType.CALL_END,
                                                appPackage = "",
                                                appName = "",
                                                title = getString(R.string.marker_call_ended),
                                                detail = "",
                                            ),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                telephonyManager = tm
                callListener = listener
                runCatching { tm.registerTelephonyCallback(mainExecutor, listener) }
            }
        }
    }

    private fun stopMarkerWatchers() {
        appWatcherRunning = false
        handler.removeCallbacks(appWatcher)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            callListener?.let { listener ->
                runCatching { telephonyManager?.unregisterTelephonyCallback(listener) }
            }
            callListener = null
            telephonyManager = null
        }
        inCall = false
    }

    private fun pollForegroundApp() {
        val ops = getSystemService(APP_OPS_SERVICE) as AppOpsManager
        val mode = runCatching {
            ops.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                packageName,
            )
        }.getOrDefault(AppOpsManager.MODE_ERRORED)
        if (mode != AppOpsManager.MODE_ALLOWED) return
        val usage = getSystemService(USAGE_STATS_SERVICE) as UsageStatsManager
        val now = System.currentTimeMillis()
        val stats = runCatching {
            usage.queryUsageStats(
                UsageStatsManager.INTERVAL_DAILY,
                now - 120_000,
                now,
            )
        }.getOrNull() ?: return
        val top = stats.maxByOrNull { it.lastTimeUsed } ?: return
        val pkg = top.packageName
        if (pkg == packageName || pkg == launcherPackage()) return
        if (pkg != lastForegroundPackage) {
            val wasFirst = lastForegroundPackage == null
            lastForegroundPackage = pkg
            if (!wasFirst) {
                val label = runCatching {
                    packageManager.getApplicationInfo(pkg, 0)
                        .let { packageManager.getApplicationLabel(it).toString() }
                }.getOrDefault(pkg)
                MarkerStore.add(
                    this,
                    Marker(
                        id = "m_${System.currentTimeMillis()}_app",
                        timeMillis = now,
                        type = MarkerType.APP_CHANGE,
                        appPackage = pkg,
                        appName = label,
                        title = label,
                        detail = getString(R.string.marker_app_switched, label),
                    ),
                )
            }
        }
    }

    private fun launcherPackage(): String? {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        return runCatching {
            packageManager.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo?.packageName
        }.getOrNull()
    }

    fun stopRecording() = stopRecordingInternal()

    private fun stopRecordingInternal() {
        // 1.1.2: always clean up and clear state, even if a failed swap
        // already set isRecording=false / recorder=null while the
        // VirtualDisplay, projection and wake lock were still held.
        // The old early-return left recording=true in the UI after a
        // system stop.
        stopping = true
        isRecording = false
        handler.removeCallbacks(watchdog)
        handler.removeCallbacks(segmentTimer)
        stopMarkerWatchers()
        runCatching { recorder?.stop() }
        runCatching { recorder?.reset() }
        runCatching { recorder?.release() }
        recorder = null
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        vdWidth = 0
        vdHeight = 0
        runCatching { mediaProjection?.unregisterCallback(projectionCallback) }
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
        runCatching { wakeLock?.release() }
        wakeLock = null
        ActiveFiles.markDone(writingFile)
        writingFile = null
        Thread { RecordingStore.applyRetention(this) }.start()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the app from recents must NOT stop recording; the
        // foreground service keeps running with its visible notification.
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        val wasRecording = isRecording
        stopRecordingInternal()
        if (wasRecording && RecordingHealth.desired(this)) {
            RecordingHealth.recordGap(this, RecordingHealth.REASON_SERVICE_DESTROYED)
            RecordingAlerts.postStopped(
                this, RecordingHealth.REASON_SERVICE_DESTROYED, force = true,
            )
        }
        super.onDestroy()
    }
}
