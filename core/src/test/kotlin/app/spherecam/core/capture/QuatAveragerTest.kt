package app.spherecam.core.capture

import app.spherecam.core.math.Quat
import app.spherecam.core.math.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.PI

class QuatAveragerTest {

    private val ms = 1_000_000L
    private val degToRad = PI / 180.0

    @Test
    fun antipodalQuaternionsAverageToSameRotation() {
        val averager = QuatAverager()
        val q = Quat.fromAxisAngle(Vec3.UNIT_Z, 35.0 * degToRad)
        val negQ = Quat(-q.w, -q.x, -q.y, -q.z)

        averager.push(100 * ms, q)
        averager.push(110 * ms, negQ)
        averager.push(120 * ms, q)

        val avg = averager.averageOver(90 * ms, 130 * ms)
        assertNotNull(avg)
        assertEquals(0.0, avg!!.angleTo(q), 1e-9)
    }

    @Test
    fun twentyDegreeSweepInsideWindowAveragesToMidpoint() {
        val averager = QuatAverager()
        // Linear sweep from 0 deg to +20 deg over [100 ms .. 300 ms]; midpoint = +10 deg.
        for (tMs in 100L..300L step 10L) {
            val angleDeg = (tMs - 100L) * (20.0 / 200.0)
            averager.push(tMs * ms, Quat.fromAxisAngle(Vec3.UNIT_Z, angleDeg * degToRad))
        }

        val avg = averager.averageOver(100 * ms, 300 * ms)
        assertNotNull(avg)
        val expectedMid = Quat.fromAxisAngle(Vec3.UNIT_Z, 10.0 * degToRad)
        assertEquals(0.0, avg!!.angleTo(expectedMid), 0.1 * degToRad)
    }

    @Test
    fun emptyWindowFallsBackToSampleNearestWindowCenter() {
        val averager = QuatAverager()
        assertNull(averager.averageOver(0L, 100 * ms))

        val qEarly = Quat.fromAxisAngle(Vec3.UNIT_Z, 10.0 * degToRad)
        val qLate = Quat.fromAxisAngle(Vec3.UNIT_Z, 50.0 * degToRad)
        averager.push(50 * ms, qEarly)
        averager.push(500 * ms, qLate)

        // Window [100 ms, 200 ms] has center 150 ms -> nearest is 50 ms (qEarly).
        val nearEarly = averager.averageOver(100 * ms, 200 * ms)
        assertEquals(0.0, nearEarly!!.angleTo(qEarly), 1e-9)

        // Window [400 ms, 450 ms] has center 425 ms -> nearest is 500 ms (qLate).
        val nearLate = averager.averageOver(400 * ms, 450 * ms)
        assertEquals(0.0, nearLate!!.angleTo(qLate), 1e-9)
    }
}
