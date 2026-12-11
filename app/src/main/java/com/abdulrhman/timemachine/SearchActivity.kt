package com.abdulrhman.timemachine

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.abdulrhman.timemachine.player.PlaybackActivity
import com.abdulrhman.timemachine.storage.OcrIndex
import com.abdulrhman.timemachine.storage.RecordingStore
import com.abdulrhman.timemachine.storage.SearchEngine
import com.abdulrhman.timemachine.storage.SearchReason
import com.abdulrhman.timemachine.storage.SearchResult
import com.abdulrhman.timemachine.storage.Segment
import com.abdulrhman.timemachine.storage.ThumbnailCache

/**
 * Search screen (0.1.4) — one box over everything stored locally:
 *
 * - By app: "واتساب", "WhatsApp", "instagram" — moments/markers where
 *   that app was in the foreground.
 * - By time: "22:14", "2026-12-10 22:14", "قبل 3 ساعات", "قبل 30 دقيقة",
 *   "أمس" — jumps to the closest recorded moment.
 * - By text on screen: a word OCR read from a frame — Latin via ML
 *   Kit, Arabic via on-device Tesseract (0.1.6; see OcrIndex).
 * - By pinned notes and notification titles.
 *
 * Results show time, app, thumbnail, and a snippet/reason; tapping one
 * jumps playback to that exact moment (PlaybackActivity, target_millis).
 * Search runs off the main thread. OCR indexing runs in the background
 * when this screen opens (if enabled) and only covers new segments.
 */
class SearchActivity : BaseActivity() {

    private lateinit var queryInput: EditText
    private lateinit var resultsContainer: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var ocrStatusText: TextView
    private lateinit var ocrCheck: CheckBox

