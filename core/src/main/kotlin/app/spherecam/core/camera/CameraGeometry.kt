package app.spherecam.core.camera

import app.spherecam.core.session.IntrinsicsSource
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.hypot
import kotlin.math.tan

// Target 35 mm equivalent focal length used to score the main wide back camera (Prompt 10).
const val MAIN_CAMERA_TARGET_EQ35_MM: Double = 26.0

// Minimum full-array pixel count (5 MP) to exclude depth/macro/low-res auxiliary cameras (Prompt 10).
const val MIN_SENSOR_PIXELS: Int = 5_000_000

// Maximum still JPEG pixel count (13 MP) balancing detail against stitching memory and runtime (Prompt 10).
const val MAX_STILL_PIXELS: Int = 13_000_000

// Relative aspect-ratio tolerance (1%) between sensor array, still JPEG, and preview streams (Prompt 10).
const val ASPECT_TOLERANCE: Double = 0.01

// Maximum preview long-side dimension in pixels (1080p-class cap) (Prompt 10).
const val PREVIEW_MAX_LONG_SIDE: Int = 1920

// Assumed landscape horizontal FOV in degrees when calibration and physical metadata are unusable (Prompt 10).
const val FALLBACK_HFOV_DEG: Double = 66.0

// 35 mm full-frame sensor diagonal in millimeters = sqrt(36^2 + 24^2) (Prompt 10).
const val FULL_FRAME_DIAGONAL_MM: Double = 43.2666

// Minimum elements in Camera2 LENS_INTRINSIC_CALIBRATION [fx, fy, cx, cy, (s)].
private const val MIN_CALIB_ELEMENTS = 4

// Trigonometry conversion constants.
private const val RAD_TO_DEG = 180.0 / PI
private const val DEG_TO_RAD = PI / 180.0
private const val HALF = 0.5
private const val RIGHT_ANGLE_DEG = 90
private const val STRAIGHT_ANGLE_DEG = 180
private const val FULL_ROTATION_LEFT_DEG = 270
private const val MAX_FOV_DEG = 180.0

data class PixelRect(
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int
)

data class PixelSize(
    val width: Int,
    val height: Int
) {
    val area: Long get() = width.toLong() * height.toLong()
    val longSide: Int get() = maxOf(width, height)
    val aspect: Double get() = width.toDouble() / height.toDouble()
}

data class Intrinsics(
    val fx: Double,
    val fy: Double,
    val cx: Double,
    val cy: Double,
    val source: IntrinsicsSource
)

/**
 * Pure-Kotlin Camera2 pinhole intrinsics, field-of-view, and stream-resolution geometry.
 */
object CameraGeometry {

    fun intrinsicsFromCalibration(
        calib: DoubleArray?,
        preCorrection: PixelRect?,
        active: PixelRect?,
        jpegW: Int,
        jpegH: Int
    ): Intrinsics? {
        if (calib == null || calib.size < MIN_CALIB_ELEMENTS || preCorrection == null || active == null) {
            return null
        }
        if (preCorrection.width <= 0 || preCorrection.height <= 0 ||
            active.width <= 0 || active.height <= 0 ||
            jpegW <= 0 || jpegH <= 0
        ) {
            return null
        }
        val fx = calib[0]
        val fy = calib[1]
        val cx = calib[2]
        val cy = calib[3]
        if (!fx.isFinite() || !fy.isFinite() || !cx.isFinite() || !cy.isFinite() || fx <= 0.0 || fy <= 0.0) {
            return null
        }
        if (active.width != preCorrection.width || active.height != preCorrection.height) {
            return null
        }
        val arrayAspect = active.width.toDouble() / active.height.toDouble()
        val jpegAspect = jpegW.toDouble() / jpegH.toDouble()
        if (!aspectsMatch(jpegAspect, arrayAspect)) {
            return null
        }

        val cxTranslated = cx - (active.left - preCorrection.left)
        val cyTranslated = cy - (active.top - preCorrection.top)
        val scale = jpegW.toDouble() / preCorrection.width.toDouble()
        return Intrinsics(
            fx = fx * scale,
            fy = fy * scale,
            cx = cxTranslated * scale,
            cy = cyTranslated * scale,
            source = IntrinsicsSource.LENS_INTRINSIC_CALIBRATION
        )
    }

