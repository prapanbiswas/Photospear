package app.spherecam.core.capture

import kotlin.math.PI

// Degrees-to-radians multiplier (PI / 180).
private const val DEG_TO_RAD = PI / 180.0

// Nanoseconds per second conversion factor.
private const val NS_PER_SEC = 1_000_000_000.0

/**
 * Computes the maximum camera rotation speed (rad/s) keeping motion blur within
 * [CaptureTuning.MAX_BLUR_PX] pixels during exposure.
 */
object BlurBudget {

    fun maxAngularSpeedRadPerSec(exposureTimeNs: Long, fxPx: Double): Double {
        if (exposureTimeNs <= 0L || fxPx <= 0.0 || !fxPx.isFinite()) {
            return CaptureTuning.UNKNOWN_EXPOSURE_DEFAULT_SPEED_DEG_S * DEG_TO_RAD
        }
        val exposureSec = exposureTimeNs.toDouble() / NS_PER_SEC
        val rawRadPerSec = CaptureTuning.MAX_BLUR_PX / (exposureSec * fxPx)
        val floorRadPerSec = CaptureTuning.MIN_SPEED_FLOOR_DEG_S * DEG_TO_RAD
        val capRadPerSec = CaptureTuning.MAX_SPEED_CAP_DEG_S * DEG_TO_RAD
        return rawRadPerSec.coerceIn(floorRadPerSec, capRadPerSec)
    }

    /**
     * Returns the maximum exposure time (ns) whose motion blur stays within
     * [CaptureTuning.MAX_BLUR_PX] at [CaptureTuning.MIN_SPEED_FLOOR_DEG_S], or 0 when inputs are invalid.
     */
    fun maxExposureNsForFloor(fxPx: Double): Long {
        if (fxPx <= 0.0 || !fxPx.isFinite()) {
            return 0L
        }
        val floorRadPerSec = CaptureTuning.MIN_SPEED_FLOOR_DEG_S * DEG_TO_RAD
        val maxExposureSec = CaptureTuning.MAX_BLUR_PX / (floorRadPerSec * fxPx)
        return (maxExposureSec * NS_PER_SEC).toLong().coerceAtLeast(1L)
    }
}
