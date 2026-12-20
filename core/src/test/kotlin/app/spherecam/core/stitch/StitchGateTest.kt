package app.spherecam.core.stitch

import app.spherecam.core.settings.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StitchGateTest {

    @Test
    fun `evaluate runs when charging not required and battery and thermal healthy`() {
        val decision = StitchGate.evaluate(
            settings = AppSettings(stitchOnlyCharging = false),
            charging = false,
            thermalStatus = StitchGate.THERMAL_STATUS_LIGHT,
            batteryPercent = 45
        )
        assertEquals(GateDecision.Run, decision)
    }

    @Test
    fun `evaluate pauses for charging when stitchOnlyCharging enabled and unplugged`() {
        val decision = StitchGate.evaluate(
            settings = AppSettings(stitchOnlyCharging = true),
            charging = false,
            thermalStatus = StitchGate.THERMAL_STATUS_NONE,
            batteryPercent = 80
        )
        assertEquals(GateDecision.Pause(GatePauseReason.CHARGING), decision)
    }

    @Test
    fun `evaluate runs when stitchOnlyCharging enabled and forceChargingOverride true`() {
        val decision = StitchGate.evaluate(
            settings = AppSettings(stitchOnlyCharging = true),
            charging = false,
            thermalStatus = StitchGate.THERMAL_STATUS_NONE,
            batteryPercent = 80,
            forceChargingOverride = true
        )
        assertEquals(GateDecision.Run, decision)
    }

    @Test
    fun `evaluate pauses for thermal at SEVERE even when charging or force override set`() {
        val decision = StitchGate.evaluate(
            settings = AppSettings(stitchOnlyCharging = true),
            charging = true,
            thermalStatus = StitchGate.THERMAL_STATUS_SEVERE,
            batteryPercent = 95,
            forceChargingOverride = true
        )
        assertEquals(GateDecision.Pause(GatePauseReason.THERMAL), decision)
    }

    @Test
    fun `evaluate pauses for low battery below 10 percent when not charging`() {
        val lowUnplugged = StitchGate.evaluate(
            settings = AppSettings(stitchOnlyCharging = false),
            charging = false,
            thermalStatus = StitchGate.THERMAL_STATUS_NONE,
            batteryPercent = 9
        )
        assertEquals(GateDecision.Pause(GatePauseReason.LOW_BATTERY), lowUnplugged)

        val lowPluggedIn = StitchGate.evaluate(
            settings = AppSettings(stitchOnlyCharging = false),
            charging = true,
            thermalStatus = StitchGate.THERMAL_STATUS_NONE,
            batteryPercent = 9
        )
        assertEquals(GateDecision.Run, lowPluggedIn)
    }

    @Test
    fun `thermal cooldown pauses on SEVERE and resumes only after 30s at LIGHT or below`() {
        val tracker = ThermalCooldownTracker(cooldownHoldMs = 30_000L)

        // Moderate alone does not pause
        assertEquals(ThermalTransition.UNCHANGED, tracker.onStatusChanged(StitchGate.THERMAL_STATUS_MODERATE, 1_000L))
        assertFalse(tracker.isPausedForThermal)

        // Severe triggers thermal pause
        assertEquals(ThermalTransition.PAUSE_FOR_THERMAL, tracker.onStatusChanged(StitchGate.THERMAL_STATUS_SEVERE, 2_000L))
        assertTrue(tracker.isPausedForThermal)

        // Dropping to LIGHT starts 30s hold
        assertEquals(ThermalTransition.UNCHANGED, tracker.onStatusChanged(StitchGate.THERMAL_STATUS_LIGHT, 5_000L))
        assertEquals(20_000L, tracker.remainingCooldownMs(StitchGate.THERMAL_STATUS_LIGHT, 15_000L))

        // Spiking back to MODERATE resets hold
        assertEquals(ThermalTransition.UNCHANGED, tracker.onStatusChanged(StitchGate.THERMAL_STATUS_MODERATE, 25_000L))
        assertEquals(30_000L, tracker.remainingCooldownMs(StitchGate.THERMAL_STATUS_MODERATE, 25_000L))

        // Dropping to NONE starts fresh 30s hold
        assertEquals(ThermalTransition.UNCHANGED, tracker.onStatusChanged(StitchGate.THERMAL_STATUS_NONE, 30_000L))
        assertEquals(ThermalTransition.UNCHANGED, tracker.onStatusChanged(StitchGate.THERMAL_STATUS_NONE, 59_999L))
        assertEquals(ThermalTransition.READY_TO_RESUME, tracker.onStatusChanged(StitchGate.THERMAL_STATUS_LIGHT, 60_000L))
        assertFalse(tracker.isPausedForThermal)
        assertNull(tracker.remainingCooldownMs(StitchGate.THERMAL_STATUS_LIGHT, 60_000L))
    }
}