    fun intrinsicsFromPhysical(
        focalMm: Double?,
        physW: Double?,
        physH: Double?,
        pixelArray: PixelSize?,
        active: PixelRect?,
        jpegW: Int,
        jpegH: Int
    ): Intrinsics? {
        if (focalMm == null || physW == null || physH == null || pixelArray == null || active == null) {
            return null
        }
        if (!focalMm.isFinite() || !physW.isFinite() || !physH.isFinite() ||
            focalMm <= 0.0 || physW <= 0.0 || physH <= 0.0 ||
            pixelArray.width <= 0 || pixelArray.height <= 0 ||
            active.width <= 0 || active.height <= 0 ||
            jpegW <= 0 || jpegH <= 0
        ) {
            return null
        }

        val pitchX = physW / pixelArray.width.toDouble()
        val pitchY = physH / pixelArray.height.toDouble()
        val fx = (focalMm / pitchX) * (jpegW.toDouble() / active.width.toDouble())
        val fy = (focalMm / pitchY) * (jpegH.toDouble() / active.height.toDouble())
        return Intrinsics(
            fx = fx,
            fy = fy,
            cx = jpegW * HALF,
            cy = jpegH * HALF,
            source = IntrinsicsSource.PHYSICAL_FOCAL_LENGTH
        )
    }

    fun intrinsicsFromAssumedHFov(
        hfovDeg: Double = FALLBACK_HFOV_DEG,
        jpegW: Int,
        jpegH: Int
    ): Intrinsics {
        require(hfovDeg.isFinite() && hfovDeg > 0.0 && hfovDeg < MAX_FOV_DEG) {
            "hfovDeg=$hfovDeg must be in (0, 180)"
        }
        require(jpegW > 0 && jpegH > 0) {
            "jpeg dimensions must be positive: ${jpegW}x${jpegH}"
        }
        val f = (jpegW * HALF) / tan(hfovDeg * DEG_TO_RAD * HALF)
        return Intrinsics(
            fx = f,
            fy = f,
            cx = jpegW * HALF,
            cy = jpegH * HALF,
            source = IntrinsicsSource.ASSUMED_FOV
        )
    }

    fun resolveIntrinsics(
        calib: DoubleArray?,
        preCorrection: PixelRect?,
        active: PixelRect?,
        focalMm: Double?,
        physW: Double?,
        physH: Double?,
        pixelArray: PixelSize?,
        jpegW: Int,
        jpegH: Int
    ): Intrinsics =
        intrinsicsFromCalibration(calib, preCorrection, active, jpegW, jpegH)
            ?: intrinsicsFromPhysical(focalMm, physW, physH, pixelArray, active, jpegW, jpegH)
            ?: intrinsicsFromAssumedHFov(FALLBACK_HFOV_DEG, jpegW, jpegH)

    fun fovDeg(focalPx: Double, sizePx: Int): Double {
        require(focalPx.isFinite() && focalPx > 0.0) { "focalPx=$focalPx must be > 0" }
        require(sizePx > 0) { "sizePx=$sizePx must be > 0" }
        return 2.0 * atan((sizePx * HALF) / focalPx) * RAD_TO_DEG
    }

    fun portraitFov(
        hfovStored: Double,
        vfovStored: Double,
        sensorOrientation: Int
    ): Pair<Double, Double> = when (sensorOrientation) {
        RIGHT_ANGLE_DEG, FULL_ROTATION_LEFT_DEG -> vfovStored to hfovStored
        0, STRAIGHT_ANGLE_DEG -> hfovStored to vfovStored
        else -> throw IllegalArgumentException(
            "Unsupported sensorOrientation=$sensorOrientation (expected 0, 90, 180, or 270)"
        )
    }

