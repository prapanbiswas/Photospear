package app.spherecam.camera

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.os.Build
import android.util.Range
import app.spherecam.core.camera.CameraCandidate
import app.spherecam.core.camera.CameraGeometry
import app.spherecam.core.camera.CameraSelection
import app.spherecam.core.camera.Intrinsics
import app.spherecam.core.camera.PixelRect
import app.spherecam.core.camera.PixelSize
import app.spherecam.core.capture.HdrDeviceLimits
import app.spherecam.core.capture.HdrMode

// Fallback 4:3 aspect ratio if active array and pixel array metadata are both missing.
private const val FALLBACK_ASPECT = 4.0 / 3.0

/**
 * Result of inspecting Camera2 characteristics for 3-shot HDR bracket capability.
 */
enum class HdrSupportStatus {
    MANUAL_SENSOR,
    AE_COMPENSATION,
    UNSUPPORTED
}

data class HdrSupportInfo(
    val status: HdrSupportStatus,
    val limits: HdrDeviceLimits?
) {
    val isSupported: Boolean
        get() = status != HdrSupportStatus.UNSUPPORTED && limits != null

    companion object {
        val UNSUPPORTED = HdrSupportInfo(HdrSupportStatus.UNSUPPORTED, null)
    }
}

data class CameraDescription(
    val candidate: CameraCandidate,
    val sensorOrientation: Int,
    val activeArray: PixelRect?,
    val preCorrectionArray: PixelRect?,
    val pixelArray: PixelSize?,
    val physicalSize: Pair<Double, Double>?,
    val hardwareLevel: Int,
    val capabilities: IntArray,
    val awbLockAvailable: Boolean,
    val oisModes: IntArray,
    val distortionModes: IntArray,
    val afModes: IntArray,
    val fpsRanges: List<Range<Int>>,
    val timestampSource: Int,
    val calibration: DoubleArray?,
    val jpegSizes: List<PixelSize>,
    val previewSizes: List<PixelSize>,
    val jpegThumbnailSizes: List<PixelSize> = emptyList(),
    val exposureTimeRangeNs: LongRange? = null,
    val sensitivityRange: IntRange? = null,
    val maxFrameDurationNs: Long? = null,
    val aeCompRange: IntRange? = null,
    val aeCompStepStops: Double? = null
) {
    fun hdrSupport(): HdrSupportInfo {
        val hasManualSensor = capabilities.contains(
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR
        )
        val expRange = exposureTimeRangeNs
        val isoRange = sensitivityRange
        if (hasManualSensor && expRange != null && isoRange != null) {
            return HdrSupportInfo(
                status = HdrSupportStatus.MANUAL_SENSOR,
                limits = HdrDeviceLimits(
                    mode = HdrMode.MANUAL_SENSOR,
                    exposureRangeNs = expRange,
                    isoRange = isoRange,
                    maxFrameDurationNs = maxFrameDurationNs
                )
            )
        }
        val compRange = aeCompRange
        val compStep = aeCompStepStops
        if (compRange != null &&
            compStep != null &&
            compStep > 0.0 &&
            compRange.first < 0 &&
            compRange.last > 0
        ) {
            return HdrSupportInfo(
                status = HdrSupportStatus.AE_COMPENSATION,
                limits = HdrDeviceLimits(
                    mode = HdrMode.AE_COMPENSATION,
                    aeCompRange = compRange,
                    aeCompStepStops = compStep
                )
            )
        }
        return HdrSupportInfo.UNSUPPORTED
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CameraDescription) return false
        return candidate == other.candidate && sensorOrientation == other.sensorOrientation
    }

    override fun hashCode(): Int = candidate.hashCode() * 31 + sensorOrientation
}

data class ResolvedCamera(
    val description: CameraDescription,
    val stillSize: PixelSize,
    val previewSize: PixelSize,
    val intrinsics: Intrinsics,
    val hfovDeg: Double,
    val vfovDeg: Double,
    val portraitHFovDeg: Double,
    val portraitVFovDeg: Double
) {
    fun toCameraInfo(): CameraInfo = CameraInfo(
        cameraId = description.candidate.id,
        sensorOrientation = description.sensorOrientation,
        imageWidth = stillSize.width,
        imageHeight = stillSize.height,
        fxPx = intrinsics.fx,
        fyPx = intrinsics.fy,
        cxPx = intrinsics.cx,
        cyPx = intrinsics.cy,
        intrinsicsSource = intrinsics.source.name,
        hfovDeg = hfovDeg,
        vfovDeg = vfovDeg,
        portraitHFovDeg = portraitHFovDeg,
        portraitVFovDeg = portraitVFovDeg
    )
}

/**
 * Inspects [CameraManager] characteristics into plain data objects and resolves stream geometry
 * and pinhole intrinsics using `:core` [CameraGeometry] and [CameraSelection].
 */
object CameraCapabilities {

    fun describeAll(manager: CameraManager): List<CameraDescription> {
        val ids = runCatching { manager.cameraIdList }.getOrNull() ?: return emptyList()
        val descriptions = ArrayList<CameraDescription>(ids.size)
        for (id in ids) {
            val chars = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: continue
            descriptions.add(readDescription(id, chars))
        }
        return descriptions
    }

    fun pickMain(manager: CameraManager): CameraDescription? {
        val all = describeAll(manager)
        if (all.isEmpty()) return null
        val chosen = CameraSelection.selectMainBackCamera(all.map { it.candidate }) ?: return null
        return all.firstOrNull { it.candidate.id == chosen.id }
    }

