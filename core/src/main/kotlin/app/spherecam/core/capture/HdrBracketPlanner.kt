package app.spherecam.core.capture

import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

// Standard 3-shot HDR exposure bracket offsets in EV stops (Prompt 24 Section 2).
private val HDR_BRACKET_STOPS = doubleArrayOf(-2.0, 0.0, 2.0)

// Tolerance above which quantization counts as hardware range clamping (1/20 EV stop).
private const val EV_CLAMP_TOLERANCE = 0.05

// Fallback anchor exposure time (1/100 s) when live AE telemetry is unavailable.
private const val FALLBACK_EXPOSURE_NS = 10_000_000L

// Fallback anchor sensitivity when live AE telemetry is unavailable.
private const val FALLBACK_ISO = 100

/**
 * Hardware bracket control strategy supported by the active Camera2 device.
 */
enum class HdrMode {
    MANUAL_SENSOR,
    AE_COMPENSATION
}

/**
 * Camera2 exposure, sensitivity, and AE-compensation limits consumed by [HdrBracketPlanner].
 */
data class HdrDeviceLimits(
    val mode: HdrMode,
    val exposureRangeNs: LongRange = 100_000L..1_000_000_000L,
    val isoRange: IntRange = 50..3200,
    val maxFrameDurationNs: Long? = null,
    val aeCompRange: IntRange = 0..0,
    val aeCompStepStops: Double = 0.0
)

/**
 * Single planned exposure step within a 3-shot (−2 EV, 0 EV, +2 EV) HDR bracket.
 */
data class HdrBracketShot(
    val evStops: Double,
    val achievedEvStops: Double,
    val exposureNs: Long,
    val iso: Int,
    val aeCompIndex: Int,
    val exceedsBlurBudget: Boolean,
    val isClamped: Boolean
)

/**
 * Complete 3-shot HDR bracket plan emitted for one captured node.
 */
data class HdrBracketPlan(
    val mode: HdrMode,
    val blurLimitExposureNs: Long,
    val shots: List<HdrBracketShot>
) {
    val hasClampedShot: Boolean
        get() = shots.any { it.isClamped }

    val positiveExceedsBlurBudget: Boolean
        get() = shots.any { it.evStops > 0.0 && it.exceedsBlurBudget }
}

/**
 * Pure planner computing 3-shot HDR exposure brackets (−2 EV, 0 EV, +2 EV) from live AE
 * metadata, device sensor/AE limits, and [BlurBudget] motion-blur ceilings.
 */
object HdrBracketPlanner {

    fun plan(
        baseExposureNs: Long,
        baseIso: Int,
        fxPx: Double,
        limits: HdrDeviceLimits
    ): HdrBracketPlan {
        val rawBlurLimitNs = BlurBudget.maxExposureNsForFloor(fxPx)
        val effectiveBlurLimitNs = if (rawBlurLimitNs > 0L) rawBlurLimitNs else Long.MAX_VALUE

        val shots = when (limits.mode) {
            HdrMode.MANUAL_SENSOR -> planManual(
                baseExposureNs = baseExposureNs,
                baseIso = baseIso,
                blurLimitNs = effectiveBlurLimitNs,
                limits = limits
            )

            HdrMode.AE_COMPENSATION -> planAeCompensation(
                baseExposureNs = baseExposureNs,
                blurLimitNs = effectiveBlurLimitNs,
                limits = limits
            )
        }

        return HdrBracketPlan(
            mode = limits.mode,
            blurLimitExposureNs = rawBlurLimitNs,
            shots = shots
        )
    }

    private fun planManual(
        baseExposureNs: Long,
        baseIso: Int,
        blurLimitNs: Long,
        limits: HdrDeviceLimits
    ): List<HdrBracketShot> {
        val minExp = limits.exposureRangeNs.first.coerceAtLeast(1L)
        val maxFrameDur = limits.maxFrameDurationNs ?: Long.MAX_VALUE
        val deviceMaxExp = min(limits.exposureRangeNs.last, maxFrameDur).coerceAtLeast(minExp)

        val minIso = limits.isoRange.first.coerceAtLeast(1)
        val maxIso = limits.isoRange.last.coerceAtLeast(minIso)

        val rawExp = if (baseExposureNs > 0L) baseExposureNs else FALLBACK_EXPOSURE_NS
        val rawIso = if (baseIso > 0) baseIso else FALLBACK_ISO

        val anchorExp = rawExp.coerceIn(minExp, deviceMaxExp)
        val anchorIso = rawIso.coerceIn(minIso, maxIso)
        val anchorProduct = anchorExp.toDouble() * anchorIso.toDouble()

        val negativeZeroMaxExp = min(deviceMaxExp, blurLimitNs).coerceAtLeast(minExp)

        return HDR_BRACKET_STOPS.map { targetEv ->
            val shotMaxExp = if (targetEv <= 0.0) negativeZeroMaxExp else deviceMaxExp
            val desiredProduct = anchorProduct * 2.0.pow(targetEv)

            // Allocate EV changes to exposure time first within the frame's ceiling, keeping base ISO.
            val chosenExp = (desiredProduct / anchorIso.toDouble())
                .roundToLong()
                .coerceIn(minExp, shotMaxExp)

            // Absorb any remaining stops (from blur/hardware caps) via sensitivity.
            val chosenIso = (desiredProduct / chosenExp.toDouble())
                .roundToInt()
                .coerceIn(minIso, maxIso)

            val achievedProduct = chosenExp.toDouble() * chosenIso.toDouble()
            val achievedEv = log2(achievedProduct / anchorProduct)
            val exceedsBlur = chosenExp > blurLimitNs
            val clamped = abs(achievedEv - targetEv) > EV_CLAMP_TOLERANCE

            HdrBracketShot(
                evStops = targetEv,
                achievedEvStops = achievedEv,
                exposureNs = chosenExp,
                iso = chosenIso,
                aeCompIndex = 0,
                exceedsBlurBudget = exceedsBlur,
                isClamped = clamped
            )
        }
    }

    private fun planAeCompensation(
        baseExposureNs: Long,
        blurLimitNs: Long,
        limits: HdrDeviceLimits
    ): List<HdrBracketShot> {
        val minComp = minOf(limits.aeCompRange.first, limits.aeCompRange.last)
        val maxComp = maxOf(limits.aeCompRange.first, limits.aeCompRange.last)
        val step = limits.aeCompStepStops

        return HDR_BRACKET_STOPS.map { targetEv ->
            val index = if (step > 0.0 && step.isFinite()) {
                (targetEv / step).roundToInt().coerceIn(minComp, maxComp)
            } else {
                0
            }
            val achievedEv = if (step > 0.0 && step.isFinite()) index * step else 0.0
            val estimatedExp = if (baseExposureNs > 0L) {
                baseExposureNs.toDouble() * 2.0.pow(achievedEv)
            } else {
                0.0
            }
            val exceedsBlur = blurLimitNs != Long.MAX_VALUE &&
                estimatedExp > blurLimitNs.toDouble()
            val clamped = abs(achievedEv - targetEv) > EV_CLAMP_TOLERANCE

            HdrBracketShot(
                evStops = targetEv,
                achievedEvStops = achievedEv,
                exposureNs = 0L,
                iso = 0,
                aeCompIndex = index,
                exceedsBlurBudget = exceedsBlur,
                isClamped = clamped
            )
        }
    }
}
