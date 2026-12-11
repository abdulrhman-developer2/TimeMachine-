package com.abdulrhman.timemachine.storage

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * On-screen text index (0.1.4) — OCR of recorded frames, on-device.
 *
 * Engine: ML Kit Text Recognition v2, bundled Latin model
 * (com.google.mlkit:text-recognition 16.0.1 + bundled-common 17.0.0).
 * The model ships INSIDE the APK (assets + native library), so OCR
 * works with no internet and no Google Play Services download.
 *
 * 0.1.6: Arabic text on screen is recognised too, by on-device
 * Tesseract (tess-two 9.1.0, `ara.traineddata` from tessdata_fast) —
 * see ArabicOcr. Each frame is read by BOTH engines and the texts are
 * merged into one OcrEntry. Tesseract's fast model is less accurate
 * than ML Kit's Latin model on small/low-contrast text, and slower
 * (a few seconds per frame), so the first full indexing pass takes
 * longer. If either engine cannot start, the other still runs.
 *
 * Indexing is incremental and background-only: one frame per segment
 * is recognised at a time (middle of the segment, then 25% and 75%),
 * and results are stored in ocr_index.json. If the engine cannot
 * start (missing native library, no Play Services context, any
 * exception), OCR is marked unavailable and search simply skips it —
 * markers, pins, app and time search keep working.
 *
 * Cost: recognising a frame takes ~0.5–2 seconds on a phone, so a
 * full day (up to 144 segments) takes minutes the first time. The
 * index persists, so later runs only cover new segments.
 */
data class OcrEntry(
    val segmentId: String,
    val timeMillis: Long,
    val text: String,
)

object OcrIndex {
    private const val MAX_ENTRIES = 500
    private const val MAX_TEXT_CHARS = 2000
    private const val RECOGNIZE_TIMEOUT_SEC = 15L
    private const val MAX_FRAME_WIDTH = 1024

    @Volatile
    var engineAvailable: Boolean? = null
        private set

    private var recognizer: TextRecognizer? = null

    private fun file(context: Context): File =
        File(context.filesDir, "ocr_index.json")

    @Synchronized
    fun load(context: Context): List<OcrEntry> {
        val f = file(context)
        if (!f.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                OcrEntry(
                    segmentId = o.optString("segmentId"),
                    timeMillis = o.optLong("timeMillis"),
                    text = o.optString("text"),
                )
            }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    private fun save(context: Context, entries: List<OcrEntry>) {
        val arr = JSONArray()
        for (e in entries.takeLast(MAX_ENTRIES)) {
            arr.put(
                JSONObject()
                    .put("segmentId", e.segmentId)
                    .put("timeMillis", e.timeMillis)
                    .put("text", e.text),
            )
        }
        runCatching { file(context).writeText(arr.toString()) }
    }

    /** Segments not yet indexed (playable only — in-progress files have
     * no finalized header and cannot be read). */
    fun unindexedSegments(context: Context, segments: List<Segment>): List<Segment> {
        val done = load(context).map { it.segmentId }.toSet()
        return segments.filter { it.durationMs > 0 && !it.inProgress && it.id !in done }
    }

    /**
     * Index the given segments in the background. Calls onProgress after
     * each segment. Stops early if the engine is unavailable or the
     * caller cancels. Never throws.
     */
    fun indexSegments(
        context: Context,
        segments: List<Segment>,
        onProgress: (done: Int, total: Int) -> Unit,
        isCancelled: () -> Boolean = { false },
    ) {
        val appContext = context.applicationContext
        var done = 0
        val existing = load(appContext).toMutableList()
        for (seg in segments) {
            if (isCancelled()) break
            val texts = ArrayList<String>()
            for (fraction in listOf(0.5f, 0.25f, 0.75f)) {
                if (isCancelled()) break
                val atMs = (seg.durationMs * fraction).toLong()
                val frame = extractFrame(seg.file, atMs) ?: continue
                // 0.1.6: read the frame with BOTH engines — ML Kit for
                // Latin, Tesseract for Arabic — and merge the texts.
                // A frame counts as good if either engine returns text.
                val latin = recognize(appContext, frame)
                val arabic = ArabicOcr.recognize(appContext, frame)
                frame.recycle()
                val merged = listOfNotNull(latin, arabic)
                    .joinToString("\n").trim()
                if (merged.isNotBlank()) {
                    texts.add(merged)
                    if (texts.size >= 2) break // two good frames are enough
                }
            }
            val joined = texts.distinct().joinToString("\n").take(MAX_TEXT_CHARS)
            if (joined.isNotBlank()) {
                existing.removeAll { it.segmentId == seg.id }
                existing.add(
                    OcrEntry(
                        segmentId = seg.id,
                        timeMillis = seg.startMillis + seg.durationMs / 2,
                        text = joined,
                    ),
                )
                save(appContext, existing)
            }
            done++
            onProgress(done, segments.size)
        }
    }

    /** Drop index entries whose segment no longer exists on disk. */
    @Synchronized
    fun prune(context: Context, liveSegmentIds: Set<String>) {
        val kept = load(context).filter { it.segmentId in liveSegmentIds }
        if (kept.size != load(context).size) save(context, kept)
    }

    /** Recognise Latin text in one frame. Null when the engine is
     * unavailable or the frame has no readable text. Never throws. */
    private fun recognize(context: Context, bitmap: Bitmap): String? {
        val client = getRecognizer(context) ?: return null
        return try {
            val image = InputImage.fromBitmap(bitmap, 0)
            val task = client.process(image)
            val result = Tasks.await(task, RECOGNIZE_TIMEOUT_SEC, TimeUnit.SECONDS)
            result.text.trim().ifBlank { null }
        } catch (_: Exception) {
            engineAvailable = false
            null
        }
    }

    private fun getRecognizer(context: Context): TextRecognizer? {
        recognizer?.let { return it }
        if (engineAvailable == false) return null
        return try {
            // Auto-init runs via MlKitInitProvider (declared in the app
            // manifest). If it did not run, getClient still works — the
            // bundled recogniser initialises lazily on first use.
            val client = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            recognizer = client
            engineAvailable = true
            client
        } catch (_: Exception) {
            engineAvailable = false
            null
        }
    }

    private fun extractFrame(file: File, atMs: Long): Bitmap? {
        if (!file.exists() || file.length() == 0L) return null // 1.1.3: valid static-screen segments can be <64KB
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val frame = retriever.getFrameAtTime(
                atMs * 1000,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
            ) ?: return null
            scaleDown(frame)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun scaleDown(bitmap: Bitmap): Bitmap {
        if (bitmap.width <= MAX_FRAME_WIDTH) return bitmap
        val ratio = MAX_FRAME_WIDTH.toFloat() / bitmap.width
        val height = (bitmap.height * ratio).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(bitmap, MAX_FRAME_WIDTH, height, true)
        bitmap.recycle()
        return scaled
    }
}
