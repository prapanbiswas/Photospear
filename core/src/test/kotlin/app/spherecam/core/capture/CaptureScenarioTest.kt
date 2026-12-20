package app.spherecam.core.capture

import app.spherecam.core.grid.GridPlanner
import app.spherecam.core.testutil.SCRIPTED_SAMPLE_STEP_NS
import app.spherecam.core.testutil.ScriptedSweep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI

class CaptureScenarioTest {

    private val ms = 1_000_000L
    private val degToRad = PI / 180.0

    @Test
    fun fullGuidedSweepCapturesAll28NodesWithoutDoubleFiresInGuidedOrder() {
        val plan = GridPlanner.plan(51.5, 66.0, 0.30)
        val result = ScriptedSweep.runFullGuidedCapture(
            plan = plan,
            startHeadingDeg = 35.0,
            maxSpeedRadPerSec = 6.0 * degToRad
        )

        assertEquals(28, result.firedNodeIds.size)
        assertEquals(28, result.firedNodeIds.toSet().size)
        assertEquals(plan.order, result.firedNodeIds)
        assertEquals(CapturePhase.FINISHED, result.finalUi.phase)
        assertEquals(CaptureHint.ALL_DONE, result.finalUi.hint)
        assertEquals(28, result.session.frames.size)
        assertEquals(plan.nodes.indices.toSet(), result.session.capturedNodeIds())
    }

    @Test
    fun speedAboveLimitBlocksHoldAndShowsMoveSlowerHint() {
        val plan = GridPlanner.plan(51.5, 66.0, 0.30)
        val machine = CaptureStateMachine(plan, startHeadingDeg = 0.0)
        val maxSpeed = 3.0 * degToRad
        var tNs = 0L
        var sawMoveSlower = false

        // Sweep quickly through node 0 (yaw -2 deg -> +2 deg at 8 deg/s inside alignment cone).
        for (step in 0..50) {
            val yawDeg = -2.0 + step * 0.08 // 0.08 deg / 10 ms = 8.0 deg/s
            val q = ScriptedSweep.worldFromDevice(yawDeg = yawDeg, pitchDeg = 0.0)
            val res = machine.onOrientation(OrientationInput(tNs, q), maxSpeed)
            assertNull("Fast sweep > maxSpeed must never fire", res.command)
            if (res.ui.hint == CaptureHint.MOVE_SLOWER) {
                sawMoveSlower = true
            }
            tNs += SCRIPTED_SAMPLE_STEP_NS
        }
        assertTrue(sawMoveSlower)
    }

    @Test
    fun jitteryHoldAboveSpeedLimitNeverFiresWith28DegLimit() {
        val plan = GridPlanner.plan(51.5, 66.0, 0.30)
        val machine = CaptureStateMachine(plan, startHeadingDeg = 0.0)
        val limit28Deg = 2.8 * degToRad
        var tNs = 0L

        // Oscillate at +-3.0 deg/s (continuous triangle sweep reversing every 200 ms inside +-0.6 deg).
        for (step in 0 until 150) {
            val inHalfCycleMs = (step * 10L) % 400L
            val yawDeg = if (inHalfCycleMs <= 200L) {
                -0.6 + 6.0 * (inHalfCycleMs / 1000.0)
            } else {
                0.6 - 6.0 * ((inHalfCycleMs - 200L) / 1000.0)
            }
            val q = ScriptedSweep.worldFromDevice(yawDeg = yawDeg, pitchDeg = 0.0)
            val res = machine.onOrientation(OrientationInput(tNs, q), limit28Deg)
            assertNull("Jittery hold above 2.8 deg/s limit must never fire (step=$step)", res.command)
            tNs += SCRIPTED_SAMPLE_STEP_NS
        }
    }

