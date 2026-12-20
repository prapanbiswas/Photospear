package app.spherecam.core.session

import app.spherecam.core.settings.AppSettings
import app.spherecam.core.settings.GridDensity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class SessionBootstrapTest {

    private val sampleDevice = DeviceSpec(
        manufacturer = "SimulatedCamera",
        model = "Pixel 8",
        androidSdk = 35
    )

    private val sampleCamera = CameraBootstrapSpec(
        cameraId = "sim",
        sensorOrientation = 90,
        imageWidth = 4000,
        imageHeight = 3000,
        fxPx = 3080.0,
        fyPx = 3080.0,
        cxPx = 2000.0,
        cyPx = 1500.0,
        intrinsicsSource = IntrinsicsSource.ASSUMED_FOV,
        hfovDeg = 66.0,
        vfovDeg = 51.9,
        portraitHFovDeg = 51.9,
        portraitVFovDeg = 66.0
    )

    @Test
    fun mapsAllImuSensorKindsAccurately() {
        val game = SessionBootstrap.mapImuSection(ImuSensorInput.GAME)
        assertEquals("GAME_ROTATION_VECTOR", game.sensorType)
        assertEquals(WorldFrame.GAME, game.worldFrame)
        assertTrue(game.gyroTrustworthy)

        val magnetic = SessionBootstrap.mapImuSection(ImuSensorInput.MAGNETIC)
        assertEquals("ROTATION_VECTOR", magnetic.sensorType)
        assertEquals(WorldFrame.ENU, magnetic.worldFrame)
        assertFalse(magnetic.gyroTrustworthy)

        val simulated = SessionBootstrap.mapImuSection(ImuSensorInput.SIMULATED)
        assertEquals("SIMULATED", simulated.sensorType)
        assertEquals(WorldFrame.GAME, simulated.worldFrame)
        assertTrue(simulated.gyroTrustworthy)
    }

    @Test
    fun createsInitialSessionPopulatingCameraDeviceSettingsAndCaptureMetadata() {
        val settings = AppSettings(
            awbLock = false,
            hdrEnabled = true,
            keepRawFrames = false,
            gridDensity = GridDensity.DENSE
        )
        val session = SessionBootstrap.createInitialSession(
            device = sampleDevice,
            camera = sampleCamera,
            imuSensor = ImuSensorInput.SIMULATED,
            settings = settings,
            proHdrFeatureEnabled = false,
            startHeadingDeg = 123.4,
            plannedFrameCount = 52,
            appVersion = "0.1.0",
            nowEpochMs = 1_795_000_000_000L,
            rnd = Random(7)
        )

        assertEquals(SessionStatus.CAPTURING, session.status)
        assertEquals("SimulatedCamera", session.device?.manufacturer)
        assertEquals("sim", session.camera?.cameraId)
        assertEquals(3080.0, session.camera?.fxPx ?: -1.0, 1e-6)
        assertEquals(IntrinsicsSource.ASSUMED_FOV, session.camera?.intrinsicsSource)
        assertEquals(ImuSection("SIMULATED", WorldFrame.GAME, true), session.imu)

        val cap = session.capture!!
        assertFalse(cap.awbLocked)
        assertFalse(cap.hdr) // FeatureFlags.PRO_HDR = false gates hdrEnabled
        assertEquals(95, cap.jpegQuality)
        assertFalse(cap.keepRawFrames)
        assertEquals(0.40, cap.overlapTarget, 1e-6)
        assertEquals(1, cap.gridVersion)
        assertEquals(51.9, cap.portraitHFovDeg!!, 1e-6)
        assertEquals(66.0, cap.portraitVFovDeg!!, 1e-6)
        assertEquals(123.4, cap.startHeadingDeg!!, 1e-6)
        assertEquals(52, cap.plannedFrameCount)
        assertNull(session.output)
        assertTrue(session.frames.isEmpty())
    }
}
