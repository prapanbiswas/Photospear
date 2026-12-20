package app.spherecam.core.capture

import app.spherecam.core.math.Quat
import app.spherecam.core.math.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.PI

class AngularVelocityEstimatorTest {

    private val ms = 1_000_000L

    @Test
    fun returnsNullUntilSamplesSpanAtLeast30Ms() {
        val estimator = AngularVelocityEstimator()
        assertNull(estimator.push(0L, Quat.IDENTITY))
        assertNull(estimator.push(10 * ms, Quat.IDENTITY))
        assertNull(estimator.push(29 * ms, Quat.IDENTITY))

        val speed = estimator.push(30 * ms, Quat.IDENTITY)
        assertEquals(0.0, speed!!, 1e-9)
    }

    @Test
    fun measuresConstantRotationRateAndIgnoresQuaternionSignFlip() {
        val estimator = AngularVelocityEstimator()
        // Rotate at 90 deg/s around Z axis over 120 ms.
        val rateRadPerSec = PI / 2.0
        for (i in 0..6) {
            val tMs = i * 20L
            val angle = rateRadPerSec * (tMs / 1000.0)
            var q = Quat.fromAxisAngle(Vec3.UNIT_Z, angle)
            if (i % 2 == 1) {
                q = Quat(-q.w, -q.x, -q.y, -q.z)
            }
            val est = estimator.push(tMs * ms, q)
            if (tMs >= 40L) {
                assertEquals(rateRadPerSec, est!!, 1e-6)
            }
        }
    }

    @Test
    fun resetsOnTimestampJumpOver500MsAndIgnoresBackwardsTimestamps() {
        val estimator = AngularVelocityEstimator()
        val targetRate = 1.0
        estimator.push(0L, Quat.IDENTITY)
        val first = estimator.push(50 * ms, Quat.fromAxisAngle(Vec3.UNIT_X, 0.05))
        assertEquals(targetRate, first!!, 1e-6)

        // Backwards timestamp returns prior estimate safely without corrupting history.
        assertEquals(targetRate, estimator.push(40 * ms, Quat.IDENTITY)!!, 1e-6)

        // Jump > 500 ms resets history -> null until >= 30 ms of new samples.
        assertNull(estimator.push(600 * ms, Quat.fromAxisAngle(Vec3.UNIT_X, 1.5)))
        assertEquals(0.0, estimator.push(640 * ms, Quat.fromAxisAngle(Vec3.UNIT_X, 1.5))!!, 1e-6)
    }
}
