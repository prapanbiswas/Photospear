package app.spherecam.core.session

import app.spherecam.core.grid.CameraBasis
import app.spherecam.core.grid.GridPlanner
import app.spherecam.core.math.Mat3
import app.spherecam.core.math.Quat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SessionFinalizerTest {

    @Test
    fun finalizeCapturePopulatesWrapAndPoleNeighborsAndSetsCapturedStatus() {
        val hFov = 51.5
        val vFov = 66.0
        val plan = GridPlanner.plan(hFov, vFov, 0.30)

        val frames = plan.nodes.map { node ->
            val basis = CameraBasis.fromYawPitch(node.yawDeg, node.pitchDeg)
            val rWorldFromDevice = Mat3(
                basis.right.x, basis.up.x, -basis.forward.x,
                basis.right.y, basis.up.y, -basis.forward.y,
                basis.right.z, basis.up.z, -basis.forward.z
            )
            val quat = Quat.fromMat3(rWorldFromDevice).toDto()
            FrameRecord(
                id = node.id,
                nodeId = node.nodeId,
                ring = node.ring,
                index = node.index,
                plannedYawDeg = node.yawDeg,
                plannedPitchDeg = node.pitchDeg,
                file = "frames/f${node.id.toString().padStart(3, '0')}.jpg",
                quat = quat
            )
        }

        val capturingSession = SessionFile(
            sessionId = "20261122T101530Z_fin001",
            createdAtEpochMs = 1_795_000_000_000L,
            status = SessionStatus.CAPTURING,
            capture = CaptureSection(
                portraitHFovDeg = hFov,
                portraitVFovDeg = vFov,
                plannedFrameCount = frames.size
            ),
            frames = frames
        )

        val finalized = SessionFinalizer.finalizeCapture(capturingSession, hFov, vFov)
        assertEquals(SessionStatus.CAPTURED, finalized.status)

        // Wrap neighbors on horizon ring: yaw 0 and yaw 324 must be neighbors.
        val yaw0Id = plan.nodes.first { abs(it.pitchDeg) < 1e-6 && abs(it.yawDeg) < 1e-6 }.id
        val yaw324Id = plan.nodes.first { abs(it.pitchDeg) < 1e-6 && abs(it.yawDeg - 324.0) < 1e-6 }.id
        val yaw0Frame = finalized.frames[yaw0Id]
        val yaw324Frame = finalized.frames[yaw324Id]
        assertTrue(yaw0Frame.neighbors.any { it.id == yaw324Id })
        assertTrue(yaw324Frame.neighbors.any { it.id == yaw0Id })

        // Zenith and nadir poles must connect to the +/- 43.8 deg rings.
        val zenithId = plan.nodes.first { it.pitchDeg > 89.0 }.id
        val nadirId = plan.nodes.first { it.pitchDeg < -89.0 }.id
        val upperRingIds = plan.nodes.filter { abs(it.pitchDeg - 43.8) < 1.0 }.map { it.id }.toSet()
        val lowerRingIds = plan.nodes.filter { abs(it.pitchDeg + 43.8) < 1.0 }.map { it.id }.toSet()

        val zenithNeighbors = finalized.frames[zenithId].neighbors.map { it.id }.toSet()
        val nadirNeighbors = finalized.frames[nadirId].neighbors.map { it.id }.toSet()
        assertEquals(upperRingIds, zenithNeighbors)
        assertEquals(lowerRingIds, nadirNeighbors)
    }
}
