package app.spherecam.core.stitch

import org.junit.Assert.assertEquals
import org.junit.Test

class DegradePolicyTest {

    @Test
    fun exhaustiveTableForEveryCodeAttemptAndLevel() {
        val codes = StitchErrorCode.entries
        val attempts = 0..4
        val levels = 0..3

        for (code in codes) {
            for (attempt in attempts) {
                for (level in levels) {
                    val actual = DegradePolicy.nextAfter(code = code, attempt = attempt, level = level)
                    val expected = when (code) {
                        StitchErrorCode.OUT_OF_MEMORY,
                        StitchErrorCode.BUDGET_INFEASIBLE -> {
                            if (level < MAX_DEGRADE_LEVEL) {
                                DegradeDecision.Retry(
                                    nextAttempt = attempt + 1,
                                    nextDegradeLevel = level + 1
                                )
                            } else {
                                DegradeDecision.Fail
                            }
                        }

                        StitchErrorCode.IO_ERROR,
                        StitchErrorCode.INTERNAL_ERROR -> {
                            if (attempt == 0) {
                                DegradeDecision.Retry(
                                    nextAttempt = 1,
                                    nextDegradeLevel = level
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
                    assertEquals(
                        "Mismatch for code=$code attempt=$attempt level=$level",
                        expected,
                        actual
                    )
                }
            }
        }
    }
}
