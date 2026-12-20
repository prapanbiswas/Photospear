package app.spherecam.core.stitch

// Reject coarse fixes (> 500 m) so EXIF GPS stays reasonably accurate (Prompt 23).
const val MAX_GPS_ACCURACY_METERS: Float = 500.0f

// Reject stale cached fixes older than 10 minutes (Prompt 23).
const val MAX_GPS_AGE_MS: Long = 10L * 60L * 1000L

// Allow slight monotonic/wall clock skew (up to 60 s ahead) without dropping valid fixes.
private const val MAX_FUTURE_SKEW_MS: Long = 60L * 1000L

private const val MIN_LAT = -90.0
private const val MAX_LAT = 90.0
private const val MIN_LON = -180.0
private const val MAX_LON = 180.0

/**
 * Pure JVM snapshot of an Android location fix for deterministic GPS selection.
 */
data class LocationFixSample(
    val latitude: Double,
    val longitude: Double,
    val altitudeMeters: Double? = null,
    val accuracyMeters: Float,
    val timeEpochMs: Long
)

/**
 * Selects the most accurate recent GPS fix meeting [MAX_GPS_ACCURACY_METERS] and [MAX_GPS_AGE_MS].
 */
object GpsPicker {

    fun selectBest(
        samples: List<LocationFixSample>,
        nowEpochMs: Long
    ): StitchGps? {
        val eligible = samples.asSequence().filter { sample ->
            val ageMs = nowEpochMs - sample.timeEpochMs
            sample.latitude.isFinite() &&
                sample.longitude.isFinite() &&
                sample.latitude in MIN_LAT..MAX_LAT &&
                sample.longitude in MIN_LON..MAX_LON &&
                sample.accuracyMeters.isFinite() &&
                sample.accuracyMeters >= 0f &&
                sample.accuracyMeters <= MAX_GPS_ACCURACY_METERS &&
                sample.timeEpochMs > 0L &&
                ageMs in -MAX_FUTURE_SKEW_MS..MAX_GPS_AGE_MS
        }

        val best = eligible.minWithOrNull(
            compareBy<LocationFixSample> { it.accuracyMeters }
                .thenByDescending { it.timeEpochMs }
        ) ?: return null

        return StitchGps(
            lat = best.latitude,
            lon = best.longitude,
            altM = best.altitudeMeters?.takeIf { it.isFinite() }
        )
    }
}
