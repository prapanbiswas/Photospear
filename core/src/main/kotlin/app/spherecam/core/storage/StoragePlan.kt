package app.spherecam.core.storage

import kotlin.math.ceil

// Binary megabyte (1024 * 1024 bytes) matching UI storage formatting across SphereCam.
private const val BYTES_PER_MB = 1024L * 1024L

// Conservative JPEG q95 payload size per pixel (0.5 bytes/px) per Prompt 12 requirement 1.
private const val JPEG_BYTES_PER_PIXEL = 0.5

// 25% safety margin on estimated JPEG payload bytes per Prompt 12 requirement 1.
private const val CAPTURE_SAFETY_MULTIPLIER = 1.25

// Minimum free headroom required above frame storage when starting a capture (150 MB).
private const val START_HEADROOM_MB = 150L

// Minimum free space required before triggering each individual shot (60 MB).
private const val MIN_SHOT_FREE_MB = 60L

// Number of JPEG files stored per captured node in 3-shot HDR bracket mode (Prompt 24).
private const val HDR_SHOT_MULTIPLIER = 3

/**
 * Pure storage budget math for capture preflight and per-shot free-space checks.
 */
object StoragePlan {

    const val START_HEADROOM_BYTES: Long = START_HEADROOM_MB * BYTES_PER_MB
    const val MIN_FREE_BEFORE_SHOT_BYTES: Long = MIN_SHOT_FREE_MB * BYTES_PER_MB

    /**
     * Computes required free bytes to start capture:
     * `plannedFrames * shotMultiplier * (imageW * imageH * 0.5 bytes) * 1.25 + 150 MB`.
     */
    fun requiredForCapture(
        plannedFrames: Int,
        imageW: Int,
        imageH: Int,
        hdr: Boolean = false
    ): Long {
        if (plannedFrames <= 0 || imageW <= 0 || imageH <= 0) {
            return START_HEADROOM_BYTES
        }
        val multiplier = if (hdr) HDR_SHOT_MULTIPLIER else 1
        val pixelsPerFrame = imageW.toDouble() * imageH.toDouble()
        val estimatedFramesBytes = plannedFrames.toDouble() *
            multiplier.toDouble() *
            (pixelsPerFrame * JPEG_BYTES_PER_PIXEL) *
            CAPTURE_SAFETY_MULTIPLIER
        return ceil(estimatedFramesBytes).toLong() + START_HEADROOM_BYTES
    }

    fun hasEnoughToStart(
        freeBytes: Long,
        plannedFrames: Int,
        imageW: Int,
        imageH: Int,
        hdr: Boolean = false
    ): Boolean = freeBytes >= requiredForCapture(plannedFrames, imageW, imageH, hdr)

    fun hasEnoughForNextShot(
        freeBytes: Long,
        hdr: Boolean = false
    ): Boolean {
        val multiplier = if (hdr) HDR_SHOT_MULTIPLIER else 1
        return freeBytes >= MIN_FREE_BEFORE_SHOT_BYTES * multiplier
    }
}
