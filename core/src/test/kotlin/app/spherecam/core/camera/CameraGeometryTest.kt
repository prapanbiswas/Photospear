package app.spherecam.core.camera

import app.spherecam.core.session.IntrinsicsSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class CameraGeometryTest {

    private val eps = 1e-4

    @Test
    fun intrinsicsFromCalibrationUnchangedScaledAndRejectedCases() {
        val calib = doubleArrayOf(3125.0, 3125.0, 2000.0, 1500.0, 0.0)
        val pre = PixelRect(0, 0, 4000, 3000)
        val active = PixelRect(0, 0, 4000, 3000)

        val full = CameraGeometry.intrinsicsFromCalibration(calib, pre, active, 4000, 3000)
        assertNotNull(full)
        assertEquals(3125.0, full!!.fx, eps)
        assertEquals(3125.0, full.fy, eps)
        assertEquals(2000.0, full.cx, eps)
        assertEquals(1500.0, full.cy, eps)
        assertEquals(IntrinsicsSource.LENS_INTRINSIC_CALIBRATION, full.source)

        val half = CameraGeometry.intrinsicsFromCalibration(calib, pre, active, 2000, 1500)
        assertNotNull(half)
        assertEquals(1562.5, half!!.fx, eps)
        assertEquals(1562.5, half.fy, eps)
        assertEquals(1000.0, half.cx, eps)
        assertEquals(750.0, half.cy, eps)

        val mismatchedActive = PixelRect(0, 0, 3840, 2880)
        assertNull(
            CameraGeometry.intrinsicsFromCalibration(calib, pre, mismatchedActive, 3840, 2880)
        )

        // Aspect mismatch > 1%
        assertNull(
            CameraGeometry.intrinsicsFromCalibration(calib, pre, active, 4000, 2250)
        )
        // Too short or invalid
        assertNull(
            CameraGeometry.intrinsicsFromCalibration(doubleArrayOf(3125.0, 3125.0, 2000.0), pre, active, 4000, 3000)
        )
        assertNull(
            CameraGeometry.intrinsicsFromCalibration(doubleArrayOf(0.0, 3125.0, 2000.0, 1500.0), pre, active, 4000, 3000)
        )
        assertNull(
            CameraGeometry.intrinsicsFromCalibration(doubleArrayOf(Double.NaN, 3125.0, 2000.0, 1500.0), pre, active, 4000, 3000)
        )
    }

    @Test
    fun intrinsicsFromPhysicalMatchesExactPixelPitchMath() {
        val pixelArray = PixelSize(4000, 3000)
        val active = PixelRect(0, 0, 4000, 3000)

        val full = CameraGeometry.intrinsicsFromPhysical(
            focalMm = 5.0,
            physW = 6.4,
            physH = 4.8,
            pixelArray = pixelArray,
            active = active,
            jpegW = 4000,
            jpegH = 3000
        )
        assertNotNull(full)
        assertEquals(3125.0, full!!.fx, eps)
        assertEquals(3125.0, full.fy, eps)
        assertEquals(2000.0, full.cx, eps)
        assertEquals(1500.0, full.cy, eps)
        assertEquals(IntrinsicsSource.PHYSICAL_FOCAL_LENGTH, full.source)

        val half = CameraGeometry.intrinsicsFromPhysical(
            focalMm = 5.0,
            physW = 6.4,
            physH = 4.8,
            pixelArray = pixelArray,
            active = active,
            jpegW = 2000,
            jpegH = 1500
        )
        assertNotNull(half)
        assertEquals(1562.5, half!!.fx, eps)
        assertEquals(1562.5, half.fy, eps)
        assertEquals(1000.0, half.cx, eps)
        assertEquals(750.0, half.cy, eps)
    }

    @Test
    fun resolveIntrinsicsFallsBackThroughCalibrationPhysicalAssumed() {
        val assumed = CameraGeometry.resolveIntrinsics(
            calib = null,
            preCorrection = null,
            active = null,
            focalMm = null,
            physW = null,
            physH = null,
            pixelArray = null,
            jpegW = 4000,
            jpegH = 3000
        )
        assertEquals(IntrinsicsSource.ASSUMED_FOV, assumed.source)
        assertEquals(FALLBACK_HFOV_DEG, CameraGeometry.fovDeg(assumed.fx, 4000), 1e-4)

        val physical = CameraGeometry.resolveIntrinsics(
            calib = null,
            preCorrection = PixelRect(0, 0, 4000, 3000),
            active = PixelRect(0, 0, 3840, 2880),
            focalMm = 5.0,
            physW = 6.4,
            physH = 4.8,
            pixelArray = PixelSize(4000, 3000),
            jpegW = 3840,
            jpegH = 2880
        )
        assertEquals(IntrinsicsSource.PHYSICAL_FOCAL_LENGTH, physical.source)
    }

    @Test
    fun fovAndPortraitFovAndEquivalent35mm() {
        val hfov = CameraGeometry.fovDeg(3125.0, 4000)
        val vfov = CameraGeometry.fovDeg(3125.0, 3000)
        assertEquals(65.24, hfov, 0.01)
        assertEquals(51.28, vfov, 0.01)

        val (pH90, pV90) = CameraGeometry.portraitFov(hfov, vfov, 90)
        assertEquals(51.28, pH90, 0.01)
        assertEquals(65.24, pV90, 0.01)

        val (pH0, pV0) = CameraGeometry.portraitFov(hfov, vfov, 0)
        assertEquals(65.24, pH0, 0.01)
        assertEquals(51.28, pV0, 0.01)

        val eq35 = CameraGeometry.equivalentFocal35mm(5.0, 6.4, 4.8)
        assertEquals(27.04, eq35, 0.01)
    }

    @Test(expected = IllegalArgumentException::class)
    fun portraitFovRejectsInvalidOrientation() {
        CameraGeometry.portraitFov(65.24, 51.28, 45)
    }

    @Test
    fun chooseStillSizeAndPreviewSizeAndPortraitContent() {
        val stillSizes = listOf(
            PixelSize(4000, 3000),
            PixelSize(4032, 3024),
            PixelSize(8000, 6000),
            PixelSize(4000, 2250),
            PixelSize(1920, 1080),
            PixelSize(4608, 3456)
        )
        assertEquals(
            PixelSize(4032, 3024),
            CameraGeometry.chooseStillSize(stillSizes, 4.0 / 3.0)
        )

        val previewSizes = listOf(
            PixelSize(1920, 1440),
            PixelSize(1440, 1080),
            PixelSize(1280, 960),
            PixelSize(640, 480),
            PixelSize(1920, 1080)
        )
        assertEquals(
            PixelSize(1920, 1440),
            CameraGeometry.choosePreviewSize(previewSizes, 4.0 / 3.0)
        )

        assertEquals(
            PixelSize(1080, 1440),
            CameraGeometry.previewContentSizePortrait(1440, 1080, 90)
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun chooseStillSizeRejectsEmptyList() {
        CameraGeometry.chooseStillSize(emptyList(), 4.0 / 3.0)
    }
}
