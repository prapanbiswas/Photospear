package app.spherecam.core.stitch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProgressMapTest {

    @Test
    fun weightsSumTo1000TenthsWithAndWithoutHdr() {
        val sumNoHdr = StitchStage.entries.sumOf { ProgressMap.stageWeightTenths(it, hdr = false) }
        val sumHdr = StitchStage.entries.sumOf { ProgressMap.stageWeightTenths(it, hdr = true) }

        assertEquals(1000, sumNoHdr)
        assertEquals(1000, sumHdr)
        assertEquals(0, ProgressMap.stageWeightTenths(StitchStage.HDR_FUSE, hdr = false))
        assertEquals(200, ProgressMap.stageWeightTenths(StitchStage.HDR_FUSE, hdr = true))
    }

    @Test
    fun allStagesCompleteReaches1000() {
        assertEquals(1000, ProgressMap.overallTenths(StitchStage.FINALIZE.id, 1000, hdr = false))
        assertEquals(1000, ProgressMap.overallTenths(StitchStage.FINALIZE.id, 1000, hdr = true))
    }

    @Test
    fun stageJumpFromCheckpointProducesExactEndOfPreviousStages() {
        // Without HDR: PREFLIGHT(10) + FEATURES(200) + MATCHING(100) + ALIGNMENT(50) + SEAMS(100) = 460
        assertEquals(460, ProgressMap.overallTenths(StitchStage.BLEND.id, 0, hdr = false))
        assertEquals(660, ProgressMap.overallTenths(StitchStage.BLEND.id, 500, hdr = false))
        assertEquals(860, ProgressMap.overallTenths(StitchStage.BLEND.id, 1000, hdr = false))

        // With HDR: PREFLIGHT(8) + HDR(200) + FEATURES(160) + MATCHING(80) + ALIGNMENT(40) + SEAMS(80) = 568
        assertEquals(568, ProgressMap.overallTenths(StitchStage.BLEND.id, 0, hdr = true))
        assertEquals(888, ProgressMap.overallTenths(StitchStage.BLEND.id, 1000, hdr = true))
    }

    @Test
    fun progressIsMonotonicAcrossAllStagesAndClamped() {
        for (hdr in listOf(false, true)) {
            var prev = 0
            for (stage in StitchStage.entries) {
                for (t in 0..1000 step 100) {
                    val value = ProgressMap.overallTenths(stage.id, t, hdr = hdr)
                    assertTrue(
                        "Progress went backward at stage=${stage.name} t=$t hdr=$hdr: $value < $prev",
                        value >= prev
                    )
                    prev = value
                }
            }
            assertEquals(1000, prev)
        }
        assertEquals(0, ProgressMap.overallTenths(-1, 500, hdr = false))
        assertEquals(1000, ProgressMap.overallTenths(99, 0, hdr = false))
    }
}
