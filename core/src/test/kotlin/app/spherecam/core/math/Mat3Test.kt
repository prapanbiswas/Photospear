package app.spherecam.core.math

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Mat3Test {

    private val eps = 1e-9

    @Test
    fun elementaryRotationsAreRightHandedAndProper() {
        val rx = Mat3.rotX(90.0)
        val ry = Mat3.rotY(90.0)
        val rz = Mat3.rotZ(90.0)

        assertTrue(Mat3.IDENTITY.isRotation())
        assertTrue(rx.isRotation())
        assertTrue(ry.isRotation())
        assertTrue(rz.isRotation())

        assertVecEquals(Vec3(0.0, 0.0, 1.0), rx * Vec3.UNIT_Y)
        assertVecEquals(Vec3(1.0, 0.0, 0.0), ry * Vec3.UNIT_Z)
        assertVecEquals(Vec3(0.0, 1.0, 0.0), rz * Vec3.UNIT_X)

        val composed = rz * ry * rx
        assertTrue(composed.isRotation())
        assertEquals(1.0, composed.det(), eps)
    }

    @Test
    fun transposeEqualsInverseAndDetRejectsReflections() {
        val rot = Mat3.rotZ(37.0) * Mat3.rotX(-22.0)
        val shouldBeIdentity = rot * rot.transpose()
        assertVecEquals(Vec3.UNIT_X, shouldBeIdentity * Vec3.UNIT_X)
        assertVecEquals(Vec3.UNIT_Y, shouldBeIdentity * Vec3.UNIT_Y)
        assertVecEquals(Vec3.UNIT_Z, shouldBeIdentity * Vec3.UNIT_Z)

        val reflection = Mat3(
            -1.0, 0.0, 0.0,
            0.0, 1.0, 0.0,
            0.0, 0.0, 1.0
        )
        assertEquals(-1.0, reflection.det(), eps)
        assertFalse(reflection.isRotation())
    }

    private fun assertVecEquals(expected: Vec3, actual: Vec3) {
        assertEquals(expected.x, actual.x, eps)
        assertEquals(expected.y, actual.y, eps)
        assertEquals(expected.z, actual.z, eps)
    }
}
