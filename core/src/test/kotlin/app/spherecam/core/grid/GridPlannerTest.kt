package app.spherecam.core.grid

import app.spherecam.core.settings.GridDensity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.round

class GridPlannerTest {

    @Test
    fun plannerMatchesAllExpectedNodeAndRingCountsFromContract() {
        data class Case(
            val h: Double,
            val v: Double,
            val overlap: Double,
            val totalNodes: Int,
            val ringsByAscendingPitch: List<Pair<Double, Int>>
        )

        val cases = listOf(
            Case(
                h = 51.5, v = 66.0, overlap = 0.30, totalNodes = 28,
                ringsByAscendingPitch = listOf(-90.0 to 1, -43.8 to 8, 0.0 to 10, 43.8 to 8, 90.0 to 1)
            ),
            Case(
                h = 54.0, v = 69.0, overlap = 0.30, totalNodes = 28,
                ringsByAscendingPitch = listOf(-90.0 to 1, -41.7 to 8, 0.0 to 10, 41.7 to 8, 90.0 to 1)
            ),
            Case(
                h = 60.0, v = 75.0, overlap = 0.30, totalNodes = 25,
                ringsByAscendingPitch = listOf(-90.0 to 1, -37.5 to 7, 0.0 to 9, 37.5 to 7, 90.0 to 1)
            ),
            Case(
                h = 45.0, v = 60.0, overlap = 0.30, totalNodes = 52,
                ringsByAscendingPitch = listOf(
                    -90.0 to 1, -48.0 to 8, -24.0 to 11, 0.0 to 12, 24.0 to 11, 48.0 to 8, 90.0 to 1
                )
            ),
            Case(
                h = 51.5, v = 66.0, overlap = 0.40, totalNodes = 52,
                ringsByAscendingPitch = listOf(
                    -90.0 to 1, -50.4 to 8, -25.2 to 11, 0.0 to 12, 25.2 to 11, 50.4 to 8, 90.0 to 1
                )
            )
        )

        for (case in cases) {
            val plan = GridPlanner.plan(case.h, case.v, case.overlap)
            assertEquals("Node count mismatch for $case", case.totalNodes, plan.nodes.size)
            assertEquals(case.totalNodes, plan.order.size)
            assertEquals((0 until case.totalNodes).toSet(), plan.order.toSet())

            val grouped = plan.nodes
                .groupBy { round(it.pitchDeg * 10.0) / 10.0 }
                .entries
                .sortedBy { it.key }
                .map { it.key to it.value.size }

            assertEquals("Ring breakdown mismatch for $case", case.ringsByAscendingPitch, grouped)
        }
    }

    @Test
    fun horizonAndUpperRingStaggerMatchContract515x66() {
        val plan = GridPlanner.plan(51.5, 66.0, GridDensity.NORMAL)
        val horizonYaws = plan.nodes.filter { abs(it.pitchDeg) < 1e-6 }.map { it.yawDeg }
        assertEquals(listOf(0.0, 36.0, 72.0, 108.0, 144.0, 180.0, 216.0, 252.0, 288.0, 324.0), horizonYaws)

        val upperYaws = plan.nodes.filter { it.pitchDeg > 10.0 && it.pitchDeg < 80.0 }.map { it.yawDeg }
        assertEquals(listOf(22.5, 67.5, 112.5, 157.5, 202.5, 247.5, 292.5, 337.5), upperYaws)

        val lowerYaws = plan.nodes.filter { it.pitchDeg < -10.0 && it.pitchDeg > -80.0 }.map { it.yawDeg }
        assertEquals(listOf(22.5, 67.5, 112.5, 157.5, 202.5, 247.5, 292.5, 337.5), lowerYaws)
    }

    @Test
    fun densePresetUsesOverlap040AndProduces52Nodes() {
        val plan = GridPlanner.plan(51.5, 66.0, GridDensity.DENSE)
        assertEquals(0.40, plan.overlapTarget, 1e-9)
        assertEquals(52, plan.nodes.size)
    }

    @Test
    fun serpentineCaptureOrderVisitsHorizonUpperZenithLowerNadirDeterministically() {
        val plan1 = GridPlanner.plan(45.0, 60.0, GridDensity.NORMAL)
        val plan2 = GridPlanner.plan(45.0, 60.0, GridDensity.NORMAL)
        assertEquals(plan1.order, plan2.order)

        val orderedNodes = plan1.order.map { id -> plan1.nodes[id] }
        // First 12 nodes are horizon pitch 0.0 starting at yaw 0.0.
        val horizonSlice = orderedNodes.subList(0, 12)
        assertTrue(horizonSlice.all { abs(it.pitchDeg) < 1e-6 })
        assertEquals(0.0, horizonSlice.first().yawDeg, 1e-6)

        // Next 20 nodes are upper rings ascending (+24, +48), then zenith (+90).
        val upperAndZenith = orderedNodes.subList(12, 32)
        assertEquals(24.0, upperAndZenith.first().pitchDeg, 0.5)
        assertEquals(90.0, upperAndZenith.last().pitchDeg, 1e-6)

        // Remaining nodes are lower rings descending (-24, -48), then nadir (-90).
        val lowerAndNadir = orderedNodes.subList(32, orderedNodes.size)
        assertEquals(-24.0, lowerAndNadir.first().pitchDeg, 0.5)
        assertEquals(-90.0, lowerAndNadir.last().pitchDeg, 1e-6)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsFovBelowMinimum() {
        GridPlanner.plan(19.9, 60.0)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsFovAboveMaximum() {
        GridPlanner.plan(60.0, 140.1)
    }

    @Test(expected = IllegalStateException::class)
    fun throwsWhenRingSearchExceeds64Nodes() {
        GridPlanner.plan(20.0, 20.0, overlapTarget = 0.98)
    }
}
