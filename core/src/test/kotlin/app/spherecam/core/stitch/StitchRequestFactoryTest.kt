package app.spherecam.core.stitch

import app.spherecam.core.session.CaptureSection
import app.spherecam.core.session.DeviceSection
import app.spherecam.core.session.ImuSection
import app.spherecam.core.session.SessionFile
import app.spherecam.core.session.SessionStatus
import app.spherecam.core.session.WorldFrame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class StitchRequestFactoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun buildsValidRequestAndCapsWidthAtDegradeLevel3() {
        val sessionDir = tempFolder.newFolder("20261122T101530Z_ab12cd")
        val session = SessionFile(
            sessionId = "20261122T101530Z_ab12cd",
            createdAtEpochMs = 1_795_000_000_000L,
            status = SessionStatus.QUEUED,
            device = DeviceSection(manufacturer = "Xiaomi", model = "23049PCD8G", androidSdk = 34),
            imu = ImuSection(worldFrame = WorldFrame.GAME),
            capture = CaptureSection(hdr = true, startHeadingDeg = 42.0)
        )
        val job = StitchJob(
            jobId = "j_1",
            sessionId = session.sessionId,
            preset = "ULTRA",
            canvasWidth = 8192,
            jpegQuality = 98,
            degradeLevel = 0,
            enqueuedAtEpochMs = 1_795_000_001_000L
        )

        val request = StitchRequestFactory.build(
            session = session,
            sessionDir = sessionDir,
            job = job,
            memoryBudgetMb = 600,
            maxThreads = 4,
            software = "SphereCam 1.0.0"
        )

        assertEquals(8192, request.canvasWidth)
        assertEquals(4096, request.canvasHeight)
        assertEquals(File(sessionDir, "out/pano.jpg").absolutePath, request.outputJpegPath)
        assertEquals(File(sessionDir, "out/pano_view.jpg").absolutePath, request.viewerProxyPath)
        assertEquals(File(sessionDir, "out/pano_thumb.jpg").absolutePath, request.thumbPath)
        assertEquals(File(sessionDir, "stitch_report.json").absolutePath, request.reportPath)
        assertEquals("Xiaomi", request.exif.make)
        assertEquals("23049PCD8G", request.exif.model)
        assertNull(request.exif.gps)
        assertEquals(true, request.hdrFusion)
        assertNull(request.poseHeadingDeg)

        val degradedJob = job.copy(degradeLevel = 3)
        val degradedReq = StitchRequestFactory.build(
            session = session,
            sessionDir = sessionDir,
            job = degradedJob,
            memoryBudgetMb = 300,
            maxThreads = 1,
            software = "SphereCam 1.0.0"
        )
        assertEquals(6144, degradedReq.canvasWidth)
        assertEquals(3072, degradedReq.canvasHeight)

        val roundTripped = StitchJson.decodeRequest(
            StitchJson.encodeRequest(request).toByteArray()
        )
        assertEquals(request, roundTripped)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsOddCanvasWidth() {
        val sessionDir = tempFolder.newFolder("odd_width")
        val session = SessionFile(
            sessionId = "20261122T101530Z_odd001",
            createdAtEpochMs = 1_795_000_000_000L
        )
        val job = StitchJob(
            jobId = "j_odd",
            sessionId = session.sessionId,
            preset = "HIGH",
            canvasWidth = 4095,
            jpegQuality = 95,
            enqueuedAtEpochMs = 1_795_000_001_000L
        )
        StitchRequestFactory.build(
            session = session,
            sessionDir = sessionDir,
            job = job,
            memoryBudgetMb = 500,
            maxThreads = 4,
            software = "SphereCam 1.0.0"
        )
    }

    @Test
    fun forwardsCaptureGpsAndComputesThermalScaledThreads() {
        assertEquals(1, StitchRequestFactory.computeMaxThreads(cores = 1, isThermalThrottled = false))
        assertEquals(1, StitchRequestFactory.computeMaxThreads(cores = 2, isThermalThrottled = false))
        assertEquals(3, StitchRequestFactory.computeMaxThreads(cores = 4, isThermalThrottled = false))
        assertEquals(4, StitchRequestFactory.computeMaxThreads(cores = 8, isThermalThrottled = false))
        assertEquals(1, StitchRequestFactory.computeMaxThreads(cores = 2, isThermalThrottled = true))
        assertEquals(2, StitchRequestFactory.computeMaxThreads(cores = 4, isThermalThrottled = true))
        assertEquals(3, StitchRequestFactory.computeMaxThreads(cores = 8, isThermalThrottled = true))

        val sessionDir = tempFolder.newFolder("with_gps")
        val gps = StitchGps(lat = 48.8566, lon = 2.3522, altM = 35.0)
        val session = SessionFile(
            sessionId = "20261122T101530Z_gps001",
            createdAtEpochMs = 1_795_000_000_000L,
            capture = CaptureSection(gps = gps)
        )
        val job = StitchJob(
            jobId = "j_gps",
            sessionId = session.sessionId,
            preset = "BALANCED",
            canvasWidth = 6144,
            jpegQuality = 92,
            enqueuedAtEpochMs = 1_795_000_001_000L
        )
        val request = StitchRequestFactory.build(
            session = session,
            sessionDir = sessionDir,
            job = job,
            memoryBudgetMb = 500,
            maxThreads = 3,
            software = "SphereCam 1.0.0"
        )
        assertEquals(gps, request.exif.gps)
    }
}
