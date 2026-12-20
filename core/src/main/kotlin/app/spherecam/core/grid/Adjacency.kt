package app.spherecam.core.grid

import app.spherecam.core.math.Quat
import app.spherecam.core.math.Vec3
import app.spherecam.core.session.NeighborDto
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan

// Sample grid resolution used by the reference Python planner and overlap evaluator.
private const val OVERLAP_GRID_X = 24
private const val OVERLAP_GRID_Y = 18

// Minimum forward-component threshold avoiding division by zero behind the camera plane.
private const val RAY_Z_EPSILON = 1e-9

// Degrees-to-radians conversion factor (pi / 180).
private const val DEG_TO_RAD = PI / 180.0

// Quick-reject angular distance multiplier over max(hFov, vFov) before dense overlap sampling.
private const val QUICK_REJECT_FOV_MULTIPLIER = 1.1

// Default minimum symmetric overlap required for neighbor edges per CONTRACT session_json.
const val DEFAULT_MIN_NEIGHBOR_OVERLAP = 0.08

// Default maximum neighbor entries per frame per CONTRACT session_json.
const val DEFAULT_MAX_NEIGHBORS = 8

/**
 * Orthonormal camera basis vectors (`right`, `up`, `forward`) expressed in IMU world `W`.
 * Constructed directly from device orientation `R_W_from_D` so `right` aligns with portrait
 * horizontal FOV and `up` aligns with portrait vertical FOV.
 */
data class CameraBasis(
    val right: Vec3,
    val up: Vec3,
    val forward: Vec3
) {
    fun containsRay(ray: Vec3, tanHalfH: Double, tanHalfV: Double): Boolean {
        val z = ray.dot(forward)
        if (z <= RAY_Z_EPSILON) return false
        return abs(ray.dot(right) / z) <= tanHalfH && abs(ray.dot(up) / z) <= tanHalfV
    }

    companion object {
        /**
         * Builds a [CameraBasis] from Hamilton unit quaternion `R_W_from_D` (`right = R*(1,0,0)`,
         * `up = R*(0,1,0)`, `forward = R*(0,0,-1)`).
         */
        fun fromQuaternion(qWorldFromDevice: Quat): CameraBasis = CameraBasis(
            right = qWorldFromDevice.rotate(Vec3.UNIT_X).normalized(),
            up = qWorldFromDevice.rotate(Vec3.UNIT_Y).normalized(),
            forward = qWorldFromDevice.rotate(-Vec3.UNIT_Z).normalized()
        )

        /**
         * Builds a [CameraBasis] matching the reference planner's `basis(yaw_deg, pitch_deg)`
         * where world is `x` east, `y` north, `z` up, yaw is clockwise from `+Y`, and pitch `+` is up.
         */
        fun fromYawPitch(yawDeg: Double, pitchDeg: Double): CameraBasis {
            val y = yawDeg * DEG_TO_RAD
            val p = pitchDeg * DEG_TO_RAD
            val forward = Vec3(
                x = sin(y) * cos(p),
                y = cos(y) * cos(p),
                z = sin(p)
            )
            val right = Vec3(
                x = cos(y),
                y = -sin(y),
                z = 0.0
            )
            val up = right.cross(forward)
            return CameraBasis(right = right, up = up, forward = forward)
        }
    }
}

/**
 * Result of building the geometric neighbor graph across captured frames.
 */
data class AdjacencyResult(
    val neighbors: List<List<NeighborDto>>,
    val addedBridgeEdges: Boolean
)

/**
 * Geometric rectangular-FOV overlap evaluator and undirected neighbor-graph builder.
 */
object Adjacency {

