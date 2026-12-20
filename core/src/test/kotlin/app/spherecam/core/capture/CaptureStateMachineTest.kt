package app.spherecam.core.capture

import app.spherecam.core.grid.GridPlanner
import app.spherecam.core.testutil.ScriptedSweep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI

class CaptureStateMachineTest {

    private val ms = 1_000_000L
    private val degToRad = PI / 180.0

    @Test
    fun manualShutterFiresWithin10DegreesAndRejectsOutside() {
        val plan = GridPlanner.plan(51.5, 66.0, 0.30)
        val machine = CaptureStateMachine(plan, startHeadingDeg = 0.0)
        val maxSpeed = 6.0 * degToRad

        // 12 deg away from horizon yaw 0 -> > MANUAL_FIRE_MAX_ERR_DEG (10 deg) -> rejected.
        val farQ = ScriptedSweep.worldFromDevice(yawDeg = 12.0, pitchDeg = 0.0)
        machine.onOrientation(OrientationInput(100 * ms, farQ), maxSpeed)
        val farManual = machine.onManualShutter()
        assertNull(farManual.command)
        assertEquals(CaptureHint.MOVE_TO_TARGET, farManual.ui.hint)

        // 8 deg away -> <= 10 deg -> fires FireShutter immediately on nearest node.
        val nearQ = ScriptedSweep.worldFromDevice(yawDeg = 8.0, pitchDeg = 0.0)
        machine.onOrientation(OrientationInput(120 * ms, nearQ), maxSpeed)
        val nearManual = machine.onManualShutter()
        assertTrue(nearManual.command is CaptureCommand.FireShutter)
        assertEquals(CapturePhase.CAPTURING, nearManual.ui.phase)
    }

    @Test
    fun shutterFailureReturnsToReadyWithCaptureFailedAndOneSecondCooldown() {
        val plan = GridPlanner.plan(51.5, 66.0, 0.30)
        val machine = CaptureStateMachine(plan, startHeadingDeg = 0.0)
        val maxSpeed = 6.0 * degToRad
        val q0 = ScriptedSweep.worldFromDevice(0.0, 0.0)

        machine.onOrientation(OrientationInput(100 * ms, q0), maxSpeed)
        val step = machine.onManualShutter()
        val fired = (step.command as CaptureCommand.FireShutter).nodeId

        machine.onShutterFailed(fired, "CameraBusy", tNs = 200 * ms)
        val failedUi = machine.currentUi()
        assertEquals(CapturePhase.READY, failedUi.phase)
        assertEquals(CaptureHint.CAPTURE_FAILED, failedUi.hint)
        assertEquals(0, failedUi.capturedCount)

        // Hold steady for 900 ms (< 1000 ms cooldown) -> must stay READY with CAPTURE_FAILED and not fire.
        for (t in 300L..1100L step 50L) {
            val s = machine.onOrientation(OrientationInput(t * ms, q0), maxSpeed)
            assertNull("Must not fire during 1 s failed cooldown (t=$t)", s.command)
            assertEquals(CapturePhase.READY, s.ui.phase)
            assertEquals(CaptureHint.CAPTURE_FAILED, s.ui.hint)
        }

        // After 1000 ms cooldown expires (at >= 1200 ms), holding 350 ms arms and fires again.
        var refired = false
        for (t in 1200L..1700L step 20L) {
            val s = machine.onOrientation(OrientationInput(t * ms, q0), maxSpeed)
            if (s.command is CaptureCommand.FireShutter) {
                refired = true
                break
            }
        }
        assertTrue("Expected auto-shutter to re-arm after 1 s failure cooldown", refired)
    }

    @Test
    fun canFinishRequiresAtLeast8FramesAndFinishReportIsCached() {
        val plan = GridPlanner.plan(51.5, 66.0, 0.30)
        val machine = CaptureStateMachine(
            plan = plan,
            startHeadingDeg = 0.0,
            alreadyCaptured = (0 until 7).toSet()
        )
        assertFalse(machine.currentUi().canFinish)

        val q7 = ScriptedSweep.nodeOrientation(plan.nodes[7], startHeadingDeg = 0.0)
        machine.onOrientation(OrientationInput(100 * ms, q7), 6.0 * degToRad)
        val fired = (machine.onManualShutter().command as CaptureCommand.FireShutter).nodeId
        machine.onShutterCompleted(fired, 200 * ms)

        assertEquals(8, machine.currentUi().capturedCount)
        assertTrue(machine.currentUi().canFinish)

        val report1 = machine.finishReport()
        val report2 = machine.finishReport()
        assertSame("finishReport() must return cached instance when captured set unchanged", report1, report2)
        assertFalse(report1.complete)
        assertTrue(report1.uncoveredFraction > 0.0)
    }

    @Test
    fun rollAbove80DegreesPitchIgnoresMaxRollGate() {
        val plan = GridPlanner.plan(51.5, 66.0, 0.30)
        val machine = CaptureStateMachine(plan, startHeadingDeg = 0.0)
        val maxSpeed = 6.0 * degToRad
        val zenithNode = plan.nodes.first { it.pitchDeg > 89.0 }

        // Aim at zenith with 45 deg roll (> 20 deg MAX_ROLL_DEG); ignored because |pitch| > 80 deg.
        val rolledZenith = ScriptedSweep.nodeOrientation(zenithNode, startHeadingDeg = 0.0, rollDeg = 45.0)
        var firedZenith = false
        for (t in 0L..600L step 20L) {
            val s = machine.onOrientation(OrientationInput(t * ms, rolledZenith), maxSpeed)
            assertTrue(s.ui.hint != CaptureHint.KEEP_UPRIGHT)
            val cmd = s.command
            if (cmd is CaptureCommand.FireShutter) {
                firedZenith = true
                assertEquals(zenithNode.id, cmd.nodeId)
                break
            }
        }
        assertTrue("Roll gate must be bypassed above 80 deg pitch", firedZenith)
    }

    @Test
    fun candidateHysteresisKeepsCurrentCandidateUntilLeaveAlignDeg() {
        val plan = GridPlanner.plan(51.5, 66.0, 0.30)
        val machine = CaptureStateMachine(plan, startHeadingDeg = 0.0)
        val maxSpeed = 6.0 * degToRad

        // Node at yaw=0 is closer initially (1 deg away).
        val qClose = ScriptedSweep.worldFromDevice(yawDeg = 1.0, pitchDeg = 0.0)
        val s1 = machine.onOrientation(OrientationInput(100 * ms, qClose), maxSpeed)
        val initialCand = s1.ui.candidateId
        assertNotNull(initialCand)

        // Drift 4.5 deg away (> 3.5 enter, < 5.5 leave): retains same candidate due to hysteresis.
        val qMid = ScriptedSweep.worldFromDevice(yawDeg = 4.5, pitchDeg = 0.0)
        val s2 = machine.onOrientation(OrientationInput(150 * ms, qMid), maxSpeed)
        assertEquals(initialCand, s2.ui.candidateId)
    }
}
