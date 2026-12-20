package app.spherecam.core.camera

import org.junit.Assert.assertEquals
import org.junit.Test

class CoverFitTest {

    private val eps = 1e-3f

    @Test
    fun coverFitComputesExactScaledDimensionsAndCenteredOffsets() {
        val tallPhone = CoverFitMath.coverFit(
            viewW = 1080f,
            viewH = 2400f,
            contentW = 1080f,
            contentH = 1440f
        )
        assertEquals(1800f, tallPhone.width, eps)
        assertEquals(2400f, tallPhone.height, eps)
        assertEquals(-360f, tallPhone.offsetX, eps)
        assertEquals(0f, tallPhone.offsetY, eps)

        val boxThreeFour = CoverFitMath.coverFit(
            viewW = 1080f,
            viewH = 1800f,
            contentW = 1080f,
            contentH = 1440f
        )
        assertEquals(1350f, boxThreeFour.width, eps)
        assertEquals(1800f, boxThreeFour.height, eps)
        assertEquals(-135f, boxThreeFour.offsetX, eps)
        assertEquals(0f, boxThreeFour.offsetY, eps)
    }
}
