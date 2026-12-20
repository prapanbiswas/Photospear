package app.spherecam.core.capture

import java.io.File

/**
 * Hardware/simulated still-image capture port invoked by [CaptureRunner].
 */
interface ShutterPort {
    /**
     * Writes the JPEG to [request.destination] (temp file in the same dir, then rename) and returns
     * its metadata. Throws [CaptureFailedException] on failure. Must be cancellable.
     */
    suspend fun takeStill(request: StillRequest): StillResult
}

data class StillRequest(
    val frameId: Int,
    val nodeId: Int,
    val destination: File,
    val relativeFile: String,
    val captureHdr: Boolean = false
)

class CaptureFailedException(
    val reason: String,
    cause: Throwable? = null
) : Exception(reason, cause)
