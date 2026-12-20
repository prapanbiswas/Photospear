package app.spherecam.core.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HdrBracketPlannerTest {

    // Focal length of the step 7 reference 4000x3000 66 deg pinhole camera (~27.9 ms blur ceiling).
    private val refFxPx = 3080.0

    private val phoneManualLimits = HdrDeviceLimits(
        mode = HdrMode.MANUAL_SENSOR,
        exposureRangeNs = 100_000L..500_000_000L,
        isoRange = 50..3200,
        maxFrameDurationNs = 500_000_000L
    )

    @Test
    fun `bright scene 1_1000s ISO 50 scales exposure only without exceeding blur budget`() {
        val plan = HdrBracketPlanner.plan(
            baseExposureNs = 1_000_000L,
            baseIso = 50,
            fxPx = refFxPx,
            limits = phoneManualLimits
        )

        assertEquals(HdrMode.MANUAL_SENSOR, plan.mode)
        assertEquals(3, plan.shots.size)
        assertFalse(plan.hasClampedShot)
        assertFalse(plan.positiveExceedsBlurBudget)

        val m2 = plan.shots[0]
        val zero = plan.shots[1]
        val p2 = plan.shots[2]

        assertEquals(-2.0, m2.evStops, 1e-6)
        assertEquals(250_000L, m2.exposureNs)
        assertEquals(50, m2.iso)
        assertEquals(-2.0, m2.achievedEvStops, 0.02)
        assertFalse(m2.exceedsBlurBudget)

        assertEquals(0.0, zero.evStops, 1e-6)
        assertEquals(1_000_000L, zero.exposureNs)
        assertEquals(50, zero.iso)
        assertEquals(0.0, zero.achievedEvStops, 0.02)
        assertFalse(zero.exceedsBlurBudget)

        assertEquals(2.0, p2.evStops, 1e-6)
        assertEquals(4_000_000L, p2.exposureNs)
        assertEquals(50, p2.iso)
        assertEquals(2.0, p2.achievedEvStops, 0.02)
        assertFalse(p2.exceedsBlurBudget)
    }

    @Test
    fun `indoor 1_30s ISO 400 caps zero EV at blur budget via ISO and allows longer positive EV`() {
        val plan = HdrBracketPlanner.plan(
            baseExposureNs = 33_333_333L,
            baseIso = 400,
            fxPx = refFxPx,
            limits = phoneManualLimits
        )

        val blurLimit = BlurBudget.maxExposureNsForFloor(refFxPx)
        assertEquals(blurLimit, plan.blurLimitExposureNs)
        assertTrue(plan.positiveExceedsBlurBudget)
        assertFalse(plan.hasClampedShot)

        val m2 = plan.shots[0]
        val zero = plan.shots[1]
        val p2 = plan.shots[2]

        // -2 EV = 8.33 ms @ ISO 400 (well inside 27.9 ms blur limit).
        assertEquals(8_333_333L, m2.exposureNs)
        assertEquals(400, m2.iso)
        assertFalse(m2.exceedsBlurBudget)
        assertEquals(-2.0, m2.achievedEvStops, 0.02)

        // 0 EV clamps exposure to blur limit (~27.9 ms) and lifts ISO (~478) to preserve exposure.
        assertEquals(blurLimit, zero.exposureNs)
        assertTrue(zero.iso > 400)
        assertFalse(zero.exceedsBlurBudget)
        assertEquals(0.0, zero.achievedEvStops, 0.02)

        // +2 EV scales exposure to ~133.3 ms @ ISO 400 and flags blur budget exceeded.
        assertEquals(133_333_332L, p2.exposureNs)
        assertEquals(400, p2.iso)
        assertTrue(p2.exceedsBlurBudget)
        assertEquals(2.0, p2.achievedEvStops, 0.02)
    }

    @Test
    fun `dark 1_10s ISO 1600 hitting ISO ceiling reports clamped achieved EVs accurately`() {
        val strictManualLimits = HdrDeviceLimits(
            mode = HdrMode.MANUAL_SENSOR,
            exposureRangeNs = 100_000L..150_000_000L,
            isoRange = 50..3200,
            maxFrameDurationNs = 150_000_000L
        )

        val plan = HdrBracketPlanner.plan(
            baseExposureNs = 100_000_000L,
            baseIso = 1600,
            fxPx = refFxPx,
            limits = strictManualLimits
        )

        assertTrue(plan.hasClampedShot)
        assertTrue(plan.positiveExceedsBlurBudget)

        val m2 = plan.shots[0]
        val zero = plan.shots[1]
        val p2 = plan.shots[2]

        // -2 EV = 25 ms @ ISO 1600 fits inside ~27.9 ms blur limit without clamping.
        assertEquals(25_000_000L, m2.exposureNs)
        assertEquals(1600, m2.iso)
        assertFalse(m2.isClamped)
        assertFalse(m2.exceedsBlurBudget)

        // 0 EV is capped to blur limit (~27.9 ms) and max ISO 3200 -> clamped negative EV.
        assertEquals(plan.blurLimitExposureNs, zero.exposureNs)
        assertEquals(3200, zero.iso)
        assertTrue(zero.isClamped)
        assertTrue(zero.achievedEvStops < -0.5)
        assertFalse(zero.exceedsBlurBudget)

        // +2 EV hits both 150 ms max exposure and ISO 3200 ceiling -> achievedEv < +2 EV.
        assertEquals(150_000_000L, p2.exposureNs)
        assertEquals(3200, p2.iso)
        assertTrue(p2.isClamped)
        assertTrue(p2.achievedEvStops < 1.7)
        assertTrue(p2.exceedsBlurBudget)
    }

    @Test
    fun `ae compensation mode rounds indices and clamps to range for half and third stops`() {
        val thirdStopPlan = HdrBracketPlanner.plan(
            baseExposureNs = 5_000_000L,
            baseIso = 100,
            fxPx = refFxPx,
            limits = HdrDeviceLimits(
                mode = HdrMode.AE_COMPENSATION,
                aeCompRange = -6..6,
                aeCompStepStops = 1.0 / 3.0
            )
        )
        assertEquals(listOf(-6, 0, 6), thirdStopPlan.shots.map { it.aeCompIndex })
        assertFalse(thirdStopPlan.hasClampedShot)
        assertEquals(-2.0, thirdStopPlan.shots[0].achievedEvStops, 1e-6)
        assertEquals(2.0, thirdStopPlan.shots[2].achievedEvStops, 1e-6)

        val halfStopClamped = HdrBracketPlanner.plan(
            baseExposureNs = 5_000_000L,
            baseIso = 100,
            fxPx = refFxPx,
            limits = HdrDeviceLimits(
                mode = HdrMode.AE_COMPENSATION,
                aeCompRange = -3..3,
                aeCompStepStops = 0.5
            )
        )
        assertEquals(listOf(-3, 0, 3), halfStopClamped.shots.map { it.aeCompIndex })
        assertTrue(halfStopClamped.hasClampedShot)
        assertEquals(-1.5, halfStopClamped.shots[0].achievedEvStops, 1e-6)
        assertEquals(1.5, halfStopClamped.shots[2].achievedEvStops, 1e-6)
    }

    @Test
    fun `manual mode clamps minimum exposure floor on ultra bright base exposure`() {
        val narrowMinLimits = HdrDeviceLimits(
            mode = HdrMode.MANUAL_SENSOR,
            exposureRangeNs = 500_000L..100_000_000L,
            isoRange = 100..1600
        )

        val plan = HdrBracketPlanner.plan(
            baseExposureNs = 600_000L,
            baseIso = 100,
            fxPx = refFxPx,
            limits = narrowMinLimits
        )

        val m2 = plan.shots[0]
        assertEquals(500_000L, m2.exposureNs)
        assertEquals(100, m2.iso)
        assertTrue(m2.isClamped)
        assertTrue(m2.achievedEvStops > -0.5)
    }
}
