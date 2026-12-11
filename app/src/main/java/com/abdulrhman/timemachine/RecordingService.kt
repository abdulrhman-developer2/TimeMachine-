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
 * writing ([writingFile]) and which file it has reserved as the next
 * output ([pendingFile]). Both are registered in ActiveFiles, so the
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
    private var pendingFile: File? = null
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

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            // User stopped sharing / screen locked / token revoked.
            stopRecording()
            // Ask to resume as soon as the user unlocks the phone.
            if (Prefs.autoResume(this@RecordingService)) {
                BootReceiver.postResumeNotification(this@RecordingService)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundWithNotification()
        when (intent?.action) {
            ACTION_STOP -> {
                stopRecording()
                stopSelf()
            }
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                val data = intent.getParcelableExtra<Intent>(EXTRA_DATA)
                if (resultCode == 0 || data == null) {
                    // No valid consent (e.g. service restarted after death):
                    // we cannot invent a projection token. Stop and let the
                    // user re-grant consent from the app.
                    BootReceiver.postResumeNotification(this)
                    stopSelf()
                    return START_NOT_STICKY
                }
                projectionResultCode = resultCode
                projectionData = data
                startRecording(resultCode, data)
            }
        }
        return START_STICKY
    }

    private fun startForegroundWithNotification() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel),
            NotificationManager.IMPORTANCE_LOW,
        )
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(channel)
        // Framework startForeground with the mediaProjection type (API 29+).
        startForeground(
            NOTIFICATION_ID,
            buildNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
        )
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

    private fun startRecording(resultCode: Int, data: Intent) {
        if (isRecording) return
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = manager.getMediaProjection(resultCode, data) ?: return
        mediaProjection = projection
        projection.registerCallback(projectionCallback, handler)

        val metrics = DisplayMetrics()
        (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)

        val first = RecordingStore.newSegmentFile(this)
        val next = RecordingStore.newSegmentFile(this)
        writingFile = first
        pendingFile = next
        ActiveFiles.markActive(first)
        ActiveFiles.markActive(next)

        val rec = createRecorder(first).also { recorder = it }
        // Listen for rotation BEFORE starting, so no event is missed.
        rec.setOnInfoListener { _, what, _ ->
            if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED ||
                what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED
            ) {
                rotateSegment(rec)
            }
        }
        try {
            rec.prepare()
        } catch (_: Exception) {
            ActiveFiles.markDone(first)
            ActiveFiles.markDone(next)
            writingFile = null
            pendingFile = null
            stopRecording()
            return
        }
        virtualDisplay = projection.createVirtualDisplay(
            "TimeMachine",
            RecordingStore.RECORD_WIDTH,
            RecordingStore.RECORD_HEIGHT,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            rec.surface,
            null,
            handler,
        )
        rec.start()
        isRecording = true

        // 0.1.3: start the smart-marker watchers (app changes + calls).
        // Both are best-effort: they silently do nothing when their
        // permission was not granted — recording is unaffected.
        startMarkerWatchers()

        // Reserve the next 10-minute file without dropping frames.
        rec.setNextOutputFile(next)

        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TimeMachine:recording")
            .also { it.acquire(24L * 60 * 60 * 1000) }
    }

    /**
     * Called when MediaRecorder reaches max duration/size and switches to
     * the reserved next file. The file it was writing is now finalized
     * (its MP4 header was written by the switch), so it becomes playable;
     * the new pending file is reserved and marked active.
     */
    private fun rotateSegment(rec: MediaRecorder) {
        val finished = writingFile
        ActiveFiles.markDone(finished)
        writingFile = pendingFile
        val newNext = RecordingStore.newSegmentFile(this)
        pendingFile = newNext
        ActiveFiles.markActive(newNext)
        runCatching { rec.setNextOutputFile(newNext) }
        // Housekeeping on every rotation: enforce the 24h window.
        Thread { RecordingStore.applyRetention(this) }.start()
    }

    private fun createRecorder(file: File): MediaRecorder {
        val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(this) else MediaRecorder()
        rec.apply {
            setVideoSource(MediaRecorder.VideoSource.SURFACE)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            setVideoSize(RecordingStore.RECORD_WIDTH, RecordingStore.RECORD_HEIGHT)
            setVideoFrameRate(RecordingStore.RECORD_FPS)
            setVideoEncodingBitRate(RecordingStore.RECORD_BITRATE)
            setMaxDuration(RecordingStore.SEGMENT_MS.toInt())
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

    fun stopRecording() {
        if (!isRecording && recorder == null) return
        isRecording = false
        stopMarkerWatchers()
        // stop() finalizes the file being written (writes its MP4 header).
        runCatching { recorder?.stop() }
        runCatching { recorder?.reset() }
        runCatching { recorder?.release() }
        recorder = null
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { mediaProjection?.unregisterCallback(projectionCallback) }
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
        runCatching { wakeLock?.release() }
        wakeLock = null
        // The file being written is now finalized and playable.
        ActiveFiles.markDone(writingFile)
        writingFile = null
        // The reserved next file was never written: delete the empty
        // placeholder instead of leaving a 0-byte file in the timeline.
        pendingFile?.let { if (it.exists() && it.length() == 0L) it.delete() }
        ActiveFiles.markDone(pendingFile)
        pendingFile = null
        Thread { RecordingStore.applyRetention(this) }.start()
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        stopRecording()
        super.onDestroy()
    }
}