    /**
     * Fraction of 24x18 pixel-centre rays from camera [a] that fall inside camera [b]'s
     * rectangular `[hFovDeg] x [vFovDeg]` field of view.
     */
    fun overlapFraction(
        a: CameraBasis,
        b: CameraBasis,
        hFovDeg: Double,
        vFovDeg: Double,
        gx: Int = OVERLAP_GRID_X,
        gy: Int = OVERLAP_GRID_Y
    ): Double {
        val tanHalfH = tan(hFovDeg * DEG_TO_RAD * 0.5)
        val tanHalfV = tan(vFovDeg * DEG_TO_RAD * 0.5)
        var hits = 0
        for (i in 0 until gx) {
            val ax = -1.0 + 2.0 * (i + 0.5) / gx
            for (j in 0 until gy) {
                val by = -1.0 + 2.0 * (j + 0.5) / gy
                val ray = a.forward + a.right * (ax * tanHalfH) + a.up * (by * tanHalfV)
                if (b.containsRay(ray, tanHalfH, tanHalfV)) {
                    hits++
                }
            }
        }
        return hits.toDouble() / (gx * gy).toDouble()
    }

    /**
     * Symmetrised overlap fraction `0.5 * (overlap(a, b) + overlap(b, a))`.
     */
    fun symmetricOverlap(
        a: CameraBasis,
        b: CameraBasis,
        hFovDeg: Double,
        vFovDeg: Double
    ): Double = 0.5 * (overlapFraction(a, b, hFovDeg, vFovDeg) + overlapFraction(b, a, hFovDeg, vFovDeg))

    /**
     * Builds symmetric, overlap-descending neighbor lists (up to [maxNeighbors] per node)
     * from [bases], enforcing global graph connectivity across components if needed.
     */
    fun buildNeighbors(
        bases: List<CameraBasis>,
        hFovDeg: Double,
        vFovDeg: Double,
        minOverlap: Double = DEFAULT_MIN_NEIGHBOR_OVERLAP,
        maxNeighbors: Int = DEFAULT_MAX_NEIGHBORS
    ): AdjacencyResult {
        val n = bases.size
        if (n == 0) return AdjacencyResult(emptyList(), addedBridgeEdges = false)
        if (n == 1) return AdjacencyResult(listOf(emptyList()), addedBridgeEdges = false)

        val maxRejectRad = QUICK_REJECT_FOV_MULTIPLIER * maxOf(hFovDeg, vFovDeg) * DEG_TO_RAD
        val symmetricCache = HashMap<Long, Double>()

        fun pairKey(i: Int, j: Int): Long {
            val lo = minOf(i, j).toLong()
            val hi = maxOf(i, j).toLong()
            return (lo shl 32) or (hi and 0xFFFFFFFFL)
        }

        fun pairOverlap(i: Int, j: Int): Double =
            symmetricCache.getOrPut(pairKey(i, j)) {
                symmetricOverlap(bases[i], bases[j], hFovDeg, vFovDeg)
            }

        // 1. Per-node strongest candidates passing quick-reject and minOverlap.
        val directedTop = Array<List<NeighborDto>>(n) { emptyList() }
        for (i in 0 until n) {
            val candidates = ArrayList<NeighborDto>()
            for (j in 0 until n) {
                if (i == j) continue
                if (bases[i].forward.angleTo(bases[j].forward) > maxRejectRad) continue
                val ov = pairOverlap(i, j)
                if (ov >= minOverlap) {
                    candidates.add(NeighborDto(id = j, overlap = ov))
                }
            }
            candidates.sortWith(compareByDescending<NeighborDto> { it.overlap }.thenBy { it.id })
            directedTop[i] = candidates.take(maxNeighbors)
        }

        // 2. Symmetrise: if a lists b, b lists a.
        val adj = Array<MutableMap<Int, Double>>(n) { LinkedHashMap() }
        for (i in 0 until n) {
            for (edge in directedTop[i]) {
                val j = edge.id
                adj[i][j] = edge.overlap
                adj[j][i] = edge.overlap
            }
        }

        // 3. Enforce maxNeighbors cap symmetrically where possible without disconnecting components.
        trimOverfullNodesSymmetrically(adj, maxNeighbors)

        // 4. Ensure graph connectivity across all captured nodes.
        val addedBridge = ensureConnected(adj, bases, ::pairOverlap)

        val sorted = adj.map { map ->
            map.entries
                .map { (id, overlap) -> NeighborDto(id = id, overlap = overlap) }
                .sortedWith(compareByDescending<NeighborDto> { it.overlap }.thenBy { it.id })
        }
        return AdjacencyResult(neighbors = sorted, addedBridgeEdges = addedBridge)
    }

