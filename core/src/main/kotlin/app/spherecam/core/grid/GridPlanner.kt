package app.spherecam.core.grid

import app.spherecam.core.settings.GridDensity
import kotlin.math.abs
import kotlin.math.ceil

// Accepted camera field-of-view range in degrees for spherical grid planning.
private const val MIN_FOV_DEG = 20.0
private const val MAX_FOV_DEG = 140.0

// Pole pitch magnitudes in degrees.
private const val ZENITH_PITCH_DEG = 90.0
private const val NADIR_PITCH_DEG = -90.0

// Ring index assigned to the nadir pole matching the Python reference planner.
private const val NADIR_RING_INDEX = -1

// Minimum nodes per horizontal elevation ring and hard upper bound per requirement.
private const val MIN_NODES_PER_RING = 3
private const val MAX_NODES_PER_RING = 64

// Ceiling epsilon matching the reference Python planner (`math.ceil(p_last / step_v - 1e-9)`).
private const val CEIL_EPSILON = 1e-9

// Full-circle degrees for yaw wrap-around normalization.
private const val FULL_CIRCLE_DEG = 360.0
private const val HALF_CIRCLE_DEG = 180.0

// Overlap targets mapped from GridDensity per CONTRACT runtime/grid rules.
private const val OVERLAP_NORMAL = 0.30
private const val OVERLAP_DENSE = 0.40

/**
 * 1:1 Kotlin port of the reference spherical grid planner with deterministic serpentine capture order.
 */
object GridPlanner {

    fun overlapFor(density: GridDensity): Double = when (density) {
        GridDensity.NORMAL -> OVERLAP_NORMAL
        GridDensity.DENSE -> OVERLAP_DENSE
    }

    fun plan(
        portraitHFovDeg: Double,
        portraitVFovDeg: Double,
        density: GridDensity
    ): GridPlan = plan(portraitHFovDeg, portraitVFovDeg, overlapFor(density))

    fun plan(
        portraitHFovDeg: Double,
        portraitVFovDeg: Double,
        overlapTarget: Double = OVERLAP_NORMAL
    ): GridPlan {
        require(portraitHFovDeg.isFinite() && portraitHFovDeg in MIN_FOV_DEG..MAX_FOV_DEG) {
            "portraitHFovDeg=$portraitHFovDeg outside allowed [$MIN_FOV_DEG, $MAX_FOV_DEG] range"
        }
        require(portraitVFovDeg.isFinite() && portraitVFovDeg in MIN_FOV_DEG..MAX_FOV_DEG) {
            "portraitVFovDeg=$portraitVFovDeg outside allowed [$MIN_FOV_DEG, $MAX_FOV_DEG] range"
        }
        require(overlapTarget.isFinite() && overlapTarget > 0.0 && overlapTarget < 1.0) {
            "overlapTarget=$overlapTarget must be in (0, 1)"
        }

        val stepV = portraitVFovDeg * (1.0 - overlapTarget)
        val pLast = ZENITH_PITCH_DEG - stepV
        val nUp = maxOf(1, ceil(pLast / stepV - CEIL_EPSILON).toInt())
        val ups = (1..nUp).map { k -> pLast * k / nUp.toDouble() }
        val pitches = ups.reversed().map { -it } + listOf(0.0) + ups
        val horizonRingIdx = pitches.indexOf(0.0)

        val nodes = ArrayList<GridNode>()
        var nextId = 0

        for ((ri, pitch) in pitches.withIndex()) {
            var count = MIN_NODES_PER_RING
            while (true) {
                if (count > MAX_NODES_PER_RING) {
                    throw IllegalStateException(
                        "Ring node count exceeded cap $MAX_NODES_PER_RING for h=$portraitHFovDeg, v=$portraitVFovDeg, overlap=$overlapTarget, pitch=$pitch"
                    )
                }
                val step = FULL_CIRCLE_DEG / count
                val b0 = CameraBasis.fromYawPitch(0.0, pitch)
                val b1 = CameraBasis.fromYawPitch(step, pitch)
                if (Adjacency.symmetricOverlap(b0, b1, portraitHFovDeg, portraitVFovDeg) >= overlapTarget) {
                    break
                }
                count++
            }
            // Horizon ring keeps a node at yaw 0; odd rings relative to horizon are staggered by half a step.
            val staggerOffset = if ((ri - horizonRingIdx) % 2 != 0) FULL_CIRCLE_DEG / count / 2.0 else 0.0
            for (k in 0 until count) {
                val yaw = normalizeYaw((k * FULL_CIRCLE_DEG / count) + staggerOffset)
                nodes.add(
                    GridNode(
                        id = nextId++,
                        nodeId = GridNode.formatNodeId(ri, k),
                        ring = ri,
                        index = k,
                        yawDeg = yaw,
                        pitchDeg = pitch
                    )
                )
            }
        }

        val zenithRing = pitches.size
        nodes.add(
            GridNode(
                id = nextId++,
                nodeId = GridNode.formatNodeId(zenithRing, 0),
                ring = zenithRing,
                index = 0,
                yawDeg = 0.0,
                pitchDeg = ZENITH_PITCH_DEG
            )
        )
        nodes.add(
            GridNode(
                id = nextId,
                nodeId = GridNode.formatNodeId(NADIR_RING_INDEX, 0),
                ring = NADIR_RING_INDEX,
                index = 0,
                yawDeg = 0.0,
                pitchDeg = NADIR_PITCH_DEG
            )
        )

        val order = buildCaptureOrder(nodes, pitches, horizonRingIdx, zenithRing)
        return GridPlan(
            nodes = nodes,
            order = order,
            portraitHFovDeg = portraitHFovDeg,
            portraitVFovDeg = portraitVFovDeg,
            overlapTarget = overlapTarget
        )
    }

