package app.spherecam.core.grid

/**
 * Planned spherical capture target node in the portrait capture grid.
 *
 * @property id Sequential node identifier matching its index in [GridPlan.nodes].
 * @property nodeId Stable ring/column label formatted as `r<ring>c<index>` per CONTRACT `session_json`.
 * @property ring Ring index (`-1` for nadir, `0..n-1` for elevation rings, `n` for zenith).
 * @property index Zero-based node index within [ring].
 * @property yawDeg Target heading clockwise from the capture start heading (`[0, 360)`).
 * @property pitchDeg Target elevation above the horizon in degrees (`[-90, 90]`, `+` is up).
 */
data class GridNode(
    val id: Int,
    val nodeId: String,
    val ring: Int,
    val index: Int,
    val yawDeg: Double,
    val pitchDeg: Double
) {
    companion object {
        fun formatNodeId(ring: Int, index: Int): String = "r${ring}c${index}"
    }
}

/**
 * Complete planned capture sphere together with its deterministic serpentine visit [order].
 */
data class GridPlan(
    val nodes: List<GridNode>,
    val order: List<Int>,
    val portraitHFovDeg: Double,
    val portraitVFovDeg: Double,
    val overlapTarget: Double
)
