package app.spherecam.core.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StillMetadataMapperTest {

    @Test
    fun mapsRealtimeMetadataWithoutMissingFields() {
        val mapped = StillMetadataMapper.map(
            relativeFile = "frames/f000.jpg",
            raw = StillMetadataMapper.RawStillMetadata(
                exposureTimeNs = 8_000_000L,
                iso = 100,
                focusDistanceDiopters = 0.25f,
                sensorTimestampNs = 123_456_789L,
                timestampSource = StillMetadataMapper.TIMESTAMP_SOURCE_REALTIME
            )
        )

        assertTrue(mapped.missingFields.isEmpty())
        assertEquals("frames/f000.jpg", mapped.stillResult.relativeFile)
        assertEquals(8_000_000L, mapped.stillResult.exposureTimeNs)
        assertEquals(100, mapped.stillResult.iso)
        assertEquals(0.25, mapped.stillResult.focusDistanceDiopters, 1e-6)
        assertEquals(123_456_789L, mapped.stillResult.sensorTimestampNs)
        assertTrue(mapped.stillResult.timestampsComparable)
    }

    @Test
    fun nullExposureDefaultsToZeroAndUnknownSourceSetsNotComparable() {
        val mapped = StillMetadataMapper.map(
            relativeFile = "frames/f001.jpg",
            raw = StillMetadataMapper.RawStillMetadata(
                exposureTimeNs = null,
                iso = null,
                focusDistanceDiopters = null,
                sensorTimestampNs = 987_654_321L,
                timestampSource = StillMetadataMapper.TIMESTAMP_SOURCE_UNKNOWN
            )
        )

        assertEquals(0L, mapped.stillResult.exposureTimeNs)
        assertEquals(0, mapped.stillResult.iso)
        assertEquals(0.0, mapped.stillResult.focusDistanceDiopters, 1e-9)
        assertEquals(987_654_321L, mapped.stillResult.sensorTimestampNs)
        assertFalse(mapped.stillResult.timestampsComparable)
        assertEquals(
            listOf("SENSOR_EXPOSURE_TIME", "SENSOR_SENSITIVITY", "LENS_FOCUS_DISTANCE"),
            mapped.missingFields
        )
    }

    @Test
    fun nullSensorTimestampSetsNotComparableEvenWithRealtimeSource() {
        val mapped = StillMetadataMapper.map(
            relativeFile = "frames/f002.jpg",
            raw = StillMetadataMapper.RawStillMetadata(
                exposureTimeNs = 10_000_000L,
                iso = 200,
                focusDistanceDiopters = 0f,
                sensorTimestampNs = null,
                timestampSource = StillMetadataMapper.TIMESTAMP_SOURCE_REALTIME
            )
        )

        assertNull(mapped.stillResult.sensorTimestampNs)
        assertFalse(mapped.stillResult.timestampsComparable)
        assertTrue(mapped.missingFields.contains("SENSOR_TIMESTAMP"))
    }

    @Test
    fun frameRelativePathFormatsThreeDigitZeroPadded() {
        assertEquals("frames/f000.jpg", StillMetadataMapper.frameRelativePath(0))
        assertEquals("frames/f009.jpg", StillMetadataMapper.frameRelativePath(9))
        assertEquals("frames/f027.jpg", StillMetadataMapper.frameRelativePath(27))
        assertEquals("frames/f100.jpg", StillMetadataMapper.frameRelativePath(100))
    }

    @Test(expected = IllegalArgumentException::class)
    fun frameRelativePathRejectsNegativeId() {
        StillMetadataMapper.frameRelativePath(-1)
    }

    @Test
    fun sensorImuDeltaMsComputesSignedDifference() {
        assertEquals(
            12.5,
            StillMetadataMapper.sensorImuDeltaMs(112_500_000L, 100_000_000L)!!,
            1e-6
        )
        assertEquals(
            -4.0,
            StillMetadataMapper.sensorImuDeltaMs(96_000_000L, 100_000_000L)!!,
            1e-6
        )
        assertNull(StillMetadataMapper.sensorImuDeltaMs(null, 100_000_000L))
        assertNull(StillMetadataMapper.sensorImuDeltaMs(100_000_000L, 0L))
    }
}
