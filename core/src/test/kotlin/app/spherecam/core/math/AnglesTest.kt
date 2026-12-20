package app.spherecam.core.math

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnglesTest {

    private val eps = 1e-6

    // Portrait upright phone facing North (+Y_W).
    private val rUprightNorth = Mat3(
        1.0, 0.0, 0.0,
        0.0, 0.0, -1.0,
        0.0, 1.0, 0.0
    )

    @Test
    fun uprightNorthEastSouthWestProduceExpectedHeadingsAndZeroPitchRoll() {
        val north = Angles.fromQuaternion(Quat.fromMat3(rUprightNorth))
        assertFalse(north.isNearPole)
        assertEquals(0.0, north.headingDeg!!, eps)
        assertEquals(0.0, north.pitchDeg, eps)
        assertEquals(0.0, north.rollDeg, eps)

        val east = Angles.fromQuaternion(Quat.fromMat3(Mat3.rotZ(-90.0) * rUprightNorth))
        assertEquals(90.0, east.headingDeg!!, eps)
        assertEquals(0.0, east.pitchDeg, eps)
        assertEquals(0.0, east.rollDeg, eps)

        val south = Angles.fromQuaternion(Quat.fromMat3(Mat3.rotZ(180.0) * rUprightNorth))
        assertEquals(180.0, south.headingDeg!!, eps)

        val west = Angles.fromQuaternion(Quat.fromMat3(Mat3.rotZ(90.0) * rUprightNorth))
        assertEquals(270.0, west.headingDeg!!, eps)
    }

    @Test
    fun pitchUpAndRollRightFollowSignConventions() {
        val pitchedUp = Angles.fromQuaternion(Quat.fromMat3(Mat3.rotX(35.0) * rUprightNorth))
        assertFalse(pitchedUp.isNearPole)
        assertEquals(0.0, pitchedUp.headingDeg!!, eps)
        assertEquals(35.0, pitchedUp.pitchDeg, eps)
        assertEquals(0.0, pitchedUp.rollDeg, eps)

        // Tilting top of portrait phone clockwise toward right (+X_W when looking North) -> +15° roll.
        val rolledRight = Angles.fromQuaternion(Quat.fromMat3(rUprightNorth * Mat3.rotZ(-15.0)))
        assertEquals(15.0, rolledRight.rollDeg, eps)

        val rolledLeft = Angles.fromQuaternion(Quat.fromMat3(rUprightNorth * Mat3.rotZ(20.0)))
        assertEquals(-20.0, rolledLeft.rollDeg, eps)
    }

    @Test
    fun nearZenithAndNadirUsePoleFallbackHoldingPreviousHeadingAndComputingHorizontalRoll() {
        // Looking straight up (+88° pitch) while facing heading 120° and rolled +12°.
        val headingDeg = 120.0
        val rZenith = Mat3.rotZ(-headingDeg) * Mat3.rotX(88.0) * rUprightNorth * Mat3.rotZ(-12.0)
        val qZenith = Quat.fromMat3(rZenith)

        val withoutPrev = Angles.fromQuaternion(qZenith, previousHeadingDeg = null)
        assertTrue(withoutPrev.isNearPole)
        assertNull(withoutPrev.headingDeg)
        assertEquals(88.0, withoutPrev.pitchDeg, 1e-4)

        val withPrev = Angles.fromQuaternion(qZenith, previousHeadingDeg = headingDeg)
        assertTrue(withPrev.isNearPole)
        assertEquals(headingDeg, withPrev.headingDeg!!, eps)
        assertEquals(12.0, withPrev.rollDeg, 0.05)

        // Looking straight down (-88° pitch) while facing heading 45° and rolled -18°.
        val rNadir = Mat3.rotZ(-45.0) * Mat3.rotX(-88.0) * rUprightNorth * Mat3.rotZ(18.0)
        val nadirAngles = Angles.fromQuaternion(Quat.fromMat3(rNadir), previousHeadingDeg = 45.0)
        assertTrue(nadirAngles.isNearPole)
        assertEquals(45.0, nadirAngles.headingDeg!!, eps)
        assertEquals(-88.0, nadirAngles.pitchDeg, 1e-4)
        assertEquals(-18.0, nadirAngles.rollDeg, 0.05)
    }
}
