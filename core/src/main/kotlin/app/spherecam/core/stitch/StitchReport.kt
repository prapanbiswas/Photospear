package app.spherecam.core.stitch

import app.spherecam.core.session.AtomicFile
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlin.math.roundToInt

private const val REPORT_FILE_NAME = "stitch_report.json"
private const val MS_PER_SEC = 1000.0
private const val SECONDS_PER_MIN = 60

@Serializable
data class StitchPlanSummary(
    val requestedCanvasW: Int = 0,
    val effectiveCanvasW: Int = 0,
    val effectiveCanvasH: Int = 0,
    val tileCoreW: Int = 0,
    val tileCoreH: Int = 0,
    val tileRows: Int = 0,
    val tileCols: Int = 0,
    val margin: Int = 0,
    val numBands: Int = 0,
    val seamFinder: String? = null,
    val threads: Int = 0,
    val featureMp: Double = 0.0,
    val seamCanvasW: Int = 0,
    val overallPeakMb: Double = 0.0
)

/**
 * Tolerant model for `stitch_report.json` produced by the native C++ stitcher.
 * Missing or unknown fields are handled safely.
 */
@Serializable
data class StitchReport(
    val sessionId: String = "",
    val status: String = "FAILED",
    val errorCode: Int = StitchErrorCode.INTERNAL_ERROR.code,
    val errorMessage: String = "",
    val stageTimingsMs: Map<String, Double> = emptyMap(),
    val totalElapsedMs: Double? = null,
    val durationMs: Long? = null,
    val peakRssMb: Double = 0.0,
    val frameCount: Int = 0,
    val pairCount: Int = 0,
    val matchCount: Int = 0,
    val inlierCount: Int = 0,
    val usedFrameCount: Int = 0,
    val warnings: List<String> = emptyList(),
    val uncoveredFraction: Double = 0.0,
    val degradeLevel: Int = 0,
    val software: String = "",
    val effectivePlan: StitchPlanSummary? = null
) {
    val resolvedElapsedMs: Double
        get() = totalElapsedMs ?: durationMs?.toDouble() ?: 0.0

    val resolvedCanvasWidth: Int
        get() = effectivePlan?.effectiveCanvasW ?: 0

    val resolvedCanvasHeight: Int
        get() = effectivePlan?.effectiveCanvasH ?: 0

    fun formattedElapsed(): String {
        val ms = resolvedElapsedMs
        if (ms <= 0.0) return "—"
        val totalSecs = ms / MS_PER_SEC
        if (totalSecs < SECONDS_PER_MIN) {
            return String.format(Locale.US, "%.1fs", totalSecs)
        }
        val rounded = totalSecs.roundToInt()
        val mins = rounded / SECONDS_PER_MIN
        val secs = rounded % SECONDS_PER_MIN
        return "${mins}m ${secs}s"
    }

    fun formattedPeakRss(): String {
        if (peakRssMb <= 0.0) return "—"
        return "${peakRssMb.roundToInt()} MB"
    }
}

object StitchReportParser {

    private val tolerantJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    fun parse(rawJson: String): StitchReport? {
        if (rawJson.isBlank()) return null
        return runCatching {
            tolerantJson.decodeFromString(StitchReport.serializer(), rawJson)
        }.getOrNull()
    }

    fun readFile(reportFile: File): StitchReport? {
        return AtomicFile.readParsedWithRecovery(reportFile) { bytes ->
            parse(String(bytes, StandardCharsets.UTF_8))
        }
    }

    fun readFromSessionDir(sessionDir: File): StitchReport? =
        readFile(File(sessionDir, REPORT_FILE_NAME))
}
