package app.spherecam.core.capture

import app.spherecam.core.grid.CameraBasis
import app.spherecam.core.grid.CoverageChecker
import app.spherecam.core.grid.GridPlan
import app.spherecam.core.math.Angles
import app.spherecam.core.math.Vec3
import kotlin.math.abs

// Nanoseconds per millisecond conversion factor.
private const val NS_PER_MS = 1_000_000L

// Default angular error reported when no uncaptured target remains.
private const val ZERO_ERROR_DEG = 0.0

// Default initial angular error before the first orientation sample arrives.
private const val INITIAL_ERROR_DEG = 180.0

/**
 * Deterministic capture state machine coordinating target selection with hysteresis,
 * roll gating, steady-hold detection, single-shot shutter commands, cooldowns, undo,
 * and coverage completion reporting.
 *
 * Pure and clock-free: time advances solely via sample and shutter event timestamps.
 */
class CaptureStateMachine(
    private val plan: GridPlan,
    private val startHeadingDeg: Double,
    alreadyCaptured: Set<Int> = emptySet(),
    private val hdrMode: Boolean = false
) {
    private val nodeCount = plan.nodes.size
    private val nodeDirections: Array<Vec3> = Array(nodeCount) { idx ->
        NodeMath.nodeDirectionWorld(plan.nodes[idx], startHeadingDeg)
    }
    private val plannedBases: Array<CameraBasis> = Array(nodeCount) { idx ->
        NodeMath.plannedBasis(plan.nodes[idx], startHeadingDeg)
    }
    private val detectors: Array<SteadyDetector> = Array(nodeCount) { SteadyDetector() }
    private val nodeErrorsDeg = DoubleArray(nodeCount) { INITIAL_ERROR_DEG }

    private val capturedIds = LinkedHashSet<Int>()
    private val captureHistory = ArrayDeque<Int>()

    private var phase: CapturePhase
    private var phaseBeforePause: CapturePhase = CapturePhase.READY
    private var hint: CaptureHint
    private var candidateId: Int? = null
    private var capturingNodeId: Int? = null
    private var holdProgress: Float = 0f
    private var currentSpeedDegPerSec: Double = 0.0
    private var lastSample: OrientationInput? = null
    private var lastTimestampNs: Long? = null
    private var cooldownUntilNs: Long? = null
    private var failedCooldownUntilNs: Long? = null

    private var lastHeadingDeg: Double? = startHeadingDeg
    private var lastPitchDeg: Double = 0.0
    private var lastRollDeg: Double = 0.0

    private var cachedUi: CaptureUiState? = null
    private var cachedReportKey: Set<Int>? = null
    private var cachedReport: FinishReport? = null

    init {
        for (id in alreadyCaptured) {
            if (id in 0 until nodeCount && capturedIds.add(id)) {
                captureHistory.addLast(id)
            }
        }
        if (capturedIds.size >= nodeCount && nodeCount > 0) {
            phase = CapturePhase.FINISHED
            hint = CaptureHint.ALL_DONE
        } else {
            phase = CapturePhase.READY
            hint = CaptureHint.MOVE_TO_TARGET
        }
    }

    fun onOrientation(
        sample: OrientationInput,
        maxSpeedRadPerSec: Double
    ): CaptureStep {
        val prevTs = lastTimestampNs
        if (prevTs != null && sample.timestampNs <= prevTs) {
            return CaptureStep(currentUi(), null)
        }
        lastTimestampNs = sample.timestampNs
        lastSample = sample

        val angles = Angles.fromQuaternion(sample.quat, lastHeadingDeg)
        lastHeadingDeg = angles.headingDeg ?: lastHeadingDeg
        lastPitchDeg = angles.pitchDeg
        lastRollDeg = angles.rollDeg

        val forward = NodeMath.cameraForwardWorld(sample.quat)
        var nearestId = -1
        var nearestError = Double.POSITIVE_INFINITY
        for (i in 0 until nodeCount) {
            val err = NodeMath.angularErrorDeg(forward, nodeDirections[i])
            nodeErrorsDeg[i] = err
            if (i !in capturedIds && err < nearestError) {
                nearestError = err
                nearestId = i
            }
        }

        // Candidate selection with hysteresis: retain current candidate while error < LEAVE_ALIGN_DEG.
        val prevCandidate = candidateId
        val nextCandidate = when {
            nearestId < 0 -> null
            prevCandidate != null &&
                prevCandidate !in capturedIds &&
                nodeErrorsDeg[prevCandidate] < CaptureTuning.LEAVE_ALIGN_DEG -> prevCandidate
            else -> nearestId
        }
        if (nextCandidate != prevCandidate) {
            if (prevCandidate != null && prevCandidate in 0 until nodeCount) {
                detectors[prevCandidate].reset()
            }
            if (nextCandidate != null && nextCandidate in 0 until nodeCount) {
                detectors[nextCandidate].reset()
            }
            candidateId = nextCandidate
        }

        if (phase == CapturePhase.FINISHED || nextCandidate == null) {
            if (capturedIds.size >= nodeCount && nodeCount > 0) {
                phase = CapturePhase.FINISHED
                hint = CaptureHint.ALL_DONE
                holdProgress = 0f
            }
            invalidateUi()
            return CaptureStep(currentUi(), null)
        }

        if (phase == CapturePhase.PAUSED_SENSOR || phase == CapturePhase.CAPTURING) {
            invalidateUi()
            return CaptureStep(currentUi(), null)
        }

        val activeCooldown = cooldownUntilNs
        if (phase == CapturePhase.COOLDOWN) {
            if (activeCooldown != null && sample.timestampNs < activeCooldown) {
                // Feed sample to velocity estimator while keeping detector in cooldown.
                detectors[nextCandidate].setCooldownUntil(activeCooldown)
                val res = detectors[nextCandidate].update(sample, nodeDirections[nextCandidate], maxSpeedRadPerSec)
                currentSpeedDegPerSec = res.speedDegPerSec
                holdProgress = 0f
                hint = CaptureHint.SHOT_TAKEN
                invalidateUi()
                return CaptureStep(currentUi(), null)
            } else {
                cooldownUntilNs = null
                phase = CapturePhase.READY
            }
        }

        val activeFailedCooldown = failedCooldownUntilNs
        if (activeFailedCooldown != null) {
            if (sample.timestampNs < activeFailedCooldown) {
                detectors[nextCandidate].setCooldownUntil(activeFailedCooldown)
                val res = detectors[nextCandidate].update(sample, nodeDirections[nextCandidate], maxSpeedRadPerSec)
                currentSpeedDegPerSec = res.speedDegPerSec
                phase = CapturePhase.READY
                holdProgress = 0f
                hint = CaptureHint.CAPTURE_FAILED
                invalidateUi()
                return CaptureStep(currentUi(), null)
            } else {
                failedCooldownUntilNs = null
            }
        }

        val rollBlocked =
            abs(lastPitchDeg) <= CaptureTuning.ROLL_IGNORE_PITCH_THRESHOLD_DEG &&
                abs(lastRollDeg) > CaptureTuning.MAX_ROLL_DEG
        if (rollBlocked) {
            detectors[nextCandidate].reset()
            val probe = detectors[nextCandidate].update(sample, nodeDirections[nextCandidate], maxSpeedRadPerSec)
            currentSpeedDegPerSec = probe.speedDegPerSec
            // Reset hold start immediately so no hold accumulates while rolled.
            detectors[nextCandidate].reset()
            phase = CapturePhase.READY
            holdProgress = 0f
            hint = CaptureHint.KEEP_UPRIGHT
            invalidateUi()
            return CaptureStep(currentUi(), null)
        }

        val steady = detectors[nextCandidate].update(sample, nodeDirections[nextCandidate], maxSpeedRadPerSec)
        currentSpeedDegPerSec = steady.speedDegPerSec

        val command: CaptureCommand? = when (steady.state) {
            SteadyState.READY -> {
                phase = CapturePhase.CAPTURING
                capturingNodeId = nextCandidate
                holdProgress = 1f
                hint = if (hdrMode) CaptureHint.HOLD_STILL_HDR else CaptureHint.HOLD_STILL
                CaptureCommand.FireShutter(nextCandidate)
            }
            SteadyState.HOLDING -> {
                phase = CapturePhase.HOLDING
                holdProgress = steady.holdProgress
                hint = CaptureHint.HOLD_STILL
                null
            }
            SteadyState.ALIGNED_MOVING -> {
                phase = CapturePhase.READY
                holdProgress = 0f
                hint = CaptureHint.MOVE_SLOWER
                null
            }
            SteadyState.NOT_ALIGNED, SteadyState.COOLDOWN -> {
                phase = CapturePhase.READY
                holdProgress = 0f
                hint = CaptureHint.MOVE_TO_TARGET
                null
            }
        }

        invalidateUi()
        return CaptureStep(currentUi(), command)
    }

    fun onSensorStall(stalled: Boolean) {
        if (stalled) {
            if (phase != CapturePhase.FINISHED && phase != CapturePhase.PAUSED_SENSOR) {
                phaseBeforePause = if (phase == CapturePhase.HOLDING) CapturePhase.READY else phase
                phase = CapturePhase.PAUSED_SENSOR
                hint = CaptureHint.SENSOR_LOST
                holdProgress = 0f
                candidateId?.let { if (it in 0 until nodeCount) detectors[it].reset() }
                invalidateUi()
            }
        } else if (phase == CapturePhase.PAUSED_SENSOR) {
            phase = phaseBeforePause
            hint = when (phase) {
                CapturePhase.COOLDOWN -> CaptureHint.SHOT_TAKEN
                CapturePhase.FINISHED -> CaptureHint.ALL_DONE
                else -> CaptureHint.MOVE_TO_TARGET
            }
            candidateId?.let { if (it in 0 until nodeCount) detectors[it].reset() }
            invalidateUi()
        }
    }

    fun onShutterCompleted(nodeId: Int, tNs: Long) {
        if (nodeId in 0 until nodeCount && capturedIds.add(nodeId)) {
            captureHistory.addLast(nodeId)
        }
        capturingNodeId = null
        holdProgress = 0f
        if (nodeId in 0 until nodeCount) {
            detectors[nodeId].reset()
        }
        candidateId = null
        cachedReport = null
        cachedReportKey = null

        if (capturedIds.size >= nodeCount && nodeCount > 0) {
            cooldownUntilNs = null
            phase = CapturePhase.FINISHED
            hint = CaptureHint.ALL_DONE
        } else {
            val cooldownMs = CaptureTuning.COOLDOWN_MS +
                if (hdrMode) CaptureTuning.HDR_EXTRA_COOLDOWN_MS else 0L
            val endNs = tNs + cooldownMs * NS_PER_MS
            cooldownUntilNs = endNs
            phase = CapturePhase.COOLDOWN
            hint = CaptureHint.SHOT_TAKEN
        }
        invalidateUi()
    }

    fun onShutterFailed(nodeId: Int, @Suppress("UNUSED_PARAMETER") reason: String, tNs: Long) {
        capturingNodeId = null
        holdProgress = 0f
        val endNs = tNs + CaptureTuning.FAILED_SHOT_COOLDOWN_MS * NS_PER_MS
        failedCooldownUntilNs = endNs
        if (nodeId in 0 until nodeCount) {
            detectors[nodeId].setCooldownUntil(endNs)
        }
        phase = CapturePhase.READY
        hint = CaptureHint.CAPTURE_FAILED
        invalidateUi()
    }

    fun onStorageLow(nodeId: Int) {
        capturingNodeId = null
        holdProgress = 0f
        candidateId = null
        if (nodeId in 0 until nodeCount) {
            detectors[nodeId].reset()
        }
        phase = CapturePhase.READY
        hint = CaptureHint.STORAGE_LOW
        invalidateUi()
    }

    fun onManualShutter(): CaptureStep {
        if (phase == CapturePhase.CAPTURING ||
            phase == CapturePhase.FINISHED ||
            phase == CapturePhase.PAUSED_SENSOR
        ) {
            return CaptureStep(currentUi(), null)
        }
        val sample = lastSample ?: return CaptureStep(currentUi(), null)
        val forward = NodeMath.cameraForwardWorld(sample.quat)
        val nearest = NodeMath.nearestUncaptured(plan, capturedIds, forward, startHeadingDeg)
        if (nearest != null && nearest.second <= CaptureTuning.MANUAL_FIRE_MAX_ERR_DEG) {
            val targetId = nearest.first
            candidateId = targetId
            capturingNodeId = targetId
            phase = CapturePhase.CAPTURING
            holdProgress = 1f
            hint = if (hdrMode) CaptureHint.HOLD_STILL_HDR else CaptureHint.HOLD_STILL
            detectors[targetId].reset()
            invalidateUi()
            return CaptureStep(currentUi(), CaptureCommand.FireShutter(targetId))
        }
        hint = CaptureHint.MOVE_TO_TARGET
        invalidateUi()
        return CaptureStep(currentUi(), null)
    }

    fun undoLast(): Int? {
        if (phase == CapturePhase.CAPTURING || captureHistory.isEmpty()) {
            return null
        }
        val removed = captureHistory.removeLast()
        capturedIds.remove(removed)
        if (removed in 0 until nodeCount) {
            detectors[removed].reset()
        }
        candidateId?.let { if (it in 0 until nodeCount) detectors[it].reset() }
        candidateId = null
        cooldownUntilNs = null
        failedCooldownUntilNs = null
        holdProgress = 0f
        phase = CapturePhase.READY
        hint = CaptureHint.MOVE_TO_TARGET
        cachedReport = null
        cachedReportKey = null
        invalidateUi()
        return removed
    }

    fun finishReport(): FinishReport {
        val currentKey = HashSet(capturedIds)
        val existing = cachedReport
        if (existing != null && cachedReportKey == currentKey) {
            return existing
        }

        val capturedBases = capturedIds.map { plannedBases[it] }
        val coverage = CoverageChecker.check(
            bases = capturedBases,
            hFovDeg = plan.portraitHFovDeg,
            vFovDeg = plan.portraitVFovDeg
        )
        val missingIds = (0 until nodeCount).filter { it !in capturedIds }
        val report = FinishReport(
            complete = coverage.uncoveredFraction == 0.0 && missingIds.isEmpty(),
            uncoveredFraction = coverage.uncoveredFraction,
            holes = coverage.holes,
            missingNodeIds = missingIds
        )
        cachedReportKey = currentKey
        cachedReport = report
        return report
    }

    fun currentUi(): CaptureUiState {
        cachedUi?.let { return it }

        val guidedId = plan.order.firstOrNull { it !in capturedIds }
        val currentId = when (phase) {
            CapturePhase.HOLDING, CapturePhase.CAPTURING -> candidateId ?: guidedId
            else -> guidedId ?: candidateId
        }
        val nodeStates = List(nodeCount) { idx ->
            val state = when {
                idx in capturedIds -> NodeState.CAPTURED
                idx == currentId -> NodeState.CURRENT
                else -> NodeState.PENDING
            }
            NodeUi(
                id = idx,
                state = state,
                errorDeg = nodeErrorsDeg[idx]
            )
        }
        val activeErrorId = candidateId ?: guidedId
        val activeError = if (activeErrorId != null && activeErrorId in 0 until nodeCount) {
            nodeErrorsDeg[activeErrorId]
        } else {
            ZERO_ERROR_DEG
        }

        val built = CaptureUiState(
            phase = phase,
            nodes = nodeStates,
            guidedTargetId = guidedId,
            candidateId = candidateId,
            holdProgress = holdProgress,
            angularErrorDeg = activeError,
            speedDegPerSec = currentSpeedDegPerSec,
            hint = hint,
            capturedCount = capturedIds.size,
            plannedCount = nodeCount,
            canUndo = captureHistory.isNotEmpty() && phase != CapturePhase.CAPTURING,
            canFinish = capturedIds.size >= CaptureTuning.MIN_FRAMES_TO_FINISH,
            headingDeg = lastHeadingDeg,
            pitchDeg = lastPitchDeg,
            rollDeg = lastRollDeg
        )
        cachedUi = built
        return built
    }

    private fun invalidateUi() {
        cachedUi = null
    }
}
