package app.spherecam.core.stitch

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.charset.StandardCharsets

@Serializable
enum class JobState {
    QUEUED,
    RUNNING,
    DONE,
    FAILED,
    CANCELLED;

    val isTerminal: Boolean
        get() = this == DONE || this == FAILED || this == CANCELLED
}

@Serializable
data class StitchJob(
    val jobId: String,
    val sessionId: String,
    val preset: String,
    val canvasWidth: Int,
    val jpegQuality: Int,
    val state: JobState = JobState.QUEUED,
    val attempt: Int = 0,
    val degradeLevel: Int = 0,
    val enqueuedAtEpochMs: Long,
    val startedAtEpochMs: Long? = null,
    val finishedAtEpochMs: Long? = null,
    val lastStageId: Int? = null,
    val tenthsOfPercent: Int = 0,
    val errorCode: Int? = null,
    val errorMessage: String? = null,
    val keepBothOnExport: Boolean = false
)

@Serializable
data class QueueFile(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val jobs: List<StitchJob> = emptyList()
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION = 1
    }
}

@Serializable
data class StitchGps(
    val lat: Double,
    val lon: Double,
    val altM: Double? = null
)

@Serializable
data class StitchExif(
    val make: String? = null,
    val model: String? = null,
    val dateTimeOriginal: String? = null,
    val gps: StitchGps? = null
)

@Serializable
data class StitchRequest(
    val schemaVersion: Int = QueueFile.CURRENT_SCHEMA_VERSION,
    val sessionDir: String,
    val outputJpegPath: String,
    val viewerProxyPath: String,
    val thumbPath: String,
    val reportPath: String,
    val canvasWidth: Int,
    val jpegQuality: Int,
    val featureType: String = "SIFT",
    val memoryBudgetMb: Int,
    val maxThreads: Int,
    val degradeLevel: Int = 0,
    val hdrFusion: Boolean = false,
    val software: String,
    val exif: StitchExif = StitchExif(),
    val poseHeadingDeg: Double? = null
) {
    val canvasHeight: Int
        get() = canvasWidth / 2
}

object StitchJson {

    @OptIn(ExperimentalSerializationApi::class)
    val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = true
        prettyPrint = false
    }

    fun decodeQueue(bytes: ByteArray): QueueFile {
        val text = bytes.toString(StandardCharsets.UTF_8)
        val decoded = json.decodeFromString(QueueFile.serializer(), text)
        require(decoded.schemaVersion in 1..QueueFile.CURRENT_SCHEMA_VERSION) {
            "Unsupported queue schemaVersion=${decoded.schemaVersion}"
        }
        return decoded
    }

    fun encodeQueue(queue: QueueFile): ByteArray =
        json.encodeToString(QueueFile.serializer(), queue).toByteArray(StandardCharsets.UTF_8)

    fun decodeRequest(bytes: ByteArray): StitchRequest {
        val text = bytes.toString(StandardCharsets.UTF_8)
        val decoded = json.decodeFromString(StitchRequest.serializer(), text)
        require(decoded.schemaVersion in 1..QueueFile.CURRENT_SCHEMA_VERSION) {
            "Unsupported request schemaVersion=${decoded.schemaVersion}"
        }
        return decoded
    }

    fun encodeRequest(request: StitchRequest): String =
        json.encodeToString(StitchRequest.serializer(), request)
}
