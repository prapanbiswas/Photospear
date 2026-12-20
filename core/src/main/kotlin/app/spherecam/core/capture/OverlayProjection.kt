package app.spherecam.core.capture

import app.spherecam.core.math.Vec3
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.tan

// Degrees-to-radians conversion factor (pi / 180).
private const val DEG_TO_RAD = PI / 180.0

// Radians-to-degrees conversion factor (180 / pi).
private const val RAD_TO_DEG = 180.0 / PI

// Minimum `-dDev.z` depth component considered strictly in front of the camera plane.
private const val FRONT_Z_EPSILON = 1e-9

// Tiny planar norm guard for edge ray-box intersection and straight-behind detection.
private const val PLANE_NORM_EPSILON = 1e-12

// Half-scale factor for preview center and half-angle tangent computation.
private const val HALF = 0.5

// Downward screen arrow rotation (in degrees from +X screen right) when target is dead-behind.
private const val STRAIGHT_DOWN_ANGLE_DEG = 90f

/**
 * Visible tangent half-extents of the camera preview after "cover" aspect cropping.
 */
data class VisibleTangents(
    val tanH: Double,
    val tanV: Double
)

/**
 * Projected 2D location of a world direction on the portrait camera preview surface.
 */
data class ScreenPoint(
    val x: Float,
    val y: Float,
    val inFront: Boolean,
    val onScreen: Boolean
)

/**
 * Off-screen directional indicator anchored on an inset rectangle around the preview.
 *
 * @property x Screen X coordinate in pixels (`[marginPx, viewW - marginPx]`).
 * @property y Screen Y coordinate in pixels (`[marginPx, viewH - marginPx]`).
 * @property angleDeg Clockwise screen rotation in degrees (`0°` = right, `+90°` = down, `±180°` = left, `-90°` = up).
 */
data class EdgeArrow(
    val x: Float,
    val y: Float,
    val angleDeg: Float
)

/**
 * Portrait preview projection and edge-guidance math per CONTRACT `frames`.
 */
object OverlayProjection {

    fun visibleTangents(
        portraitHFovDeg: Double,
        portraitVFovDeg: Double,
        viewWidth: Float,
        viewHeight: Float
    ): VisibleTangents {
        require(viewWidth > 0f && viewHeight > 0f) {
            "Preview dimensions must be positive: ${viewWidth}x${viewHeight}"
        }
        val tH = tan(portraitHFovDeg * DEG_TO_RAD * HALF)
        val tV = tan(portraitVFovDeg * DEG_TO_RAD * HALF)
        val aS = tH / tV
        val aV = viewWidth.toDouble() / viewHeight.toDouble()
        return if (aV < aS) {
            // Viewport is narrower than sensor FOV aspect: vertical fits, sides cropped.
            VisibleTangents(tanH = tV * aV, tanV = tV)
        } else {
            // Viewport is wider than or equal to sensor FOV aspect: horizontal fits, top/bottom cropped.
            VisibleTangents(tanH = tH, tanV = tH / aV)
        }
    }

    fun project(
        dDev: Vec3,
        viewW: Float,
        viewH: Float,
        tanH: Double,
        tanV: Double
    ): ScreenPoint {
        val halfW = viewW * HALF
        val halfH = viewH * HALF
        if (dDev.z >= -FRONT_Z_EPSILON) {
            return ScreenPoint(
                x = halfW.toFloat(),
                y = halfH.toFloat(),
                inFront = false,
                onScreen = false
            )
        }
        val depth = -dDev.z
        val xs = dDev.x / depth
        val ys = dDev.y / depth
        val px = (halfW + (xs / tanH) * halfW).toFloat()
        val py = (halfH - (ys / tanV) * halfH).toFloat()
        val onScreen = px in 0f..viewW && py in 0f..viewH
        return ScreenPoint(
            x = px,
            y = py,
            inFront = true,
            onScreen = onScreen
        )
    }

    fun edgeGuidance(
        dDev: Vec3,
        viewW: Float,
        viewH: Float,
        marginPx: Float
    ): EdgeArrow {
        val cx = viewW * HALF
        val cy = viewH * HALF
        val minX = marginPx.toDouble().coerceAtMost(cx)
        val maxX = (viewW - marginPx).toDouble().coerceAtLeast(cx)
        val minY = marginPx.toDouble().coerceAtMost(cy)
        val maxY = (viewH - marginPx).toDouble().coerceAtLeast(cy)
        val halfBoxW = (maxX - minX) * HALF
        val halfBoxH = (maxY - minY) * HALF

        val planarNorm = hypot(dDev.x, dDev.y)
        if (planarNorm <= PLANE_NORM_EPSILON) {
            // Straight ahead or dead behind: contract specifies pointing straight down.
            return EdgeArrow(
                x = cx.toFloat(),
                y = maxY.toFloat(),
                angleDeg = STRAIGHT_DOWN_ANGLE_DEG
            )
        }

        // Device-plane vector (dDev.x right, dDev.y up) mapped to screen coordinates (+x right, +y down).
        val dxScreen = dDev.x
        val dyScreen = -dDev.y

        val tx = if (abs(dxScreen) > PLANE_NORM_EPSILON) halfBoxW / abs(dxScreen) else Double.POSITIVE_INFINITY
        val ty = if (abs(dyScreen) > PLANE_NORM_EPSILON) halfBoxH / abs(dyScreen) else Double.POSITIVE_INFINITY
        val t = minOf(tx, ty)

        val rawX = (cx + t * dxScreen).toFloat()
        val rawY = (cy + t * dyScreen).toFloat()
        val clampedX = rawX.coerceIn(minX.toFloat(), maxX.toFloat())
        val clampedY = rawY.coerceIn(minY.toFloat(), maxY.toFloat())
        val angleDeg = (atan2(dyScreen, dxScreen) * RAD_TO_DEG).toFloat()

        return EdgeArrow(
            x = clampedX,
            y = clampedY,
            angleDeg = if (angleDeg == -0f) 0f else angleDeg
        )
    }
}
