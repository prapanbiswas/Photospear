package app.spherecam.core.stitch

import java.util.Locale
import kotlin.math.ceil

// Minimum fallback free-storage hint when byte requirement is unavailable (Prompt 23).
private const val DEFAULT_MIN_FREE_GB = 1.0
private const val ABSOLUTE_MIN_FREE_GB = 0.5
private const val BYTES_PER_GB = 1_000_000_000.0
private const val MIB_PER_GIB = 1024.0
private const val BYTES_PER_RGB_PIXEL = 3L
private const val WORK_OVERHEAD_BYTES = 512L * 1024L * 1024L
private const val FULL_PERCENT = 100.0
private const val ONE_PERCENT = 1.0

private val REQUIRED_MIB_REGEX = Regex("""required\s*=\s*(\d+)\s*MiB""", RegexOption.IGNORE_CASE)
private val FREE_GB_HINT_REGEX = Regex("""(\d+(?:\.\d+)?)\s*GB""", RegexOption.IGNORE_CASE)

/**
 * Human-readable stitch failure explanation paired with a concrete next action.
 */
data class StitchErrorNotice(
    val code: StitchErrorCode,
    val explanation: String,
    val suggestedAction: String,
    val requiredSpaceGb: Double? = null
) {
    fun formatFull(): String =
        if (suggestedAction.isBlank()) explanation else "$explanation $suggestedAction"
}

/**
 * Human-readable non-fatal warning from `stitch_report.json`.
 */
data class StitchWarningNotice(
    val code: String,
    val message: String
)

/**
 * Pure mapper converting [StitchErrorCode] and `stitch_report.json` warning tokens into clear,
 * actionable user copy for Queue items, Viewer InfoSheet, and failure notifications.
 */
object StitchMessages {

    fun forError(
        code: StitchErrorCode,
        detail: String? = null,
        canvasWidth: Int? = null
    ): StitchErrorNotice {
        return when (code) {
            StitchErrorCode.OK -> StitchErrorNotice(
                code = code,
                explanation = "Stitch completed.",
                suggestedAction = ""
            )

            StitchErrorCode.CANCELLED -> StitchErrorNotice(
                code = code,
                explanation = "Stitching was cancelled.",
                suggestedAction = "Tap Retry whenever you are ready to stitch again."
            )

            StitchErrorCode.INVALID_REQUEST -> StitchErrorNotice(
                code = code,
                explanation = "The capture session or stitch settings could not be read.",
                suggestedAction = "Check that captured frames are intact, or capture a new sphere."
            )

            StitchErrorCode.IO_ERROR -> StitchErrorNotice(
                code = code,
                explanation = "Could not read captured frames or write panorama output files.",
                suggestedAction = "Check available storage and try retrying the job."
            )

            StitchErrorCode.NO_SPACE -> {
                val gb = resolveRequiredSpaceGb(detail = detail, canvasWidth = canvasWidth)
                val formattedGb = String.format(Locale.US, "%.1f", gb)
                StitchErrorNotice(
                    code = code,
                    explanation = "Not enough free storage space to finish stitching.",
                    suggestedAction = "Free up at least $formattedGb GB and try again.",
                    requiredSpaceGb = gb
                )
            }

            StitchErrorCode.BUDGET_INFEASIBLE -> StitchErrorNotice(
                code = code,
                explanation = "This quality preset needs more RAM than the device currently allows.",
                suggestedAction = "Tap Retry at lower quality or close background apps."
            )

            StitchErrorCode.ALIGNMENT_FAILED -> StitchErrorNotice(
                code = code,
                explanation = "Could not align enough overlapping photos automatically.",
                suggestedAction = "Try re-capturing with more overlap or brighter, steadier lighting."
            )

            StitchErrorCode.OUT_OF_MEMORY -> StitchErrorNotice(
                code = code,
                explanation = "Ran out of memory while blending the panorama.",
                suggestedAction = "Try lowering the quality preset or closing other apps."
            )

            StitchErrorCode.INTERNAL_ERROR -> StitchErrorNotice(
                code = code,
                explanation = "An unexpected stitcher error interrupted processing.",
                suggestedAction = "Tap Retry to run the job again."
            )
        }
    }

    fun forReportWarnings(
        warnings: List<String>,
        uncoveredFraction: Double = 0.0
    ): List<StitchWarningNotice> {
        if (warnings.isEmpty()) return emptyList()
        val seen = LinkedHashSet<String>()
        val result = ArrayList<StitchWarningNotice>(warnings.size)
        for (raw in warnings) {
            val token = raw.trim()
            if (token.isEmpty() || !seen.add(token)) continue
            val message = when (token) {
                "IMU_ONLY_ALIGNMENT" ->
                    "Aligned with motion sensors only because visual matches were sparse; close subjects may show slight seams."

                "FRAME_MOSTLY_HIDDEN" ->
                    "At least one frame was mostly overlapped by neighboring frames during seam placement."

                "UNCOVERED_CANVAS_REGIONS" -> {
                    val pctText = formatUncoveredPercent(uncoveredFraction)
                    "About $pctText of the sphere lacked photo coverage and was smoothly filled."
                }

                "FOCAL_CLAMPED_TO_SEED" ->
                    "Lens calibration stayed near the device estimate because tie-points were limited."

                "COMPONENT_FALLBACK_IMU" ->
                    "Disconnected frame groups were joined using capture motion sensor poses."

                else -> token
            }
            result.add(StitchWarningNotice(code = token, message = message))
        }
        return result
    }

    private fun formatUncoveredPercent(fraction: Double): String {
        if (!fraction.isFinite() || fraction <= 0.0) return "some"
        val pct = (fraction * FULL_PERCENT).coerceIn(0.0, FULL_PERCENT)
        return if (pct < ONE_PERCENT) {
            "<1%"
        } else {
            String.format(Locale.US, "%.1f%%", pct)
        }
    }

    private fun resolveRequiredSpaceGb(detail: String?, canvasWidth: Int?): Double {
        val mibMatch = detail?.let { REQUIRED_MIB_REGEX.find(it)?.groupValues?.getOrNull(1)?.toDoubleOrNull() }
        if (mibMatch != null && mibMatch > 0.0) {
            val rawGb = maxOf(mibMatch / MIB_PER_GIB, ABSOLUTE_MIN_FREE_GB)
            return ceil(rawGb * 10.0) / 10.0
        }
        val gbMatch = detail?.let { FREE_GB_HINT_REGEX.find(it)?.groupValues?.getOrNull(1)?.toDoubleOrNull() }
        if (gbMatch != null && gbMatch > 0.0) {
            val rawGb = maxOf(gbMatch, ABSOLUTE_MIN_FREE_GB)
            return ceil(rawGb * 10.0) / 10.0
        }
        if (canvasWidth != null && canvasWidth > 0) {
            val h = canvasWidth / 2L
            val estimatedBytes = canvasWidth.toLong() * h * BYTES_PER_RGB_PIXEL + WORK_OVERHEAD_BYTES
            val rawGb = maxOf(estimatedBytes / BYTES_PER_GB, DEFAULT_MIN_FREE_GB)
            return ceil(rawGb * 10.0) / 10.0
        }
        return DEFAULT_MIN_FREE_GB
    }
}
