package app.spherecam.stitcher

import app.spherecam.core.session.AtomicFile
import app.spherecam.core.stitch.GatePauseReason
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.charset.StandardCharsets

@Serializable
data class StitchPrefsConfig(
    val stitchOnlyCharging: Boolean = false
)

@Serializable
data class GateStateRecord(
    val reason: GatePauseReason = GatePauseReason.NONE,
    val updatedAtEpochMs: Long = 0L
)

class StitchPrefsStore(
    private val prefsFile: File,
    private val gateStateFile: File
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Synchronized
    fun readPrefs(): StitchPrefsConfig =
        AtomicFile.readParsedWithRecovery(prefsFile) { bytes ->
            json.decodeFromString(StitchPrefsConfig.serializer(), String(bytes, StandardCharsets.UTF_8))
        } ?: StitchPrefsConfig()

    @Synchronized
    fun writePrefs(prefs: StitchPrefsConfig) {
        AtomicFile.writeAtomically(
            prefsFile,
            json.encodeToString(prefs).toByteArray(StandardCharsets.UTF_8)
        )
    }

    @Synchronized
    fun readGateState(): GateStateRecord =
        AtomicFile.readParsedWithRecovery(gateStateFile) { bytes ->
            json.decodeFromString(GateStateRecord.serializer(), String(bytes, StandardCharsets.UTF_8))
        } ?: GateStateRecord()

    @Synchronized
    fun writeGateState(reason: GatePauseReason, nowEpochMs: Long = System.currentTimeMillis()) {
        val record = GateStateRecord(reason = reason, updatedAtEpochMs = nowEpochMs)
        AtomicFile.writeAtomically(
            gateStateFile,
            json.encodeToString(record).toByteArray(StandardCharsets.UTF_8)
        )
    }
}
