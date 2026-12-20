package app.spherecam.core.session

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import java.nio.charset.StandardCharsets

/**
 * Typed error raised when decoding a `session.json` with an unsupported [schemaVersion].
 */
class UnsupportedSchema(val schemaVersion: Int) : IllegalArgumentException(
    "Unsupported session schemaVersion=$schemaVersion (supported=${SessionFile.CURRENT_SCHEMA_VERSION})"
)

/**
 * JSON codec for `session.json` schema v1 using the exact `kotlinx-serialization` flags from
 * CONTRACT `session_json`. Validates finite doubles before serialization.
 */
object SessionJson {

    @OptIn(ExperimentalSerializationApi::class)
    val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = false
    }

    fun decode(bytes: ByteArray): SessionFile {
        val text = bytes.toString(StandardCharsets.UTF_8)
        val decoded = json.decodeFromString(SessionFile.serializer(), text)
        if (decoded.schemaVersion > SessionFile.CURRENT_SCHEMA_VERSION || decoded.schemaVersion < 1) {
            throw UnsupportedSchema(decoded.schemaVersion)
        }
        return decoded
    }

    fun encode(session: SessionFile): ByteArray {
        validateFiniteDoubles(session)
        val encoded = json.encodeToString(SessionFile.serializer(), session)
        return encoded.toByteArray(StandardCharsets.UTF_8)
    }

    private fun validateFiniteDoubles(session: SessionFile) {
        session.camera?.let { cam ->
            requireFinite("camera.fxPx", cam.fxPx)
            requireFinite("camera.fyPx", cam.fyPx)
            requireFinite("camera.cxPx", cam.cxPx)
            requireFinite("camera.cyPx", cam.cyPx)
            cam.hfovDeg?.let { requireFinite("camera.hfovDeg", it) }
            cam.vfovDeg?.let { requireFinite("camera.vfovDeg", it) }
        }
        session.capture?.let { cap ->
            requireFinite("capture.overlapTarget", cap.overlapTarget)
            cap.portraitHFovDeg?.let { requireFinite("capture.portraitHFovDeg", it) }
            cap.portraitVFovDeg?.let { requireFinite("capture.portraitVFovDeg", it) }
            cap.startHeadingDeg?.let { requireFinite("capture.startHeadingDeg", it) }
            cap.headingOffsetDeg?.let { requireFinite("capture.headingOffsetDeg", it) }
        }
        session.frames.forEachIndexed { idx, frame ->
            frame.plannedYawDeg?.let { requireFinite("frames[$idx].plannedYawDeg", it) }
            frame.plannedPitchDeg?.let { requireFinite("frames[$idx].plannedPitchDeg", it) }
            requireFinite("frames[$idx].quat.w", frame.quat.w)
            requireFinite("frames[$idx].quat.x", frame.quat.x)
            requireFinite("frames[$idx].quat.y", frame.quat.y)
            requireFinite("frames[$idx].quat.z", frame.quat.z)
            frame.focusDistanceDiopters?.let { requireFinite("frames[$idx].focusDistanceDiopters", it) }
            frame.neighbors.forEachIndexed { nIdx, neighbor ->
                requireFinite("frames[$idx].neighbors[$nIdx].overlap", neighbor.overlap)
            }
        }
        session.output?.heading?.let { heading ->
            heading.initialViewHeadingDeg?.let { requireFinite("output.heading.initialViewHeadingDeg", it) }
            heading.poseHeadingDeg?.let { requireFinite("output.heading.poseHeadingDeg", it) }
        }
    }

    private fun requireFinite(fieldName: String, value: Double) {
        require(value.isFinite()) {
            "Non-finite Double ($value) in $fieldName cannot be serialized to JSON"
        }
    }
}
