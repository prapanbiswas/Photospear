package app.spherecam.core.stitch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class GpsPickerTest {

    @Test
    fun picksBestAccuracyWithin500mAnd10Minutes() {
        val now = 1_800_000_000_000L
        val samples = listOf(
            // Stale (> 10 min) even though very accurate.
            LocationFixSample(
                latitude = 10.0,
                longitude = 20.0,
                accuracyMeters = 3f,
                timeEpochMs = now - MAX_GPS_AGE_MS - 1L
            ),
            // Too coarse (> 500 m).
            LocationFixSample(
                latitude = 11.0,
                longitude = 21.0,
                accuracyMeters = 500.5f,
                timeEpochMs = now - 10_000L
            ),
            // Valid coarse-ish.
            LocationFixSample(
                latitude = 37.42,
                longitude = -122.08,
                altitudeMeters = 25.0,
                accuracyMeters = 45.0f,
                timeEpochMs = now - 5_000L
            ),
            // Valid sharpest.
            LocationFixSample(
                latitude = 37.421998,
                longitude = -122.084,
                altitudeMeters = 30.5,
                accuracyMeters = 8.0f,
                timeEpochMs = now - 60_000L
            )
        )

        val picked = GpsPicker.selectBest(samples, now)
        assertNotNull(picked)
        assertEquals(37.421998, picked!!.lat, 1e-6)
        assertEquals(-122.084, picked.lon, 1e-6)
        assertEquals(30.5, picked.altM!!, 1e-6)
    }

    @Test
    fun breaksEqualAccuracyTiesByNewestTimestampAndRejectsInvalidCoords() {
        val now = 1_800_000_000_000L
        val tieSamples = listOf(
            LocationFixSample(1.0, 2.0, null, 12.0f, now - 120_000L),
            LocationFixSample(3.0, 4.0, null, 12.0f, now - 5_000L)
        )
        val picked = GpsPicker.selectBest(tieSamples, now)
        assertEquals(3.0, picked!!.lat, 1e-6)
        assertEquals(4.0, picked.lon, 1e-6)

        val invalidSamples = listOf(
            LocationFixSample(Double.NaN, 10.0, null, 5f, now),
            LocationFixSample(95.0, 10.0, null, 5f, now),
            LocationFixSample(10.0, 181.0, null, 5f, now),
            LocationFixSample(10.0, 10.0, null, -1f, now)
        )
        assertNull(GpsPicker.selectBest(invalidSamples, now))
    }
}
