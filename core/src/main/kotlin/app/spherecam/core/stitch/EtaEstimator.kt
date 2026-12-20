package app.spherecam.core.stitch

import kotlin.math.roundToLong

// Minimum progress required (10.0% = 100 tenths of a percent) before displaying an ETA.
const val ETA_MIN_PROGRESS_TENTHS = 100
private const val TENTHS_COMPLETE = 1000
private const val MS_PER_SECOND = 1000L
private const val SECONDS_PER_MINUTE = 60L

data class EtaEstimate(
    val remainingMs: Long,
    val minutes: Long,
    val seconds: Long
)

/**
 * Computes conservative remaining-time estimates from job elapsed time and tenths-of-percent
 * once progress has reached at least 10%.
 */
object EtaEstimator {

    fun estimate(
        startedAtEpochMs: Long?,
        nowEpochMs: Long,
        tenthsOfPercent: Int
    ): EtaEstimate? {
        if (startedAtEpochMs == null) return null
        if (tenthsOfPercent < ETA_MIN_PROGRESS_TENTHS || tenthsOfPercent >= TENTHS_COMPLETE) {
            return null
        }
        val elapsedMs = nowEpochMs - startedAtEpochMs
        if (elapsedMs <= 0L) return null

        val estimatedTotalMs = (elapsedMs.toDouble() * TENTHS_COMPLETE.toDouble()) / tenthsOfPercent.toDouble()
        val remainingMs = (estimatedTotalMs - elapsedMs.toDouble()).roundToLong().coerceAtLeast(0L)
        val totalSec = (remainingMs + MS_PER_SECOND - 1L) / MS_PER_SECOND
        val minutes = totalSec / SECONDS_PER_MINUTE
        val seconds = totalSec % SECONDS_PER_MINUTE
        return EtaEstimate(
            remainingMs = remainingMs,
            minutes = minutes,
            seconds = seconds
        )
    }
}
