package app.spherecam.core.settings

import app.spherecam.core.stitch.QualityPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppSettingsAndQualityTest {

    @Test
    fun appSettingsDefaultsMatchContractNavSettings() {
        val defaults = AppSettings()
        assertEquals(QualityPreset.HIGH, defaults.defaultPreset)
        assertEquals(-1, defaults.jpegQuality)
        assertTrue(defaults.keepRawFrames)
        assertTrue(defaults.awbLock)
        assertFalse(defaults.hdrEnabled)
        assertFalse(defaults.locationTagging)
        assertTrue(defaults.haptics)
        assertFalse(defaults.shutterSound)
        assertEquals(GridDensity.NORMAL, defaults.gridDensity)
        assertFalse(defaults.stitchOnlyCharging)
        assertFalse(defaults.viewerGyroDefault)
        assertFalse(defaults.onboardingDone)
        assertEquals("", defaults.lastSeenVersion)
    }

    @Test
    fun enumParsingFallsBackToDefaultsOnUnknownValues() {
        assertEquals(QualityPreset.STUDIO, SettingsParser.parseQualityPreset("STUDIO"))
        assertEquals(QualityPreset.HIGH, SettingsParser.parseQualityPreset("UNKNOWN_TIER"))
        assertEquals(QualityPreset.HIGH, SettingsParser.parseQualityPreset(null))
        assertEquals(QualityPreset.HIGH, SettingsParser.parseQualityPreset(""))

        assertEquals(GridDensity.DENSE, SettingsParser.parseGridDensity("DENSE"))
        assertEquals(GridDensity.NORMAL, SettingsParser.parseGridDensity("SUPER_DENSE"))
        assertEquals(GridDensity.NORMAL, SettingsParser.parseGridDensity(null))
    }

    @Test
    fun effectiveQualityUsesPresetDefaultWhenMinusOne() {
        assertEquals(
            QualityPreset.STANDARD.defaultQuality,
            JpegQualityRule.effectiveQuality(QualityPreset.STANDARD, JPEG_QUALITY_USE_PRESET_DEFAULT)
        )
        assertEquals(
            QualityPreset.STUDIO.defaultQuality,
            JpegQualityRule.effectiveQuality(QualityPreset.STUDIO, JPEG_QUALITY_USE_PRESET_DEFAULT)
        )
    }

    @Test
    fun effectiveQualityClampsLowAndHighValuesPerPreset() {
        assertEquals(85, JpegQualityRule.effectiveQuality(QualityPreset.STANDARD, 40))
        assertEquals(92, JpegQualityRule.effectiveQuality(QualityPreset.STANDARD, 92))
        assertEquals(100, JpegQualityRule.effectiveQuality(QualityPreset.STANDARD, 120))

        assertEquals(95, JpegQualityRule.effectiveQuality(QualityPreset.STUDIO, 88))
        assertEquals(97, JpegQualityRule.effectiveQuality(QualityPreset.STUDIO, 97))
        assertEquals(100, JpegQualityRule.effectiveQuality(QualityPreset.STUDIO, 105))
    }
}
