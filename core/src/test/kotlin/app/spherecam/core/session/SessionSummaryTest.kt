package app.spherecam.core.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionSummaryTest {

    @Test
    fun statusTerminalAndStitchableFlagsMatchContract() {
        assertFalse(SessionStatus.CAPTURING.isTerminal)
        assertFalse(SessionStatus.CAPTURED.isTerminal)
        assertFalse(SessionStatus.QUEUED.isTerminal)
        assertFalse(SessionStatus.STITCHING.isTerminal)
        assertTrue(SessionStatus.DONE.isTerminal)
        assertTrue(SessionStatus.FAILED.isTerminal)
        assertTrue(SessionStatus.CANCELLED.isTerminal)

        assertFalse(SessionStatus.CAPTURING.isStitchable)
        assertFalse(SessionStatus.QUEUED.isStitchable)
        assertFalse(SessionStatus.STITCHING.isStitchable)
        assertTrue(SessionStatus.CAPTURED.isStitchable)
        assertTrue(SessionStatus.FAILED.isStitchable)
        assertTrue(SessionStatus.CANCELLED.isStitchable)
        assertTrue(SessionStatus.DONE.isStitchable)
    }

    @Test
    fun coverageHandlesNullZeroPartialAndOverflow() {
        assertNull(summary(frameCount = 5, planned = null).coverage)
        assertNull(summary(frameCount = 5, planned = 0).coverage)
        assertNull(summary(frameCount = 5, planned = -3).coverage)
        assertEquals(0f, summary(frameCount = 0, planned = 26).coverage!!, 0.0001f)
        assertEquals(0.5f, summary(frameCount = 13, planned = 26).coverage!!, 0.0001f)
        assertEquals(1f, summary(frameCount = 30, planned = 26).coverage!!, 0.0001f)
    }

    private fun summary(frameCount: Int, planned: Int?) = SessionSummary(
        sessionId = "s1",
        createdAtEpochMs = 1_700_000_000_000L,
        status = SessionStatus.CAPTURED,
        frameCount = frameCount,
        plannedFrameCount = planned,
        outputWidth = null,
        outputHeight = null,
        thumbPath = null,
        viewerProxyPath = null
    )
}
