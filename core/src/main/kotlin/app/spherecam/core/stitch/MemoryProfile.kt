package app.spherecam.core.stitch

// 1 MB in binary bytes (1024 * 1024), matching StoragePlan and ActivityManager memory reporting conventions.
private const val BYTES_PER_MB = 1024L * 1024L

// CONTRACT `presets` memory profile thresholds and budgets in MB.
private const val LOW_AVAIL_THRESHOLD_MB = 1200L
private const val MID_AVAIL_THRESHOLD_MB = 2500L
private const val LOW_BUDGET_MB = 300
private const val MID_BUDGET_MB = 500
private const val HIGH_BUDGET_MB = 900

// Never budget more than 45% of currently available RAM.
private const val MAX_AVAIL_PERCENT_NUMERATOR = 45L
private const val PERCENT_DENOMINATOR = 100L

/**
 * Pure memory budget selector implementing CONTRACT `presets`:
 * `availMem < 1200 MB -> 300`, `< 2500 MB -> 500`, `else 900`, capped at `0.45 * availMem`.
 */
object MemoryProfile {

    fun budgetMb(availMemBytes: Long): Int {
        if (availMemBytes <= 0L) return 0
        val availMb = availMemBytes / BYTES_PER_MB
        val tierBudget = when {
            availMb < LOW_AVAIL_THRESHOLD_MB -> LOW_BUDGET_MB
            availMb < MID_AVAIL_THRESHOLD_MB -> MID_BUDGET_MB
            else -> HIGH_BUDGET_MB
        }
        val capMb = ((availMemBytes * MAX_AVAIL_PERCENT_NUMERATOR) / (PERCENT_DENOMINATOR * BYTES_PER_MB)).toInt()
        return minOf(tierBudget, capMb).coerceAtLeast(0)
    }
}
