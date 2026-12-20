package app.spherecam.core.capture

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.PI

class BlurBudgetTest {

    private val radToDeg = 180.0 / PI

    @Test
    fun blurBudgetMatchesExpectedReferenceValuesAndClamps() {
        val fx = 3080.0

        // t = 1/100 s -> 1.5 / (0.01 * 3080) rad/s ≈ 2.7904 deg/s.
        val hundredth = BlurBudget.maxAngularSpeedRadPerSec(exposureTimeNs = 10_000_000L, fxPx = fx)
        assertEquals(2.79, hundredth * radToDeg, 0.01)

        // t = 1/1000 s -> 27.9 deg/s raw -> capped at 12.0 deg/s.
        val thousandth = BlurBudget.maxAngularSpeedRadPerSec(exposureTimeNs = 1_000_000L, fxPx = fx)
        assertEquals(12.0, thousandth * radToDeg, 1e-6)

        // t = 1/10 s -> 0.279 deg/s raw -> floored at 1.0 deg/s.
        val tenth = BlurBudget.maxAngularSpeedRadPerSec(exposureTimeNs = 100_000_000L, fxPx = fx)
        assertEquals(1.0, tenth * radToDeg, 1e-6)

        // Unknown exposure (<= 0) -> default 6.0 deg/s.
        val unknown = BlurBudget.maxAngularSpeedRadPerSec(exposureTimeNs = 0L, fxPx = fx)
        assertEquals(6.0, unknown * radToDeg, 1e-6)
        val negative = BlurBudget.maxAngularSpeedRadPerSec(exposureTimeNs = -1L, fxPx = fx)
        assertEquals(6.0, negative * radToDeg, 1e-6)
    }
}
