package app.spherecam.core.stitch

import app.spherecam.core.session.SessionFile
import app.spherecam.core.session.WorldFrame
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

// Maximum canvas width enforced when degradeLevel == 3 per CONTRACT `presets`.
const val DEGRADE_LEVEL_3_MAX_CANVAS_WIDTH = 6144
private const val DEGRADE_LEVEL_CAP = 3

// Relative output/report paths inside a session directory per CONTRACT `runtime_files`.
private const val OUTPUT_PANO_REL = "out/pano.jpg"
private const val VIEWER_PROXY_REL = "out/pano_view.jpg"
private const val OUTPUT_THUMB_REL = "out/pano_thumb.jpg"
private const val STITCH_REPORT_REL = "stitch_report.json"

private const val DEFAULT_FEATURE_TYPE = "SIFT"

// Thread ceiling per Prompt 23 requirement 3: clamp(cores - 1, 1, 4), reduced by 1 under thermal pressure.
private const val MIN_STITCH_THREADS = 1
private const val MAX_STITCH_THREADS = 4

/**
 * Builds CONTRACT `jni_api` [StitchRequest] payloads from a [SessionFile] and queued [StitchJob].
 */
object StitchRequestFactory {

    private val exifDateFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss").withZone(ZoneOffset.UTC)

    /**
     * Computes base `maxThreads = clamp(cores - 1, 1, 4)` and subtracts 1 (clamped >= 1) when
     * device thermal status is moderate or higher.
     */
    fun computeMaxThreads(cores: Int, isThermalThrottled: Boolean): Int {
        val safeCores = cores.coerceAtLeast(1)
        val base = (safeCores - 1).coerceIn(MIN_STITCH_THREADS, MAX_STITCH_THREADS)
        return if (isThermalThrottled) {
            (base - 1).coerceAtLeast(MIN_STITCH_THREADS)
        } else {
            base
        }
    }

    fun build(
        session: SessionFile,
        sessionDir: File,
        job: StitchJob,
        memoryBudgetMb: Int,
        maxThreads: Int,
        software: String,
        featureType: String = DEFAULT_FEATURE_TYPE
    ): StitchRequest {
        require(job.canvasWidth > 0 && job.canvasWidth % 2 == 0) {
            "canvasWidth must be positive and even, was ${job.canvasWidth}"
        }
        require(maxThreads >= 1) {
            "maxThreads must be >= 1, was $maxThreads"
        }

        val clampedDegrade = job.degradeLevel.coerceIn(0, DEGRADE_LEVEL_CAP)
        val effectiveWidth = if (clampedDegrade >= DEGRADE_LEVEL_CAP) {
            minOf(job.canvasWidth, DEGRADE_LEVEL_3_MAX_CANVAS_WIDTH)
        } else {
            job.canvasWidth
        }
        require(effectiveWidth % 2 == 0) {
            "Effective canvasWidth must remain even, was $effectiveWidth"
        }

        val absSessionDir = sessionDir.absoluteFile
        val dateTimeOriginal = exifDateFormatter.format(Instant.ofEpochMilli(session.createdAtEpochMs))
        val enuHeading = if (session.imu?.worldFrame == WorldFrame.ENU) {
            session.capture?.startHeadingDeg
        } else {
            null
        }

        return StitchRequest(
            schemaVersion = QueueFile.CURRENT_SCHEMA_VERSION,
            sessionDir = absSessionDir.absolutePath,
            outputJpegPath = File(absSessionDir, OUTPUT_PANO_REL).absolutePath,
            viewerProxyPath = File(absSessionDir, VIEWER_PROXY_REL).absolutePath,
            thumbPath = File(absSessionDir, OUTPUT_THUMB_REL).absolutePath,
            reportPath = File(absSessionDir, STITCH_REPORT_REL).absolutePath,
            canvasWidth = effectiveWidth,
            jpegQuality = job.jpegQuality,
            featureType = featureType,
            memoryBudgetMb = memoryBudgetMb.coerceAtLeast(0),
            maxThreads = maxThreads,
            degradeLevel = clampedDegrade,
            hdrFusion = session.capture?.hdr ?: false,
            software = software,
            exif = StitchExif(
                make = session.device?.manufacturer,
                model = session.device?.model,
                dateTimeOriginal = dateTimeOriginal,
                gps = session.capture?.gps
            ),
            poseHeadingDeg = enuHeading
        )
    }
}
