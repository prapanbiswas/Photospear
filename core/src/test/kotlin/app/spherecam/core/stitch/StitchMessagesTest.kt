package app.spherecam.core.stitch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StitchMessagesTest {

    @Test
    fun mapsEveryErrorCodeToNonBlankExplanationAndSuggestedAction() {
        for (code in StitchErrorCode.entries) {
            val notice = StitchMessages.forError(code, canvasWidth = 8192)
            assertEquals(code, notice.code)
            assertTrue("Missing explanation for $code", notice.explanation.isNotBlank())
            if (code != StitchErrorCode.OK) {
                assertTrue("Missing suggestedAction for $code", notice.suggestedAction.isNotBlank())
            }
        }
    }

    @Test
    fun formatsNoSpaceWithExactRequiredGbFromNativeDetailOrCanvasFallback() {
        val fromNative = StitchMessages.forError(
            code = StitchErrorCode.NO_SPACE,
            detail = "Insufficient free storage: available=400 MiB, required=1850 MiB",
            canvasWidth = 4096
        )
        assertEquals(1.9, fromNative.requiredSpaceGb!!, 0.01)
        assertTrue(fromNative.suggestedAction.contains("1.9 GB"))

        val fromFallback = StitchMessages.forError(
            code = StitchErrorCode.NO_SPACE,
            detail = null,
            canvasWidth = 4096
        )
        assertTrue(fromFallback.requiredSpaceGb!! >= 1.0)
        assertTrue(fromFallback.suggestedAction.contains("GB"))
    }

    @Test
    fun mapsAllReportWarningsIncludingUncoveredPercentageAndDeduplicates() {
        val notices = StitchMessages.forReportWarnings(
            warnings = listOf(
                "IMU_ONLY_ALIGNMENT",
                "FRAME_MOSTLY_HIDDEN",
                "UNCOVERED_CANVAS_REGIONS",
                "IMU_ONLY_ALIGNMENT",
                "FOCAL_CLAMPED_TO_SEED",
                "COMPONENT_FALLBACK_IMU"
            ),
            uncoveredFraction = 0.074
        )
        assertEquals(5, notices.size)
        assertEquals("IMU_ONLY_ALIGNMENT", notices[0].code)
        assertEquals("FRAME_MOSTLY_HIDDEN", notices[1].code)
        assertEquals("UNCOVERED_CANVAS_REGIONS", notices[2].code)
        assertTrue(notices[2].message.contains("7.4%"))

        val tiny = StitchMessages.forReportWarnings(
            warnings = listOf("UNCOVERED_CANVAS_REGIONS"),
            uncoveredFraction = 0.004
        ).single()
        assertTrue(tiny.message.contains("<1%"))
    }
}
