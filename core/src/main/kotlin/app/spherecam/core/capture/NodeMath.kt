package app.spherecam.core.capture

import app.spherecam.core.grid.CameraBasis
import app.spherecam.core.grid.GridNode
import app.spherecam.core.grid.GridPlan
import app.spherecam.core.math.FrameMath
import app.spherecam.core.math.Quat
import app.spherecam.core.math.Vec3
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

// Degrees-to-radians conversion factor (pi / 180).
private const val DEG_TO_RAD = PI / 180.0

// Radians-to-degrees conversion factor (180 / pi).
private const val RAD_TO_DEG = 180.0 / PI

// Pitch magnitude above which a node is treated as a zenith/nadir pole.
private const val POLE_PITCH_DEG = 89.9

/**
 * Planned node world directions, camera orientation queries, and nearest-target helpers.
 */
object NodeMath {

    fun nodeDirectionWorld(
        yawDeg: Double,
        pitchDeg: Double,
        startHeadingDeg: Double
    ): Vec3 {
        val hRad = (startHeadingDeg + yawDeg) * DEG_TO_RAD
        val pRad = pitchDeg * DEG_TO_RAD
        val cosP = cos(pRad)
        return Vec3(
            x = sin(hRad) * cosP,
            y = cos(hRad) * cosP,
            z = sin(pRad)
        ).normalized()
    }

    fun nodeDirectionWorld(node: GridNode, startHeadingDeg: Double): Vec3 =
        nodeDirectionWorld(node.yawDeg, node.pitchDeg, startHeadingDeg)

    fun cameraForwardWorld(qWorldFromDevice: Quat): Vec3 =
        FrameMath.cameraForwardWorld(qWorldFromDevice)

    /**
     * Transforms a unit world direction vector into portrait device coordinates `R^T * d_world`.
     */
    fun worldToDevice(qWorldFromDevice: Quat, worldDir: Vec3): Vec3 =
        qWorldFromDevice.normalized().conjugate().rotate(worldDir)

    fun angularErrorDeg(a: Vec3, b: Vec3): Double = a.angleTo(b) * RAD_TO_DEG

    /**
     * Returns `(nodeId, errorDeg)` for the uncaptured node in [plan] with minimum angular error
     * from [forwardWorld], or `null` if every node has already been captured.
     */
    fun nearestUncaptured(
        plan: GridPlan,
        captured: Set<Int>,
        forwardWorld: Vec3,
        startHeadingDeg: Double
    ): Pair<Int, Double>? {
        var bestId = -1
        var bestError = Double.POSITIVE_INFINITY
        for (node in plan.nodes) {
            if (node.id in captured) continue
            val dir = nodeDirectionWorld(node, startHeadingDeg)
            val err = angularErrorDeg(forwardWorld, dir)
            if (err < bestError) {
                bestError = err
                bestId = node.id
            }
        }
        return if (bestId >= 0) bestId to bestError else null
    }

    /**
     * Constructs the planned [CameraBasis] matching step 7's reference `basis()` in world `W`
     * for [node] shifted by [startHeadingDeg]. At the poles `h` uses the node's own yaw (`0°`).
     */
    fun plannedBasis(node: GridNode, startHeadingDeg: Double): CameraBasis {
        val isPole = abs(node.pitchDeg) >= POLE_PITCH_DEG
        val hDeg = if (isPole) node.yawDeg else startHeadingDeg + node.yawDeg
        val hRad = hDeg * DEG_TO_RAD
        val pRad = node.pitchDeg * DEG_TO_RAD
        val cosP = cos(pRad)
        val forward = Vec3(
            x = sin(hRad) * cosP,
            y = cos(hRad) * cosP,
            z = sin(pRad)
        )
        val right = Vec3(
            x = cos(hRad),
            y = -sin(hRad),
            z = 0.0
        )
        val up = right.cross(forward)
        return CameraBasis(right = right, up = up, forward = forward)
    }
}
