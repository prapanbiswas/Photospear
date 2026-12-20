package app.spherecam.core.capture

/**
 * Non-blocking environmental warnings evaluated during guided capture.
 */
enum class CaptureWarningType {
    LOW_BATTERY,
    THERMAL_HIGH,
    LOW_LIGHT
}

/**
 * Pure capture hardware/scene warning evaluation per Prompt 12 requirement 3.
 */
object CaptureWarnings {

    // Battery warning threshold in percent when device is not charging.
    const val LOW_BATTERY_THRESHOLD_PERCENT: Int = 15

    // Mirrors Android PowerManager.THERMAL_STATUS_MODERATE (API 29+) for pure-Kotlin :core logic.
    const val THERMAL_STATUS_MODERATE_LEVEL: Int = 2

    // Low-light shutter threshold: strictly slower than 1/15 s in nanoseconds.
    const val LOW_LIGHT_EXPOSURE_THRESHOLD_NS: Long = 1_000_000_000L / 15L

    /**
     * Returns all active warning conditions for the supplied telemetry snapshot.
     * Passing `null` for any field skips that check cleanly (e.g., thermal status below API 29).
     */
    fun evaluate(
        batteryPercent: Int?,
        isCharging: Boolean,
        thermalStatus: Int?,
        exposureTimeNs: Long?
    ): List<CaptureWarningType> {
        val warnings = ArrayList<CaptureWarningType>(3)
        if (batteryPercent != null &&
            batteryPercent in 0 until LOW_BATTERY_THRESHOLD_PERCENT &&
            !isCharging
        ) {
            warnings.add(CaptureWarningType.LOW_BATTERY)
        }
        if (thermalStatus != null && thermalStatus >= THERMAL_STATUS_MODERATE_LEVEL) {
            warnings.add(CaptureWarningType.THERMAL_HIGH)
        }
        if (exposureTimeNs != null && exposureTimeNs > LOW_LIGHT_EXPOSURE_THRESHOLD_NS) {
            warnings.add(CaptureWarningType.LOW_LIGHT)
        }
        return warnings
    }
}
