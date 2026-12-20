package app.spherecam.core.capture

import app.spherecam.core.grid.GridPlanner
import app.spherecam.core.math.Quat
import app.spherecam.core.math.Vec3
import app.spherecam.core.session.SessionFile
import app.spherecam.core.session.SessionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI

class CaptureSessionTest {

    private val ms = 1_000_000L
    private val degToRad = PI / 180.0

    @Test
    fun addFrameUsesExposureWindowWhenComparableAndFallbackWhenNotComparable() {
        val plan = GridPlanner.plan(51.5, 66.0, 0.30)
        val session = CaptureSession(plan, startHeadingDeg = 15.0)

        // Push samples from 0..1000 ms rotating linearly from 0 deg to 100 deg (0.1 deg/ms).
        for (tMs in 0L..1000L step 10L) {
            val angleDeg = tMs * 0.1
            session.onSample(tMs * ms, Quat.fromAxisAngle(Vec3.UNIT_Z, angleDeg * degToRad))
        }

        // Case 1: timestampsComparable = true; sensorTs = 300 ms, exposure = 20 ms, PAD = 30 ms -> window [270..350], center = 310 ms -> 31 deg.
        val f0 = session.addFrame(
            nodeId = 0,
            still = StillResult(
                relativeFile = "frames/f000.jpg",
                exposureTimeNs = 20 * ms,
                iso = 100,
                focusDistanceDiopters = 0.25,
                sensorTimestampNs = 300 * ms,
                timestampsComparable = true
            ),
            nowNs = 900 * ms
        )
        val expectedComparableQ = Quat.fromAxisAngle(Vec3.UNIT_Z, 31.0 * degToRad)
        assertEquals(0, f0.id)
        assertEquals(0.0, f0.quat.toQuat().angleTo(expectedComparableQ), 0.2 * degToRad)

        // Case 2: timestampsComparable = false; nowNs = 900 ms -> fallback [750..900], center = 825 ms -> 82.5 deg.
        val f1 = session.addFrame(
            nodeId = 1,
            still = StillResult(
                relativeFile = "frames/f001.jpg",
                exposureTimeNs = 20 * ms,
                iso = 200,
                focusDistanceDiopters = 0.5,
                sensorTimestampNs = 300 * ms,
                timestampsComparable = false
            ),
            nowNs = 900 * ms
        )
        val expectedFallbackQ = Quat.fromAxisAngle(Vec3.UNIT_Z, 82.5 * degToRad)
        assertEquals(1, f1.id)
        assertEquals(0.0, f1.quat.toQuat().angleTo(expectedFallbackQ), 0.2 * degToRad)
    }

    @Test
    fun removeLastCapturedNodeIdsAndToSessionFileRoundTrip() {
        val plan = GridPlanner.plan(51.5, 66.0, 0.30)
        val session = CaptureSession(plan, startHeadingDeg = 90.0)
        session.onSample(10 * ms, Quat.IDENTITY)

        val still = StillResult("frames/f000.jpg", 8 * ms, 100, 0.0, 10 * ms, true)
        session.addFrame(plan.order[0], still, 20 * ms)
        session.addFrame(plan.order[1], still.copy(relativeFile = "frames/f001.jpg"), 30 * ms)

        assertEquals(setOf(plan.order[0], plan.order[1]), session.capturedNodeIds())
        val removed = session.removeLast()
        assertEquals(1, removed?.id)
        assertEquals(setOf(plan.order[0]), session.capturedNodeIds())

        val base = SessionFile(
            sessionId = "20261122T101530Z_cap001",
            createdAtEpochMs = 1_795_000_000_000L,
            status = SessionStatus.DONE
        )
        val updated = session.toSessionFile(base)
        assertEquals(SessionStatus.CAPTURING, updated.status)
        assertEquals(1, updated.frames.size)
        assertEquals(plan.nodes.size, updated.capture?.plannedFrameCount)
        assertEquals(90.0, updated.capture?.startHeadingDeg ?: -1.0, 1e-9)
        assertTrue(updated.frames.first().neighbors.isEmpty())

        assertEquals(0, session.removeLast()?.id)
        assertNull(session.removeLast())
    }

    @Test
    fun hdrBurstWindowAveragesOverAllThreeExposuresAndSerializesExposureFiles() {
        val plan = GridPlanner.plan(51.5, 66.0, 0.30)
        val session = CaptureSession(plan, startHeadingDeg = 0.0)

        for (tMs in 0L..1000L step 10L) {
            val angleDeg = tMs * 0.1
            session.onSample(tMs * ms, Quat.fromAxisAngle(Vec3.UNIT_Z, angleDeg * degToRad))
        }

        // Burst spans [200..400] ms, plus 30 ms pad -> [170..430] ms, midpoint 300 ms -> 30 deg.
        val hdrStill = StillResult(
            relativeFile = "frames/f000.jpg",
            exposureTimeNs = 20 * ms,
            iso = 200,
            focusDistanceDiopters = 0.0,
            sensorTimestampNs = 300 * ms,
            timestampsComparable = true,
            exposureFiles = listOf("frames/f000_m2.jpg", "frames/f000_p2.jpg"),
            burstStartNs = 200 * ms,
            burstEndNs = 400 * ms
        )
        val rec = session.addFrame(plan.order[0], hdrStill, 450 * ms)
        assertEquals(listOf("frames/f000_m2.jpg", "frames/f000_p2.jpg"), rec.exposureFiles)
        val expectedQ = Quat.fromAxisAngle(Vec3.UNIT_Z, 30.0 * degToRad)
        assertEquals(0.0, rec.quat.toQuat().angleTo(expectedQ), 0.2 * degToRad)

        val base = SessionFile(
            sessionId = "20261122T101530Z_hdr001",
            createdAtEpochMs = 1_795_000_000_000L,
            status = SessionStatus.CAPTURING
        )
        val sessionFile = session.toSessionFile(base)
        assertTrue(sessionFile.capture?.hdr == true)

        val encoded = app.spherecam.core.session.SessionJson.encode(sessionFile)
        val decoded = app.spherecam.core.session.SessionJson.decode(encoded)
        assertTrue(decoded.capture?.hdr == true)
        assertEquals(
            listOf("frames/f000_m2.jpg", "frames/f000_p2.jpg"),
            decoded.frames.single().exposureFiles
        )
    }
}
