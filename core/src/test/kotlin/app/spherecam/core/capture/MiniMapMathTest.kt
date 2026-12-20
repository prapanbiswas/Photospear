package app.spherecam.core.capture

import org.junit.Assert.assertEquals
import org.junit.Test

class MiniMapMathTest {

    private val eps = 1e-4f

    @Test
    fun cardinalAndPoleCoordinatesMapCorrectly() {
        val w = 120f
        val h = 60f

        // Yaw 0, horizon -> left edge, vertical center.
        val origin = MiniMapMath.miniMapPoint(0.0, 0.0, w, h)
        assertEquals(0f, origin.x, eps)
        assertEquals(30f, origin.y, eps)

        // Zenith (+90) -> top edge; nadir (-90) -> bottom edge.
        val zenith = MiniMapMath.miniMapPoint(90.0, 90.0, w, h)
        assertEquals(30f, zenith.x, eps)
        assertEquals(0f, zenith.y, eps)

        val nadir = MiniMapMath.miniMapPoint(180.0, -90.0, w, h)
        assertEquals(60f, nadir.x, eps)
        assertEquals(60f, nadir.y, eps)
    }

    @Test
    fun negativeAndGreaterThan360YawsWrapInto0ToWidthRange() {
        val w = 360f
        val h = 180f

        // -90 mod 360 == 270
        val negYaw = MiniMapMath.miniMapPoint(-90.0, 45.0, w, h)
        assertEquals(270f, negYaw.x, eps)
        assertEquals(45f, negYaw.y, eps)

        // 450 mod 360 == 90
        val overYaw = MiniMapMath.miniMapPoint(450.0, -45.0, w, h)
        assertEquals(90f, overYaw.x, eps)
        assertEquals(135f, overYaw.y, eps)

        // 360 wraps cleanly to 0
        val exact360 = MiniMapMath.miniMapPoint(360.0, 0.0, w, h)
        assertEquals(0f, exact360.x, eps)
    }
}
