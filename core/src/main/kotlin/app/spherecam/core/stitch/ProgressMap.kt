package app.spherecam.core.stitch

// Overall progress is represented in integer tenths of percent (0..1000 == 0.0%..100.0%).
private const val TENTHS_TOTAL = 1000
private const val TENTHS_PER_PERCENT = 10

// HDR factor applied to the 8 non-HDR stages when HDR_FUSE takes 20% (= 200 tenths).
private const val HDR_SCALE_NUMERATOR = 4
private const val HDR_SCALE_DENOMINATOR = 5

/**
 * Computes monotonic overall stitch progress in tenths of percent (`0..1000`) from a stage id and
 * per-stage completion (`0..1000`) using CONTRACT `jni_api` weights.
 */
object ProgressMap {

    /**
     * Exact integer weight in tenths of percent (`0..1000`) for [stage] given [hdr] mode.
     * Both `hdr = false` and `hdr = true` sum to exactly 1000 tenths.
     */
    fun stageWeightTenths(stage: StitchStage, hdr: Boolean): Int {
        return if (!hdr) {
            if (stage == StitchStage.HDR_FUSE) 0 else stage.baseWeightPercent * TENTHS_PER_PERCENT
        } else {
            if (stage == StitchStage.HDR_FUSE) {
                stage.baseWeightPercent * TENTHS_PER_PERCENT
            } else {
                // 0.8 * baseWeightPercent in tenths == baseWeightPercent * 10 * 4 / 5 = baseWeightPercent * 8.
                (stage.baseWeightPercent * TENTHS_PER_PERCENT * HDR_SCALE_NUMERATOR) / HDR_SCALE_DENOMINATOR
            }
        }
    }

    /**
     * Cumulative overall tenths completed at the beginning of [stage].
     */
    fun stageStartTenths(stage: StitchStage, hdr: Boolean): Int {
        var sum = 0
        for (entry in StitchStage.entries) {
            if (entry.id < stage.id) {
                sum += stageWeightTenths(entry, hdr)
            }
        }
        return sum
    }

    fun overallTenths(stageId: Int, stageTenths: Int, hdr: Boolean): Int {
        if (stageId < 0) return 0
        if (stageId > StitchStage.FINALIZE.id) return TENTHS_TOTAL
        val stage = StitchStage.fromId(stageId)
        val clampedStageTenths = stageTenths.coerceIn(0, TENTHS_TOTAL)
        val start = stageStartTenths(stage, hdr)
        val weight = stageWeightTenths(stage, hdr)
        val contribution = (weight * clampedStageTenths) / TENTHS_TOTAL
        return (start + contribution).coerceIn(0, TENTHS_TOTAL)
    }
}
