package app.spherecam.core.capture

import java.util.Locale

// Nanoseconds per millisecond for sensor-to-IMU clock delta formatting.
private const val NS_TO_MS = 1_000_000.0

// Relative path format inside a session directory per CONTRACT session_json.
private const val FRAME_RELATIVE_PATH_FORMAT = "frames/f%03d.jpg"

/**
 * Pure-Kotlin mapper converting Camera2 [TotalCaptureResult] / [CameraCharacteristics] raw values
 * into [StillResult] metadata and reporting any null/invalid fields so callers log them once.
 */
object StillMetadataMapper {

    // Matches CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN (0).
    const val TIMESTAMP_SOURCE_UNKNOWN: Int = 0

    // Matches CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME (1).
    const val TIMESTAMP_SOURCE_REALTIME: Int = 1

    data class RawStillMetadata(
        val exposureTimeNs: Long?,
        val iso: Int?,
        val focusDistanceDiopters: Float?,
        val sensorTimestampNs: Long?,
        val timestampSource: Int?
    )

    data class MappingResult(
        val stillResult: StillResult,
        val missingFields: List<String>
    )

    fun frameRelativePath(frameId: Int): String {
        require(frameId >= 0) { "frameId must be >= 0, was $frameId" }
        return String.format(Locale.US, FRAME_RELATIVE_PATH_FORMAT, frameId)
    }

    fun map(
        relativeFile: String,
        raw: RawStillMetadata
    ): MappingResult {
        val missing = ArrayList<String>(4)

        val exposureNs = if (raw.exposureTimeNs != null && raw.exposureTimeNs >= 0L) {
            raw.exposureTimeNs
        } else {
            missing.add("SENSOR_EXPOSURE_TIME")
            0L
        }

        val iso = if (raw.iso != null && raw.iso >= 0) {
            raw.iso
        } else {
            missing.add("SENSOR_SENSITIVITY")
            0
        }

        val focusDiopters = if (raw.focusDistanceDiopters != null && raw.focusDistanceDiopters.isFinite()) {
            raw.focusDistanceDiopters.toDouble()
        } else {
            missing.add("LENS_FOCUS_DISTANCE")
            0.0
        }

        val sensorTimestampNs = if (raw.sensorTimestampNs != null && raw.sensorTimestampNs >= 0L) {
            raw.sensorTimestampNs
        } else {
            missing.add("SENSOR_TIMESTAMP")
            null
        }

        val comparable = raw.timestampSource == TIMESTAMP_SOURCE_REALTIME && sensorTimestampNs != null

        return MappingResult(
            stillResult = StillResult(
                relativeFile = relativeFile,
                exposureTimeNs = exposureNs,
                iso = iso,
                focusDistanceDiopters = focusDiopters,
                sensorTimestampNs = sensorTimestampNs,
                timestampsComparable = comparable
            ),
            missingFields = missing
        )
    }

    fun sensorImuDeltaMs(sensorTimestampNs: Long?, newestImuTimestampNs: Long): Double? {
        if (sensorTimestampNs == null || newestImuTimestampNs <= 0L) return null
        return (sensorTimestampNs - newestImuTimestampNs) / NS_TO_MS
    }
}
