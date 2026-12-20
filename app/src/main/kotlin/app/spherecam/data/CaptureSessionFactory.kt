package app.spherecam.data

import android.os.Build
import app.spherecam.BuildConfig
import app.spherecam.FeatureFlags
import app.spherecam.camera.CameraInfo
import app.spherecam.core.session.DeviceSpec
import app.spherecam.core.session.ImuSensorInput
import app.spherecam.core.session.SessionBootstrap
import app.spherecam.core.session.SessionFile
import app.spherecam.core.settings.AppSettings
import app.spherecam.sensors.SensorKind

/**
 * Assembles initial [SessionFile] descriptors from Android device metadata, [CameraInfo],
 * active [SensorKind], and persisted [AppSettings].
 */
class CaptureSessionFactory {

    fun create(
        cameraInfo: CameraInfo,
        sensorKind: SensorKind,
        settings: AppSettings,
        startHeadingDeg: Double,
        plannedFrameCount: Int,
        awbLocked: Boolean = settings.awbLock,
        nowEpochMs: Long = System.currentTimeMillis()
    ): SessionFile {
        val imuInput = when (sensorKind) {
            SensorKind.GAME -> ImuSensorInput.GAME
            SensorKind.MAGNETIC -> ImuSensorInput.MAGNETIC
            SensorKind.NONE -> throw IllegalStateException("Cannot create session without orientation sensor")
        }

        val manufacturer = Build.MANUFACTURER.orEmpty()

        val created = SessionBootstrap.createInitialSession(
            device = DeviceSpec(
                manufacturer = manufacturer,
                model = Build.MODEL.orEmpty(),
                androidSdk = Build.VERSION.SDK_INT
            ),
            camera = cameraInfo.toBootstrapSpec(),
            imuSensor = imuInput,
            settings = settings,
            proHdrFeatureEnabled = FeatureFlags.PRO_HDR,
            startHeadingDeg = startHeadingDeg,
            plannedFrameCount = plannedFrameCount,
            appVersion = BuildConfig.VERSION_NAME,
            nowEpochMs = nowEpochMs
        )
        return created.copy(
            capture = created.capture?.copy(awbLocked = awbLocked)
        )
    }
}
