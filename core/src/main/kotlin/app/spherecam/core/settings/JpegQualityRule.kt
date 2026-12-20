package app.spherecam.core.settings

import app.spherecam.core.stitch.QualityPreset

object JpegQualityRule {

    /**
     * Resolves the effective JPEG quality for [preset] given the stored [userValue].
     * Values equal to [JPEG_QUALITY_USE_PRESET_DEFAULT] (`-1`) resolve to [QualityPreset.defaultQuality];
     * explicit values are clamped into `[preset.minQuality, preset.maxQuality]`.
     */
    fun effectiveQuality(preset: QualityPreset, userValue: Int): Int {
        if (userValue == JPEG_QUALITY_USE_PRESET_DEFAULT) {
            return preset.defaultQuality
        }
        return userValue.coerceIn(preset.minQuality, preset.maxQuality)
    }

    /**
     * Returns either [JPEG_QUALITY_USE_PRESET_DEFAULT] if the user selects the preset default,
     * or the clamped quality value within [preset]'s bounds.
     */
    fun clampOrDefault(preset: QualityPreset, userValue: Int): Int {
        if (userValue == JPEG_QUALITY_USE_PRESET_DEFAULT) {
            return JPEG_QUALITY_USE_PRESET_DEFAULT
        }
        return userValue.coerceIn(preset.minQuality, preset.maxQuality)
    }
}
