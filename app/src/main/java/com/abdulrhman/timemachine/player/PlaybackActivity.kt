package com.abdulrhman.timemachine.player

import android.app.Activity
import android.app.AlertDialog
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import com.abdulrhman.timemachine.BaseActivity
import com.abdulrhman.timemachine.R
import com.abdulrhman.timemachine.storage.Moment
import com.abdulrhman.timemachine.storage.Pin
import com.abdulrhman.timemachine.storage.PinStore
import com.abdulrhman.timemachine.storage.RecordingStore
import com.abdulrhman.timemachine.storage.Segment
import com.abdulrhman.timemachine.storage.Timeline
import java.io.File

/**
 * Plays the 24-hour timeline as one continuous window.
 *
 * 0.1.2 changes (was: one finished segment only, standard controller):
 * - The playlist is every playable segment, oldest first. When a
 *   segment ends, playback advances automatically to the next one —
 *   the user watches time flow, not files.
 * - The seek bar spans the WHOLE window (sum of all segment
 *   durations), not just one file: scrubbing past a segment's start
 *   loads the previous segment, scrubbing past its end loads the next.
 * - Opened with EXTRA_TARGET_MILLIS (absolute wall-clock time, from
 *   instant replay or a timeline thumbnail) it resolves to the right
 *   segment + offset, even across segment boundaries. The old
 *   EXTRA_PATH / EXTRA_START_MS path is still supported.
 * - Play/pause and previous/next-segment buttons, with the current
 *   absolute time shown under the video.
 *
 * 0.1.1 fix kept: the file is validated first (exists, non-trivial
 * size, real duration from the MP4 header), and playback errors are
 * explained in Arabic with the file's size and duration.
 */
class PlaybackActivity : BaseActivity() {

    companion object {
        const val EXTRA_PATH = "path"
        const val EXTRA_TITLE = "title"
        const val EXTRA_START_MS = "start_ms"
        /** Absolute wall-clock time to jump to (from replay / timeline). */
        const val EXTRA_TARGET_MILLIS = "target_millis"
    }

    private lateinit var videoView: VideoView
    private lateinit var errorText: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var currentTimeText: TextView
    private lateinit var totalTimeText: TextView
    private lateinit var playPauseButton: Button
    private lateinit var prevButton: Button
    private lateinit var nextButton: Button
    private lateinit var momentText: TextView

