package app.spherecam.core.capture

import app.spherecam.core.math.Quat

// Nanoseconds per millisecond conversion factor.
private const val NS_PER_MS = 1_000_000L

// Nanoseconds per second conversion factor.
private const val NS_PER_SEC = 1_000_000_000.0

/**
 * Estimates scalar angular speed (rad/s) directly from quaternion geodesic angle
 * over a sliding [CaptureTuning.VELOCITY_WINDOW_MS] window, avoiding Euler gimbal artifacts.
 */
class AngularVelocityEstimator {

    private data class Sample(val timestampNs: Long, val quat: Quat)

    private val windowNs: Long = CaptureTuning.VELOCITY_WINDOW_MS * NS_PER_MS
    private val minSpanNs: Long = CaptureTuning.MIN_VELOCITY_SPAN_MS * NS_PER_MS
    private val jumpResetNs: Long = CaptureTuning.VELOCITY_JUMP_RESET_MS * NS_PER_MS

    private val samples = ArrayDeque<Sample>()
    private var lastEstimateRadPerSec: Double? = null

    /**
     * Pushes a new sample and returns angular speed in rad/s, or `null` until at least
     * 2 samples span >= 30 ms inside the sliding window.
     */
    fun push(timestampNs: Long, quat: Quat): Double? {
        val unitQuat = quat.normalized()
        val last = samples.lastOrNull()
        if (last != null) {
            if (timestampNs <= last.timestampNs) {
                return lastEstimateRadPerSec
            }
            if (timestampNs - last.timestampNs > jumpResetNs) {
                samples.clear()
                lastEstimateRadPerSec = null
            }
        }

        samples.addLast(Sample(timestampNs, unitQuat))
        while (samples.size > 1 && timestampNs - samples.first().timestampNs > windowNs) {
            samples.removeFirst()
        }

        if (samples.size < 2) {
            lastEstimateRadPerSec = null
            return null
        }

        val oldest = samples.first()
        val newest = samples.last()
        val spanNs = newest.timestampNs - oldest.timestampNs
        if (spanNs < minSpanNs) {
            lastEstimateRadPerSec = null
            return null
        }

        val angleRad = oldest.quat.angleTo(newest.quat)
        val dtSec = spanNs.toDouble() / NS_PER_SEC
        val speed = angleRad / dtSec
        lastEstimateRadPerSec = speed
        return speed
    }

    fun reset() {
        samples.clear()
        lastEstimateRadPerSec = null
    }
}
