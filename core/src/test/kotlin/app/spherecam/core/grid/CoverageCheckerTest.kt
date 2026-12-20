package app.spherecam.core.grid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CoverageCheckerTest {

    @Test
    fun allExpectedPlannerConfigurationsAchieveFullSphereCoverage() {
        val configs = listOf(
            Triple(51.5, 66.0, 0.30),
            Triple(54.0, 69.0, 0.30),
            Triple(60.0, 75.0, 0.30),
            Triple(45.0, 60.0, 0.30),
            Triple(51.5, 66.0, 0.40)
        )

        for ((h, v, o) in configs) {
            val plan = GridPlanner.plan(h, v, o)
            val bases = plan.nodes.map { CameraBasis.fromYawPitch(it.yawDeg, it.pitchDeg) }
            val report = CoverageChecker.check(bases, h, v, samples = DEFAULT_COVERAGE_SAMPLES)
            assertEquals(
                "Expected zero uncovered fraction for ($h x $v, overlap=$o)",
                0.0,
                report.uncoveredFraction,
                0.0
            )
            assertTrue(report.holes.isEmpty())
            assertTrue(report.singleCoverageFraction in 0.0..1.0)
        }
    }

    @Test
    fun removingZenithProducesHoleWithPitchAtLeast75Degrees() {
        val plan = GridPlanner.plan(51.5, 66.0, 0.30)
        val withoutZenith = plan.nodes
            .filter { it.pitchDeg < 89.0 }
            .map { CameraBasis.fromYawPitch(it.yawDeg, it.pitchDeg) }

        val report = CoverageChecker.check(withoutZenith, 51.5, 66.0, samples = DEFAULT_COVERAGE_SAMPLES)
        assertTrue(report.uncoveredFraction > 0.0)
        assertTrue(report.holes.isNotEmpty())
        assertTrue(report.holes.size <= 8)
        assertTrue(
            "Expected a coverage hole with pitchDeg >= 75.0, got ${report.holes}",
            report.holes.any { it.pitchDeg >= 75.0 }
        )
    }
}
