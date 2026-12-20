package app.spherecam.core.viewer

import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

// Viewer angle and FOV boundaries from CONTRACT.
const val VIEWER_DEFAULT_YAW_DEG = 0f
const val VIEWER_DEFAULT_PITCH_DEG = 0f
const val VIEWER_DEFAULT_ROLL_DEG = 0f
const val VIEWER_DEFAULT_FOV_Y_DEG = 80f
const val VIEWER_ZOOMED_FOV_Y_DEG = 45f
const val VIEWER_MIN_FOV_Y_DEG = 30f
const val VIEWER_MAX_FOV_Y_DEG = 110f
const val VIEWER_MIN_PITCH_DEG = -89.9f
const val VIEWER_MAX_PITCH_DEG = 89.9f

// Projection FOV limits from CONTRACT Projections.
const val LITTLE_PLANET_DEFAULT_FOV_Y_DEG = 240f
const val LITTLE_PLANET_ZOOMED_FOV_Y_DEG = 200f
const val LITTLE_PLANET_MIN_FOV_Y_DEG = 180f
const val LITTLE_PLANET_MAX_FOV_Y_DEG = 300f

const val FISHEYE_DEFAULT_FOV_Y_DEG = 160f
const val FISHEYE_ZOOMED_FOV_Y_DEG = 115f
const val FISHEYE_MIN_FOV_Y_DEG = 90f
const val FISHEYE_MAX_FOV_Y_DEG = 200f

// Android Surface.ROTATION_* integer constants mirrored cleanly in pure Kotlin.
const val DISPLAY_ROTATION_0 = 0
const val DISPLAY_ROTATION_90 = 1
const val DISPLAY_ROTATION_180 = 2
const val DISPLAY_ROTATION_270 = 3

private const val FULL_CIRCLE_DEG = 360f
private const val HALF_CIRCLE_DEG = 180f
private const val DEG_TO_RAD = (PI / 180.0).toFloat()
private const val RAD_TO_DEG = (180.0 / PI).toFloat()
private const val TWO_PI_F = (2.0 * PI).toFloat()
private const val PI_F = PI.toFloat()
private const val UV_CENTER = 0.5f
private const val UNIT_EPSILON = 1e-6f
private const val MATRIX_SIZE = 9

enum class ProjectionMode(val uniformId: Int) {
    NORMAL(0),
    LITTLE_PLANET(1),
    FISHEYE(2)
}

data class ViewState(
    val yawDeg: Float = VIEWER_DEFAULT_YAW_DEG,
    val pitchDeg: Float = VIEWER_DEFAULT_PITCH_DEG,
    val rollDeg: Float = VIEWER_DEFAULT_ROLL_DEG,
    val fovYDeg: Float = VIEWER_DEFAULT_FOV_Y_DEG,
    val projection: ProjectionMode = ProjectionMode.NORMAL
)

object ViewerMath {

    fun degPerPixel(fovYDeg: Float, viewHeightPx: Int): Float {
        if (viewHeightPx <= 0) return 0f
        return fovYDeg / viewHeightPx.toFloat()
    }

    fun clampPitch(pitchDeg: Float): Float {
        return pitchDeg.coerceIn(VIEWER_MIN_PITCH_DEG, VIEWER_MAX_PITCH_DEG)
    }

    fun clampFov(
        fovYDeg: Float,
        projection: ProjectionMode = ProjectionMode.NORMAL
    ): Float {
        return when (projection) {
            ProjectionMode.NORMAL -> fovYDeg.coerceIn(VIEWER_MIN_FOV_Y_DEG, VIEWER_MAX_FOV_Y_DEG)
            ProjectionMode.LITTLE_PLANET ->
                fovYDeg.coerceIn(LITTLE_PLANET_MIN_FOV_Y_DEG, LITTLE_PLANET_MAX_FOV_Y_DEG)
            ProjectionMode.FISHEYE ->
                fovYDeg.coerceIn(FISHEYE_MIN_FOV_Y_DEG, FISHEYE_MAX_FOV_Y_DEG)
        }
    }

    fun defaultFovFor(projection: ProjectionMode): Float {
        return when (projection) {
            ProjectionMode.NORMAL -> VIEWER_DEFAULT_FOV_Y_DEG
            ProjectionMode.LITTLE_PLANET -> LITTLE_PLANET_DEFAULT_FOV_Y_DEG
            ProjectionMode.FISHEYE -> FISHEYE_DEFAULT_FOV_Y_DEG
        }
    }

