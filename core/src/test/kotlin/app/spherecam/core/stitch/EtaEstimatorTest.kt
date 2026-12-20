package app.spherecam.core.stitch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class EtaEstimatorTest {

    @Test
    fun returnsNullBeforeTenPercentOrInvalidInputs() {
        assertNull(EtaEstimator.estimate(startedAtEpochMs = null, nowEpochMs = 5_000L, tenthsOfPercent = 250))
        assertNull(EtaEstimator.estimate(startedAtEpochMs = 1_000L, nowEpochMs = 1_000L, tenthsOfPercent = 250))
        assertNull(EtaEstimator.estimate(startedAtEpochMs = 1_000L, nowEpochMs = 3_000L, tenthsOfPercent = 99))
        assertNull(EtaEstimator.estimate(startedAtEpochMs = 1_000L, nowEpochMs = 10_000L, tenthsOfPercent = 1000))
    }

    @Test
    fun computesExpectedRemainingDurationFromElapsedAndPercent() {
        // 10s elapsed at 25.0% (250 tenths) -> total 40s -> remaining 30s (0m 30s)
        val quarter = EtaEstimator.estimate(
            startedAtEpochMs = 1_000L,
            nowEpochMs = 11_000L,
            tenthsOfPercent = 250
        )
        assertNotNull(quarter)
        assertEquals(30_000L, quarter?.remainingMs)
        assertEquals(0L, quarter?.minutes)
        assertEquals(30L, quarter?.seconds)

        // 20s elapsed at 10.0% (100 tenths) -> total 200s -> remaining 180s (3m 0s)
        val tenth = EtaEstimator.estimate(
            startedAtEpochMs = 1_000L,
            nowEpochMs = 21_000L,
            tenthsOfPercent = 100
        )
        assertNotNull(tenth)
        assertEquals(180_000L, tenth?.remainingMs)
        assertEquals(3L, tenth?.minutes)
        assertEquals(0L, tenth?.seconds)
    }
}
