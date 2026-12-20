package app.spherecam.core.capture

import app.spherecam.core.math.Mat3
import app.spherecam.core.math.Quat
import app.spherecam.core.math.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI

class SteadyDetectorTest {

    private val ms = 1_000_000L
    private val degToRad = PI / 180.0

    // Upright portrait facing North: cameraForwardWorld = (0, 1, 0).
    private val qNorth = Quat.fromMat3(
        Mat3(
            1.0, 0.0, 0.0,
            0.0, 0.0, -1.0,
            0.0, 1.0, 0.0
        )
    )
    private val targetNorth = Vec3(0.0, 1.0, 0.0)

    private fun yawFromNorth(yawDeg: Double): Quat =
        Quat.fromAxisAngle(Vec3.UNIT_Z, -yawDeg * degToRad) * qNorth

    @Test
    fun steadyHoldFiresReadyOnceAfter350MsThenEntersCooldownFor600Ms() {
        val detector = SteadyDetector()
        val maxSpeed = 6.0 * degToRad

        val r0 = detector.update(OrientationInput(0L, qNorth), targetNorth, maxSpeed)
        assertEquals(SteadyState.HOLDING, r0.state)
        assertEquals(0f, r0.holdProgress, 1e-5f)

        val rMid = detector.update(OrientationInput(200 * ms, qNorth), targetNorth, maxSpeed)
        assertEquals(SteadyState.HOLDING, rMid.state)
        assertTrue(rMid.holdProgress > 0.5f && rMid.holdProgress < 0.7f)

        val rReady = detector.update(OrientationInput(350 * ms, qNorth), targetNorth, maxSpeed)
        assertEquals(SteadyState.READY, rReady.state)
        assertEquals(1f, rReady.holdProgress, 1e-5f)

        // Immediately after READY, subsequent samples stay in COOLDOWN until 350 + 600 = 950 ms.
        val rCooldown1 = detector.update(OrientationInput(400 * ms, qNorth), targetNorth, maxSpeed)
        val rCooldown2 = detector.update(OrientationInput(940 * ms, qNorth), targetNorth, maxSpeed)
        assertEquals(SteadyState.COOLDOWN, rCooldown1.state)
        assertEquals(SteadyState.COOLDOWN, rCooldown2.state)

        // At 950 ms cooldown expires and holding can begin again without double-firing READY.
        val rPostCooldown = detector.update(OrientationInput(950 * ms, qNorth), targetNorth, maxSpeed)
        assertEquals(SteadyState.HOLDING, rPostCooldown.state)
    }

    @Test
    fun jitterAboveSpeedLimitResetsHoldTimerAndNeverFires() {
        val detector = SteadyDetector()
        val maxSpeed = 3.0 * degToRad

        // Continuous 6 deg/s sweep reversing every 200 ms inside [-0.6°, +0.6°]:
        // well inside alignment cone, yet > 3.0 deg/s and turns around before 350 ms hold.
        var tMs = 0L
        repeat(60) { step ->
            val inHalfCycle = (tMs % 400L)
            val angleDeg = if (inHalfCycle <= 200L) {
                -0.6 + 6.0 * (inHalfCycle / 1000.0)
            } else {
                0.6 - 6.0 * ((inHalfCycle - 200L) / 1000.0)
            }
            val res = detector.update(OrientationInput(tMs * ms, yawFromNorth(angleDeg)), targetNorth, maxSpeed)
            assertTrue("Jitter above speed limit must never fire READY (step=$step)", res.state != SteadyState.READY)
            if (inHalfCycle in 120L..200L) {
                assertEquals(SteadyState.ALIGNED_MOVING, res.state)
            }
            tMs += 20L
        }
    }

    @Test
    fun hysteresisPreventsFlickerBetweenEnter35AndLeave55Degrees() {
        val detector = SteadyDetector()
        val maxSpeed = 12.0 * degToRad

        // Start outside enter threshold (4.5° > 3.5°): NOT_ALIGNED.
        val outside = detector.update(OrientationInput(0L, yawFromNorth(4.5)), targetNorth, maxSpeed)
        assertEquals(SteadyState.NOT_ALIGNED, outside.state)

        // Move inside enter threshold (2.0° <= 3.5°): enters alignment cleanly.
        val inside = detector.update(OrientationInput(100 * ms, yawFromNorth(2.0)), targetNorth, maxSpeed)
        assertTrue(inside.state == SteadyState.HOLDING || inside.state == SteadyState.ALIGNED_MOVING)

        // Drift to 5.0° (between 3.5° and 5.5°): stays aligned, no flicker to NOT_ALIGNED.
        val edge = detector.update(OrientationInput(200 * ms, yawFromNorth(5.0)), targetNorth, maxSpeed)
        assertTrue(edge.state != SteadyState.NOT_ALIGNED)

        // Exceed leave threshold (6.0° > 5.5°): leaves alignment cleanly.
        val exited = detector.update(OrientationInput(300 * ms, yawFromNorth(6.0)), targetNorth, maxSpeed)
        assertEquals(SteadyState.NOT_ALIGNED, exited.state)
    }

    @Test
    fun patienceFiresAfter2500MsBelowTwiceMinFloorEvenIfAboveBlurBudget() {
        val detector = SteadyDetector()
        // Tight blur budget = 1.0 deg/s, while simulated hand moves at 1.4 deg/s (<= 2x floor = 2.0 deg/s).
        val maxSpeed = 1.0 * degToRad
        val rateDegPerSec = 1.4

        var readyCount = 0
        var tMs = 0L
        while (tMs <= 2600L) {
            // Sweep gently back and forth inside +-2 deg at 1.4 deg/s.
            val phaseSec = tMs / 1000.0
            val yaw = if (tMs < 1300L) rateDegPerSec * phaseSec else rateDegPerSec * (2.6 - phaseSec)
            val res = detector.update(OrientationInput(tMs * ms, yawFromNorth(yaw)), targetNorth, maxSpeed)
            if (res.state == SteadyState.READY) {
                readyCount++
                assertTrue("Patience should not fire before 2500 ms (fired at $tMs ms)", tMs >= 2500L)
            }
            tMs += 50L
        }
        assertEquals(1, readyCount)
    }

    @Test
    fun backwardsTimestampsAndManualCooldownResetAreHandledSafely() {
        val detector = SteadyDetector()
        val maxSpeed = 6.0 * degToRad

        val r1 = detector.update(OrientationInput(100 * ms, qNorth), targetNorth, maxSpeed)
        assertEquals(SteadyState.HOLDING, r1.state)

        // Backwards timestamp returns prior result without advancing or throwing.
        val rBack = detector.update(OrientationInput(50 * ms, yawFromNorth(40.0)), targetNorth, maxSpeed)
        assertEquals(r1, rBack)

        detector.setCooldownUntil(1000 * ms)
        val rCooldown = detector.update(OrientationInput(500 * ms, qNorth), targetNorth, maxSpeed)
        assertEquals(SteadyState.COOLDOWN, rCooldown.state)

        detector.reset()
        val rAfterReset = detector.update(OrientationInput(10 * ms, qNorth), targetNorth, maxSpeed)
        assertEquals(SteadyState.HOLDING, rAfterReset.state)
        assertEquals(0f, rAfterReset.holdProgress, 1e-5f)
    }
}
