package app.spherecam.core.math

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

// Conversion factor from radians to degrees (180 / PI).
private const val RAD_TO_DEG = 180.0 / PI

// Conversion factor from degrees to radians (PI / 180).
private const val DEG_TO_RAD = PI / 180.0

// Full circle in degrees for [0, 360) heading normalization.
private const val FULL_CIRCLE_DEG = 360.0

// Pitch threshold above which camera forward approaches world zenith/nadir and heading locks.
const val POLE_PITCH_THRESHOLD_DEG = 85.0

// Tiny horizontal norm guard for degenerate cross products or projections.
private const val HORIZ_NORM_EPS = 1e-9

/**
 * Portrait capture UI angles derived from `q_W_from_D`.
 *
 * @property headingDeg clockwise azimuth from `+Y_W` in `[0, 360)`, or `null` when
 *           `|pitchDeg| > 85°` and no [previousHeadingDeg] fallback was supplied.
 * @property pitchDeg elevation above the horizon in `[-90, 90]` (`+` = looking up).
 * @property rollDeg rotation about the camera optical axis (`+` = top of portrait phone tilts right).
 * @property isNearPole `true` when `|pitchDeg| > 85°` (gimbal fallback active).
 */
data class CameraAngles(
    val headingDeg: Double?,
    val pitchDeg: Double,
    val rollDeg: Double,
    val isNearPole: Boolean
)

object Angles {

    /**
     * Computes UI display angles `(headingDeg, pitchDeg, rollDeg)` from [qWorldFromDevice].
     *
     * Near zenith/nadir (`|pitchDeg| > 85°`):
     * - `headingDeg` returns [previousHeadingDeg] (normalized into `[0, 360)`) or `null` if absent.
     * - `rollDeg` projects the device's portrait `+y` axis onto the horizontal plane relative to
     *   the horizontal direction defined by `previousHeadingDeg` (or world `+Y` if null).
     */
    fun fromQuaternion(
        qWorldFromDevice: Quat,
        previousHeadingDeg: Double? = null
    ): CameraAngles {
        val r = qWorldFromDevice.toMat3()
        val forward = Vec3(-r.m02, -r.m12, -r.m22).normalized()
        val deviceUp = Vec3(r.m01, r.m11, r.m21).normalized()

        val pitchDeg = asin(forward.z.coerceIn(-1.0, 1.0)) * RAD_TO_DEG
        val isNearPole = abs(pitchDeg) > POLE_PITCH_THRESHOLD_DEG

        if (!isNearPole) {
            val heading = normalizeHeading(atan2(forward.x, forward.y) * RAD_TO_DEG)
            val rightH = forward.cross(Vec3.UNIT_Z).normalized()
            val upH = rightH.cross(forward).normalized()
            val rollDeg = atan2(deviceUp.dot(rightH), deviceUp.dot(upH)) * RAD_TO_DEG
            return CameraAngles(
                headingDeg = heading,
                pitchDeg = pitchDeg,
                rollDeg = cleanSignedZero(rollDeg),
                isNearPole = false
            )
        }

        val heldHeading = previousHeadingDeg?.let { normalizeHeading(it) }
        val refHeadingRad = (heldHeading ?: 0.0) * DEG_TO_RAD
        val refForward = Vec3(sin(refHeadingRad), cos(refHeadingRad), 0.0)
        val refRight = Vec3(cos(refHeadingRad), -sin(refHeadingRad), 0.0)

        val horizDevUp = Vec3(deviceUp.x, deviceUp.y, 0.0)
        val rollDeg = if (horizDevUp.norm() <= HORIZ_NORM_EPS) {
            0.0
        } else {
            val projectedForward = horizDevUp.dot(refForward)
            val projectedRight = horizDevUp.dot(refRight)
            // Looking up flips device +y behind the reference forward vector (-refForward);
            // looking down aligns device +y with +refForward.
            val referenceUpComponent = if (pitchDeg > 0.0) -projectedForward else projectedForward
            atan2(projectedRight, referenceUpComponent) * RAD_TO_DEG
        }

        return CameraAngles(
            headingDeg = heldHeading,
            pitchDeg = pitchDeg,
            rollDeg = cleanSignedZero(rollDeg),
            isNearPole = true
        )
    }

    private fun normalizeHeading(deg: Double): Double {
        var wrapped = deg % FULL_CIRCLE_DEG
        if (wrapped < 0.0) wrapped += FULL_CIRCLE_DEG
        if (wrapped >= FULL_CIRCLE_DEG) wrapped -= FULL_CIRCLE_DEG
        return cleanSignedZero(wrapped)
    }

    private fun cleanSignedZero(value: Double): Double = if (value == -0.0) 0.0 else value
}
