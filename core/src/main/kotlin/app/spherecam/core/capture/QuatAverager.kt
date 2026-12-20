package app.spherecam.core.capture

import app.spherecam.core.math.Quat
import kotlin.math.abs

// Retention horizon (2 seconds in nanoseconds) kept in the quaternion ring buffer.
private const val QUAT_RETENTION_NS = 2_000_000_000L

// Half-window divisor for trapezoidal interval weighting and midpoint lookup.
private const val HALF_DIVISOR = 2L

/**
 * Bounded 2-second buffer of `(timestampNs, Quat)` samples computing sign-aligned quaternion averages
 * across camera exposure windows.
 *
 * **Thread confinement:** this class is mutable and NOT thread-safe; callers must invoke all methods
 * from a single capture coordinator thread/executor.
 */
class QuatAverager {

    private data class TimestampedQuat(
        val timestampNs: Long,
        val quat: Quat
    )

    private val buffer = ArrayDeque<TimestampedQuat>()

    fun push(timestampNs: Long, quat: Quat) {
        val prev = buffer.lastOrNull()
        if (prev != null && timestampNs <= prev.timestampNs) {
            return
        }
        val unit = quat.normalized()
        buffer.addLast(TimestampedQuat(timestampNs, unit))
        while (buffer.size > 1 && (timestampNs - buffer.first().timestampNs) > QUAT_RETENTION_NS) {
            buffer.removeFirst()
        }
    }

    fun latest(): Quat? = buffer.lastOrNull()?.quat

    fun clear() {
        buffer.clear()
    }

    /**
     * Sign-aligned weighted average of all samples in `[startNs, endNs]`, falling back to the
     * sample nearest the window midpoint when no samples lie inside `[startNs, endNs]`.
     */
    fun averageOver(startNs: Long, endNs: Long): Quat? {
        if (buffer.isEmpty()) return null
        val lo = minOf(startNs, endNs)
        val hi = maxOf(startNs, endNs)

        val inWindow = ArrayList<TimestampedQuat>()
        for (sample in buffer) {
            if (sample.timestampNs in lo..hi) {
                inWindow.add(sample)
            }
        }

        if (inWindow.isEmpty()) {
            val center = lo + (hi - lo) / HALF_DIVISOR
            var nearest = buffer.first()
            var minDist = abs(nearest.timestampNs - center)
            for (sample in buffer) {
                val dist = abs(sample.timestampNs - center)
                if (dist < minDist) {
                    minDist = dist
                    nearest = sample
                }
            }
            return nearest.quat
        }

        if (inWindow.size == 1) {
            return inWindow[0].quat
        }

        val reference = inWindow[0].quat
        var sumW = 0.0
        var sumX = 0.0
        var sumY = 0.0
        var sumZ = 0.0

        val lastIdx = inWindow.lastIndex
        for (i in inWindow.indices) {
            val cur = inWindow[i]
            val leftBound = if (i == 0) lo else (inWindow[i - 1].timestampNs + cur.timestampNs) / HALF_DIVISOR
            val rightBound = if (i == lastIdx) hi else (cur.timestampNs + inWindow[i + 1].timestampNs) / HALF_DIVISOR
            val weight = (rightBound - leftBound).coerceAtLeast(1L).toDouble()

            // Align hemisphere with reference quaternion so q and -q never cancel out.
            val sign = if (cur.quat.dot(reference) < 0.0) -1.0 else 1.0
            sumW += cur.quat.w * sign * weight
            sumX += cur.quat.x * sign * weight
            sumY += cur.quat.y * sign * weight
            sumZ += cur.quat.z * sign * weight
        }

        return Quat(sumW, sumX, sumY, sumZ).normalized()
    }
}
