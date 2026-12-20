package app.spherecam.stitcher

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import app.spherecam.core.stitch.StitchGate
import app.spherecam.core.stitch.ThermalCooldownTracker
import app.spherecam.core.stitch.ThermalTransition

/**
 * Monitors device thermal status on API 29+ (`PowerManager.addThermalStatusListener`) and feeds
 * a deterministic [ThermalCooldownTracker]. Below API 29, thermal listener registration is skipped
 * safely and status defaults to `THERMAL_STATUS_NONE`.
 */
class ThermalMonitor(
    context: Context,
    private val elapsedRealtimeMs: () -> Long = { SystemClock.elapsedRealtime() },
    cooldownHoldMs: Long = StitchGate.THERMAL_COOLDOWN_HOLD_MS,
    private val onTransition: (status: Int, transition: ThermalTransition) -> Unit
) {
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val tracker = ThermalCooldownTracker(cooldownHoldMs = cooldownHoldMs)

    @Volatile
    private var started = false

    private val api29Listener: Any? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        PowerManager.OnThermalStatusChangedListener { status ->
            evaluateStatus(status)
        }
    } else {
        null
    }

    fun start() {
        if (started) return
        started = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && api29Listener != null) {
            runCatching {
                powerManager.addThermalStatusListener(
                    api29Listener as PowerManager.OnThermalStatusChangedListener
                )
            }
        }
        evaluateStatus(currentStatus())
    }

    fun stop() {
        if (!started) return
        started = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && api29Listener != null) {
            runCatching {
                powerManager.removeThermalStatusListener(
                    api29Listener as PowerManager.OnThermalStatusChangedListener
                )
            }
        }
    }

    fun currentStatus(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return StitchGate.THERMAL_STATUS_NONE
        }
        return runCatching { powerManager.currentThermalStatus }
            .getOrDefault(StitchGate.THERMAL_STATUS_NONE)
    }

    fun isModerateOrAbove(): Boolean =
        currentStatus() >= StitchGate.THERMAL_STATUS_MODERATE

    fun isPausedForThermal(): Boolean = tracker.isPausedForThermal

    /**
     * Polls the cooldown hold timer using the current thermal status; returns `true` when
     * `THERMAL_STATUS_LIGHT` or lower has been sustained for the full cooldown hold window.
     */
    fun pollCooldown(): Boolean =
        evaluateStatus(currentStatus()) == ThermalTransition.READY_TO_RESUME

    @Synchronized
    private fun evaluateStatus(status: Int): ThermalTransition {
        val transition = tracker.onStatusChanged(status, elapsedRealtimeMs())
        if (transition != ThermalTransition.UNCHANGED) {
            onTransition(status, transition)
        }
        return transition
    }
}
