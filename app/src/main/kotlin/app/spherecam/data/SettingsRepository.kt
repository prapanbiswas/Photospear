package app.spherecam.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import app.spherecam.core.settings.AppSettings
import app.spherecam.core.settings.JPEG_QUALITY_USE_PRESET_DEFAULT
import app.spherecam.core.settings.SettingsParser
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import java.io.IOException

private const val SETTINGS_STORE_NAME = "spherecam_settings"

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = SETTINGS_STORE_NAME
)

data class ViewerPreferences(
    val viewerGyroDefault: Boolean = false,
    val lastSeenVersion: String = ""
)

class SettingsRepository(private val context: Context) {

    private object Keys {
        val DEFAULT_PRESET = stringPreferencesKey("default_preset")
        val JPEG_QUALITY = intPreferencesKey("jpeg_quality")
        val KEEP_RAW_FRAMES = booleanPreferencesKey("keep_raw_frames")
        val AWB_LOCK = booleanPreferencesKey("awb_lock")
        val HDR_ENABLED = booleanPreferencesKey("hdr_enabled")
        val LOCATION_TAGGING = booleanPreferencesKey("location_tagging")
        val HAPTICS = booleanPreferencesKey("haptics")
        val SHUTTER_SOUND = booleanPreferencesKey("shutter_sound")
        val GRID_DENSITY = stringPreferencesKey("grid_density")
        val STITCH_ONLY_CHARGING = booleanPreferencesKey("stitch_only_charging")
        val VIEWER_GYRO_DEFAULT = booleanPreferencesKey("viewer_gyro_default")
        val ONBOARDING_DONE = booleanPreferencesKey("onboarding_done")
        val CAPTURE_COACH_SEEN = booleanPreferencesKey("capture_coach_seen")
        val LAST_SEEN_VERSION = stringPreferencesKey("last_seen_version")
    }

    private val defaults = AppSettings()

    val settings: Flow<AppSettings> = context.applicationContext.settingsDataStore.data
        .catch { err ->
            if (err is IOException) {
                emit(emptyPreferences())
            } else {
                throw err
            }
        }
        .map { prefs -> prefs.toAppSettings(defaults) }

    val viewerPreferences: Flow<ViewerPreferences> = settings.map { current ->
        ViewerPreferences(
            viewerGyroDefault = current.viewerGyroDefault,
            lastSeenVersion = current.lastSeenVersion
        )
    }

    suspend fun update(transform: AppSettings.() -> AppSettings) {
        context.applicationContext.settingsDataStore.edit { prefs ->
            val current = prefs.toAppSettings(defaults)
            val updated = current.transform()
            prefs.writeAppSettings(updated)
        }
    }

    suspend fun setViewerGyroDefault(enabled: Boolean) {
        update { copy(viewerGyroDefault = enabled) }
    }

    suspend fun setLastSeenVersion(version: String) {
        update { copy(lastSeenVersion = version) }
    }

    suspend fun markCaptureCoachSeen() {
        update { copy(captureCoachSeen = true) }
    }

    private fun Preferences.toAppSettings(defaults: AppSettings): AppSettings = AppSettings(
        defaultPreset = SettingsParser.parseQualityPreset(
            raw = this[Keys.DEFAULT_PRESET],
            default = defaults.defaultPreset
        ),
        jpegQuality = this[Keys.JPEG_QUALITY] ?: JPEG_QUALITY_USE_PRESET_DEFAULT,
        keepRawFrames = this[Keys.KEEP_RAW_FRAMES] ?: defaults.keepRawFrames,
        awbLock = this[Keys.AWB_LOCK] ?: defaults.awbLock,
        hdrEnabled = this[Keys.HDR_ENABLED] ?: defaults.hdrEnabled,
        locationTagging = this[Keys.LOCATION_TAGGING] ?: defaults.locationTagging,
        haptics = this[Keys.HAPTICS] ?: defaults.haptics,
        shutterSound = this[Keys.SHUTTER_SOUND] ?: defaults.shutterSound,
        gridDensity = SettingsParser.parseGridDensity(
            raw = this[Keys.GRID_DENSITY],
            default = defaults.gridDensity
        ),
        stitchOnlyCharging = this[Keys.STITCH_ONLY_CHARGING] ?: defaults.stitchOnlyCharging,
        viewerGyroDefault = this[Keys.VIEWER_GYRO_DEFAULT] ?: defaults.viewerGyroDefault,
        onboardingDone = this[Keys.ONBOARDING_DONE] ?: defaults.onboardingDone,
        captureCoachSeen = this[Keys.CAPTURE_COACH_SEEN] ?: defaults.captureCoachSeen,
        lastSeenVersion = this[Keys.LAST_SEEN_VERSION] ?: defaults.lastSeenVersion
    )

    private fun MutablePreferences.writeAppSettings(settings: AppSettings) {
        this[Keys.DEFAULT_PRESET] = settings.defaultPreset.name
        this[Keys.JPEG_QUALITY] = settings.jpegQuality
        this[Keys.KEEP_RAW_FRAMES] = settings.keepRawFrames
        this[Keys.AWB_LOCK] = settings.awbLock
        this[Keys.HDR_ENABLED] = settings.hdrEnabled
        this[Keys.LOCATION_TAGGING] = settings.locationTagging
        this[Keys.HAPTICS] = settings.haptics
        this[Keys.SHUTTER_SOUND] = settings.shutterSound
        this[Keys.GRID_DENSITY] = settings.gridDensity.name
        this[Keys.STITCH_ONLY_CHARGING] = settings.stitchOnlyCharging
        this[Keys.VIEWER_GYRO_DEFAULT] = settings.viewerGyroDefault
        this[Keys.ONBOARDING_DONE] = settings.onboardingDone
        this[Keys.CAPTURE_COACH_SEEN] = settings.captureCoachSeen
        this[Keys.LAST_SEEN_VERSION] = settings.lastSeenVersion
    }
}