    /**
     * Deterministic serpentine capture order:
     * 1. Horizon ring (ascending yaw from yaw 0)
     * 2. Upper rings by ascending pitch
     * 3. Zenith
     * 4. Lower rings by ascending |pitch|
     * 5. Nadir
     * Within each ring, starts at the node nearest the previous target's yaw and alternates direction.
     */
    private fun buildCaptureOrder(
        nodes: List<GridNode>,
        pitches: List<Double>,
        horizonRingIdx: Int,
        zenithRing: Int
    ): List<Int> {
        val byRing = nodes.groupBy { it.ring }
        val order = ArrayList<Int>(nodes.size)

        // 1. Horizon ring: ascending yaw from yaw 0.
        val horizonNodes = byRing[horizonRingIdx].orEmpty().sortedBy { it.yawDeg }
        for (node in horizonNodes) {
            order.add(node.id)
        }
        var prevYaw = horizonNodes.lastOrNull()?.yawDeg ?: 0.0
        var ascending = false // Alternate direction on the next ring.

        // 2. Upper rings by ascending pitch.
        val upperRings = ((horizonRingIdx + 1) until pitches.size)
        for (ringIdx in upperRings) {
            val ringNodes = byRing[ringIdx].orEmpty().sortedBy { it.yawDeg }
            if (ringNodes.isNotEmpty()) {
                prevYaw = appendSerpentineRing(ringNodes, prevYaw, ascending, order)
                ascending = !ascending
            }
        }

        // 3. Zenith.
        for (node in byRing[zenithRing].orEmpty()) {
            order.add(node.id)
        }

        // 4. Lower rings by ascending |pitch| (downwards from horizon: horizonRingIdx - 1 down to 0).
        for (ringIdx in (horizonRingIdx - 1) downTo 0) {
            val ringNodes = byRing[ringIdx].orEmpty().sortedBy { it.yawDeg }
            if (ringNodes.isNotEmpty()) {
                prevYaw = appendSerpentineRing(ringNodes, prevYaw, ascending, order)
                ascending = !ascending
            }
        }

        // 5. Nadir.
        for (node in byRing[NADIR_RING_INDEX].orEmpty()) {
            order.add(node.id)
        }

        return order
    }

    private fun appendSerpentineRing(
        sortedRingNodes: List<GridNode>,
        prevYaw: Double,
        ascending: Boolean,
        outOrder: MutableList<Int>
    ): Double {
        val count = sortedRingNodes.size
        val startPos = sortedRingNodes.indices.minWith(
            compareBy<Int> { angularDistanceDeg(sortedRingNodes[it].yawDeg, prevYaw) }
                .thenBy { sortedRingNodes[it].yawDeg }
        )
        val step = if (ascending) 1 else -1
        var lastYaw = prevYaw
        for (offset in 0 until count) {
            val idx = ((startPos + offset * step) % count + count) % count
            val node = sortedRingNodes[idx]
            outOrder.add(node.id)
            lastYaw = node.yawDeg
        }
        return lastYaw
    }

    private fun normalizeYaw(yawDeg: Double): Double {
        val mod = yawDeg % FULL_CIRCLE_DEG
        return if (mod < 0.0) mod + FULL_CIRCLE_DEG else if (mod == -0.0) 0.0 else mod
    }

    private fun angularDistanceDeg(aDeg: Double, bDeg: Double): Double {
        val wrapped = ((aDeg - bDeg) % FULL_CIRCLE_DEG + FULL_CIRCLE_DEG) % FULL_CIRCLE_DEG
        return if (wrapped > HALF_CIRCLE_DEG) FULL_CIRCLE_DEG - wrapped else wrapped
    }
}
