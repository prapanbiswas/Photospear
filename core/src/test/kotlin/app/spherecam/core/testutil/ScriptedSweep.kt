package app.spherecam.core.testutil

import app.spherecam.core.capture.CaptureCommand
import app.spherecam.core.capture.CaptureSession
import app.spherecam.core.capture.CaptureStateMachine
import app.spherecam.core.capture.CaptureTuning
import app.spherecam.core.capture.CaptureUiState
import app.spherecam.core.capture.OrientationInput
import app.spherecam.core.capture.StillResult
import app.spherecam.core.grid.CameraBasis
import app.spherecam.core.grid.GridNode
import app.spherecam.core.grid.GridPlan
import app.spherecam.core.math.Mat3
import app.spherecam.core.math.Quat
import app.spherecam.core.math.Vec3
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private const val NS_PER_MS = 1_000_000L
private const val DEG_TO_RAD = PI / 180.0

// 100 Hz simulated IMU step interval (10 ms).
const val SCRIPTED_SAMPLE_STEP_NS: Long = 10L * NS_PER_MS

// Default camera shutter latency after FireShutter (120 ms = 12 frames at 100 Hz).
const val SCRIPTED_SHUTTER_DELAY_NS: Long = 120L * NS_PER_MS

// Default steady-hold jitter amplitude (0.4 deg) and frequency (0.5 Hz -> ~1.26 deg/s peak).
private const val HOLD_JITTER_AMPLITUDE_DEG = 0.4
private const val HOLD_JITTER_OMEGA_RAD_S = 2.0 * PI * 0.5

// Sweep duration between adjacent targets (350 ms = 35 samples at 100 Hz).
private const val SWEEP_STEPS_BETWEEN_TARGETS = 35

// Hold budget per target (450 ms + extra steps if cooldown is still draining).
private const val MAX_HOLD_STEPS_PER_TARGET = 120

data class ScriptedRunResult(
    val firedNodeIds: List<Int>,
    val finalUi: CaptureUiState,
    val session: CaptureSession,
    val lastTimestampNs: Long
)

/**
 * Deterministic 100 Hz synthetic orientation & shutter simulator shared by Prompt 08 scenario tests
 * and Prompt 09 capture ViewModel tests.
 */
object ScriptedSweep {

    fun worldFromDevice(
        yawDeg: Double,
        pitchDeg: Double,
        rollDeg: Double = 0.0
    ): Quat {
        val basis = CameraBasis.fromYawPitch(yawDeg, pitchDeg)
        val rollRad = rollDeg * DEG_TO_RAD
        val c = cos(rollRad)
        val s = sin(rollRad)
        val deviceRight = basis.right * c - basis.up * s
        val deviceUp = basis.right * s + basis.up * c
        val rWorldFromDevice = Mat3(
            deviceRight.x, deviceUp.x, -basis.forward.x,
            deviceRight.y, deviceUp.y, -basis.forward.y,
            deviceRight.z, deviceUp.z, -basis.forward.z
        )
        return Quat.fromMat3(rWorldFromDevice)
    }

    fun nodeOrientation(node: GridNode, startHeadingDeg: Double, rollDeg: Double = 0.0): Quat =
        worldFromDevice(
            yawDeg = startHeadingDeg + node.yawDeg,
            pitchDeg = node.pitchDeg,
            rollDeg = rollDeg
        )

    /**
     * Sweeps smoothly at 100 Hz through every node in [plan.order], holding with `+-0.4°` jitter
     * for 450 ms and completing each simulated shutter 120 ms after `FireShutter`.
     */
    fun runFullGuidedCapture(
        plan: GridPlan,
        startHeadingDeg: Double = 0.0,
        maxSpeedRadPerSec: Double = 6.0 * DEG_TO_RAD,
        initialTimestampNs: Long = 10_000L * NS_PER_MS
    ): ScriptedRunResult {
        val machine = CaptureStateMachine(plan, startHeadingDeg)
        val session = CaptureSession(plan, startHeadingDeg)
        val firedIds = ArrayList<Int>(plan.nodes.size)

        var nowNs = initialTimestampNs
        var currentQuat = nodeOrientation(plan.nodes[plan.order.first()], startHeadingDeg)
        var pendingShotNodeId: Int? = null
        var pendingCompleteAtNs = Long.MAX_VALUE

        fun stepSample(q: Quat) {
            val sample = OrientationInput(nowNs, q)
            session.onSample(nowNs, q)
            val step = machine.onOrientation(sample, maxSpeedRadPerSec)
            val cmd = step.command
            if (cmd is CaptureCommand.FireShutter) {
                check(pendingShotNodeId == null) {
                    "Double FireShutter emitted while shot $pendingShotNodeId already in flight"
                }
                firedIds.add(cmd.nodeId)
                pendingShotNodeId = cmd.nodeId
                pendingCompleteAtNs = nowNs + SCRIPTED_SHUTTER_DELAY_NS
            }
            val activeId = pendingShotNodeId
            if (activeId != null && nowNs >= pendingCompleteAtNs) {
                val frameNum = session.frames.size
                session.addFrame(
                    nodeId = activeId,
                    still = StillResult(
                        relativeFile = "frames/f${frameNum.toString().padStart(3, '0')}.jpg",
                        exposureTimeNs = 8L * NS_PER_MS,
                        iso = 100,
                        focusDistanceDiopters = 0.0,
                        sensorTimestampNs = nowNs - 20L * NS_PER_MS,
                        timestampsComparable = true
                    ),
                    nowNs = nowNs
                )
                machine.onShutterCompleted(activeId, nowNs)
                pendingShotNodeId = null
                pendingCompleteAtNs = Long.MAX_VALUE
            }
            currentQuat = q
            nowNs += SCRIPTED_SAMPLE_STEP_NS
        }

        // Initial settle samples on first node.
        repeat(5) {
            stepSample(currentQuat)
        }

        for (targetId in plan.order) {
            val node = plan.nodes[targetId]
            val targetQ = nodeOrientation(node, startHeadingDeg)
            val startQ = currentQuat

            // Smooth sweep to target.
            for (step in 1..SWEEP_STEPS_BETWEEN_TARGETS) {
                val t = step.toDouble() / SWEEP_STEPS_BETWEEN_TARGETS.toDouble()
                stepSample(startQ.slerp(targetQ, t))
            }

            // Hold with +-0.4 deg gentle hand jitter until shot fires and completes.
            var holdStep = 0
            while (targetId !in session.capturedNodeIds() && holdStep < MAX_HOLD_STEPS_PER_TARGET) {
                val tSec = holdStep * 0.01
                val jitterDeg = HOLD_JITTER_AMPLITUDE_DEG * sin(HOLD_JITTER_OMEGA_RAD_S * tSec)
                val qJitter = Quat.fromAxisAngle(Vec3.UNIT_X, jitterDeg * DEG_TO_RAD) * targetQ
                stepSample(qJitter)
                holdStep++
            }
        }

        // Drain cooldown tail for clean final state check.
        val tailSteps = (CaptureTuning.COOLDOWN_MS / 10L).toInt() + 2
        repeat(tailSteps) {
            stepSample(currentQuat)
        }

        return ScriptedRunResult(
            firedNodeIds = firedIds,
            finalUi = machine.currentUi(),
            session = session,
            lastTimestampNs = nowNs
        )
    }
}