    fun doubleTapTargetFov(currentFovYDeg: Float, projection: ProjectionMode): Float {
        return when (projection) {
            ProjectionMode.NORMAL ->
                if (currentFovYDeg > (VIEWER_DEFAULT_FOV_Y_DEG + VIEWER_ZOOMED_FOV_Y_DEG) * 0.5f) {
                    VIEWER_ZOOMED_FOV_Y_DEG
                } else {
                    VIEWER_DEFAULT_FOV_Y_DEG
                }
            ProjectionMode.LITTLE_PLANET ->
                if (currentFovYDeg > (LITTLE_PLANET_DEFAULT_FOV_Y_DEG + LITTLE_PLANET_ZOOMED_FOV_Y_DEG) * 0.5f) {
                    LITTLE_PLANET_ZOOMED_FOV_Y_DEG
                } else {
                    LITTLE_PLANET_DEFAULT_FOV_Y_DEG
                }
            ProjectionMode.FISHEYE ->
                if (currentFovYDeg > (FISHEYE_DEFAULT_FOV_Y_DEG + FISHEYE_ZOOMED_FOV_Y_DEG) * 0.5f) {
                    FISHEYE_ZOOMED_FOV_Y_DEG
                } else {
                    FISHEYE_DEFAULT_FOV_Y_DEG
                }
        }
    }

    fun normalizeYaw(yawDeg: Float): Float {
        var wrapped = (yawDeg + HALF_CIRCLE_DEG) % FULL_CIRCLE_DEG
        if (wrapped < 0f) wrapped += FULL_CIRCLE_DEG
        val result = wrapped - HALF_CIRCLE_DEG
        return if (result == -0f) 0f else result
    }

    fun applyDrag(
        state: ViewState,
        dxPx: Float,
        dyPx: Float,
        viewHeightPx: Int
    ): ViewState {
        val dpp = degPerPixel(state.fovYDeg, viewHeightPx)
        if (dpp == 0f) return state
        val newYaw = normalizeYaw(state.yawDeg - dxPx * dpp)
        val newPitch = clampPitch(state.pitchDeg + dyPx * dpp)
        return state.copy(yawDeg = newYaw, pitchDeg = newPitch)
    }

    fun applyPinch(state: ViewState, scaleFactor: Float): ViewState {
        if (!scaleFactor.isFinite() || scaleFactor <= 0f) return state
        return state.copy(fovYDeg = clampFov(state.fovYDeg / scaleFactor, state.projection))
    }

    /**
     * Returns a 3x3 column-major matrix `mat3(right, up, forward)` mapping
     * camera-space rays into the viewer world (y up, x right, z forward).
     */
    fun viewMatrix(state: ViewState): FloatArray {
        val yaw = state.yawDeg * DEG_TO_RAD
        val pitch = state.pitchDeg * DEG_TO_RAD
        val roll = state.rollDeg * DEG_TO_RAD

        val sinYaw = sin(yaw)
        val cosYaw = cos(yaw)
        val sinPitch = sin(pitch)
        val cosPitch = cos(pitch)

        val fx = sinYaw * cosPitch
        val fy = sinPitch
        val fz = cosYaw * cosPitch

        val r0x = cosYaw
        val r0y = 0f
        val r0z = -sinYaw

        val u0x = -sinYaw * sinPitch
        val u0y = cosPitch
        val u0z = -cosYaw * sinPitch

        val cosRoll = cos(roll)
        val sinRoll = sin(roll)

        val rx = r0x * cosRoll + u0x * sinRoll
        val ry = r0y * cosRoll + u0y * sinRoll
        val rz = r0z * cosRoll + u0z * sinRoll

        val ux = -r0x * sinRoll + u0x * cosRoll
        val uy = -r0y * sinRoll + u0y * cosRoll
        val uz = -r0z * sinRoll + u0z * cosRoll

        return floatArrayOf(
            rx, ry, rz,
            ux, uy, uz,
            fx, fy, fz
        )
    }

