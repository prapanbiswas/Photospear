package app.spherecam.core.stitch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class StitchReportTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun parsesFullCppReportJsonIncludingEffectivePlanAndWarnings() {
        val raw = """
            {
              "sessionId": "s_123",
              "status": "DONE",
              "errorCode": 0,
              "errorMessage": "",
              "stageTimingsMs": {
                "PREFLIGHT": 12.5,
                "BLEND": 1400.0
              },
              "totalElapsedMs": 4320.0,
              "peakRssMb": 248.6,
              "frameCount": 26,
              "pairCount": 60,
              "matchCount": 3100,
              "inlierCount": 2450,
              "usedFrameCount": 26,
              "warnings": ["UNCOVERED_CANVAS_REGIONS"],
              "uncoveredFraction": 0.032,
              "degradeLevel": 1,
              "effectivePlan": {
                "requestedCanvasW": 8192,
                "effectiveCanvasW": 6144,
                "effectiveCanvasH": 3072,
                "tileCoreW": 512,
                "tileCoreH": 512,
                "tileRows": 6,
                "tileCols": 12,
                "margin": 32,
                "numBands": 4,
                "seamFinder": "GC_CAP_GRAPH",
                "threads": 3,
                "featureMp": 2.0,
                "seamCanvasW": 1536,
                "overallPeakMb": 410.0
              }
            }
        """.trimIndent()

        val report = StitchReportParser.parse(raw)
        assertNotNull(report)
        assertEquals("s_123", report!!.sessionId)
        assertEquals("DONE", report.status)
        assertEquals(4320.0, report.resolvedElapsedMs, 0.001)
        assertEquals("4.3s", report.formattedElapsed())
        assertEquals("249 MB", report.formattedPeakRss())
        assertEquals(6144, report.resolvedCanvasWidth)
        assertEquals(3072, report.resolvedCanvasHeight)
        assertEquals(1, report.degradeLevel)
        assertEquals(listOf("UNCOVERED_CANVAS_REGIONS"), report.warnings)
    }

    @Test
    fun toleratesLegacyDurationMsAndCorruptOrMissingReports() {
        val fakeJson = """
            {
              "sessionId": "s_fake",
              "status": "DONE",
              "errorCode": 0,
              "durationMs": 75000,
              "degradeLevel": 0
            }
        """.trimIndent()
        val fakeReport = StitchReportParser.parse(fakeJson)
        assertNotNull(fakeReport)
        assertEquals("1m 15s", fakeReport!!.formattedElapsed())
        assertEquals("—", fakeReport.formattedPeakRss())

        assertNull(StitchReportParser.parse("{ not valid json"))
        assertNull(StitchReportParser.parse("   "))

        val dir = tempFolder.newFolder("s_missing")
        assertNull(StitchReportParser.readFromSessionDir(dir))
        File(dir, "stitch_report.json").writeText("{ corrupt")
        assertNull(StitchReportParser.readFromSessionDir(dir))
    }
}
