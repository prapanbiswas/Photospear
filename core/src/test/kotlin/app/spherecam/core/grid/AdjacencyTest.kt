package app.spherecam.core.grid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class AdjacencyTest {

    @Test
    fun pairOverlapsMatchReferenceValuesWithinTolerance() {
        val h = 51.5
        val v = 66.0
        val tol = 0.005

        val b00 = CameraBasis.fromYawPitch(0.0, 0.0)
        val b036 = CameraBasis.fromYawPitch(36.0, 0.0)
        val bUpper = CameraBasis.fromYawPitch(22.5, 43.8)
        val bZenith = CameraBasis.fromYawPitch(0.0, 90.0)
        val bOpposite = CameraBasis.fromYawPitch(180.0, 0.0)

        assertEquals(0.324, Adjacency.symmetricOverlap(b00, b036, h, v), tol)
        assertEquals(0.199, Adjacency.symmetricOverlap(b00, bUpper, h, v), tol)
        assertEquals(0.269, Adjacency.symmetricOverlap(bUpper, bZenith, h, v), tol)
        assertEquals(0.0, Adjacency.symmetricOverlap(b00, bOpposite, h, v), 1e-9)
    }

    @Test
    fun buildNeighborsIsSymmetricSortedBoundedAndConnectedFor515x66Plan() {
        val plan = GridPlanner.plan(51.5, 66.0, 0.30)
        val bases = plan.nodes.map { CameraBasis.fromYawPitch(it.yawDeg, it.pitchDeg) }

        val result = Adjacency.buildNeighbors(bases, 51.5, 66.0)
        assertFalse(result.addedBridgeEdges)
        assertEquals(plan.nodes.size, result.neighbors.size)

        for (i in bases.indices) {
            val list = result.neighbors[i]
            assertTrue("Node $i exceeded 8 neighbors: ${list.size}", list.size <= DEFAULT_MAX_NEIGHBORS)
            assertTrue("Node $i should have >= 2 neighbors", list.size >= 2)

            // Sorted descending by overlap.
            for (k in 1 until list.size) {
                assertTrue(list[k - 1].overlap >= list[k].overlap)
            }
            // Symmetric and valid overlap bounds.
            for (edge in list) {
                assertTrue(edge.overlap in DEFAULT_MIN_NEIGHBOR_OVERLAP..1.0)
                val reverse = result.neighbors[edge.id].firstOrNull { it.id == i }
                assertTrue("Edge $i -> ${edge.id} must be symmetric", reverse != null)
                assertTrue(abs(reverse!!.overlap - edge.overlap) < 1e-12)
            }
        }

        // Verify wrap-around neighbor on horizon ring (yaw 0 <-> yaw 324).
        val n0 = plan.nodes.first { abs(it.pitchDeg) < 1e-6 && abs(it.yawDeg) < 1e-6 }.id
        val n324 = plan.nodes.first { abs(it.pitchDeg) < 1e-6 && abs(it.yawDeg - 324.0) < 1e-6 }.id
        assertTrue(result.neighbors[n0].any { it.id == n324 })
        assertTrue(result.neighbors[n324].any { it.id == n0 })
    }

    @Test
    fun buildNeighborsBridgesDisconnectedClustersAndFlagsIt() {
        // Two clusters on opposite sides of the sphere (yaw 0/10 and yaw 180/190).
        val bases = listOf(
            CameraBasis.fromYawPitch(0.0, 0.0),
            CameraBasis.fromYawPitch(10.0, 0.0),
            CameraBasis.fromYawPitch(180.0, 0.0),
            CameraBasis.fromYawPitch(190.0, 0.0)
        )
        val result = Adjacency.buildNeighbors(bases, hFovDeg = 51.5, vFovDeg = 66.0)
        assertTrue(result.addedBridgeEdges)

        // Verify all 4 nodes form one connected component via BFS.
        val visited = BooleanArray(4)
        val queue = ArrayDeque<Int>()
        visited[0] = true
        queue.addLast(0)
        while (queue.isNotEmpty()) {
            val u = queue.removeFirst()
            for (e in result.neighbors[u]) {
                if (!visited[e.id]) {
                    visited[e.id] = true
                    queue.addLast(e.id)
                }
            }
        }
        assertTrue(visited.all { it })
    }
}