    /**
     * Computes column-major `uView` from IMU rotation matrix [rWorldFromDevice] (row-major 3x3),
     * Android [displayRotation] (`0..3`), and viewer yaw offset [yawOffsetDeg].
     */
    fun gyroViewMatrix(
        rWorldFromDevice: FloatArray,
        displayRotation: Int,
        yawOffsetDeg: Float
    ): FloatArray {
        require(rWorldFromDevice.size >= MATRIX_SIZE) { "Expected 3x3 matrix of >= 9 elements" }

        val rightDx: Float
        val rightDy: Float
        val upDx: Float
        val upDy: Float
        when (displayRotation) {
            DISPLAY_ROTATION_90 -> {
                rightDx = 0f; rightDy = -1f
                upDx = 1f; upDy = 0f
            }
            DISPLAY_ROTATION_180 -> {
                rightDx = -1f; rightDy = 0f
                upDx = 0f; upDy = -1f
            }
            DISPLAY_ROTATION_270 -> {
                rightDx = 0f; rightDy = 1f
                upDx = -1f; upDy = 0f
            }
            else -> {
                rightDx = 1f; rightDy = 0f
                upDx = 0f; upDy = 1f
            }
        }

        val yawRad = yawOffsetDeg * DEG_TO_RAD
        val cosY = cos(yawRad)
        val sinY = sin(yawRad)

        fun transformBasis(dx: Float, dy: Float, dz: Float): Triple<Float, Float, Float> {
            // Rotate device vector by R (row-major).
            val wx = rWorldFromDevice[0] * dx + rWorldFromDevice[1] * dy + rWorldFromDevice[2] * dz
            val wy = rWorldFromDevice[3] * dx + rWorldFromDevice[4] * dy + rWorldFromDevice[5] * dz
            val wz = rWorldFromDevice[6] * dx + rWorldFromDevice[7] * dy + rWorldFromDevice[8] * dz

            // Reflect IMU world (Z up) -> viewer world (Y up): S(x, y, z) = (x, z, y).
            val sx = wx
            val sy = wz
            val sz = wy

            // Rotate about viewer +y by yawOffsetDeg.
            val vx = sx * cosY + sz * sinY
            val vy = sy
            val vz = -sx * sinY + sz * cosY
            return Triple(vx, vy, vz)
        }

        val (rx, ry, rz) = transformBasis(rightDx, rightDy, 0f)
        val (ux, uy, uz) = transformBasis(upDx, upDy, 0f)
        val (fx, fy, fz) = transformBasis(0f, 0f, -1f)

        return floatArrayOf(
            rx, ry, rz,
            ux, uy, uz,
            fx, fy, fz
        )
    }

    /**
     * Computes `yawOffset = currentViewYaw - atan2(f.x, f.z)` of the un-offset gyro matrix.
     */
    fun computeRecenterYawOffsetDeg(
        currentViewYawDeg: Float,
        rWorldFromDevice: FloatArray,
        displayRotation: Int
    ): Float {
        val baseMatrix = gyroViewMatrix(rWorldFromDevice, displayRotation, yawOffsetDeg = 0f)
        val gyroYawDeg = atan2(baseMatrix[6], baseMatrix[8]) * RAD_TO_DEG
        return normalizeYaw(currentViewYawDeg - gyroYawDeg)
    }

    /**
     * Extracts `(yawDeg, pitchDeg)` from the `forward` column of a column-major `uView` matrix.
     */
    fun extractYawPitchFromViewMatrix(viewMatrix: FloatArray): Pair<Float, Float> {
        require(viewMatrix.size >= MATRIX_SIZE) { "Expected 3x3 matrix of >= 9 elements" }
        val fx = viewMatrix[6]
        val fy = viewMatrix[7].coerceIn(-1f, 1f)
        val fz = viewMatrix[8]
        val yawDeg = normalizeYaw(atan2(fx, fz) * RAD_TO_DEG)
        val pitchDeg = clampPitch(asin(fy) * RAD_TO_DEG)
        return yawDeg to pitchDeg
    }

    /**
     * Maps a 3D world direction `(x, y, z)` to equirectangular `(u, v)` in `[0, 1]`.
     */
    fun directionToUv(x: Float, y: Float, z: Float): Pair<Float, Float> {
        val len = sqrt(x * x + y * y + z * z)
        if (len <= UNIT_EPSILON) return UV_CENTER to UV_CENTER
        val nx = x / len
        val ny = (y / len).coerceIn(-1f, 1f)
        val nz = z / len

        val u = atan2(nx, nz) / TWO_PI_F + UV_CENTER
        val v = UV_CENTER - asin(ny) / PI_F
        return u to v
    }

    /**
     * Inverse of [directionToUv]: maps equirectangular `(u, v)` to unit `(x, y, z)`.
     */
    fun uvToDirection(u: Float, v: Float): Triple<Float, Float, Float> {
        val phi = (u - UV_CENTER) * TWO_PI_F
        val theta = (UV_CENTER - v) * PI_F
        val cosTheta = cos(theta)
        val x = cosTheta * sin(phi)
        val y = sin(theta)
        val z = cosTheta * cos(phi)
        return Triple(x, y, z)
    }
}
