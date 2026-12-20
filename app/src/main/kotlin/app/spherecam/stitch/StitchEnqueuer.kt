package app.spherecam.stitch

import app.spherecam.core.stitch.QualityPreset

/**
 * Result returned when queuing a finished `CAPTURED` (or re-stitchable) session for stitching.
 */
sealed interface EnqueueResult {
    data class Enqueued(val jobId: String) : EnqueueResult
    data class Rejected(val reason: String) : EnqueueResult
}

/**
 * Hand-off seam between `:app` (Capture/Gallery/Viewer) and the background stitch queue (`:stitcher`).
 */
interface StitchEnqueuer {
    suspend fun enqueue(
        sessionId: String,
        preset: QualityPreset? = null,
        jpegQuality: Int? = null,
        keepBothOnExport: Boolean = false
    ): EnqueueResult
}
