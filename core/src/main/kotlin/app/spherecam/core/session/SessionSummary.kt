package app.spherecam.core.session

import kotlinx.serialization.Serializable

@Serializable
data class SessionSummary(
    val sessionId: String,
    val createdAtEpochMs: Long,
    val status: SessionStatus,
    val frameCount: Int,
    val plannedFrameCount: Int?,
    val outputWidth: Int?,
    val outputHeight: Int?,
    val thumbPath: String?,
    val viewerProxyPath: String?,
    val progressTenths: Int = 0,
    val mediaUri: String? = null,
    val preset: String? = null
) {
    val coverage: Float?
        get() {
            val planned = plannedFrameCount ?: return null
            if (planned <= 0) return null
            return (frameCount.toFloat() / planned.toFloat()).coerceIn(0f, 1f)
        }
}