    fun inspectMainHdrSupport(manager: CameraManager): HdrSupportInfo =
        pickMain(manager)?.hdrSupport() ?: HdrSupportInfo.UNSUPPORTED

    fun resolve(description: CameraDescription): ResolvedCamera {
        val targetAspect = description.activeArray?.let {
            if (it.height > 0) it.width.toDouble() / it.height.toDouble() else null
        } ?: description.pixelArray?.let {
            if (it.height > 0) it.aspect else null
        } ?: FALLBACK_ASPECT

        val stillSize = CameraGeometry.chooseStillSize(description.jpegSizes, targetAspect)
        val previewSize = CameraGeometry.choosePreviewSize(description.previewSizes, targetAspect)
        val intrinsics = CameraGeometry.resolveIntrinsics(
            calib = description.calibration,
            preCorrection = description.preCorrectionArray,
            active = description.activeArray,
            focalMm = description.candidate.focalLengthsMm.firstOrNull(),
            physW = description.physicalSize?.first,
            physH = description.physicalSize?.second,
            pixelArray = description.pixelArray,
            jpegW = stillSize.width,
            jpegH = stillSize.height
        )
        val hfovDeg = CameraGeometry.fovDeg(intrinsics.fx, stillSize.width)
        val vfovDeg = CameraGeometry.fovDeg(intrinsics.fy, stillSize.height)
        val (portraitH, portraitV) = CameraGeometry.portraitFov(
            hfovStored = hfovDeg,
            vfovStored = vfovDeg,
            sensorOrientation = description.sensorOrientation
        )

        return ResolvedCamera(
            description = description,
            stillSize = stillSize,
            previewSize = previewSize,
            intrinsics = intrinsics,
            hfovDeg = hfovDeg,
            vfovDeg = vfovDeg,
            portraitHFovDeg = portraitH,
            portraitVFovDeg = portraitV
        )
    }

    private fun readDescription(id: String, chars: CameraCharacteristics): CameraDescription {
        val facingBack = chars.get(CameraCharacteristics.LENS_FACING) ==
            CameraCharacteristics.LENS_FACING_BACK
        val capabilities = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
        val backwardCompatible = capabilities.contains(
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE
        )

        val focalLengths = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?.map { it.toDouble() }
            ?.toDoubleArray()
            ?: doubleArrayOf()

        val physSizeF = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val physicalPair = physSizeF?.let { it.width.toDouble() to it.height.toDouble() }

        val pixelSizeRaw = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val pixelArray = pixelSizeRaw?.let { PixelSize(it.width, it.height) }

        val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.toPixelRect()
        val preCorrectionArray = chars.get(
            CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE
        )?.toPixelRect()

        val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val hardwareLevel = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
            ?: CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY
        val awbLockAvailable = chars.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) ?: false
        val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            ?: intArrayOf()
        val distortionModes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            chars.get(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES) ?: intArrayOf()
        } else {
            intArrayOf()
        }
        val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
        val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.toList()
            ?: emptyList()
        val timestampSource = chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
            ?: CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN
        val calibration = chars.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)
            ?.map { it.toDouble() }
            ?.toDoubleArray()

        val exposureTimeRangeNs = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            ?.let { it.lower..it.upper }
        val sensitivityRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            ?.let { it.lower..it.upper }
        val maxFrameDurationNs = chars.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION)
        val aeCompRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            ?.let { it.lower..it.upper }
        val aeCompStepStops = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
            ?.toDouble()
            ?.takeIf { it.isFinite() && it > 0.0 }

        val streamMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val jpegSizes = streamMap?.getOutputSizes(ImageFormat.JPEG)
            ?.map { PixelSize(it.width, it.height) }
            ?: emptyList()
        val previewSizes = streamMap?.getOutputSizes(SurfaceTexture::class.java)
            ?.map { PixelSize(it.width, it.height) }
            ?: emptyList()
        val jpegThumbnailSizes = chars.get(CameraCharacteristics.JPEG_AVAILABLE_THUMBNAIL_SIZES)
            ?.map { PixelSize(it.width, it.height) }
            ?: emptyList()

        val candidate = CameraCandidate(
            id = id,
            facingBack = facingBack,
            backwardCompatible = backwardCompatible,
            focalLengthsMm = focalLengths,
            physW = physicalPair?.first ?: 0.0,
            physH = physicalPair?.second ?: 0.0,
            pixelW = pixelArray?.width ?: 0,
            pixelH = pixelArray?.height ?: 0
        )

        return CameraDescription(
            candidate = candidate,
            sensorOrientation = sensorOrientation,
            activeArray = activeArray,
            preCorrectionArray = preCorrectionArray,
            pixelArray = pixelArray,
            physicalSize = physicalPair,
            hardwareLevel = hardwareLevel,
            capabilities = capabilities,
            awbLockAvailable = awbLockAvailable,
            oisModes = oisModes,
            distortionModes = distortionModes,
            afModes = afModes,
            fpsRanges = fpsRanges,
            timestampSource = timestampSource,
            calibration = calibration,
            jpegSizes = jpegSizes,
            previewSizes = previewSizes,
            jpegThumbnailSizes = jpegThumbnailSizes,
            exposureTimeRangeNs = exposureTimeRangeNs,
            sensitivityRange = sensitivityRange,
            maxFrameDurationNs = maxFrameDurationNs,
            aeCompRange = aeCompRange,
            aeCompStepStops = aeCompStepStops
        )
    }

    private fun Rect.toPixelRect(): PixelRect = PixelRect(
        left = left,
        top = top,
        width = width(),
        height = height()
    )
}
