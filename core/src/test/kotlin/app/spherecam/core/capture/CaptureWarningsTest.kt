package app.spherecam.core.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureWarningsTest {

    @Test
    fun allClearReturnsEmptyList() {
        val warnings = CaptureWarnings.evaluate(
            batteryPercent = 80,
            isCharging = false,
            thermalStatus = 0,
            exposureTimeNs = 10_000_000L
        )
        assertTrue(warnings.isEmpty())
    }

    @Test
    fun lowBatteryTriggeredBelow15WhenNotCharging() {
        assertEquals(
            listOf(CaptureWarningType.LOW_BATTERY),
            CaptureWarnings.evaluate(14, isCharging = false, thermalStatus = null, exposureTimeNs = null)
        )
        assertTrue(
            CaptureWarnings.evaluate(15, isCharging = false, thermalStatus = null, exposureTimeNs = null).isEmpty()
        )
        assertTrue(
            CaptureWarnings.evaluate(10, isCharging = true, thermalStatus = null, exposureTimeNs = null).isEmpty()
        )
        assertTrue(
            CaptureWarnings.evaluate(-1, isCharging = false, thermalStatus = null, exposureTimeNs = null).isEmpty()
        )
    }

    @Test
    fun thermalWarningTriggeredAtModerateOrHigher() {
        assertTrue(
            CaptureWarnings.evaluate(50, isCharging = false, thermalStatus = 1, exposureTimeNs = null).isEmpty()
        )
        assertEquals(
            listOf(CaptureWarningType.THERMAL_HIGH),
            CaptureWarnings.evaluate(50, isCharging = false, thermalStatus = 2, exposureTimeNs = null)
        )
        assertEquals(
            listOf(CaptureWarningType.THERMAL_HIGH),
            CaptureWarnings.evaluate(50, isCharging = false, thermalStatus = 4, exposureTimeNs = null)
        )
    }

    @Test
    fun lowLightWarningTriggeredStrictlyAboveOneFifteenthSecond() {
        val threshold = CaptureWarnings.LOW_LIGHT_EXPOSURE_THRESHOLD_NS
        assertTrue(
            CaptureWarnings.evaluate(50, isCharging = false, thermalStatus = null, exposureTimeNs = threshold).isEmpty()
        )
        assertEquals(
            listOf(CaptureWarningType.LOW_LIGHT),
            CaptureWarnings.evaluate(50, isCharging = false, thermalStatus = null, exposureTimeNs = threshold + 1L)
        )
    }

    @Test
    fun multipleSimultaneousWarningsReturnedInStableOrder() {
        val warnings = CaptureWarnings.evaluate(
            batteryPercent = 5,
            isCharging = false,
            thermalStatus = 3,
            exposureTimeNs = 100_000_000L
        )
        assertEquals(
            listOf(
                CaptureWarningType.LOW_BATTERY,
                CaptureWarningType.THERMAL_HIGH,
                CaptureWarningType.LOW_LIGHT
            ),
            warnings
        )
    }
}
