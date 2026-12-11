package com.abdulrhman.timemachine

/**
 * 1.1.1 encoder-stall detection.
 *
 * Why 1.1.0 false-positived on a healthy recording: the capture source
 * is a mirrored virtual display. When the screen content does not
 * change (reading a chat, a static page), SurfaceFlinger delivers no
 * new frames, the H.264 encoder writes nothing, the segment file size
 * stays frozen, and media time may not advance enough to trigger the
 * 60s max-duration rotation either. The 1.1.0 watchdog sampled the
 * file every 30s and killed the whole session after 180s without
 * growth — so a perfectly healthy recording of a mostly-static screen
 * was stopped every few minutes with "encoder stopped writing".
 *
 * This detector therefore:
 *  - tracks growth per segment file (a rotation to a new file resets
 *    everything, even if the rotation callback was missed),
 *  - grants a grace period after session start / rotation / recovery
 *    while MediaRecorder buffers its first output,
 *  - never declares a stall while the screen is off (no frames are
 *    expected then) and re-arms the grace period when it turns on,
 *  - requires sustained no-growth far beyond one segment (240s) with
 *    the screen on before reporting a stall,
 *  - reports a stall only once, then re-arms, so the caller can try
 *    automatic recovery instead of being spammed every sample.
 *
 * Even a reported stall is not proof of encoder death (a static
 * screen looks identical), so the caller must attempt in-session
 * recovery first and only alert the user if recovery fails.
 *
 * Pure Kotlin with injected time so it can be unit-tested off-device.
 */
class StallDetector(
    private val graceMs: Long = 90_000,
    private val stallMs: Long = 240_000,
) {
    private var fileId: String? = null
    private var lastSize: Long = -1L
    private var lastGrowthAt: Long = 0L
    private var segmentStartedAt: Long = 0L
    private var wasInteractive: Boolean = true

    /** Explicit reset on session start, rotation, or recovery. */
    fun reset(now: Long, newFileId: String? = null) {
        fileId = newFileId
        lastSize = -1L
        lastGrowthAt = now
        segmentStartedAt = now
    }

    /**
     * Feed one sample. Returns true exactly once when a sustained
     * stall is detected; the caller should attempt recovery.
     */
    fun sample(now: Long, currentFileId: String?, size: Long, interactive: Boolean): Boolean {
        if (currentFileId != fileId) {
            // Segment rotation (or first sample): never a stall.
            reset(now, currentFileId)
            lastSize = size
            wasInteractive = interactive
            return false
        }
        if (!interactive) {
            // Screen off: no frames expected. Keep re-arming so the
            // grace period restarts when the screen turns back on.
            lastGrowthAt = now
            segmentStartedAt = now
            lastSize = size
            wasInteractive = false
            return false
        }
        if (!wasInteractive) {
            // Screen just turned on: fresh grace period.
            wasInteractive = true
            lastGrowthAt = now
            segmentStartedAt = now
            lastSize = size
            return false
        }
        if (size != lastSize) {
            lastSize = size
            lastGrowthAt = now
            return false
        }
        if (now - segmentStartedAt < graceMs) return false
        if (now - lastGrowthAt > stallMs) {
            // Report once, then re-arm while recovery runs.
            lastGrowthAt = now
            segmentStartedAt = now
            return true
        }
        return false
    }
}
