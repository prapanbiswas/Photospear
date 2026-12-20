package app.spherecam.core.capture

import app.spherecam.core.math.FrameMath
import app.spherecam.core.math.Quat
import app.spherecam.core.math.Vec3
import kotlin.math.PI

// Nanoseconds per millisecond conversion factor.
private const val NS_PER_MS = 1_000_000L

// Radians-to-degrees conversion factor (180 / PI).
private const val RAD_TO_DEG = 180.0 / PI

// Degrees-to-radians conversion factor (PI / 180).
private const val DEG_TO_RAD = PI / 180.0

data class OrientationInput(
    val timestampNs: Long,
    val quat: Quat
)

enum class SteadyState {
    NOT_ALIGNED,
    ALIGNED_MOVING,
    HOLDING,
    READY,
    COOLDOWN
}

data class SteadyResult(
    val state: SteadyState,
    val holdProgress: Float,
    val angularErrorDeg: Double,
    val speedDegPerSec: Double
)

/**
 * Deterministic steady-hold detector driven purely by sample timestamps (no system clock calls).
 */
class SteadyDetector {

    private val velocityEstimator = AngularVelocityEstimator()

    private var lastTimestampNs: Long? = null
    private var isAligned: Boolean = false
    private var holdStartNs: Long? = null
    private var patienceStartNs: Long? = null
    private var cooldownUntilNs: Long? = null
    private var lastResult: SteadyResult = SteadyResult(
        state = SteadyState.NOT_ALIGNED,
        holdProgress = 0f,
        angularErrorDeg = 180.0,
        speedDegPerSec = 0.0
    )

    fun update(
        sample: OrientationInput,
        targetForwardWorld: Vec3,
        maxSpeedRadPerSec: Double
    ): SteadyResult {
        val prevTs = lastTimestampNs
        if (prevTs != null && sample.timestampNs <= prevTs) {
            return lastResult
        }
        lastTimestampNs = sample.timestampNs

        val estimatedSpeedRad = velocityEstimator.push(sample.timestampNs, sample.quat) ?: 0.0
        val speedDegPerSec = estimatedSpeedRad * RAD_TO_DEG

        val cameraForwardWorld = FrameMath.cameraForwardWorld(sample.quat)
        val targetNorm = targetForwardWorld.normalized()
        val errorDeg = if (targetNorm == Vec3.ZERO) {
            180.0
        } else {
            cameraForwardWorld.angleTo(targetNorm) * RAD_TO_DEG
        }

        val activeCooldownEnd = cooldownUntilNs
        if (activeCooldownEnd != null) {
            if (sample.timestampNs < activeCooldownEnd) {
                isAligned = false
                holdStartNs = null
                patienceStartNs = null
                return emit(
                    SteadyResult(
                        state = SteadyState.COOLDOWN,
                        holdProgress = 0f,
                        angularErrorDeg = errorDeg,
                        speedDegPerSec = speedDegPerSec
                    )
                )
            } else {
                cooldownUntilNs = null
            }
        }

        isAligned = if (isAligned) {
            errorDeg <= CaptureTuning.LEAVE_ALIGN_DEG
        } else {
            errorDeg <= CaptureTuning.ENTER_ALIGN_DEG
        }

        if (!isAligned) {
            holdStartNs = null
            patienceStartNs = null
            return emit(
                SteadyResult(
                    state = SteadyState.NOT_ALIGNED,
                    holdProgress = 0f,
                    angularErrorDeg = errorDeg,
                    speedDegPerSec = speedDegPerSec
                )
            )
        }

        val patienceSpeedLimitRad =
            CaptureTuning.PATIENCE_FLOOR_MULTIPLIER * CaptureTuning.MIN_SPEED_FLOOR_DEG_S * DEG_TO_RAD
        if (estimatedSpeedRad <= patienceSpeedLimitRad) {
            if (patienceStartNs == null) {
                patienceStartNs = sample.timestampNs
            }
        } else {
            patienceStartNs = null
        }

        val pStart = patienceStartNs
        val patienceFired =
            pStart != null && (sample.timestampNs - pStart) >= CaptureTuning.PATIENCE_MS * NS_PER_MS
        if (patienceFired) {
            return fireReady(sample.timestampNs, errorDeg, speedDegPerSec)
        }

        if (estimatedSpeedRad <= maxSpeedRadPerSec) {
            val hStart = holdStartNs ?: sample.timestampNs.also { holdStartNs = it }
            val elapsedMs = (sample.timestampNs - hStart) / NS_PER_MS
            if (elapsedMs >= CaptureTuning.HOLD_MS) {
                return fireReady(sample.timestampNs, errorDeg, speedDegPerSec)
            }
            val progress = (elapsedMs.toFloat() / CaptureTuning.HOLD_MS.toFloat()).coerceIn(0f, 1f)
            return emit(
                SteadyResult(
                    state = SteadyState.HOLDING,
                    holdProgress = progress,
                    angularErrorDeg = errorDeg,
                    speedDegPerSec = speedDegPerSec
                )
            )
        } else {
            holdStartNs = null
            return emit(
                SteadyResult(
                    state = SteadyState.ALIGNED_MOVING,
                    holdProgress = 0f,
                    angularErrorDeg = errorDeg,
                    speedDegPerSec = speedDegPerSec
                )
            )
        }
    }

    fun setCooldownUntil(timestampNs: Long) {
        cooldownUntilNs = timestampNs
        isAligned = false
        holdStartNs = null
        patienceStartNs = null
    }

    fun reset() {
        velocityEstimator.reset()
        lastTimestampNs = null
        isAligned = false
        holdStartNs = null
        patienceStartNs = null
        cooldownUntilNs = null
        lastResult = SteadyResult(
            state = SteadyState.NOT_ALIGNED,
            holdProgress = 0f,
            angularErrorDeg = 180.0,
            speedDegPerSec = 0.0
        )
    }

    private fun fireReady(timestampNs: Long, errorDeg: Double, speedDegPerSec: Double): SteadyResult {
        cooldownUntilNs = timestampNs + CaptureTuning.COOLDOWN_MS * NS_PER_MS
        isAligned = false
        holdStartNs = null
        patienceStartNs = null
        return emit(
            SteadyResult(
                state = SteadyState.READY,
                holdProgress = 1f,
                angularErrorDeg = errorDeg,
                speedDegPerSec = speedDegPerSec
            )
        )
    }

    private fun emit(result: SteadyResult): SteadyResult {
        lastResult = result
        return result
    }
}
