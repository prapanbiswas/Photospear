package app.spherecam.core.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CameraSelectionTest {

    @Test
    fun selectsClosestTo26MmEq35BackBackwardCompatibleAbove5Mp() {
        val main = CameraCandidate(
            id = "0",
            facingBack = true,
            backwardCompatible = true,
            focalLengthsMm = doubleArrayOf(5.0),
            physW = 6.4,
            physH = 4.8,
            pixelW = 4000,
            pixelH = 3000
        )
        val ultrawide = CameraCandidate(
            id = "2",
            facingBack = true,
            backwardCompatible = true,
            focalLengthsMm = doubleArrayOf(2.2),
            physW = 4.8,
            physH = 3.6,
            pixelW = 4000,
            pixelH = 3000
        )
        val tele = CameraCandidate(
            id = "3",
            facingBack = true,
            backwardCompatible = true,
            focalLengthsMm = doubleArrayOf(9.0),
            physW = 5.6,
            physH = 4.2,
            pixelW = 4000,
            pixelH = 3000
        )
        val front = CameraCandidate(
            id = "1",
            facingBack = false,
            backwardCompatible = true,
            focalLengthsMm = doubleArrayOf(4.8),
            physW = 6.4,
            physH = 4.8,
            pixelW = 4000,
            pixelH = 3000
        )
        val depth = CameraCandidate(
            id = "4",
            facingBack = true,
            backwardCompatible = false,
            focalLengthsMm = doubleArrayOf(4.8),
            physW = 6.4,
            physH = 4.8,
            pixelW = 4000,
            pixelH = 3000
        )

        val chosen = CameraSelection.selectMainBackCamera(listOf(ultrawide, tele, front, depth, main))
        assertEquals("0", chosen?.id)
        assertNull(CameraSelection.selectMainBackCamera(emptyList()))
        assertNull(CameraSelection.selectMainBackCamera(listOf(front, depth)))
    }
}
