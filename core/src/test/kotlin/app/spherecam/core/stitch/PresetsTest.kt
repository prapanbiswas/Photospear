package app.spherecam.core.stitch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PresetsTest {

    @Test
    fun allPresetsHaveTwoToOneEquirectangularAspect() {
        QualityPreset.entries.forEach { preset ->
            assertEquals(
                "Preset ${preset.name} must maintain 2:1 equirectangular ratio",
                preset.outputWidth,
                preset.outputHeight * 2
            )
            assertTrue(preset.minQuality in 1..preset.maxQuality)
            assertTrue(preset.defaultQuality in preset.minQuality..preset.maxQuality)
            assertEquals(100, preset.maxQuality)
        }
    }

    @Test
    fun standardAndStudioMatchAcceptanceRanges() {
        assertEquals(85, QualityPreset.STANDARD.minQuality)
        assertEquals(100, QualityPreset.STANDARD.maxQuality)
        assertEquals(95, QualityPreset.STUDIO.minQuality)
        assertEquals(100, QualityPreset.STUDIO.maxQuality)
    }

    @Test
    fun presetsIncreaseMonotonicallyInResolutionAndFloor() {
        val entries = QualityPreset.entries
        assertEquals(4, entries.size)
        for (i in 1 until entries.size) {
            assertTrue(entries[i].totalPixels > entries[i - 1].totalPixels)
            assertTrue(entries[i].minQuality >= entries[i - 1].minQuality)
        }
    }
}