    @Volatile
    private var indexingCancelled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_search)

        queryInput = findViewById(R.id.searchInput)
        resultsContainer = findViewById(R.id.searchResults)
        statusText = findViewById(R.id.searchStatus)
        ocrStatusText = findViewById(R.id.ocrStatus)
        ocrCheck = findViewById(R.id.ocrToggle)
        ocrCheck.isChecked = Prefs.ocrEnabled(this)
        ocrCheck.setOnCheckedChangeListener { _, checked ->
            Prefs.setOcrEnabled(this, checked)
            if (checked) startIndexing() else updateOcrStatus()
        }

        findViewById<Button>(R.id.searchButton).setOnClickListener { runSearch() }
        findViewById<Button>(R.id.searchHourAgoButton).setOnClickListener {
            queryInput.setText(getString(R.string.search_hour_ago))
            runSearch()
        }
        findViewById<Button>(R.id.search3HoursAgoButton).setOnClickListener {
            queryInput.setText(getString(R.string.search_3hours_ago))
            runSearch()
        }
        findViewById<Button>(R.id.searchWhatsAppButton).setOnClickListener {
            queryInput.setText(getString(R.string.search_whatsapp))
            runSearch()
        }
        findViewById<Button>(R.id.searchIndexButton).setOnClickListener { startIndexing() }

        updateOcrStatus()
        if (Prefs.ocrEnabled(this)) startIndexing()
    }

    override fun onDestroy() {
        indexingCancelled = true
        super.onDestroy()
    }

    private fun runSearch() {
        val query = queryInput.text.toString().trim()
        if (query.isEmpty()) {
            Toast.makeText(this, R.string.search_empty, Toast.LENGTH_SHORT).show()
            return
        }
        statusText.text = getString(R.string.search_running)
        resultsContainer.removeAllViews()
        Thread {
            val results = SearchEngine.search(this, query)
            val segments = RecordingStore.listSegments(this)
            runOnUiThread { render(results, query, segments) }
        }.start()
    }

    private fun render(results: List<SearchResult>, query: String, segments: List<Segment>) {
        resultsContainer.removeAllViews()
        if (results.isEmpty()) {
            statusText.text = getString(R.string.search_no_results, query)
            return
        }
        statusText.text = getString(R.string.search_count, results.size)
        val inflater = LayoutInflater.from(this)
        for (r in results) {
            resultsContainer.addView(resultRowView(inflater, r, segments))
        }
    }

    private fun resultRowView(inflater: LayoutInflater, r: SearchResult, segments: List<Segment>): View {
        val row = inflater.inflate(R.layout.item_search_result, resultsContainer, false)
        val reasonText = when (r.reason) {
            SearchReason.TIME -> getString(R.string.search_reason_time)
            SearchReason.APP -> getString(R.string.search_reason_app)
            SearchReason.NOTIFICATION_TEXT -> getString(R.string.search_reason_notification)
            SearchReason.PIN_NOTE -> getString(R.string.search_reason_pin)
            SearchReason.OCR_TEXT -> getString(R.string.search_reason_ocr)
        }
        row.findViewById<TextView>(R.id.resultTitle).text =
            if (r.reason == SearchReason.TIME) {
                getString(R.string.search_go_to_time, SearchEngine.formatShortTime(r.timeMillis))
            } else {
                r.title
            }
        row.findViewById<TextView>(R.id.resultMeta).text =
            "${SearchEngine.formatTime(r.timeMillis)} • $reasonText" +
                if (r.appName.isNotBlank()) " • ${r.appName}" else ""
        val snippetView = row.findViewById<TextView>(R.id.resultSnippet)
        val snippet = when (r.reason) {
            SearchReason.TIME -> getString(R.string.search_go_to_time_hint)
            SearchReason.APP -> r.snippet
            SearchReason.NOTIFICATION_TEXT -> r.snippet
            SearchReason.PIN_NOTE -> getString(R.string.search_reason_pin)
            SearchReason.OCR_TEXT -> getString(R.string.search_ocr_snippet, r.title)
        }
        snippetView.text = snippet
        snippetView.visibility = if (snippet.isBlank()) View.GONE else View.VISIBLE
        row.findViewById<Button>(R.id.resultPlayButton).setOnClickListener {
            openPlaybackAt(r.timeMillis)
        }
        row.setOnClickListener { openPlaybackAt(r.timeMillis) }
        // 1.0.0: thumbnail of the real segment this moment falls in,
        // if one exists; otherwise the placeholder stays.
        val seg = segments.firstOrNull {
            r.timeMillis >= it.startMillis && r.timeMillis < it.startMillis + it.durationMs
        }
        if (seg != null) {
            val image = row.findViewById<ImageView>(R.id.resultThumbnail)
            Thread {
                val bitmap = ThumbnailCache.thumbnail(this, seg)
                if (bitmap != null) {
                    runOnUiThread { if (image.isAttachedToWindow) image.setImageBitmap(bitmap) }
                }
            }.start()
        }
        return row
    }

    /** Jump playback to an absolute moment (same path as markers/pins). */
    private fun openPlaybackAt(timeMillis: Long) {
        Thread {
            val playable = RecordingStore.listSegments(this).sortedBy { it.startMillis }
            val moment = com.abdulrhman.timemachine.storage.Timeline.resolve(playable, timeMillis)
            val trash = RecordingStore.listTrash(this)
            val trashMoment = trash.firstOrNull {
                timeMillis >= it.startMillis && timeMillis < it.startMillis + it.durationMs
            }
            runOnUiThread {
                when {
                    moment != null && moment.segment.durationMs > 0 -> {
                        val intent = Intent(this, PlaybackActivity::class.java).apply {
                            putExtra(PlaybackActivity.EXTRA_PATH, moment.segment.file.absolutePath)
                            putExtra(PlaybackActivity.EXTRA_TITLE, moment.segment.id)
                            putExtra(PlaybackActivity.EXTRA_TARGET_MILLIS, moment.absoluteMillis)
                        }
                        startActivity(intent)
                    }
                    trashMoment != null -> {
                        // PlaybackActivity's playlist is recordings only
                        // (it cannot play trash files directly) — tell
                        // Abdulrhman to restore it from the trash list.
                        Toast.makeText(
                            this,
                            R.string.search_in_trash,
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                    else -> Toast.makeText(
                        this,
                        R.string.marker_no_video,
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }.start()
    }

    /** Index new segments' on-screen text in the background. */
    private fun startIndexing() {
        if (!Prefs.ocrEnabled(this)) {
            updateOcrStatus()
            return
        }
        indexingCancelled = false
        ocrStatusText.text = getString(R.string.ocr_indexing_start)
        Thread {
            val segments = RecordingStore.listSegments(this).sortedBy { it.startMillis }
            val missing = OcrIndex.unindexedSegments(this, segments)
            if (missing.isEmpty()) {
                runOnUiThread { updateOcrStatus() }
                return@Thread
            }
            OcrIndex.indexSegments(this, missing, onProgress = { done, total ->
                runOnUiThread {
                    ocrStatusText.text = getString(R.string.ocr_indexing_progress, done, total)
                }
            }, isCancelled = { indexingCancelled })
            runOnUiThread { updateOcrStatus() }
        }.start()
    }

    private fun updateOcrStatus() {
        if (!Prefs.ocrEnabled(this)) {
            ocrStatusText.text = getString(R.string.ocr_disabled)
            return
        }
        val count = OcrIndex.load(this).size
        // 0.1.6: OCR is unavailable only if BOTH engines failed — Latin
        // (ML Kit) and Arabic (Tesseract) are independent.
        val bothFailed = OcrIndex.engineAvailable == false &&
            com.abdulrhman.timemachine.storage.ArabicOcr.engineAvailable == false
        ocrStatusText.text = when {
            bothFailed -> getString(R.string.ocr_unavailable)
            else -> getString(R.string.ocr_indexed, count)
        }
    }
}
