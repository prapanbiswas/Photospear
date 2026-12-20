package app.spherecam.core.stitch

/**
 * Outcome returned by [DegradePolicy.nextAfter] after a stitch run fails.
 */
sealed interface DegradeDecision {
    data class Retry(
        val nextAttempt: Int,
        val nextDegradeLevel: Int
    ) : DegradeDecision

    data object Fail : DegradeDecision
}

/**
 * Pure degradation ladder & automatic retry policy per Prompt 23 & CONTRACT `presets`:
 * - `OUT_OF_MEMORY` / `BUDGET_INFEASIBLE`: raise `degradeLevel` by 1 (up to [MAX_DEGRADE_LEVEL] = 3).
 * - `IO_ERROR` / `INTERNAL_ERROR`: one automatic retry at the same level (`attempt == 0`), then FAIL.
 * - All other non-OK codes (`ALIGNMENT_FAILED`, `NO_SPACE`, `INVALID_REQUEST`, `CANCELLED`): never auto-retry.
 */
object DegradePolicy {

    fun nextAfter(
        code: StitchErrorCode,
        attempt: Int,
        level: Int
    ): DegradeDecision {
        val safeAttempt = attempt.coerceAtLeast(0)
        val clampedLevel = level.coerceIn(0, MAX_DEGRADE_LEVEL)
        return when (code) {
            StitchErrorCode.OUT_OF_MEMORY,
            StitchErrorCode.BUDGET_INFEASIBLE -> {
                if (clampedLevel < MAX_DEGRADE_LEVEL) {
                    DegradeDecision.Retry(
                        nextAttempt = safeAttempt + 1,
                        nextDegradeLevel = clampedLevel + 1
                    )
                } else {
                    DegradeDecision.Fail
                }
            }

            StitchErrorCode.IO_ERROR,
            StitchErrorCode.INTERNAL_ERROR -> {
                if (safeAttempt == 0) {
                    DegradeDecision.Retry(
                        nextAttempt = safeAttempt + 1,
                        nextDegradeLevel = clampedLevel
                    )
                } else {
                    DegradeDecision.Fail
                }
            }

            StitchErrorCode.OK,
            StitchErrorCode.CANCELLED,
            StitchErrorCode.INVALID_REQUEST,
            StitchErrorCode.NO_SPACE,
            StitchErrorCode.ALIGNMENT_FAILED -> DegradeDecision.Fail
        }
    }
}
