package com.abdulrhman.timemachine

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.abdulrhman.timemachine.player.PlaybackActivity
import com.abdulrhman.timemachine.storage.Marker
import com.abdulrhman.timemachine.storage.MarkerStore
import com.abdulrhman.timemachine.storage.MarkerType
import com.abdulrhman.timemachine.storage.Moment
import com.abdulrhman.timemachine.storage.Pin
import com.abdulrhman.timemachine.storage.PinStore
import com.abdulrhman.timemachine.storage.RecordingStore
import com.abdulrhman.timemachine.storage.Segment
import com.abdulrhman.timemachine.storage.ThumbnailCache
import com.abdulrhman.timemachine.storage.Timeline
import com.abdulrhman.timemachine.storage.TimelineResult

/**
 * Main screen: start/stop recording, storage usage, visual timeline,
 * instant replay, and the trash list.
 *
 * Framework APIs only (no AndroidX) so the app can also be built without
 * Gradle — see tools/manual-build.sh.
 *
 * 0.1.2 — this is what makes it a time machine, not a screen recorder:
 * - Visual timeline: a horizontal strip of one thumbnail per finished
 *   segment (oldest left, newest right), each labelled with its time.
 *   Tapping a thumbnail jumps to that exact moment. Thumbnails are
 *   generated lazily with MediaMetadataRetriever and cached on disk, so
 *   the strip does not re-decode frames on every refresh.
 * - Instant replay: "−30 seconds / −5 minutes / −15 minutes" buttons
 *   that immediately play from that moment ago. The same actions are
 *   available from the recording notification, so replay works without
 *   opening the app first (the tap opens MainActivity, which jumps
 *   straight to playback).
 * - A moment that falls inside the segment still being recorded cannot
 *   play yet (no finalized MP4 header): the app says so and plays the
 *   end of the newest finished segment instead — the closest playable
 *   moment to the one asked for.
 *
 * Recording can only start here, in the foreground, after the user grants
 * screen-capture consent in the system dialog — that consent is per
 * session (Android 14+), so every restart of recording asks again, unless
 * the PROJECT_MEDIA app-op was pre-granted via ADB (see SetupActivity).
 * There is no code anywhere in this app that confirms a system dialog
 * on the user's behalf.
 */
class MainActivity : BaseActivity() {

    private lateinit var projectionManager: MediaProjectionManager
    private lateinit var timelineContainer: LinearLayout
    private lateinit var timelineStrip: LinearLayout
    private lateinit var timelineScroll: HorizontalScrollView
    private lateinit var markersContainer: LinearLayout
    private lateinit var pinsContainer: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var storageText: TextView
    private lateinit var emptyText: TextView
    private lateinit var skippedText: TextView
    private lateinit var startButton: Button
    private lateinit var stopButton: Button

    /** Markers filter: null = all, otherwise one type (PINNED = pins). */
    private var markerFilter: MarkerType? = null

    /** Replay requested via a notification action, handled once the
     * timeline has loaded (replay needs the segment list). */
    private var pendingReplaySeconds: Int? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 0.1.5: first launch goes to the language picker first — the
        // whole app follows the language the user picks there.
        if (!Prefs.isLanguageChosen(this)) {
            startActivity(Intent(this, LanguageActivity::class.java))
            finish()
            return
        }
        setContentView(R.layout.activity_main)
        projectionManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

        timelineContainer = findViewById(R.id.timelineContainer)
        timelineStrip = findViewById(R.id.timelineStrip)
        timelineScroll = findViewById(R.id.timelineScroll)
        markersContainer = findViewById(R.id.markersContainer)
        pinsContainer = findViewById(R.id.pinsContainer)
        statusText = findViewById(R.id.statusText)
        storageText = findViewById(R.id.storageText)
        emptyText = findViewById(R.id.emptyText)
        skippedText = findViewById(R.id.skippedText)
        startButton = findViewById(R.id.startButton)
        stopButton = findViewById(R.id.stopButton)

