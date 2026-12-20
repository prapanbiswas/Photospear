package app.spherecam.core.stitch

import app.spherecam.core.settings.AppSettings

/**
 * Pure Kotlin thermal, battery, and charging gate policy shared across `:core`, `:stitcher`, and `:app`.
 * Thermal integer constants match `android.os.PowerManager.THERMAL_STATUS_*` exactly.
 */
object StitchGate {

    const val THERMAL_STATUS_NONE = 0
    const val THERMAL_STATUS_LIGHT = 1
    const val THERMAL_STATUS_MODERATE = 2
    const val THERMAL_STATUS_SEVERE = 3
    const val THERMAL_STATUS_CRITICAL = 4
    const val THERMAL_STATUS_EMERGENCY = 5
    const val THERMAL_STATUS_SHUTDOWN = 6

    const val MIN_STITCH_BATTERY_PERCENT = 10
    const val THERMAL_COOLDOWN_HOLD_MS = 30_000L

    fun evaluate(
        settings: AppSettings,
        charging: Boolean,
        thermalStatus: Int,
        batteryPercent: Int,
        forceChargingOverride: Boolean = false
    ): GateDecision {
        if (thermalStatus >= THERMAL_STATUS_SEVERE) {
            return GateDecision.Pause(GatePauseReason.THERMAL)
        }
        if (batteryPercent in 0 until MIN_STITCH_BATTERY_PERCENT && !charging) {
            return GateDecision.Pause(GatePauseReason.LOW_BATTERY)
        }
        if (settings.stitchOnlyCharging && !charging && !forceChargingOverride) {
            return GateDecision.Pause(GatePauseReason.CHARGING)
        }
        return GateDecision.Run
    }
}

enum class GatePauseReason {
    NONE,
    CHARGING,
    THERMAL,
    LOW_BATTERY
}

sealed interface GateDecision {
    data object Run : GateDecision
    data class Pause(val reason: GatePauseReason) : GateDecision
}

enum class ThermalTransition {
    UNCHANGED,
    PAUSE_FOR_THERMAL,
    READY_TO_RESUME
}

/**
 * Deterministic thermal cooldown state machine:
 * - Any status >= [StitchGate.THERMAL_STATUS_SEVERE] transitions into paused state and clears any
 *   in-progress cooldown timer.
 * - While paused, once status drops to <= [StitchGate.THERMAL_STATUS_LIGHT] and stays there
 *   continuously for at least [cooldownHoldMs] (default 30 s), transitions back to resumed.
 * - Any spike above [StitchGate.THERMAL_STATUS_LIGHT] while cooling resets the timer cleanly.
 */
class ThermalCooldownTracker(
    private val cooldownHoldMs: Long = StitchGate.THERMAL_COOLDOWN_HOLD_MS
) {

    var isPausedForThermal: Boolean = false
        private set

    private var coolSinceElapsedMs: Long? = null

    fun onStatusChanged(status: Int, nowElapsedMs: Long): ThermalTransition {
        if (status >= StitchGate.THERMAL_STATUS_SEVERE) {
            val wasPaused = isPausedForThermal
            isPausedForThermal = true
            coolSinceElapsedMs = null
            return if (!wasPaused) ThermalTransition.PAUSE_FOR_THERMAL else ThermalTransition.UNCHANGED
        }

        if (!isPausedForThermal) {
            return ThermalTransition.UNCHANGED
        }

        if (status <= StitchGate.THERMAL_STATUS_LIGHT) {
            val started = coolSinceElapsedMs
            if (started == null) {
                coolSinceElapsedMs = nowElapsedMs
                return ThermalTransition.UNCHANGED
            }
            if ((nowElapsedMs - started) >= cooldownHoldMs) {
                isPausedForThermal = false
                coolSinceElapsedMs = null
                return ThermalTransition.READY_TO_RESUME
            }
            return ThermalTransition.UNCHANGED
        } else {
            // Rose back to MODERATE before completing cooldown hold; reset 30 s window.
            coolSinceElapsedMs = null
            return ThermalTransition.UNCHANGED
        }
    }

    fun remainingCooldownMs(status: Int, nowElapsedMs: Long): Long? {
        if (!isPausedForThermal) return null
        if (status > StitchGate.THERMAL_STATUS_LIGHT) return cooldownHoldMs
        val started = coolSinceElapsedMs ?: return cooldownHoldMs
        return (cooldownHoldMs - (nowElapsedMs - started)).coerceAtLeast(0L)
    }

    fun reset() {
        isPausedForThermal = false
        coolSinceElapsedMs = null
    }
}
