package com.abdulrhman.timemachine.storage

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.util.LruCache
import java.io.File
import java.io.FileOutputStream

/**
 * A point inside the 24-hour timeline: one finished segment plus the
 * offset inside it. Absolute time is what the user thinks in
 * ("before 30 seconds"); segment + offset is what the player needs.
 */
data class Moment(
    val segment: Segment,
    val offsetMs: Long,
    val absoluteMillis: Long,
)

/**
 * Maps between absolute wall-clock time and (segment, offset).
 * Segments must be sorted ascending by startMillis.
 *
 * A segment covers [startMillis, startMillis + durationMs). A target
 * that falls in a gap (rotation, a stopped session) resolves to the
 * start of the next segment after the gap; a target before the oldest
 * segment resolves to the oldest segment's start.
 */
object Timeline {
    fun resolve(segmentsAsc: List<Segment>, targetMillis: Long): Moment? {
        if (segmentsAsc.isEmpty()) return null
        for (seg in segmentsAsc) {
            val end = seg.startMillis + seg.durationMs
            if (targetMillis < end) {
                val offset = (targetMillis - seg.startMillis).coerceIn(0, seg.durationMs)
                return Moment(seg, offset, targetMillis)
            }
        }
        // After the newest segment: clamp to its end.
        val last = segmentsAsc.last()
        return Moment(last, last.durationMs, targetMillis)
    }

    /** "That moment N seconds ago", from the newest finished segment. */
    fun replayTarget(segmentsAsc: List<Segment>, nowMillis: Long, secondsAgo: Long): Moment? =
        resolve(segmentsAsc, nowMillis - secondsAgo * 1000)

    /** Absolute start of the whole visible window (oldest segment). */
    fun windowStart(segmentsAsc: List<Segment>): Long =
        segmentsAsc.firstOrNull()?.startMillis ?: System.currentTimeMillis()

    /** Total playable time across the window, in ms. */
    fun windowDurationMs(segmentsAsc: List<Segment>): Long =
        segmentsAsc.sumOf { it.durationMs }

    /** Position of a moment inside the whole window, in ms. */
    fun windowPositionMs(segmentsAsc: List<Segment>, moment: Moment): Long {
        var pos = 0L
        for (seg in segmentsAsc) {
            if (seg == moment.segment) return pos + moment.offsetMs
            pos += seg.durationMs
        }
        return pos
    }

    /** Moment at a position inside the whole window. */
    fun momentAtWindowPosition(segmentsAsc: List<Segment>, positionMs: Long): Moment? {
        var remaining = positionMs.coerceAtLeast(0)
        for (seg in segmentsAsc) {
            if (remaining < seg.durationMs) {
                return Moment(seg, remaining, seg.startMillis + remaining)
            }
            remaining -= seg.durationMs
        }
        return segmentsAsc.lastOrNull()?.let {
            Moment(it, it.durationMs, it.startMillis + it.durationMs)
        }
    }
}

/**
 * One thumbnail per segment, generated lazily from the video file
 * itself (MediaMetadataRetriever) and cached on disk + in memory, so
 * the timeline strip does not re-decode the same frame every refresh.
 * Thumbnails are small (240px wide, JPEG 80) — a full 24h strip is
 * at most 144 segments, a few MB of cache at most.
 *
 * Must be called off the main thread: decoding a frame is disk I/O.
 */
object ThumbnailCache {
    private val memory = LruCache<String, Bitmap>(24)
    private const val THUMB_WIDTH = 240

    fun thumbnail(context: Context, segment: Segment): Bitmap? {
        memory.get(segment.id)?.let { return it }
        val cacheFile = File(thumbDir(context), segment.id + ".jpg")
        if (cacheFile.exists()) {
            BitmapFactory.decodeFile(cacheFile.absolutePath)?.let {
                memory.put(segment.id, it)
                return it
            }
            cacheFile.delete()
        }
        val frame = extractFrame(segment.file, 0L) ?: return null
        val scaled = scale(frame, THUMB_WIDTH)
        if (scaled != frame) frame.recycle()
        runCatching {
            FileOutputStream(cacheFile).use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
            }
        }
        memory.put(segment.id, scaled)
        return scaled
    }

    private fun thumbDir(context: Context): File =
        File(context.cacheDir, "thumbs").also { it.mkdirs() }

    private fun extractFrame(file: File, atMs: Long): Bitmap? {
        if (!file.exists() || file.length() == 0L) return null // 1.1.3: valid static-screen segments can be <64KB
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.getFrameAtTime(
                atMs * 1000,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
            )
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun scale(bitmap: Bitmap, width: Int): Bitmap {
        if (bitmap.width <= width) return bitmap
        val ratio = width.toFloat() / bitmap.width
        val height = (bitmap.height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, width, height, true)
    }
}
