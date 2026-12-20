package app.spherecam.core.capture

import app.spherecam.core.math.Quat
import app.spherecam.core.math.Vec3
import app.spherecam.core.session.SessionFile

/**
 * Hot-path immutable capture snapshot published for the 60 Hz overlay and reticle UI.
 */
data class CaptureSnapshot(
    val q: Quat?,
    val timestampNs: Long,
    val ui: CaptureUiState,
    val footprints: List<Footprint>
)

/**
 * Projected camera frustum corners on the world unit sphere: 4 world directions (TL, TR, BR, BL).
 */
data class Footprint(
    val frameId: Int,
    val nodeId: Int,
    val corners: List<Vec3>
)

sealed interface CaptureEvent {
    data class HoldStarted(val nodeId: Int) : CaptureEvent
    data class ShutterFired(val nodeId: Int) : CaptureEvent
    data class ShotSaved(val frameId: Int, val capturedCount: Int) : CaptureEvent
    data class ShotFailed(val reason: String) : CaptureEvent
    data object AllNodesCaptured : CaptureEvent
    data class SensorStalled(val stalled: Boolean) : CaptureEvent
    data object LowStorage : CaptureEvent
}

sealed interface FinishOutcome {
    data object Busy : FinishOutcome
    data class TooFewFrames(val count: Int) : FinishOutcome
    data class NeedsReview(val report: FinishReport) : FinishOutcome
    data class Finished(val report: FinishReport, val session: SessionFile) : FinishOutcome
}
