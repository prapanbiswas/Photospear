package app.spherecam.core.grid

import app.spherecam.core.math.Vec3
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

// Default Fibonacci sphere sample count specified in prompt 07 requirement 3.
const val DEFAULT_COVERAGE_SAMPLES = 20_000

// Maximum number of uncovered hole clusters returned to the UI.
private const val MAX_REPORTED_HOLES = 8

// Angular merge threshold in degrees for greedy hole clustering before capping to 8 clusters.
private const val HOLE_CLUSTER_RADIUS_DEG = 25.0

// Golden angle in radians = pi * (3 - sqrt(5)) for uniform Fibonacci sphere sampling.
private val GOLDEN_ANGLE_RAD = PI * (3.0 - sqrt(5.0))

private const val DEG_TO_RAD = PI / 180.0
private const val RAD_TO_DEG = 180.0 / PI
private const val FULL_CIRCLE_DEG = 360.0

/**
 * Uncovered sphere region centroid reported to the missing-areas capture UI.
 */
data class CoverageHole(
    val yawDeg: Double,
    val pitchDeg: Double,
    val sampleCount: Int
)

/**
 * Full-sphere coverage summary computed on a deterministic Fibonacci sphere.
 */
data class CoverageReport(
    val uncoveredFraction: Double,
    val singleCoverageFraction: Double,
    val holes: List<CoverageHole>
)

/**
 * Evaluates full-sphere camera coverage and clusters uncovered regions into missing-area hints.
 */
object CoverageChecker {

    fun check(
        bases: List<CameraBasis>,
        hFovDeg: Double,
        vFovDeg: Double,
        samples: Int = DEFAULT_COVERAGE_SAMPLES
    ): CoverageReport {
        require(samples > 0) { "samples=$samples must be > 0" }
        val tanHalfH = tan(hFovDeg * DEG_TO_RAD * 0.5)
        val tanHalfV = tan(vFovDeg * DEG_TO_RAD * 0.5)

        var uncoveredCount = 0
        var singleCount = 0
        val uncoveredRays = ArrayList<Vec3>()

        for (i in 0 until samples) {
            val z = 1.0 - 2.0 * (i + 0.5) / samples
            val radius = sqrt((1.0 - z * z).coerceAtLeast(0.0))
            val theta = GOLDEN_ANGLE_RAD * i
            val ray = Vec3(
                x = radius * cos(theta),
                y = radius * sin(theta),
                z = z
            )

            var hits = 0
            for (basis in bases) {
                if (basis.containsRay(ray, tanHalfH, tanHalfV)) {
                    hits++
                }
            }
            if (hits == 0) {
                uncoveredCount++
                uncoveredRays.add(ray)
            } else if (hits == 1) {
                singleCount++
            }
        }

        val holes = clusterUncoveredRays(uncoveredRays)
        return CoverageReport(
            uncoveredFraction = uncoveredCount.toDouble() / samples.toDouble(),
            singleCoverageFraction = singleCount.toDouble() / samples.toDouble(),
            holes = holes
        )
    }

    private fun clusterUncoveredRays(uncoveredRays: List<Vec3>): List<CoverageHole> {
        if (uncoveredRays.isEmpty()) return emptyList()

        data class Cluster(var sum: Vec3, var count: Int) {
            val center: Vec3 get() = sum.normalized()
        }

        val radiusRad = HOLE_CLUSTER_RADIUS_DEG * DEG_TO_RAD
        val clusters = ArrayList<Cluster>()

        for (ray in uncoveredRays) {
            var bestIdx = -1
            var bestAngle = Double.POSITIVE_INFINITY
            for (idx in clusters.indices) {
                val angle = ray.angleTo(clusters[idx].center)
                if (angle < bestAngle) {
                    bestAngle = angle
                    bestIdx = idx
                }
            }
            if (bestIdx >= 0 && bestAngle <= radiusRad) {
                val c = clusters[bestIdx]
                c.sum = c.sum + ray
                c.count++
            } else {
                clusters.add(Cluster(sum = ray, count = 1))
            }
        }

        while (clusters.size > MAX_REPORTED_HOLES) {
            var mergeI = 0
            var mergeJ = 1
            var minAngle = Double.POSITIVE_INFINITY
            for (i in clusters.indices) {
                for (j in (i + 1) until clusters.size) {
                    val angle = clusters[i].center.angleTo(clusters[j].center)
                    if (angle < minAngle) {
                        minAngle = angle
                        mergeI = i
                        mergeJ = j
                    }
                }
            }
            clusters[mergeI].sum = clusters[mergeI].sum + clusters[mergeJ].sum
            clusters[mergeI].count += clusters[mergeJ].count
            clusters.removeAt(mergeJ)
        }

        return clusters
            .sortedByDescending { it.count }
            .map { cluster ->
                val c = cluster.center
                val yawRaw = atan2(c.x, c.y) * RAD_TO_DEG
                val yawDeg = ((yawRaw % FULL_CIRCLE_DEG) + FULL_CIRCLE_DEG) % FULL_CIRCLE_DEG
                val pitchDeg = asin(c.z.coerceIn(-1.0, 1.0)) * RAD_TO_DEG
                CoverageHole(
                    yawDeg = yawDeg,
                    pitchDeg = pitchDeg,
                    sampleCount = cluster.count
                )
            }
    }
}