    private var playlist: List<Segment> = emptyList()
    private var currentIndex = -1
    private var pendingOffsetMs: Long = 0
    private var scrubbing = false
    private var prepared = false
    private val handler = Handler(Looper.getMainLooper())
    private val progressUpdater = object : Runnable {
        override fun run() {
            updateProgress()
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_playback)
        title = intent.getStringExtra(EXTRA_TITLE) ?: getString(R.string.playback)
        videoView = findViewById(R.id.videoView)
        errorText = findViewById(R.id.errorText)
        seekBar = findViewById(R.id.seekBar)
        currentTimeText = findViewById(R.id.currentTimeText)
        totalTimeText = findViewById(R.id.totalTimeText)
        playPauseButton = findViewById(R.id.playPauseButton)
        prevButton = findViewById(R.id.prevButton)
        nextButton = findViewById(R.id.nextButton)
        momentText = findViewById(R.id.momentText)

        playlist = RecordingStore.listSegments(this).sortedBy { it.startMillis }
        if (playlist.isEmpty()) {
            showError(getString(R.string.playback_error_no_segments))
            return
        }

        val startMoment = resolveStartMoment() ?: run {
            showError(getString(R.string.playback_error_no_segments))
            return
        }
        currentIndex = playlist.indexOf(startMoment.segment)
        pendingOffsetMs = startMoment.offsetMs
        seekBar.max = Timeline.windowDurationMs(playlist).toInt().coerceAtLeast(1)
        totalTimeText.text = formatDuration(Timeline.windowDurationMs(playlist))

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val moment = Timeline.momentAtWindowPosition(playlist, progress.toLong())
                    if (moment != null) {
                        currentTimeText.text = formatDuration(progress.toLong())
                        momentText.text = formatMoment(moment)
                    }
                }
            }

            override fun onStartTrackingTouch(bar: SeekBar) {
                scrubbing = true
            }

            override fun onStopTrackingTouch(bar: SeekBar) {
                scrubbing = false
                val moment = Timeline.momentAtWindowPosition(playlist, bar.progress.toLong())
                if (moment != null) jumpTo(moment)
            }
        })

        playPauseButton.setOnClickListener {
            if (videoView.isPlaying) {
                videoView.pause()
                playPauseButton.setText(R.string.resume_play)
            } else {
                videoView.start()
                playPauseButton.setText(R.string.pause)
            }
        }
        prevButton.setOnClickListener { stepSegment(-1) }
        nextButton.setOnClickListener { stepSegment(1) }

        // 0.1.3: pin the moment currently on screen, with an optional
        // Arabic note. The pin protects its segment from ever expiring.
        findViewById<Button>(R.id.pinButton).setOnClickListener {
            val seg = currentSegment()
            if (seg == null) {
                Toast.makeText(this, R.string.playback_error_no_segments, Toast.LENGTH_SHORT).show()
            } else {
                val momentMillis = seg.startMillis + videoView.currentPosition
                val input = EditText(this).apply { hint = getString(R.string.pin_note_hint) }
                AlertDialog.Builder(this)
                    .setTitle(R.string.pin_button)
                    .setView(input)
                    .setPositiveButton(R.string.save) { _, _ ->
                        PinStore.add(
                            this,
                            Pin(
                                id = "pin_$momentMillis",
                                timeMillis = momentMillis,
                                segmentName = seg.file.name,
                                note = input.text.toString().trim().take(120),
                                createdMillis = System.currentTimeMillis(),
                            ),
                        )
                        Toast.makeText(this, R.string.pin_saved, Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
        }

        videoView.setOnErrorListener { _, what, extra ->
            val seg = currentSegment()
            showError(
                getString(
                    R.string.playback_error_generic,
                    what, extra,
                    seg?.file?.name ?: "?",
                    "%.1f".format((seg?.sizeBytes ?: 0) / 1024.0 / 1024.0),
                ),
            )
            true
        }
        videoView.setOnPreparedListener { player ->
            prepared = true
            if (pendingOffsetMs > 0) {
                player.seekTo(pendingOffsetMs.toInt())
                pendingOffsetMs = 0
            }
            player.start()
            playPauseButton.setText(R.string.pause)
        }
        videoView.setOnCompletionListener {
            // End of this segment: flow into the next one automatically.
            if (!stepSegment(1, silentAtEnd = true)) {
                playPauseButton.setText(R.string.resume_play)
            }
        }
        loadCurrent()
    }

    override fun onResume() {
        super.onResume()
        handler.post(progressUpdater)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(progressUpdater)
        if (videoView.isPlaying) videoView.pause()
    }

    override fun onDestroy() {
        handler.removeCallbacks(progressUpdater)
        super.onDestroy()
    }

    /** Where playback should begin, from the intent that opened us. */
    private fun resolveStartMoment(): Moment? {
        if (intent.hasExtra(EXTRA_TARGET_MILLIS)) {
            val target = intent.getLongExtra(EXTRA_TARGET_MILLIS, 0)
            if (target > 0) return Timeline.resolve(playlist, target)
        }
        val path = intent.getStringExtra(EXTRA_PATH)
        if (path != null) {
            val seg = playlist.firstOrNull { it.file.absolutePath == path }
            if (seg != null) {
                val offset = intent.getLongExtra(EXTRA_START_MS, 0)
                    .coerceIn(0, seg.durationMs)
                return Moment(seg, offset, seg.startMillis + offset)
            }
        }
        // Default: the newest segment, from its start.
        val last = playlist.last()
        return Moment(last, 0, last.startMillis)
    }

    private fun currentSegment(): Segment? =
        if (currentIndex in playlist.indices) playlist[currentIndex] else null

    private fun loadCurrent() {
        val seg = currentSegment() ?: return
        if (!seg.file.exists() || seg.file.length() < 1024 || seg.durationMs <= 0) {
            showError(
                getString(
                    R.string.playback_error_empty,
                    seg.file.name,
                    "%.1f".format(seg.file.length() / 1024.0 / 1024.0),
                    formatDuration(seg.durationMs),
                ),
            )
            return
        }
        prepared = false
        momentText.text = formatMoment(
            Moment(seg, pendingOffsetMs, seg.startMillis + pendingOffsetMs),
        )
        videoView.setVideoURI(Uri.fromFile(seg.file))
    }

    private fun jumpTo(moment: Moment) {
        val index = playlist.indexOf(moment.segment)
        if (index < 0) return
        currentIndex = index
        pendingOffsetMs = moment.offsetMs
        loadCurrent()
    }

    /**
     * Move to the neighbouring segment. Returns false when there is no
     * further segment in that direction.
     */
    private fun stepSegment(delta: Int, silentAtEnd: Boolean = false): Boolean {
        val next = currentIndex + delta
        if (next !in playlist.indices) {
            if (!silentAtEnd) {
                Toast.makeText(
                    this,
                    if (delta < 0) R.string.no_previous_segment else R.string.no_next_segment,
                    Toast.LENGTH_SHORT,
                ).show()
            }
            return false
        }
        currentIndex = next
        val seg = playlist[next]
        pendingOffsetMs = if (delta < 0) maxOf(0, seg.durationMs - 1000) else 0
        loadCurrent()
        return true
    }

    private fun updateProgress() {
        if (!prepared || scrubbing || currentIndex !in playlist.indices) return
        val seg = playlist[currentIndex]
        val windowPos = Timeline.windowPositionMs(
            playlist,
            Moment(seg, videoView.currentPosition.toLong(), seg.startMillis),
        )
        seekBar.progress = windowPos.toInt()
        currentTimeText.text = formatDuration(windowPos)
        momentText.text = formatMoment(
            Moment(
                seg,
                videoView.currentPosition.toLong(),
                seg.startMillis + videoView.currentPosition,
            ),
        )
    }

    private fun showError(message: String) {
        videoView.visibility = View.GONE
        findViewById<View>(R.id.playbackControls).visibility = View.GONE
        errorText.visibility = View.VISIBLE
        errorText.text = message
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun formatDuration(ms: Long): String {
        if (ms <= 0) return "0:00"
        val totalSeconds = ms / 1000
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, seconds)
        else "%d:%02d".format(minutes, seconds)
    }

    private fun formatMoment(moment: Moment): String {
        val time = java.text.SimpleDateFormat(
            "HH:mm:ss", java.util.Locale.getDefault(),
        ).format(java.util.Date(moment.absoluteMillis))
        val date = java.text.SimpleDateFormat(
            "yyyy-MM-dd", java.util.Locale.getDefault(),
        ).format(java.util.Date(moment.absoluteMillis))
        return "$date  $time"
    }
}
