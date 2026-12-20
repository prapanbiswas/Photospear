package app.spherecam.core.capture

import app.spherecam.core.grid.GridNode
import app.spherecam.core.grid.GridPlanner
import app.spherecam.core.math.Mat3
import app.spherecam.core.math.Quat
import app.spherecam.core.math.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class NodeMathTest {

    private val eps = 1e-9

    @Test
    fun contractUprightNorthFixtureHasZeroErrorOnHorizonYaw0Node() {
        val plan = GridPlanner.plan(51.5, 66.0, 0.30)
        // Phone upright facing +Y_IMU (north) per CONTRACT frames fixture.
        val rUprightNorth = Mat3(
            1.0, 0.0, 0.0,
            0.0, 0.0, -1.0,
            0.0, 1.0, 0.0
        )
        val qUprightNorth = Quat.fromMat3(rUprightNorth)
        val forward = NodeMath.cameraForwardWorld(qUprightNorth)
        assertVecEquals(Vec3(0.0, 1.0, 0.0), forward)

        val horizonYaw0Id = plan.order.first()
        val nearest = NodeMath.nearestUncaptured(plan, emptySet(), forward, startHeadingDeg = 0.0)
        assertNotNull(nearest)
        assertEquals(horizonYaw0Id, nearest!!.first)
        assertEquals(0.0, nearest.second, 1e-6)

        // When all nodes captured, returns null.
        val allCaptured = plan.nodes.map { it.id }.toSet()
        assertNull(NodeMath.nearestUncaptured(plan, allCaptured, forward, startHeadingDeg = 0.0))
    }

    @Test
    fun plannedBasisMatchesReferenceForHorizonAndZenith() {
        val horizonNode = GridNode(id = 0, nodeId = "r1c0", ring = 1, index = 0, yawDeg = 0.0, pitchDeg = 0.0)
        val horizonBasis = NodeMath.plannedBasis(horizonNode, startHeadingDeg = 0.0)
        assertVecEquals(Vec3(1.0, 0.0, 0.0), horizonBasis.right)
        assertVecEquals(Vec3(0.0, 0.0, 1.0), horizonBasis.up)
        assertVecEquals(Vec3(0.0, 1.0, 0.0), horizonBasis.forward)

        val zenithNode = GridNode(id = 26, nodeId = "r3c0", ring = 3, index = 0, yawDeg = 0.0, pitchDeg = 90.0)
        val zenithBasis = NodeMath.plannedBasis(zenithNode, startHeadingDeg = 0.0)
        assertVecEquals(Vec3(0.0, 0.0, 1.0), zenithBasis.forward)
        assertVecEquals(Vec3(1.0, 0.0, 0.0), zenithBasis.right)
        assertVecEquals(Vec3(0.0, -1.0, 0.0), zenithBasis.up)

        // Verify worldToDevice maps world forward back to device -Z.
        val rUprightNorth = Mat3(1.0, 0.0, 0.0, 0.0, 0.0, -1.0, 0.0, 1.0, 0.0)
        val devDir = NodeMath.worldToDevice(Quat.fromMat3(rUprightNorth), horizonBasis.forward)
        assertVecEquals(Vec3(0.0, 0.0, -1.0), devDir)
    }

    private fun assertVecEquals(expected: Vec3, actual: Vec3) {
        assertEquals(expected.x, actual.x, eps)
        assertEquals(expected.y, actual.y, eps)
        assertEquals(expected.z, actual.z, eps)
    }
}
