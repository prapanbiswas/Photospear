package app.spherecam.core.session

import app.spherecam.core.grid.GridPlanner
import app.spherecam.core.settings.AppSettings
import kotlin.random.Random

// Source JPEG encoding quality for individual captured camera stills (CONTRACT session_json).
const val CAPTURE_FRAME_JPEG_QUALITY = 95

// Current grid planner schema version recorded in session.json capture section.
private const val GRID_VERSION = 1

enum class ImuSensorInput {
    GAME,
    MAGNETIC,
    SIMULATED
}

data class DeviceSpec(
    val manufacturer: String,
    val model: String,
    val androidSdk: Int
)

data class CameraBootstrapSpec(
    val cameraId: String,
    val sensorOrientation: Int,
    val imageWidth: Int,
    val imageHeight: Int,
    val fxPx: Double,
    val fyPx: Double,
    val cxPx: Double,
    val cyPx: Double,
    val intrinsicsSource: IntrinsicsSource,
    val hfovDeg: Double,
    val vfovDeg: Double,
    val portraitHFovDeg: Double,
    val portraitVFovDeg: Double
)

/**
 * Pure-Kotlin session bootstrapper mapping sensor kinds, camera specs, device info, and
 * [AppSettings] into an initial [SessionFile] ready for disk creation.
 */
object SessionBootstrap {

    fun parseIntrinsicsSource(raw: String): IntrinsicsSource =
        IntrinsicsSource.entries.firstOrNull { it.name == raw } ?: IntrinsicsSource.ASSUMED_FOV

    fun mapImuSection(sensor: ImuSensorInput): ImuSection = when (sensor) {
        ImuSensorInput.GAME -> ImuSection(
            sensorType = "GAME_ROTATION_VECTOR",
            worldFrame = WorldFrame.GAME,
            gyroTrustworthy = true
        )
        ImuSensorInput.MAGNETIC -> ImuSection(
            sensorType = "ROTATION_VECTOR",
            worldFrame = WorldFrame.ENU,
            gyroTrustworthy = false
        )
        ImuSensorInput.SIMULATED -> ImuSection(
            sensorType = "SIMULATED",
            worldFrame = WorldFrame.GAME,
            gyroTrustworthy = true
        )
    }

    fun createInitialSession(
        device: DeviceSpec,
        camera: CameraBootstrapSpec,
        imuSensor: ImuSensorInput,
        settings: AppSettings,
        proHdrFeatureEnabled: Boolean,
        startHeadingDeg: Double,
        plannedFrameCount: Int,
        appVersion: String,
        nowEpochMs: Long = System.currentTimeMillis(),
        rnd: Random = Random.Default
    ): SessionFile {
        val sessionId = SessionIds.newId(nowEpochMs = nowEpochMs, rnd = rnd)
        val overlapTarget = GridPlanner.overlapFor(settings.gridDensity)
        // Session records capture.hdr=true only once HDR bracket files are actually captured (Prompt 24).
        val initialHdr = false && settings.hdrEnabled && proHdrFeatureEnabled

        return SessionFile(
            schemaVersion = SessionFile.CURRENT_SCHEMA_VERSION,
            sessionId = sessionId,
            createdAtEpochMs = nowEpochMs,
            appVersion = appVersion,
            status = SessionStatus.CAPTURING,
            device = DeviceSection(
                manufacturer = device.manufacturer,
                model = device.model,
                androidSdk = device.androidSdk
            ),
            camera = CameraSection(
                cameraId = camera.cameraId,
                sensorOrientation = camera.sensorOrientation,
                imageWidth = camera.imageWidth,
                imageHeight = camera.imageHeight,
                fxPx = camera.fxPx,
                fyPx = camera.fyPx,
                cxPx = camera.cxPx,
                cyPx = camera.cyPx,
                intrinsicsSource = camera.intrinsicsSource,
                hfovDeg = camera.hfovDeg,
                vfovDeg = camera.vfovDeg
            ),
            imu = mapImuSection(imuSensor),
            capture = CaptureSection(
                awbLocked = settings.awbLock,
                hdr = initialHdr,
                jpegQuality = CAPTURE_FRAME_JPEG_QUALITY,
                keepRawFrames = settings.keepRawFrames,
                overlapTarget = overlapTarget,
                gridVersion = GRID_VERSION,
                portraitHFovDeg = camera.portraitHFovDeg,
                portraitVFovDeg = camera.portraitVFovDeg,
                startHeadingDeg = startHeadingDeg,
                plannedFrameCount = plannedFrameCount
            ),
            frames = emptyList(),
            output = null
        )
    }
}
