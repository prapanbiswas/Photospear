package app.spherecam.stitcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RollingStitchLoggerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun rotatesLogAtMaxBytesAndKeepsOnlyTwoBoundedFiles() {
        val logsDir = tempFolder.newFolder("logs")
        val logFile = File(logsDir, "stitcher.log")
        val logger = RollingStitchLogger(
            logFile = logFile,
            maxBytesPerFile = 250L,
            nowEpochMs = { 1_795_000_000_000L }
        )

        repeat(20) { idx ->
            logger.logInfo("Stage", "Transitioning stage $idx for job j_rolling_test")
        }

        val rotated = File(logsDir, "stitcher.log.1")
        assertTrue(logFile.exists())
        assertTrue(rotated.exists())
        assertTrue(logFile.length() <= 250L)
        assertTrue(rotated.length() <= 250L)
        assertEquals(2, logsDir.listFiles().orEmpty().size)
    }
}
