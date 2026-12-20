package app.spherecam.core.session

import app.spherecam.core.math.Quat
import app.spherecam.core.stitch.StitchGps
import kotlinx.serialization.Serializable

@Serializable
enum class IntrinsicsSource {
    LENS_INTRINSIC_CALIBRATION,
    PHYSICAL_FOCAL_LENGTH,
    ASSUMED_FOV
}

@Serializable
enum class WorldFrame {
    GAME,
    ENU
}

@Serializable
data class DeviceSection(
    val manufacturer: String? = null,
    val model: String? = null,
    val androidSdk: Int? = null
)

@Serializable
data class CameraSection(
    val cameraId: String = "0",
    val sensorOrientation: Int = 90,
    val imageWidth: Int,
    val imageHeight: Int,
    val fxPx: Double,
    val fyPx: Double,
    val cxPx: Double,
    val cyPx: Double,
    val intrinsicsSource: IntrinsicsSource = IntrinsicsSource.ASSUMED_FOV,
    val hfovDeg: Double? = null,
    val vfovDeg: Double? = null
)

@Serializable
data class ImuSection(
    val sensorType: String = "GAME_ROTATION_VECTOR",
    val worldFrame: WorldFrame = WorldFrame.GAME,
    val gyroTrustworthy: Boolean = true
)

@Serializable
data class CaptureSection(
    val awbLocked: Boolean = true,
    val hdr: Boolean = false,
    val jpegQuality: Int = 92,
    val keepRawFrames: Boolean = true,
    val overlapTarget: Double = 0.30,
    val gridVersion: Int = 1,
    val portraitHFovDeg: Double? = null,
    val portraitVFovDeg: Double? = null,
    val startHeadingDeg: Double? = null,
    val plannedFrameCount: Int? = null,
    val headingOffsetDeg: Double? = null,
    val gps: StitchGps? = null
)

@Serializable
data class QuatDto(
    val w: Double,
    val x: Double,
    val y: Double,
    val z: Double
) {
    fun toQuat(): Quat = Quat(w = w, x = x, y = y, z = z)
}

fun Quat.toDto(): QuatDto = QuatDto(w = w, x = x, y = y, z = z)

@Serializable
data class NeighborDto(
    val id: Int,
    val overlap: Double
)

@Serializable
data class FrameRecord(
    val id: Int,
    val nodeId: String? = null,
    val ring: Int? = null,
    val index: Int? = null,
    val plannedYawDeg: Double? = null,
    val plannedPitchDeg: Double? = null,
    val file: String,
    val exposureFiles: List<String>? = null,
    val quat: QuatDto,
    val capturedAtElapsedNs: Long? = null,
    val exposureTimeNs: Long? = null,
    val iso: Int? = null,
    val focusDistanceDiopters: Double? = null,
    val neighbors: List<NeighborDto> = emptyList()
)

@Serializable
data class HeadingSection(
    val initialViewHeadingDeg: Double? = null,
    val poseHeadingDeg: Double? = null
)

@Serializable
data class OutputSection(
    val mediaUri: String? = null,
    val width: Int,
    val height: Int,
    val preset: String? = null,
    val jpegQuality: Int? = null,
    val viewerProxy: String? = null,
    val thumb: String? = null,
    val stitchedAtEpochMs: Long? = null,
    val heading: HeadingSection? = null
)

@Serializable
data class SessionFile(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val sessionId: String,
    val createdAtEpochMs: Long,
    val appVersion: String? = null,
    val status: SessionStatus = SessionStatus.CAPTURING,
    val device: DeviceSection? = null,
    val camera: CameraSection? = null,
    val imu: ImuSection? = null,
    val capture: CaptureSection? = null,
    val frames: List<FrameRecord> = emptyList(),
    val output: OutputSection? = null
) {
    companion object {
        // Schema version v1 matching CONTRACT session_json.
        const val CURRENT_SCHEMA_VERSION = 1
    }
}

/**
 * Enforces CONTRACT `session_json` forward-only state transitions plus retry/re-stitch rules:
 * `FAILED`/`CANCELLED` -> `QUEUED` (retry) and `DONE` -> `QUEUED` (re-stitch).
 */
fun SessionStatus.canTransitionTo(target: SessionStatus): Boolean = when (this) {
    target -> true
    SessionStatus.CAPTURING -> target in setOf(
        SessionStatus.CAPTURED,
        SessionStatus.QUEUED,
        SessionStatus.FAILED,
        SessionStatus.CANCELLED
    )
    SessionStatus.CAPTURED -> target in setOf(
        SessionStatus.QUEUED,
        SessionStatus.STITCHING,
        SessionStatus.DONE,
        SessionStatus.FAILED,
        SessionStatus.CANCELLED
    )
    SessionStatus.QUEUED -> target in setOf(
        SessionStatus.CAPTURED,
        SessionStatus.STITCHING,
        SessionStatus.DONE,
        SessionStatus.FAILED,
        SessionStatus.CANCELLED
    )
    SessionStatus.STITCHING -> target in setOf(
        SessionStatus.CAPTURED,
        SessionStatus.QUEUED,
        SessionStatus.DONE,
        SessionStatus.FAILED,
        SessionStatus.CANCELLED
    )
    SessionStatus.DONE -> target == SessionStatus.QUEUED
    SessionStatus.FAILED -> target == SessionStatus.QUEUED
    SessionStatus.CANCELLED -> target == SessionStatus.QUEUED
}
