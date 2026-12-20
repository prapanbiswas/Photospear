package app.spherecam.core.settings

import app.spherecam.core.stitch.QualityPreset

/**
 * Planned capture target grid density stored under `grid_density` in DataStore.
 */
enum class GridDensity {
    NORMAL,
    DENSE
}

/**
 * Sentinel JPEG quality indicating the active [QualityPreset.defaultQuality] should be used.
 */
const val JPEG_QUALITY_USE_PRESET_DEFAULT: Int = -1

/**
 * Immutable snapshot of all persisted app preferences from CONTRACT `nav_settings`.
 */
data class AppSettings(
    val defaultPreset: QualityPreset = QualityPreset.HIGH,
    val jpegQuality: Int = JPEG_QUALITY_USE_PRESET_DEFAULT,
    val keepRawFrames: Boolean = true,
    val awbLock: Boolean = true,
    val hdrEnabled: Boolean = false,
    val locationTagging: Boolean = false,
    val haptics: Boolean = true,
    val shutterSound: Boolean = false,
    val gridDensity: GridDensity = GridDensity.NORMAL,
    val stitchOnlyCharging: Boolean = false,
    val viewerGyroDefault: Boolean = false,
    val onboardingDone: Boolean = false,
    val captureCoachSeen: Boolean = false,
    val lastSeenVersion: String = ""
)

object SettingsParser {

    fun parseQualityPreset(raw: String?, default: QualityPreset = QualityPreset.HIGH): QualityPreset {
        if (raw.isNullOrBlank()) return default
        return QualityPreset.entries.firstOrNull { it.name == raw } ?: default
    }

    fun parseGridDensity(raw: String?, default: GridDensity = GridDensity.NORMAL): GridDensity {
        if (raw.isNullOrBlank()) return default
        return GridDensity.entries.firstOrNull { it.name == raw } ?: default
    }
}