        scheduleCleanup(this)
        // 1.1.0: quarantine any segment left unfinalized by a sudden kill.
        Thread { RecordingStore.quarantineOrphanSegments(this) }.start()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        // 0.1.3: call markers need phone-state permission (runtime).
        if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.READ_PHONE_STATE), 2)
        }

        startButton.setOnClickListener { requestCapture() }
        stopButton.setOnClickListener {
            val intent = Intent(this, RecordingService::class.java).apply {
                action = RecordingService.ACTION_STOP
            }
            startService(intent)
            refresh()
        }
        findViewById<Button>(R.id.refreshButton).setOnClickListener { refresh() }
        findViewById<Button>(R.id.setupButton).setOnClickListener {
            startActivity(Intent(this, SetupActivity::class.java))
        }
        findViewById<Button>(R.id.searchButton).setOnClickListener {
            startActivity(Intent(this, SearchActivity::class.java))
        }
        findViewById<Button>(R.id.languageButton).setOnClickListener {
            startActivity(Intent(this, LanguageActivity::class.java))
        }
        findViewById<Button>(R.id.replay30Button).setOnClickListener { replay(30) }
        findViewById<Button>(R.id.replay5Button).setOnClickListener { replay(5 * 60) }
        findViewById<Button>(R.id.replay15Button).setOnClickListener { replay(15 * 60) }
        findViewById<Button>(R.id.resumeNowButton).setOnClickListener { requestCapture() }

        // 1.0.0 bottom navigation over the existing screens.
        val mainScroll = findViewById<ScrollView>(R.id.mainScroll)
        findViewById<Button>(R.id.navHomeButton).setOnClickListener {
            mainScroll.smoothScrollTo(0, 0)
        }
        findViewById<Button>(R.id.navTimelineButton).setOnClickListener {
            mainScroll.smoothScrollTo(0, findViewById<View>(R.id.timelineTitle).top)
        }
        findViewById<Button>(R.id.navSearchButton).setOnClickListener {
            startActivity(Intent(this, SearchActivity::class.java))
        }
        findViewById<Button>(R.id.navSettingsButton).setOnClickListener {
            startActivity(Intent(this, SetupActivity::class.java))
        }

        // 0.1.3: marker filters.
        findViewById<Button>(R.id.filterAllButton).setOnClickListener { markerFilter = null; refresh() }
        findViewById<Button>(R.id.filterNotifButton).setOnClickListener { markerFilter = MarkerType.NOTIFICATION; refresh() }
        findViewById<Button>(R.id.filterAppButton).setOnClickListener { markerFilter = MarkerType.APP_CHANGE; refresh() }
        findViewById<Button>(R.id.filterCallButton).setOnClickListener { markerFilter = MarkerType.CALL_START; refresh() }
        findViewById<Button>(R.id.filterPinnedButton).setOnClickListener { markerFilter = MarkerType.PINNED; refresh() }

        handleIntent(intent)

        // Auto-start path (boot / unlock notification, or resume action):
        // request capture immediately. With the PROJECT_MEDIA pre-grant the
        // dialog never appears; otherwise the system dialog appears once
        // and Abdulrhman confirms it himself — nothing here clicks it.
        if (intent?.getBooleanExtra(EXTRA_AUTO_START, false) == true &&
            Prefs.autoResume(this) && !RecordingService.isRecording
        ) {
            requestCapture()
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
        // 1.1.0: tapping the resume alert while this activity already
        // exists used to do nothing (auto-start was only checked in
        // onCreate). Now it goes straight to the consent request.
        if (intent?.getBooleanExtra(EXTRA_AUTO_START, false) == true &&
            Prefs.autoResume(this) && !RecordingService.isRecording
        ) {
            requestCapture()
        }
        refresh()
    }

    private fun handleIntent(intent: Intent?) {
        val seconds = intent?.getIntExtra(EXTRA_REPLAY_SECONDS, -1) ?: -1
        if (seconds > 0) pendingReplaySeconds = seconds
    }

    private fun requestCapture() {
        if (RecordingService.isRecording) return
        RecordingHealth.setDesired(this, true)
        startActivityForResult(projectionManager.createScreenCaptureIntent(), REQUEST_CAPTURE)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_CAPTURE) {
            if (resultCode == Activity.RESULT_OK && data != null) {
                val intent = Intent(this, RecordingService::class.java).apply {
                    action = RecordingService.ACTION_START
                    putExtra(RecordingService.EXTRA_RESULT_CODE, resultCode)
                    putExtra(RecordingService.EXTRA_DATA, data)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(intent)
                } else {
                    startService(intent)
                }
                refresh()
            } else {
                RecordingHealth.setDesired(this, false)
                RecordingHealth.recordGap(this, RecordingHealth.REASON_CONSENT_DENIED)
                Toast.makeText(this, R.string.consent_denied, Toast.LENGTH_SHORT).show()
                refresh()
            }
        }
    }

    // 1.1.2: while visible, keep status/buttons/banner in sync with the
    // service every 2s. Before, refresh only ran onResume, so if
    // recording stopped while he watched the screen the UI kept showing
    // recording=true with Stop enabled (state desync in his screenshot).
    private val uiSyncHandler = Handler(Looper.getMainLooper())
    private val uiSync = object : Runnable {
        override fun run() {
            val recording = RecordingService.isRecording
            statusText.text = if (recording) {
                getString(R.string.status_recording)
            } else {
                getString(R.string.status_stopped)
            }
            startButton.isEnabled = !recording
            stopButton.isEnabled = recording
            findViewById<View>(R.id.resumeBanner).visibility =
                if (RecordingHealth.desired(this@MainActivity) && !recording) {
                    View.VISIBLE
                } else {
                    View.GONE
                }
            uiSyncHandler.postDelayed(this, 2_000)
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
        uiSyncHandler.removeCallbacks(uiSync)
        uiSyncHandler.postDelayed(uiSync, 2_000)
    }

    override fun onPause() {
        uiSyncHandler.removeCallbacks(uiSync)
        super.onPause()
    }

    /**
     * Instant replay: play from [secondsAgo] seconds before now.
     * Loads the timeline off the main thread (duration probing is I/O).
     */
    private fun replay(secondsAgo: Int) {
        Thread {
            val result = RecordingStore.loadTimeline(this)
            val now = System.currentTimeMillis()
            val target = now - secondsAgo * 1000L
            runOnUiThread { replayWith(result, target, secondsAgo) }
        }.start()
    }

    private fun replayWith(result: TimelineResult, target: Long, secondsAgo: Int) {
        val playableAsc = result.playable.sortedBy { it.startMillis }
        if (playableAsc.isEmpty()) {
            Toast.makeText(this, R.string.replay_none, Toast.LENGTH_SHORT).show()
            return
        }
        // The requested moment is inside the segment still being
        // recorded: it has no finalized header and cannot play yet.
        val inProgress = result.inProgress.firstOrNull()
        if (inProgress != null && target >= inProgress.startMillis) {
            Toast.makeText(this, R.string.replay_in_progress, Toast.LENGTH_LONG).show()
            val last = playableAsc.last()
            openPlayback(
                Moment(last, maxOf(0, last.durationMs - 30_000), last.startMillis),
            )
            return
        }
        val moment = Timeline.resolve(playableAsc, target)
        if (moment == null) {
            Toast.makeText(this, R.string.replay_none, Toast.LENGTH_SHORT).show()
            return
        }
        if (target < playableAsc.first().startMillis) {
            Toast.makeText(this, R.string.replay_oldest, Toast.LENGTH_LONG).show()
        }
        openPlayback(moment)
    }

    private fun openPlayback(seg: Segment) {
        openPlayback(Moment(seg, 0, seg.startMillis))
    }

    private fun openPlayback(moment: Moment) {
        val intent = Intent(this, PlaybackActivity::class.java).apply {
            putExtra(PlaybackActivity.EXTRA_PATH, moment.segment.file.absolutePath)
            putExtra(PlaybackActivity.EXTRA_TITLE, moment.segment.id)
            putExtra(PlaybackActivity.EXTRA_TARGET_MILLIS, moment.absoluteMillis)
        }
        startActivity(intent)
    }

    /** Duration probing reads file headers: run off the main thread. */
    private fun refresh() {
        Thread {
            val result = RecordingStore.loadTimeline(this)
            val trash = RecordingStore.listTrash(this)
            val recBytes = RecordingStore.totalBytes(RecordingStore.segmentsDir(this))
            val trashBytes = RecordingStore.totalBytes(RecordingStore.trashDir(this))
            val markers = MarkerStore.list(this)
            val pins = PinStore.list(this)
            runOnUiThread {
                render(result, trash, recBytes, trashBytes, markers, pins)
                // A replay requested from a notification action waits for
                // the timeline to load first.
                pendingReplaySeconds?.let { seconds ->
                    pendingReplaySeconds = null
                    replayWith(result, System.currentTimeMillis() - seconds * 1000L, seconds)
                }
            }
        }.start()
    }

    private fun render(
        result: TimelineResult,
        trash: List<Segment>,
        recBytes: Long,
        trashBytes: Long,
        markers: List<Marker>,
        pins: List<Pin>,
    ) {
        val segments = result.playable
        timelineContainer.removeAllViews()
        val inflater = LayoutInflater.from(this)
        buildTimelineStrip(segments, markers, pins)
        buildMarkersSection(inflater, markers, pins)
        buildPinsSection(inflater, pins)
        addHeader(getString(R.string.header_recordings))
        for (seg in result.inProgress) timelineContainer.addView(rowView(inflater, seg))
        if (segments.isEmpty() && result.inProgress.isEmpty()) {
            addHeader(getString(R.string.no_recordings_yet))
        }
        // 1.1.0: 60s segments => cap rendered rows; older moments stay
        // reachable via replay/search/playback.
        for (seg in segments.take(240)) timelineContainer.addView(rowView(inflater, seg))
        addHeader(getString(R.string.header_trash))
        if (trash.isEmpty()) addHeader(getString(R.string.trash_empty))
        for (seg in trash) timelineContainer.addView(rowView(inflater, seg))

        storageText.text = getString(
            R.string.storage_usage,
            formatMb(recBytes), formatMb(trashBytes),
            segments.size + result.inProgress.size, trash.size,
        )
        // 1.0.0: the ring shows only segments that really exist.
        val now = System.currentTimeMillis()
        findViewById<DayRingView>(R.id.dayRing).setData(
            segments.map { it.startMillis to (it.startMillis + it.durationMs) },
            result.inProgress.firstOrNull()?.let { it.startMillis to now },
            now,
        )
        // 1.1.0 resume banner + visible gap log.
        val showBanner = RecordingHealth.desired(this) && !RecordingService.isRecording
        findViewById<View>(R.id.resumeBanner).visibility =
            if (showBanner) View.VISIBLE else View.GONE
        if (showBanner) {
            val reason = RecordingHealth.reasonText(
                this, RecordingHealth.lastStopReason(this),
            )
            findViewById<TextView>(R.id.resumeBannerText).text =
                getString(R.string.resume_banner_text, reason)
        }
        val gaps = RecordingHealth.gaps(this).take(5)
        val gapsView = findViewById<TextView>(R.id.gapsText)
        // 1.1.1 diagnostics he can screenshot or tap to share as text:
        // last stop + precise sub-reason, segments, free storage,
        // encoder config, and auto-recovery attempts.
        val diag = buildString {
            append(getString(R.string.diagnostics_title)).append("\n")
            append("version=").append(runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "?").append(" recording=").append(RecordingService.isRecording).append("\n")
            append("lastStop=").append(
                RecordingHealth.reasonText(this@MainActivity, RecordingHealth.lastStopReason(this@MainActivity)),
            ).append(" @ ").append(formatTime(RecordingHealth.lastStopAt(this@MainActivity))).append("\n")
            append("detail=").append(RecordingHealth.lastErrorDetail(this@MainActivity) ?: "-").append("\n")
            append("segments=").append(segments.size + result.inProgress.size)
                .append(" freeMB=").append(RecordingStore.freeSpaceBytes(this@MainActivity) / (1024 * 1024)).append("\n")
            append("encoder=").append(RecordingHealth.encoderConfig(this@MainActivity) ?: "-").append("\n")
            append("recoveries=").append(RecordingHealth.recoveryCount(this@MainActivity))
                .append(" last=").append(RecordingHealth.recoveryLastResult(this@MainActivity) ?: "-")
                .append(" @ ").append(formatTime(RecordingHealth.recoveryLastAt(this@MainActivity)))
        }
        gapsView.visibility = View.VISIBLE
        gapsView.text = buildString {
            if (gaps.isNotEmpty()) {
                append(getString(R.string.gaps_title)).append("\n")
                append(gaps.joinToString("\n") {
                    "• " + formatTime(it.first) + " — " +
                        RecordingHealth.reasonText(this@MainActivity, it.second)
                }).append("\n\n")
            }
            append(diag)
        }
        gapsView.setOnClickListener {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, diag)
            }
            runCatching { startActivity(Intent.createChooser(send, null)) }
        }
        statusText.text = if (RecordingService.isRecording) {
            getString(R.string.status_recording)
        } else {
            getString(R.string.status_stopped)
        }
        startButton.isEnabled = !RecordingService.isRecording
        stopButton.isEnabled = RecordingService.isRecording
        emptyText.visibility =
            if (segments.isEmpty() && trash.isEmpty() && result.inProgress.isEmpty()) {
                View.VISIBLE
            } else {
                View.GONE
            }
        skippedText.visibility = if (result.skippedCount > 0) View.VISIBLE else View.GONE
        if (result.skippedCount > 0) {
            skippedText.text = getString(R.string.skipped_note, result.skippedCount)
        }
    }

    /** Jump to an absolute wall-clock moment, from a marker or a pin.
     * Resolves against playable recordings first; if the moment's segment
     * has already moved to trash, opens the trash copy directly. */
    private fun openPlaybackAt(timeMillis: Long) {
        Thread {
            val playable = RecordingStore.listSegments(this).sortedBy { it.startMillis }
            val moment = Timeline.resolve(playable, timeMillis)
            val trash = RecordingStore.listTrash(this)
            val trashMoment = trash.firstOrNull {
                timeMillis >= it.startMillis && timeMillis < it.startMillis + it.durationMs
            }
            runOnUiThread {
                when {
                    moment != null && moment.segment.durationMs > 0 -> openPlayback(moment)
                    trashMoment != null -> openPlayback(
                        Moment(
                            trashMoment,
                            (timeMillis - trashMoment.startMillis).coerceIn(0, trashMoment.durationMs),
                            timeMillis,
                        ),
                    )
                    else -> Toast.makeText(this, R.string.marker_no_video, Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    /** Pin a moment (from playback or a segment row). Asks for an
     * optional Arabic note; the pin protects its segment forever. */
    private fun pinMomentWithNote(timeMillis: Long, segmentName: String) {
        val input = EditText(this).apply { hint = getString(R.string.pin_note_hint) }
        AlertDialog.Builder(this)
            .setTitle(R.string.pin_button)
            .setView(input)
            .setPositiveButton(R.string.save) { _, _ ->
                PinStore.add(
                    this,
                    Pin(
                        id = "pin_$timeMillis",
                        timeMillis = timeMillis,
                        segmentName = segmentName,
                        note = input.text.toString().trim().take(120),
                        createdMillis = System.currentTimeMillis(),
                    ),
                )
                Toast.makeText(this, R.string.pin_saved, Toast.LENGTH_SHORT).show()
                refresh()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun pinMoment(timeMillis: Long, segmentName: String) {
        PinStore.add(
            this,
            Pin(
                id = "pin_$timeMillis",
                timeMillis = timeMillis,
                segmentName = segmentName,
                note = "",
                createdMillis = System.currentTimeMillis(),
            ),
        )
        Toast.makeText(this, R.string.pin_saved, Toast.LENGTH_SHORT).show()
        refresh()
    }

    /** 0.1.3: markers list with the active filter applied. */
    private fun buildMarkersSection(inflater: LayoutInflater, markers: List<Marker>, pins: List<Pin>) {
        markersContainer.removeAllViews()
        val filter = markerFilter
        val shownMarkers = when (filter) {
            null -> markers
            MarkerType.CALL_START -> markers.filter {
                it.type == MarkerType.CALL_START || it.type == MarkerType.CALL_END
            }
            MarkerType.PINNED -> emptyList()
            else -> markers.filter { it.type == filter }
        }
        if (filter != MarkerType.PINNED && shownMarkers.isEmpty()) {
            markersContainer.addView(TextView(this).apply {
                text = getString(R.string.markers_empty)
                setPadding(0, 8, 0, 8)
            })
        }
        for (m in shownMarkers) markersContainer.addView(markerRowView(inflater, m))
        // Pins are also shown as markers when the filter is All or Pinned.
        if (filter == null || filter == MarkerType.PINNED) {
            for (p in pins) markersContainer.addView(pinRowView(inflater, p, showPinActions = false))
        }
    }

    /** 0.1.3: "my pinned moments" — never expire, never go to trash. */
    private fun buildPinsSection(inflater: LayoutInflater, pins: List<Pin>) {
        pinsContainer.removeAllViews()
        if (pins.isEmpty()) {
            pinsContainer.addView(TextView(this).apply {
                text = getString(R.string.pins_empty)
                setPadding(0, 8, 0, 8)
            })
            return
        }
        for (p in pins) pinsContainer.addView(pinRowView(inflater, p, showPinActions = true))
    }

    private fun markerRowView(inflater: LayoutInflater, m: Marker): View {
        val row = inflater.inflate(R.layout.item_marker, markersContainer, false)
        val icon = when (m.type) {
            MarkerType.NOTIFICATION -> getString(R.string.marker_notification)
            MarkerType.APP_CHANGE -> getString(R.string.marker_app)
            MarkerType.CALL_START -> getString(R.string.marker_call_start)
            MarkerType.CALL_END -> getString(R.string.marker_call_end)
            MarkerType.PINNED -> getString(R.string.marker_pinned)
        }
        row.findViewById<View>(R.id.markerColorBar).setBackgroundColor(
            getColor(
                when (m.type) {
                    MarkerType.NOTIFICATION -> R.color.tm_marker_notification
                    MarkerType.APP_CHANGE -> R.color.tm_marker_app
                    MarkerType.CALL_START, MarkerType.CALL_END -> R.color.tm_marker_call
                    MarkerType.PINNED -> R.color.tm_marker_pinned
                },
            ),
        )
        row.findViewById<TextView>(R.id.markerTitle).text = "$icon — ${m.title}"
        row.findViewById<TextView>(R.id.markerMeta).text =
            "${formatTime(m.timeMillis)} • ${m.appName}${if (m.detail.isNotBlank() && m.detail != m.title) " • ${m.detail}" else ""}"
        row.findViewById<Button>(R.id.markerPlayButton).setOnClickListener {
            openPlaybackAt(m.timeMillis)
        }
        val pinButton = row.findViewById<Button>(R.id.markerPinButton)
        pinButton.visibility = View.VISIBLE
        pinButton.setOnClickListener {
            Thread {
                val segs = RecordingStore.listSegments(this)
                val seg = segs.firstOrNull {
                    m.timeMillis >= it.startMillis && m.timeMillis < it.startMillis + it.durationMs
                }
                runOnUiThread {
                    if (seg != null) pinMomentWithNote(m.timeMillis, seg.file.name)
                    else Toast.makeText(this, R.string.marker_no_video, Toast.LENGTH_LONG).show()
                }
            }.start()
        }
        return row
    }

    private fun pinRowView(inflater: LayoutInflater, p: Pin, showPinActions: Boolean): View {
        val row = inflater.inflate(R.layout.item_marker, pinsContainer, false)
        row.findViewById<View>(R.id.markerColorBar)
            .setBackgroundColor(getColor(R.color.tm_marker_pinned))
        val note = if (p.note.isBlank()) getString(R.string.pin_no_note) else p.note
        row.findViewById<TextView>(R.id.markerTitle).text =
            "${getString(R.string.marker_pinned)} — $note"
        row.findViewById<TextView>(R.id.markerMeta).text = formatTime(p.timeMillis)
        row.findViewById<Button>(R.id.markerPlayButton).setOnClickListener {
            openPlaybackAt(p.timeMillis)
        }
        if (showPinActions) {
            val unpin = row.findViewById<Button>(R.id.markerUnpinButton)
            unpin.visibility = View.VISIBLE
            unpin.setOnClickListener {
                PinStore.remove(this, p.id)
                Toast.makeText(this, R.string.pin_removed, Toast.LENGTH_SHORT).show()
                refresh()
            }
            val edit = row.findViewById<Button>(R.id.markerEditButton)
            edit.visibility = View.VISIBLE
            edit.setOnClickListener {
                val input = EditText(this).apply {
                    hint = getString(R.string.pin_note_hint)
                    setText(p.note)
                }
                AlertDialog.Builder(this)
                    .setTitle(R.string.pin_edit_note)
                    .setView(input)
                    .setPositiveButton(R.string.save) { _, _ ->
                        PinStore.updateNote(this, p.id, input.text.toString().trim().take(120))
                        refresh()
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
            val del = row.findViewById<Button>(R.id.markerDeleteButton)
            del.visibility = View.VISIBLE
            del.setOnClickListener {
                AlertDialog.Builder(this)
                    .setMessage(R.string.pin_delete_confirm)
                    .setPositiveButton(R.string.delete_forever) { _, _ ->
                        PinStore.remove(this, p.id)
                        refresh()
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
        }
        return row
    }

    private fun formatTime(millis: Long): String =
        java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault())
            .format(java.util.Date(millis))

    /**
     * Visual timeline: one thumbnail per finished segment, oldest left,
     * newest right, each labelled with its time. Tapping a thumbnail
     * jumps to that moment. Thumbnails load on one background thread,
     * oldest first, so the strip appears immediately with placeholders
     * and fills in as frames are decoded.
     *
     * 0.1.3: each thumbnail also shows marker dots for its segment
     * (🔔 notifications, 📱 app changes, 📞 calls, 📌 pins), so the
     * strip itself tells Abdulrhman where the interesting moments are.
     */
    private fun buildTimelineStrip(segments: List<Segment>, markers: List<Marker>, pins: List<Pin>) {
        timelineStrip.removeAllViews()
        if (segments.isEmpty()) return
        val ascending = segments.sortedBy { it.startMillis }.takeLast(240)
        val inflater = LayoutInflater.from(this)
        val views = HashMap<String, ImageView>()
        for (seg in ascending) {
            val item = inflater.inflate(R.layout.item_thumbnail, timelineStrip, false)
            val time = java.text.SimpleDateFormat(
                "HH:mm", java.util.Locale.getDefault(),
            ).format(java.util.Date(seg.startMillis))
            item.findViewById<TextView>(R.id.thumbnailTime).text = time
            val segEnd = seg.startMillis + seg.durationMs
            val notif = markers.count { it.type == MarkerType.NOTIFICATION && it.timeMillis in seg.startMillis until segEnd }
            val apps = markers.count { it.type == MarkerType.APP_CHANGE && it.timeMillis in seg.startMillis until segEnd }
            val calls = markers.count { (it.type == MarkerType.CALL_START || it.type == MarkerType.CALL_END) && it.timeMillis in seg.startMillis until segEnd }
            val pinCount = pins.count { it.timeMillis in seg.startMillis until segEnd }
            val dots = buildString {
                if (notif > 0) append("🔔$notif ")
                if (apps > 0) append("📱$apps ")
                if (calls > 0) append("📞$calls ")
                if (pinCount > 0) append("📌$pinCount")
            }.trim()
            item.findViewById<TextView>(R.id.thumbnailMarkers).text = dots
            val image = item.findViewById<ImageView>(R.id.thumbnailImage)
            views[seg.id] = image
            item.setOnClickListener { openPlayback(seg) }
            timelineStrip.addView(item)
        }
        val nowView = TextView(this).apply {
            text = getString(R.string.timeline_now)
            textSize = 14f
            setTextColor(getColor(R.color.tm_cyan))
            setPadding(16, 0, 16, 0)
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        timelineStrip.addView(nowView)
        // Scroll to "now" (the right end) once laid out.
        timelineScroll.post { timelineScroll.fullScroll(View.FOCUS_RIGHT) }
        Thread {
            for (seg in ascending) {
                val bitmap: Bitmap? = ThumbnailCache.thumbnail(this, seg)
                val image = views[seg.id] ?: continue
                if (bitmap != null) {
                    runOnUiThread {
                        if (image.isAttachedToWindow) image.setImageBitmap(bitmap)
                    }
                }
            }
        }.start()
    }

    private fun addHeader(text: String) {
        val view = TextView(this).apply {
            this.text = text
            textSize = 16f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(0, 16, 0, 8)
        }
        timelineContainer.addView(view)
    }

    private fun rowView(inflater: LayoutInflater, seg: Segment): View {
        val row = inflater.inflate(R.layout.item_segment, timelineContainer, false)
        val whenText = java.text.SimpleDateFormat(
            "yyyy-MM-dd HH:mm", java.util.Locale.getDefault()
        ).format(java.util.Date(seg.startMillis))
        row.findViewById<TextView>(R.id.segmentTitle).text = whenText
        val mb = "%.1f".format(seg.sizeBytes / 1024.0 / 1024.0)
        val duration = formatDuration(seg.durationMs)
        row.findViewById<TextView>(R.id.segmentMeta).text = when {
            seg.inProgress -> getString(R.string.meta_recording_now, mb)
            seg.inTrash -> getString(R.string.meta_trash, mb, duration)
            else -> getString(R.string.meta_recording, mb, duration)
        }
        val playButton = row.findViewById<Button>(R.id.playButton)
        // A file still being recorded has no finalized header: it cannot
        // play yet. Offer it only after its segment completes.
        playButton.isEnabled = !seg.inProgress && seg.durationMs > 0
        playButton.setOnClickListener { openPlayback(seg) }
        val pinButton = row.findViewById<Button>(R.id.pinButton)
        if (!seg.inProgress && seg.durationMs > 0 && !seg.inTrash) {
            pinButton.visibility = View.VISIBLE
            pinButton.setOnClickListener { pinMomentWithNote(seg.startMillis, seg.file.name) }
        } else {
            pinButton.visibility = View.GONE
        }
        val restoreButton = row.findViewById<Button>(R.id.restoreButton)
        val deleteButton = row.findViewById<Button>(R.id.deleteButton)
        if (seg.inTrash) {
            restoreButton.visibility = View.VISIBLE
            deleteButton.visibility = View.VISIBLE
            restoreButton.setOnClickListener {
                if (RecordingStore.restoreFromTrash(this, seg)) {
                    Toast.makeText(this, R.string.restored, Toast.LENGTH_SHORT).show()
                    refresh()
                } else {
                    Toast.makeText(this, R.string.restore_failed, Toast.LENGTH_SHORT).show()
                }
            }
            deleteButton.setOnClickListener {
                if (RecordingStore.deletePermanently(seg)) refresh()
            }
        } else {
            restoreButton.visibility = View.GONE
            deleteButton.visibility = View.GONE
        }
        return row
    }

    private fun formatMb(bytes: Long): String = "%.1f".format(bytes / 1024.0 / 1024.0)

    private fun formatDuration(ms: Long): String {
        if (ms <= 0) return "—"
        val totalSeconds = ms / 1000
        return "%d:%02d".format(totalSeconds / 60, totalSeconds % 60)
    }

    companion object {
        private const val REQUEST_CAPTURE = 100

        /** Opened with this extra, MainActivity requests capture at once. */
        const val EXTRA_AUTO_START = "auto_start"

        /** Opened with this extra (seconds), MainActivity jumps straight
         * to instant replay from that many seconds ago. Used by the
         * notification replay actions. */
        const val EXTRA_REPLAY_SECONDS = "replay_seconds"

        /** Hourly retention cleanup via the framework JobScheduler. */
        fun scheduleCleanup(context: Context) {
            val service = ComponentName(context, CleanupJobService::class.java)
            val job = JobInfo.Builder(1, service)
                // 15 min is JobScheduler's minimum periodic interval;
                // the job doubles as the recording-health watchdog.
                .setPeriodic(15 * 60 * 1000L)
                .setPersisted(true)
                .build()
            (context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler)
                .schedule(job)
        }
    }
}
