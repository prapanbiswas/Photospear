package app.spherecam.stitcher

import app.spherecam.core.stitch.StitchErrorCode
import app.spherecam.core.stitch.StitchRequest

fun interface CancelSignal {
    fun isCancelled(): Boolean
}

interface ProgressListener {
    fun onProgress(stageId: Int, tenthsOfPercent: Int, current: Int, total: Int)
    fun onLog(level: Int, message: String)
}

/**
 * Stitch engine contract implemented by the native OpenCV JNI engine.
 */
interface StitchEngine {
    suspend fun run(
        request: StitchRequest,
        listener: ProgressListener,
        cancel: CancelSignal
    ): StitchErrorCode
}
