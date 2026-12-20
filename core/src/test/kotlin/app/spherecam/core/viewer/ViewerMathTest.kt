package app.spherecam.core.viewer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

class ViewerMathTest {

    private val eps = 1e-4f

    @Test
    fun viewMatrixIdentityAtOrigin() {
        val m = ViewerMath.viewMatrix(ViewState(0f, 0f, 0f, 80f))
        assertArrayEquals(
            floatArrayOf(
                1f, 0f, 0f,
                0f, 1f, 0f,
                0f, 0f, 1f
            ),
            m,
            eps
        )
    }

    @Test
    fun viewMatrixYaw90FacesPositiveX() {
        val m = ViewerMath.viewMatrix(ViewState(yawDeg = 90f, pitchDeg = 0f, rollDeg = 0f))
        assertArrayEquals(
            floatArrayOf(
                0f, 0f, -1f,
                0f, 1f, 0f,
                1f, 0f, 0f
            ),
            m,
            eps
        )
    }

    @Test
    fun viewMatrixPitch90FacesPositiveY() {
        val m = ViewerMath.viewMatrix(ViewState(yawDeg = 0f, pitchDeg = 90f, rollDeg = 0f))
        assertEquals(0f, m[6], eps)
        assertEquals(1f, m[7], eps)
        assertEquals(0f, m[8], eps)
        assertEquals(1f, m[0], eps)
    }

    @Test
    fun directionToUvMatchesContractLandmarks() {
        val (uCenter, vCenter) = ViewerMath.directionToUv(0f, 0f, 1f)
        assertEquals(0.5f, uCenter, eps)
        assertEquals(0.5f, vCenter, eps)

        val (uEast, vEast) = ViewerMath.directionToUv(1f, 0f, 0f)
        assertEquals(0.75f, uEast, eps)
        assertEquals(0.5f, vEast, eps)

        val (_, vZenith) = ViewerMath.directionToUv(0f, 1f, 0f)
        assertEquals(0f, vZenith, eps)

        val (_, vNadir) = ViewerMath.directionToUv(0f, -1f, 0f)
        assertEquals(1f, vNadir, eps)
    }

    @Test
    fun dragPinchClampAndNormalizeEdgeCases() {
        assertEquals(-180f, ViewerMath.normalizeYaw(180f), eps)
        assertEquals(-180f, ViewerMath.normalizeYaw(-180f), eps)
        assertEquals(-179f, ViewerMath.normalizeYaw(181f), eps)
        assertEquals(179f, ViewerMath.normalizeYaw(-181f), eps)
        assertEquals(0f, ViewerMath.normalizeYaw(360f), eps)

        assertEquals(89.9f, ViewerMath.clampPitch(120f), eps)
        assertEquals(-89.9f, ViewerMath.clampPitch(-95f), eps)

        assertEquals(30f, ViewerMath.clampFov(10f), eps)
        assertEquals(110f, ViewerMath.clampFov(150f), eps)
        assertEquals(180f, ViewerMath.clampFov(120f, ProjectionMode.LITTLE_PLANET), eps)
        assertEquals(300f, ViewerMath.clampFov(360f, ProjectionMode.LITTLE_PLANET), eps)
        assertEquals(90f, ViewerMath.clampFov(40f, ProjectionMode.FISHEYE), eps)
        assertEquals(200f, ViewerMath.clampFov(260f, ProjectionMode.FISHEYE), eps)

        val initial = ViewState(yawDeg = 0f, pitchDeg = 0f, fovYDeg = 80f)
        val dragged = ViewerMath.applyDrag(initial, dxPx = -100f, dyPx = 100f, viewHeightPx = 800)
        assertEquals(10f, dragged.yawDeg, eps)
        assertEquals(10f, dragged.pitchDeg, eps)

        assertEquals(initial, ViewerMath.applyDrag(initial, dxPx = 50f, dyPx = 50f, viewHeightPx = 0))

        assertEquals(40f, ViewerMath.applyPinch(initial, 2f).fovYDeg, eps)
        assertEquals(30f, ViewerMath.applyPinch(initial, 5f).fovYDeg, eps)
        assertEquals(110f, ViewerMath.applyPinch(initial, 0.5f).fovYDeg, eps)
        assertEquals(initial, ViewerMath.applyPinch(initial, 0f))
    }

