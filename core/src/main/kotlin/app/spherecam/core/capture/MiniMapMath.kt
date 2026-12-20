package app.spherecam.core.capture

// Full equirectangular yaw span in degrees.
private const val FULL_CIRCLE_DEG = 360.0

// Pole-to-pole elevation range in degrees and zenith offset.
private const val ZENITH_PITCH_DEG = 90.0
private const val MIN_PITCH_DEG = -90.0
private const val PITCH_SPAN_DEG = 180.0

/**
 * 2D normalized coordinates inside the rectangular coverage mini-map.
 */
data class MiniMapPoint(
    val x: Float,
    val y: Float
)

/**
 * Equirectangular projection helper for the HUD coverage mini-map.
 */
object MiniMapMath {

    /**
     * Maps relative yaw `yawRelDeg` and elevation `pitchDeg` into `[0, width] x [0, height]`:
     * `x = ((yawRel mod 360) / 360) * width`, `y = ((90 - pitch) / 180) * height`.
     * Zenith (`+90°`) sits at `y = 0`, horizon at `y = height / 2`, nadir (`-90°`) at `y = height`,
     * and `yawRel = 0°` starts at the left edge `x = 0`.
     */
    fun miniMapPoint(
        yawRelDeg: Double,
        pitchDeg: Double,
        width: Float,
        height: Float
    ): MiniMapPoint {
        val modYaw = ((yawRelDeg % FULL_CIRCLE_DEG) + FULL_CIRCLE_DEG) % FULL_CIRCLE_DEG
        val clampedPitch = pitchDeg.coerceIn(MIN_PITCH_DEG, ZENITH_PITCH_DEG)
        val x = ((modYaw / FULL_CIRCLE_DEG) * width).toFloat()
        val y = (((ZENITH_PITCH_DEG - clampedPitch) / PITCH_SPAN_DEG) * height).toFloat()
        return MiniMapPoint(
            x = if (x == -0f) 0f else x,
            y = if (y == -0f) 0f else y
        )
    }
}
