package app.spherecam.core.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StoragePlanTest {

    @Test
    fun requiredForCapture_28FramesAt4000x3000_exactBytes() {
        val expectedBytes = 28L * (4000L * 3000L / 2L) * 5L / 4L + 150L * 1024L * 1024L
        assertEquals(367_286_400L, expectedBytes)
        assertEquals(expectedBytes, StoragePlan.requiredForCapture(28, 4000, 3000))
    }

    @Test
    fun requiredForCapture_zeroOrNegativeInputs_returnsHeadroomOnly() {
        val headroom = 150L * 1024L * 1024L
        assertEquals(headroom, StoragePlan.requiredForCapture(0, 4000, 3000))
        assertEquals(headroom, StoragePlan.requiredForCapture(-4, 4000, 3000))
        assertEquals(headroom, StoragePlan.requiredForCapture(28, 0, 3000))
        assertEquals(headroom, StoragePlan.requiredForCapture(28, 4000, -1))
    }

    @Test
    fun hasEnoughToStart_boundaryJustBelowAndExact() {
        val needed = StoragePlan.requiredForCapture(28, 4000, 3000)
        assertFalse(StoragePlan.hasEnoughToStart(needed - 1L, 28, 4000, 3000))
        assertTrue(StoragePlan.hasEnoughToStart(needed, 28, 4000, 3000))
        assertTrue(StoragePlan.hasEnoughToStart(needed + 1L, 28, 4000, 3000))
    }

    @Test
    fun hasEnoughForNextShot_60MbBoundary() {
        val threshold = 60L * 1024L * 1024L
        assertEquals(threshold, StoragePlan.MIN_FREE_BEFORE_SHOT_BYTES)
        assertFalse(StoragePlan.hasEnoughForNextShot(threshold - 1L))
        assertTrue(StoragePlan.hasEnoughForNextShot(threshold))
        assertTrue(StoragePlan.hasEnoughForNextShot(threshold + 1L))
    }

    @Test
    fun hdrMode_triplesFrameEstimateAndNextShotThreshold() {
        val normalNeeded = StoragePlan.requiredForCapture(28, 4000, 3000, hdr = false)
        val hdrNeeded = StoragePlan.requiredForCapture(28, 4000, 3000, hdr = true)
        val framesPartNormal = normalNeeded - StoragePlan.START_HEADROOM_BYTES
        val framesPartHdr = hdrNeeded - StoragePlan.START_HEADROOM_BYTES
        assertEquals(framesPartNormal * 3L, framesPartHdr)
        assertFalse(StoragePlan.hasEnoughToStart(hdrNeeded - 1L, 28, 4000, 3000, hdr = true))
        assertTrue(StoragePlan.hasEnoughToStart(hdrNeeded, 28, 4000, 3000, hdr = true))

        val hdrShotThreshold = StoragePlan.MIN_FREE_BEFORE_SHOT_BYTES * 3L
        assertFalse(StoragePlan.hasEnoughForNextShot(hdrShotThreshold - 1L, hdr = true))
        assertTrue(StoragePlan.hasEnoughForNextShot(hdrShotThreshold, hdr = true))
    }
}
