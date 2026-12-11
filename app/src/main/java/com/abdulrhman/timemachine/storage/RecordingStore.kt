package com.abdulrhman.timemachine.storage

import android.content.Context
import android.media.MediaMetadataRetriever
import android.os.Environment
import java.io.File
import java.text.SimpleDateFormat
import android.os.StatFs
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.Date
import java.util.Locale

/**
 * A recorded slice of the screen.
 * File names encode the start time with millisecond precision:
 * seg_20261210_223000123.mp4 (old 0.1.0 files used second precision and
 * are still parsed).
 */
data class Segment(
    val id: String,
    val startMillis: Long,
    val file: File,
    val sizeBytes: Long,
    val durationMs: Long,
    val inTrash: Boolean,
    val trashedAtMillis: Long? = null,
    val inProgress: Boolean = false,
)

/** Result of loading the timeline for display. */
data class TimelineResult(
    val playable: List<Segment>,
    val inProgress: List<Segment>,
    /** Non-empty files that cannot be played (no finalized MP4 header). */
    val skippedCount: Int,
)

/**
 * Files the recorder is currently writing or has reserved as the next
 * output file. They have no finalized MP4 header yet (the `moov` atom is
 * only written when MediaRecorder switches files or stops), so they must
 * never be offered as playable — offering them is what made 0.1.0 show
 * "cannot play this video" for the newest segment.
 */
object ActiveFiles {
    private val active = Collections.synchronizedSet(HashSet<String>())
    fun markActive(file: File) {
        active.add(file.absolutePath)
    }

    fun markDone(file: File?) {
        if (file != null) active.remove(file.absolutePath)
    }

    fun isActive(file: File): Boolean = active.contains(file.absolutePath)
}

object RecordingStore {
    // 1.1.0: 60-second files. A sudden process kill / battery pull can
    // only lose the unfinalized tail, so the worst case is now ~1 minute
    // instead of ~10. Trade-off: up to 1440 files/day, so duration
    // probing is cached below and the UI caps how many rows it renders.
    const val SEGMENT_MS = 60L * 1000
    const val RETENTION_MS = 24L * 60 * 60 * 1000   // 24-hour rolling window
    const val TRASH_RETENTION_MS = 7L * 24 * 60 * 60 * 1000 // trash: 7 days
    const val RECORD_WIDTH = 1280
    const val RECORD_HEIGHT = 720
    const val RECORD_FPS = 15
    const val RECORD_BITRATE = 900_000              // ~0.4 GB per hour
    const val TRASH_WIDTH = 640
    const val TRASH_HEIGHT = 360
    const val TRASH_BITRATE = 400_000               // ~0.18 GB per hour
    const val RECORDING_MAX_BYTES = 8L * 1024 * 1024 * 1024  // 8 GB quota
    const val TRASH_MAX_BYTES = 3L * 1024 * 1024 * 1024      // 3 GB quota

    private val fileNameFormat = SimpleDateFormat("yyyyMMdd_HHmmssSSS", Locale.US)
    private val legacyFormat = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    /** Monotonic start times: guarantees two segment files can never share
     * a name, even when created in the same millisecond. In 0.1.0 the
     * names had only second precision, so the "current" file and the
     * pre-created "next" file could be the SAME file — the recorder would
     * then truncate/overwrite the segment it was writing on rotation. */
    @Volatile
    private var lastStartMillis = 0L

    @Synchronized
    fun nextStartMillis(): Long {
        val now = System.currentTimeMillis()
        lastStartMillis = maxOf(now, lastStartMillis + 1)
        return lastStartMillis
    }