    fun equivalentFocal35mm(focalMm: Double, physW: Double, physH: Double): Double {
        require(focalMm.isFinite() && focalMm > 0.0) { "focalMm=$focalMm must be > 0" }
        require(physW.isFinite() && physW > 0.0 && physH.isFinite() && physH > 0.0) {
            "Physical size must be positive: ${physW}x${physH}"
        }
        return focalMm * FULL_FRAME_DIAGONAL_MM / hypot(physW, physH)
    }

    fun chooseStillSize(sizes: List<PixelSize>, targetAspect: Double): PixelSize {
        require(targetAspect.isFinite() && targetAspect > 0.0) { "Invalid targetAspect=$targetAspect" }
        val valid = sizes.filter { it.width > 0 && it.height > 0 }
        require(valid.isNotEmpty()) { "Still sizes must not be empty" }

        val aspectMatched = valid.filter { aspectsMatch(it.aspect, targetAspect) }
        val pool = if (aspectMatched.isNotEmpty()) {
            aspectMatched
        } else {
            val closestAspect = valid.minOf { abs(it.aspect - targetAspect) }
            valid.filter { abs(it.aspect - targetAspect) <= closestAspect + 1e-6 }
        }

        val maxArea = MAX_STILL_PIXELS.toLong()
        val underCap = pool.filter { it.area <= maxArea }
        return if (underCap.isNotEmpty()) {
            underCap.maxWith(compareBy<PixelSize> { it.area }.thenBy { it.width })
        } else {
            pool.minWith(compareBy<PixelSize> { it.area }.thenBy { it.width })
        }
    }

    fun choosePreviewSize(sizes: List<PixelSize>, targetAspect: Double): PixelSize {
        require(targetAspect.isFinite() && targetAspect > 0.0) { "Invalid targetAspect=$targetAspect" }
        val valid = sizes.filter { it.width > 0 && it.height > 0 }
        require(valid.isNotEmpty()) { "Preview sizes must not be empty" }

        val aspectMatched = valid.filter { aspectsMatch(it.aspect, targetAspect) }
        if (aspectMatched.isNotEmpty()) {
            val underCap = aspectMatched.filter { it.longSide <= PREVIEW_MAX_LONG_SIDE }
            return if (underCap.isNotEmpty()) {
                underCap.maxWith(compareBy<PixelSize> { it.area }.thenBy { it.longSide })
            } else {
                aspectMatched.minWith(compareBy<PixelSize> { it.area }.thenBy { it.longSide })
            }
        }

        return valid.minWith(
            compareBy<PixelSize> { abs(it.aspect - targetAspect) }
                .thenByDescending { if (it.longSide <= PREVIEW_MAX_LONG_SIDE) 1 else 0 }
                .thenByDescending { it.area }
        )
    }

    fun previewContentSizePortrait(
        previewW: Int,
        previewH: Int,
        sensorOrientation: Int
    ): PixelSize {
        require(previewW > 0 && previewH > 0) {
            "Preview dimensions must be positive: ${previewW}x${previewH}"
        }
        return when (sensorOrientation) {
            RIGHT_ANGLE_DEG, FULL_ROTATION_LEFT_DEG -> PixelSize(width = previewH, height = previewW)
            0, STRAIGHT_ANGLE_DEG -> PixelSize(width = previewW, height = previewH)
            else -> throw IllegalArgumentException(
                "Unsupported sensorOrientation=$sensorOrientation (expected 0, 90, 180, or 270)"
            )
        }
    }

    private fun aspectsMatch(aspectA: Double, aspectB: Double): Boolean =
        abs(aspectA - aspectB) / aspectB <= ASPECT_TOLERANCE
}
