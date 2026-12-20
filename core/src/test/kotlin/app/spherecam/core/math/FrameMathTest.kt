package app.spherecam.core.math

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameMathTest {

    private val eps = 1e-9

    @Test
    fun rDeviceFromCamera90MatchesContractFormula() {
        val r90 = FrameMath.rDeviceFromCamera(90)
        assertArrayEquals(
            doubleArrayOf(
                0.0, -1.0, 0.0,
                -1.0, 0.0, 0.0,
                0.0, 0.0, -1.0
            ),
            r90.toRowMajorDoubleArray(),
            eps
        )
        listOf(0, 90, 180, 270).forEach { theta ->
            assertTrue("R_D_from_C($theta) must be a proper rotation", FrameMath.rDeviceFromCamera(theta).isRotation())
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidSensorOrientationThrows() {
        FrameMath.rDeviceFromCamera(45)
    }

    @Test
    fun contractFixturesUprightNorthAndYawEastMatchExactly() {
        // Fixture: phone upright, back camera facing north (+Y_W).
        val rUprightNorth = Mat3(
            1.0, 0.0, 0.0,
            0.0, 0.0, -1.0,
            0.0, 1.0, 0.0
        )
        val qUprightNorth = Quat.fromMat3(rUprightNorth)

        // Camera forward in W = (0, 1, 0) regardless of sensor orientation.
        val forwardW = FrameMath.cameraForwardWorld(qUprightNorth)
        assertVecEquals(Vec3(0.0, 1.0, 0.0), forwardW)

        // In CV world V: optical axis (+z_C) maps to (0, 0, 1) (canvas centre on the horizon).
        val cvRot = FrameMath.cvCameraRotation(qUprightNorth, sensorOrientationDeg = 90)
        assertTrue(cvRot.isRotation())
        val forwardV = cvRot * Vec3.UNIT_Z
        assertVecEquals(Vec3(0.0, 0.0, 1.0), forwardV)

        // Yaw +90° (turn right / east): clockwise in horizontal plane around Z_W = rotZ(-90°).
        val rTurnEast = Mat3.rotZ(-90.0) * rUprightNorth
        val qTurnEast = Quat.fromMat3(rTurnEast)
        val eastForwardW = FrameMath.cameraForwardWorld(qTurnEast)
        assertVecEquals(Vec3(1.0, 0.0, 0.0), eastForwardW)

        val eastForwardV = FrameMath.cvCameraRotation(qTurnEast, 90) * Vec3.UNIT_Z
        assertVecEquals(Vec3(1.0, 0.0, 0.0), eastForwardV)
    }

    private fun assertVecEquals(expected: Vec3, actual: Vec3) {
        assertEquals(expected.x, actual.x, eps)
        assertEquals(expected.y, actual.y, eps)
        assertEquals(expected.z, actual.z, eps)
    }
}