    @Test
    fun gyroViewMatrixMatchesContractFixtures() {
        // Upright phone facing +Y_IMU: R = [[1,0,0],[0,0,-1],[0,1,0]].
        val rUpright = floatArrayOf(
            1f, 0f, 0f,
            0f, 0f, -1f,
            0f, 1f, 0f
        )

        // Fixture 1: upright => identity.
        val mIdentity = ViewerMath.gyroViewMatrix(rUpright, DISPLAY_ROTATION_0, 0f)
        assertArrayEquals(
            floatArrayOf(
                1f, 0f, 0f,
                0f, 1f, 0f,
                0f, 0f, 1f
            ),
            mIdentity,
            eps
        )

        // Fixture 2: turning right 90 deg about world Z => Rz(-90) * R => forward (1, 0, 0).
        val rzMinus90 = floatArrayOf(
            0f, 1f, 0f,
            -1f, 0f, 0f,
            0f, 0f, 1f
        )
        val rTurnRight90 = mulMat3(rzMinus90, rUpright)
        val mTurnRight = ViewerMath.gyroViewMatrix(rTurnRight90, DISPLAY_ROTATION_0, 0f)
        assertEquals(1f, mTurnRight[6], eps)
        assertEquals(0f, mTurnRight[7], eps)
        assertEquals(0f, mTurnRight[8], eps)

        // Fixture 3: tilting top away by 30 deg => Rx(+30) * R => forward (0, sin 30, cos 30).
        val rad30 = (30.0 * PI / 180.0).toFloat()
        val rx30 = floatArrayOf(
            1f, 0f, 0f,
            0f, cos(rad30), -sin(rad30),
            0f, sin(rad30), cos(rad30)
        )
        val rTilted30 = mulMat3(rx30, rUpright)
        val mTilted = ViewerMath.gyroViewMatrix(rTilted30, DISPLAY_ROTATION_0, 0f)
        assertEquals(0f, mTilted[6], eps)
        assertEquals(sin(rad30), mTilted[7], eps)
        assertEquals(cos(rad30), mTilted[8], eps)

        // Recenter check: aligning gyro facing +X (90 deg) to desired yaw -45 deg.
        val offset = ViewerMath.computeRecenterYawOffsetDeg(-45f, rTurnRight90, DISPLAY_ROTATION_0)
        assertEquals(-135f, offset, eps)
        val recentered = ViewerMath.gyroViewMatrix(rTurnRight90, DISPLAY_ROTATION_0, offset)
        val (yawAfter, pitchAfter) = ViewerMath.extractYawPitchFromViewMatrix(recentered)
        assertEquals(-45f, yawAfter, eps)
        assertEquals(0f, pitchAfter, eps)
    }

    @Test
    fun gyroDisplayRotationsKeepHorizonLevel() {
        val rUpright = floatArrayOf(
            1f, 0f, 0f,
            0f, 0f, -1f,
            0f, 1f, 0f
        )
        val cases = listOf(
            DISPLAY_ROTATION_0 to floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f),
            DISPLAY_ROTATION_90 to floatArrayOf(0f, -1f, 0f, 1f, 0f, 0f, 0f, 0f, 1f),
            DISPLAY_ROTATION_180 to floatArrayOf(-1f, 0f, 0f, 0f, -1f, 0f, 0f, 0f, 1f),
            DISPLAY_ROTATION_270 to floatArrayOf(0f, 1f, 0f, -1f, 0f, 0f, 0f, 0f, 1f)
        )
        cases.forEach { (rotation, devRot) ->
            val r = mulMat3(rUpright, devRot)
            val m = ViewerMath.gyroViewMatrix(r, rotation, 0f)
            // right.y == 0 (horizon level) and forward = (0, 0, 1).
            assertEquals(0f, m[1], eps)
            assertEquals(1f, m[4], eps)
            assertEquals(1f, m[8], eps)
        }
    }

    @Test
    fun uvToDirectionRoundTrips200RandomUnitVectors() {
        val rng = Random(42)
        repeat(200) {
            var x: Float
            var y: Float
            var z: Float
            do {
                x = rng.nextFloat() * 2f - 1f
                y = rng.nextFloat() * 2f - 1f
                z = rng.nextFloat() * 2f - 1f
            } while (x * x + y * y + z * z < 1e-4f || abs(y) > 0.999f)

            val len = sqrt(x * x + y * y + z * z)
            val ux = x / len
            val uy = y / len
            val uz = z / len

            val (u, v) = ViewerMath.directionToUv(ux, uy, uz)
            val (rx, ry, rz) = ViewerMath.uvToDirection(u, v)

            assertEquals(ux, rx, 1e-3f)
            assertEquals(uy, ry, 1e-3f)
            assertEquals(uz, rz, 1e-3f)
        }
    }

    private fun mulMat3(a: FloatArray, b: FloatArray): FloatArray {
        val out = FloatArray(9)
        for (row in 0..2) {
            for (col in 0..2) {
                out[row * 3 + col] =
                    a[row * 3] * b[col] +
                    a[row * 3 + 1] * b[3 + col] +
                    a[row * 3 + 2] * b[6 + col]
            }
        }
        return out
    }
}