    private fun trimOverfullNodesSymmetrically(
        adj: Array<MutableMap<Int, Double>>,
        maxNeighbors: Int
    ) {
        val n = adj.size
        while (true) {
            val overfullIdx = (0 until n).firstOrNull { adj[it].size > maxNeighbors } ?: return
            val candidates = adj[overfullIdx].entries
                .sortedWith(compareBy<Map.Entry<Int, Double>> { it.value }.thenByDescending { it.key })

            var removedAny = false
            for (entry in candidates) {
                val other = entry.key
                val overlap = entry.value
                adj[overfullIdx].remove(other)
                adj[other].remove(overfullIdx)
                if (isStillReachable(adj, overfullIdx, other)) {
                    removedAny = true
                    break
                } else {
                    // Removing this edge would disconnect components; restore it.
                    adj[overfullIdx][other] = overlap
                    adj[other][overfullIdx] = overlap
                }
            }
            if (!removedAny) return
        }
    }

    private fun ensureConnected(
        adj: Array<MutableMap<Int, Double>>,
        bases: List<CameraBasis>,
        pairOverlap: (Int, Int) -> Double
    ): Boolean {
        val n = adj.size
        val component = IntArray(n)
        var componentCount = labelComponents(adj, component)
        if (componentCount <= 1) return false

        var bridged = false
        while (componentCount > 1) {
            var bestU = -1
            var bestV = -1
            var bestOverlap = -1.0
            var bestAngle = Double.POSITIVE_INFINITY

            for (u in 0 until n) {
                for (v in (u + 1) until n) {
                    if (component[u] == component[v]) continue
                    val ov = pairOverlap(u, v)
                    val angle = bases[u].forward.angleTo(bases[v].forward)
                    if (ov > bestOverlap + RAY_Z_EPSILON ||
                        (abs(ov - bestOverlap) <= RAY_Z_EPSILON && angle < bestAngle)
                    ) {
                        bestOverlap = ov
                        bestAngle = angle
                        bestU = u
                        bestV = v
                    }
                }
            }

            if (bestU < 0 || bestV < 0) break
            adj[bestU][bestV] = bestOverlap
            adj[bestV][bestU] = bestOverlap
            bridged = true
            componentCount = labelComponents(adj, component)
        }
        return bridged
    }

    private fun labelComponents(adj: Array<MutableMap<Int, Double>>, outComponent: IntArray): Int {
        outComponent.fill(-1)
        val queue = ArrayDeque<Int>()
        var compId = 0
        for (start in adj.indices) {
            if (outComponent[start] != -1) continue
            outComponent[start] = compId
            queue.addLast(start)
            while (queue.isNotEmpty()) {
                val u = queue.removeFirst()
                for (v in adj[u].keys) {
                    if (outComponent[v] == -1) {
                        outComponent[v] = compId
                        queue.addLast(v)
                    }
                }
            }
            compId++
        }
        return compId
    }

    private fun isStillReachable(adj: Array<MutableMap<Int, Double>>, src: Int, dst: Int): Boolean {
        val visited = BooleanArray(adj.size)
        val queue = ArrayDeque<Int>()
        visited[src] = true
        queue.addLast(src)
        while (queue.isNotEmpty()) {
            val u = queue.removeFirst()
            if (u == dst) return true
            for (v in adj[u].keys) {
                if (!visited[v]) {
                    visited[v] = true
                    queue.addLast(v)
                }
            }
        }
        return false
    }
}