    fun segmentsDir(context: Context): File =
        File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "segments")
            .also { it.mkdirs() }

    fun trashDir(context: Context): File =
        File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "trash")
            .also { it.mkdirs() }

    fun fileNameFor(startMillis: Long): String =
        "seg_${fileNameFormat.format(Date(startMillis))}.mp4"

    fun newSegmentFile(context: Context, startMillis: Long = nextStartMillis()): File =
        File(segmentsDir(context), fileNameFor(startMillis))

    private fun parseStartMillis(name: String): Long? {
        val stamp = name.removePrefix("seg_").removeSuffix(".mp4")
        return try {
            fileNameFormat.parse(stamp)?.time
        } catch (_: Exception) {
            try {
                legacyFormat.parse(stamp)?.time
            } catch (_: Exception) {
                null
            }
        }
    }

    /** Duration in ms, or 0 if the file has no finalized MP4 header
     * (`moov` atom). MediaMetadataRetriever returns a duration only when
     * the header exists, so this is the cheapest reliable "is this file
     * actually playable?" check. */
    private val probeCache = ConcurrentHashMap<String, Long>()

    fun probeDurationMs(file: File): Long {
        // 1.1.3: no minimum-size gate. A finalized segment of a static
        // screen (or a short final segment) can legitimately be well
        // under 64 KB; the old gate reported duration 0 for it, so it
        // vanished from the timeline and quarantineOrphanSegments then
        // renamed a VALID recording to .broken. The retriever itself is
        // the validity check: an unfinalized file throws / has no
        // duration regardless of size.
        if (!file.exists() || file.length() == 0L) return 0
        val cacheKey = file.absolutePath + "|" + file.length() + "|" + file.lastModified()
        probeCache[cacheKey]?.let { return it }
        // Bound the cache: one entry per segment, ~1440/day, and the
        // process can live for days. Clearing is safe (re-probe on miss).
        if (probeCache.size > 4096) probeCache.clear()
        val probed = probeDurationUncached(file)
        if (probed > 0) probeCache[cacheKey] = probed
        return probed
    }

    private fun probeDurationUncached(file: File): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0
        } catch (_: Exception) {
            0
        } finally {
            runCatching { retriever.release() }
        }
    }

    fun isPlayable(file: File): Boolean = probeDurationMs(file) > 0

    private fun toSegment(file: File, inTrash: Boolean, trashedAt: Long? = null): Segment? {
        val start = parseStartMillis(file.name) ?: return null
        val duration = if (ActiveFiles.isActive(file)) 0 else probeDurationMs(file)
        return Segment(
            id = file.name,
            startMillis = start,
            file = file,
            sizeBytes = file.length(),
            durationMs = duration,
            inTrash = inTrash,
            trashedAtMillis = trashedAt,
            inProgress = ActiveFiles.isActive(file),
        )
    }

    /** Every segment file on disk, playable or not (used by retention). */
    fun listAllSegments(context: Context): List<Segment> =
        segmentsDir(context).listFiles()
            ?.filter { it.isFile && it.name.endsWith(".mp4") }
            ?.mapNotNull { toSegment(it, inTrash = false) }
            ?.sortedByDescending { it.startMillis } ?: emptyList()

    /** Only segments that can actually be played (finalized, non-empty). */
    fun listSegments(context: Context): List<Segment> =
        listAllSegments(context).filter { !it.inProgress && it.durationMs > 0 }

    fun listInProgress(context: Context): List<Segment> =
        listAllSegments(context).filter { it.inProgress }

    /** Timeline for the UI: playable segments, the segment(s) still being
     * recorded, and how many non-empty files were skipped as unplayable. */
    fun loadTimeline(context: Context): TimelineResult {
        val all = listAllSegments(context)
        val playable = all.filter { !it.inProgress && it.durationMs > 0 }
        val inProgress = all.filter { it.inProgress }
        val skipped = all.count { !it.inProgress && it.durationMs <= 0 && it.sizeBytes > 0 }
        return TimelineResult(playable, inProgress, skipped)
    }

    fun listTrash(context: Context): List<Segment> =
        trashDir(context).listFiles()
            ?.filter { it.isFile && it.name.endsWith(".mp4") }
            ?.mapNotNull { f ->
                parseStartMillis(f.name)?.let {
                    Segment(
                        f.name, it, f, f.length(),
                        durationMs = probeDurationMs(f),
                        inTrash = true, trashedAtMillis = f.lastModified(),
                    )
                }
            }?.sortedByDescending { it.startMillis } ?: emptyList()

    fun totalBytes(dir: File): Long =
        dir.listFiles()?.sumOf { if (it.isFile) it.length() else 0L } ?: 0L

    /**
     * Retention pipeline, run periodically (CleanupJobService) and on service start:
     * 1. Empty (0-byte) placeholder files are deleted — they can never play.
     * 2. Segments older than 24h are transcoded to a compressed copy in trash
     *    and the original is deleted. Trash still uses disk space — the saving
     *    comes from the lower bitrate/resolution, NOT from the move itself.
     * 3. Trash items older than 7 days are permanently deleted.
     * 4. Quotas are enforced oldest-first (recordings 8 GB, trash 3 GB).
     * Files currently being recorded are never touched.
     */
    // 1.1.3: synchronized — retention is spawned every rotation (60s),
    // on stop, on watchdog storage pressure, and hourly by
    // CleanupJobService, all on separate threads with no coordination.
    // Two concurrent runs could transcode the same expired segment to
    // the same trash destination and delete/rename under each other.
    @Synchronized
    fun applyRetention(context: Context) {
        val now = System.currentTimeMillis()
        // 0.1.3: pinned segments are never rotated, trashed, or deleted —
        // a pin is a promise that the moment stays.
        val pinned = PinStore.pinnedSegmentNames(context)
        for (seg in listAllSegments(context)) {
            if (ActiveFiles.isActive(seg.file)) continue
            if (seg.file.name in pinned) continue
            if (seg.sizeBytes == 0L) {
                seg.file.delete()
                continue
            }
            if (now - seg.startMillis > RETENTION_MS) {
                moveToTrash(context, seg)
            }
        }
        for (trashed in listTrash(context)) {
            val trashedAt = trashed.trashedAtMillis ?: trashed.startMillis
            if (now - trashedAt > TRASH_RETENTION_MS) {
                trashed.file.delete()
            }
        }
        enforceQuota(segmentsDir(context), RECORDING_MAX_BYTES, pinned)
        enforceQuota(trashDir(context), TRASH_MAX_BYTES)
    }

    private fun moveToTrash(context: Context, seg: Segment) {
        val dest = File(trashDir(context), seg.file.name)
        // Compressed copy first; only delete the original if the copy is
        // real AND playable. A transcoded file with no valid header is
        // useless — fall back to moving the original as-is instead.
        val ok = Transcoder.transcode(seg.file, dest, TRASH_WIDTH, TRASH_HEIGHT, TRASH_BITRATE)
        if (ok && probeDurationMs(dest) > 0) {
            seg.file.delete()
        } else {
            dest.delete()
            seg.file.renameTo(dest)
        }
        dest.setLastModified(System.currentTimeMillis())
    }

    /** Restore a trash item back into the 24h recordings list. */
    fun restoreFromTrash(context: Context, seg: Segment): Boolean {
        val dest = File(segmentsDir(context), seg.file.name)
        val moved = if (seg.file.renameTo(dest)) {
            true
        } else {
            // renameTo can fail across filesystems; copy instead.
            runCatching {
                seg.file.copyTo(dest, overwrite = true)
                seg.file.delete()
                true
            }.getOrDefault(false)
        }
        // Never "restore" a file that cannot play — put it back in trash.
        if (moved && probeDurationMs(dest) <= 0 && dest.length() > 0) {
            dest.renameTo(seg.file)
            return false
        }
        return moved
    }

    fun deletePermanently(seg: Segment): Boolean = seg.file.delete()

    /** Free bytes on the volume holding the recordings. */
    fun freeSpaceBytes(context: Context): Long = try {
        StatFs(segmentsDir(context).absolutePath).availableBytes
    } catch (_: Exception) {
        Long.MAX_VALUE
    }

    /**
     * 1.1.0 orphan validation on (re)start: a segment left unfinalized by
     * a sudden kill has no moov atom and can never play. There is no safe
     * way to rebuild that header, so quarantine it as .broken (kept on
     * disk for inspection, out of the timeline) instead of leaving a
     * silent hole that looks like a recording. Recent files and pinned
     * segments are left alone. Returns how many were quarantined.
     */
    @Synchronized
    fun quarantineOrphanSegments(context: Context): Int {
        val pinned = PinStore.pinnedSegmentNames(context)
        val cutoff = System.currentTimeMillis() - 120_000
        var count = 0
        for (seg in listAllSegments(context)) {
            if (ActiveFiles.isActive(seg.file)) continue
            if (seg.file.name in pinned) continue
            if (seg.sizeBytes == 0L || seg.durationMs > 0) continue
            if (seg.file.lastModified() > cutoff) continue
            val dest = File(seg.file.parentFile, seg.file.name + ".broken")
            if (runCatching { seg.file.renameTo(dest) }.getOrDefault(false)) count++
        }
        return count
    }

    private fun enforceQuota(dir: File, maxBytes: Long, protected: Set<String> = emptySet()) {
        var total = totalBytes(dir)
        val files = dir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".mp4") && !ActiveFiles.isActive(it) && it.name !in protected }
            ?.sortedBy { it.lastModified() } ?: return
        for (f in files) {
            if (total <= maxBytes) break
            val size = f.length()
            if (f.delete()) total -= size
        }
    }
}