    @Test
    fun undoReArmsLastNodeAndDeletesLastFrameRecord() {
        val plan = GridPlanner.plan(51.5, 66.0, 0.30)
        val machine = CaptureStateMachine(plan, startHeadingDeg = 0.0)
        val session = CaptureSession(plan, startHeadingDeg = 0.0)
        val maxSpeed = 6.0 * degToRad
        val targetId = plan.order.first()
        val targetQ = ScriptedSweep.nodeOrientation(plan.nodes[targetId], startHeadingDeg = 0.0)

        var tNs = 0L
        var firedId: Int? = null
        repeat(60) {
            session.onSample(tNs, targetQ)
            val step = machine.onOrientation(OrientationInput(tNs, targetQ), maxSpeed)
            val cmd = step.command
            if (cmd is CaptureCommand.FireShutter) {
                firedId = cmd.nodeId
                val still = StillResult("frames/f000.jpg", 8 * ms, 100, 0.0, tNs, true)
                session.addFrame(cmd.nodeId, still, tNs + 120 * ms)
                machine.onShutterCompleted(cmd.nodeId, tNs + 120 * ms)
                return@repeat
            }
            tNs += SCRIPTED_SAMPLE_STEP_NS
        }
        assertEquals(targetId, firedId)
        assertEquals(1, session.frames.size)
        assertTrue(machine.currentUi().canUndo)

        // Undo removes the last FrameRecord and re-arms targetId.
        val undoneId = machine.undoLast()
        val removedFrame = session.removeLast()
        assertEquals(targetId, undoneId)
        assertNotNull(removedFrame)
        assertEquals(0, session.frames.size)
        assertEquals(0, machine.currentUi().capturedCount)
        assertEquals(targetId, machine.currentUi().guidedTargetId)

        // Holding on targetId again fires it cleanly a second time.
        var refired = false
        tNs += 200 * ms
        repeat(60) {
            val step = machine.onOrientation(OrientationInput(tNs, targetQ), maxSpeed)
            val cmd = step.command
            if (cmd is CaptureCommand.FireShutter) {
                assertEquals(targetId, cmd.nodeId)
                refired = true
                return@repeat
            }
            tNs += SCRIPTED_SAMPLE_STEP_NS
        }
        assertTrue("Undone node should re-arm and fire cleanly", refired)
    }

    @Test
    fun rolledPhoneAt40DegreesBlocksArmingWithKeepUprightHint() {
        val plan = GridPlanner.plan(51.5, 66.0, 0.30)
        val machine = CaptureStateMachine(plan, startHeadingDeg = 0.0)
        val maxSpeed = 6.0 * degToRad
        val targetQ = ScriptedSweep.worldFromDevice(yawDeg = 0.0, pitchDeg = 0.0, rollDeg = 40.0)

        var tNs = 0L
        repeat(80) {
            val step = machine.onOrientation(OrientationInput(tNs, targetQ), maxSpeed)
            assertNull("40-degree roll must block shutter fire", step.command)
            assertEquals(CapturePhase.READY, step.ui.phase)
            assertEquals(CaptureHint.KEEP_UPRIGHT, step.ui.hint)
            tNs += SCRIPTED_SAMPLE_STEP_NS
        }
    }

    @Test
    fun sensorStallPausesIntoSensorLostAndResumesCleanly() {
        val plan = GridPlanner.plan(51.5, 66.0, 0.30)
        val machine = CaptureStateMachine(plan, startHeadingDeg = 0.0)
        val maxSpeed = 6.0 * degToRad
        val q0 = ScriptedSweep.worldFromDevice(0.0, 0.0)

        // Start holding for 150 ms.
        var tNs = 0L
        repeat(16) {
            machine.onOrientation(OrientationInput(tNs, q0), maxSpeed)
            tNs += SCRIPTED_SAMPLE_STEP_NS
        }
        assertEquals(CapturePhase.HOLDING, machine.currentUi().phase)

        // Stall sensor -> pauses with SENSOR_LOST.
        machine.onSensorStall(true)
        assertEquals(CapturePhase.PAUSED_SENSOR, machine.currentUi().phase)
        assertEquals(CaptureHint.SENSOR_LOST, machine.currentUi().hint)

        // Orientation updates while paused do not fire.
        val whileStalled = machine.onOrientation(OrientationInput(tNs, q0), maxSpeed)
        assertNull(whileStalled.command)
        assertEquals(CapturePhase.PAUSED_SENSOR, whileStalled.ui.phase)

        // Resume sensor -> returns to READY and finishes holding after 350 ms.
        machine.onSensorStall(false)
        assertEquals(CapturePhase.READY, machine.currentUi().phase)

        var firedAfterResume = false
        tNs += SCRIPTED_SAMPLE_STEP_NS
        repeat(50) {
            val step = machine.onOrientation(OrientationInput(tNs, q0), maxSpeed)
            if (step.command is CaptureCommand.FireShutter) {
                firedAfterResume = true
                return@repeat
            }
            tNs += SCRIPTED_SAMPLE_STEP_NS
        }
        assertTrue(firedAfterResume)
    }

    @Test
    fun finishReportWithoutZenithDetectsHoleAtPitchAtLeast75Degrees() {
        val plan = GridPlanner.plan(51.5, 66.0, 0.30)
        val zenithId = plan.nodes.first { it.pitchDeg > 89.0 }.id
        val allExceptZenith = plan.nodes.map { it.id }.filter { it != zenithId }.toSet()

        val machine = CaptureStateMachine(
            plan = plan,
            startHeadingDeg = 0.0,
            alreadyCaptured = allExceptZenith
        )
        val report = machine.finishReport()
        assertFalse(report.complete)
        assertTrue(report.uncoveredFraction > 0.0)
        assertEquals(listOf(zenithId), report.missingNodeIds)
        assertTrue(
            "Expected uncovered hole with pitchDeg >= 75.0, got ${report.holes}",
            report.holes.any { it.pitchDeg >= 75.0 }
        )
    }
}
