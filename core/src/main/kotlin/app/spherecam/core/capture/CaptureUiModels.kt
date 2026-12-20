package app.spherecam.core.capture

/**
 * Operational phases of the capture state machine.
 */
enum class CapturePhase {
    READY,
    HOLDING,
    CAPTURING,
    COOLDOWN,
    FINISHED,
    PAUSED_SENSOR
}

/**
 * Per-node visual state for reticle and sphere progress overlay.
 */
enum class NodeState {
    CAPTURED,
    CURRENT,
    PENDING
}

/**
 * Actionable user guidance hint emitted by [CaptureStateMachine].
 */
enum class CaptureHint {
    MOVE_TO_TARGET,
    HOLD_STILL,
    HOLD_STILL_HDR,
    MOVE_SLOWER,
    KEEP_UPRIGHT,
    SHOT_TAKEN,
    ALL_DONE,
    SENSOR_LOST,
    CAPTURE_FAILED,
    STORAGE_LOW
}

/**
 * Snapshot state for a single planned node in [CaptureUiState].
 */
data class NodeUi(
    val id: Int,
    val state: NodeState,
    val errorDeg: Double
)

/**
 * Complete UI snapshot produced by [CaptureStateMachine].
 */
data class CaptureUiState(
    val phase: CapturePhase,
    val nodes: List<NodeUi>,
    val guidedTargetId: Int?,
    val candidateId: Int?,
    val holdProgress: Float,
    val angularErrorDeg: Double,
    val speedDegPerSec: Double,
    val hint: CaptureHint,
    val capturedCount: Int,
    val plannedCount: Int,
    val canUndo: Boolean,
    val canFinish: Boolean,
    val headingDeg: Double?,
    val pitchDeg: Double,
    val rollDeg: Double
)

/**
 * One-shot command emitted by [CaptureStateMachine] when the camera should fire a shot.
 */
sealed interface CaptureCommand {
    data class FireShutter(val nodeId: Int) : CaptureCommand
}

/**
 * Result of stepping [CaptureStateMachine] with an input event.
 */
data class CaptureStep(
    val ui: CaptureUiState,
    val command: CaptureCommand? = null
)

/**
 * Planned-basis sphere coverage report returned by [CaptureStateMachine.finishReport].
 */
data class FinishReport(
    val complete: Boolean,
    val uncoveredFraction: Double,
    val holes: List<app.spherecam.core.grid.CoverageHole>,
    val missingNodeIds: List<Int>
)
