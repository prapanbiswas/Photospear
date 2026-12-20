package app.spherecam.core.math

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

class QuatTest {

    private val eps = 1e-9

    @Test
    fun toMat3MatchesContractRotationMatrixFormula() {
        val half = PI / 4.0
        val qz = Quat(cos(half), 0.0, 0.0, sin(half))
        val m = qz.toMat3()
        assertArrayEquals(
            doubleArrayOf(
                0.0, -1.0, 0.0,
                1.0, 0.0, 0.0,
                0.0, 0.0, 1.0
            ),
            m.toRowMajorDoubleArray(),
            eps
        )
        assertTrue(m.isRotation())

        // General 60 deg rotation around normalized (1, 1, 0) compared to Rodrigues formula.
        val invSqrt2 = 1.0 / sqrt(2.0)
        val angleRad = PI / 3.0
        val q = Quat.fromAxisAngle(Vec3(1.0, 1.0, 0.0), angleRad)
        val rot = q.toMat3()

        val kx = invSqrt2
        val ky = invSqrt2
        val sinA = sin(angleRad)
        val oneMinusCos = 1.0 - cos(angleRad)
        val expected = doubleArrayOf(
            1.0 - oneMinusCos * ky * ky, oneMinusCos * kx * ky, sinA * ky,
            oneMinusCos * kx * ky, 1.0 - oneMinusCos * kx * kx, -sinA * kx,
            -sinA * ky, sinA * kx, 1.0 - oneMinusCos * (kx * kx + ky * ky)
        )
        assertArrayEquals(expected, rot.toRowMajorDoubleArray(), eps)
    }

    @Test
    fun fromMat3RoundTripsAcrossAllBranchesAnd500RandomQuaternions() {
        val edgeSamples = listOf(
            Quat(1.0, 0.0, 0.0, 0.0),
            Quat(0.0, 1.0, 0.0, 0.0),
            Quat(0.0, 0.0, 1.0, 0.0),
            Quat(0.0, 0.0, 0.0, 1.0),
            Quat(0.5, 0.5, -0.5, 0.5)
        )
        edgeSamples.forEach { q ->
            val roundTrip = Quat.fromMat3(q.toMat3())
            assertEquals(1.0, abs(q.normalized().dot(roundTrip)), eps)
            assertArrayEquals(q.toMat3().toRowMajorDoubleArray(), roundTrip.toMat3().toRowMajorDoubleArray(), eps)
        }

        val rng = Random(42L)
        repeat(500) {
            val q = Quat(
                w = rng.nextDouble(-1.0, 1.0),
                x = rng.nextDouble(-1.0, 1.0),
                y = rng.nextDouble(-1.0, 1.0),
                z = rng.nextDouble(-1.0, 1.0)
            ).normalized()
            val roundTrip = Quat.fromMat3(q.toMat3())
            assertEquals(1.0, abs(q.dot(roundTrip)), 1e-8)
            assertEquals(0.0, q.angleTo(roundTrip), 1e-8)
        }
    }

    @Test
    fun rotateTimesConjugateAndAngleToAreConsistent() {
        val qx = Quat.fromAxisAngle(Vec3.UNIT_X, PI / 2.0)
        val qz = Quat.fromAxisAngle(Vec3.UNIT_Z, PI / 2.0)
        val v = Vec3(1.0, 0.0, 0.0)

        val rotatedByProduct = (qz * qx).rotate(v)
        val rotatedSequentially = qz.rotate(qx.rotate(v))
        assertEquals(rotatedSequentially.x, rotatedByProduct.x, eps)
        assertEquals(rotatedSequentially.y, rotatedByProduct.y, eps)
        assertEquals(rotatedSequentially.z, rotatedByProduct.z, eps)

        // q and -q represent the identical orientation with angleTo = 0.
        val negQx = Quat(-qx.w, -qx.x, -qx.y, -qx.z)
        assertEquals(0.0, qx.angleTo(negQx), eps)
        assertEquals(PI / 2.0, Quat.IDENTITY.angleTo(qx), eps)
        assertEquals(0.0, Quat.IDENTITY.angleTo(qx * qx.conjugate()), eps)
    }

    @Test
    fun slerpHitsEndpointsAndShortestArc() {
        val a = Quat.IDENTITY
        val b = Quat.fromAxisAngle(Vec3.UNIT_Y, PI / 2.0)

        assertArrayEquals(a.toMat3().toRowMajorDoubleArray(), a.slerp(b, 0.0).toMat3().toRowMajorDoubleArray(), eps)
        assertArrayEquals(b.toMat3().toRowMajorDoubleArray(), a.slerp(b, 1.0).toMat3().toRowMajorDoubleArray(), eps)

        val negB = Quat(-b.w, -b.x, -b.y, -b.z)
        assertEquals(0.0, a.slerp(b, 0.5).angleTo(a.slerp(negB, 0.5)), eps)

        // Tiny-angle fallback uses nlerp smoothly without NaN.
        val nearA = Quat.fromAxisAngle(Vec3.UNIT_Z, 1e-5)
        val mid = a.slerp(nearA, 0.5)
        assertEquals(5e-6, a.angleTo(mid), 1e-8)
    }
}
