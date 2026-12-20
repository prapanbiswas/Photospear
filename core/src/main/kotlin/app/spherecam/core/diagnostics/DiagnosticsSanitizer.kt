package app.spherecam.core.diagnostics

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * Strips sensitive fields (`capture.gps`, `output.mediaUri`) and any absolute filesystem/URI
 * paths from `session.json` diagnostics exports while keeping unknown keys and relative paths.
 */
object DiagnosticsSanitizer {

    private const val REDACTED_PATH = "[REDACTED_PATH]"

    @OptIn(ExperimentalSerializationApi::class)
    private val prettyJson: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = true
        prettyPrint = true
        prettyPrintIndent = "  "
    }

    fun sanitizeSessionJson(rawJson: String): String {
        val root = try {
            prettyJson.parseToJsonElement(rawJson)
        } catch (_: Throwable) {
            return redactRawFallback(rawJson)
        }
        val sanitized = sanitizeElement(root, parentKey = null, grandParentKey = null)
        return prettyJson.encodeToString(JsonElement.serializer(), sanitized)
    }

    private fun sanitizeElement(
        element: JsonElement,
        parentKey: String?,
        grandParentKey: String?
    ): JsonElement = when (element) {
        is JsonObject -> {
            buildJsonObject {
                for ((key, value) in element) {
                    if (parentKey == null && key == "capture" && value is JsonObject) {
                        put(key, sanitizeCaptureObject(value))
                        continue
                    }
                    if (parentKey == null && key == "output" && value is JsonObject) {
                        put(key, sanitizeOutputObject(value))
                        continue
                    }
                    if (parentKey == "capture" && key == "gps") {
                        continue
                    }
                    if (parentKey == "output" && key == "mediaUri") {
                        continue
                    }
                    put(key, sanitizeElement(value, parentKey = key, grandParentKey = parentKey))
                }
            }
        }

        is JsonArray -> JsonArray(
            element.map { item ->
                sanitizeElement(item, parentKey = parentKey, grandParentKey = grandParentKey)
            }
        )

        is JsonPrimitive -> {
            if (element.isString && isAbsolutePathOrUri(element.content)) {
                JsonPrimitive(REDACTED_PATH)
            } else {
                element
            }
        }
    }

    private fun sanitizeCaptureObject(obj: JsonObject): JsonObject = buildJsonObject {
        for ((key, value) in obj) {
            if (key == "gps") continue
            put(key, sanitizeElement(value, parentKey = key, grandParentKey = "capture"))
        }
    }

    private fun sanitizeOutputObject(obj: JsonObject): JsonObject = buildJsonObject {
        for ((key, value) in obj) {
            if (key == "mediaUri") continue
            put(key, sanitizeElement(value, parentKey = key, grandParentKey = "output"))
        }
    }

    internal fun isAbsolutePathOrUri(value: String): Boolean {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.startsWith("/")) return true
        if (trimmed.startsWith("file://", ignoreCase = true)) return true
        if (trimmed.startsWith("content://", ignoreCase = true)) return true
        if (trimmed.length >= 3 && trimmed[0].isLetter() && trimmed[1] == ':' && (trimmed[2] == '\\' || trimmed[2] == '/')) {
            return true
        }
        return false
    }

    private fun redactRawFallback(rawJson: String): String =
        rawJson.replace(
            Regex("""(content://|file://|/(?:data|storage|sdcard|mnt|var|tmp|home|Users)/)[^\s",\]}]+"""),
            REDACTED_PATH
        )
}
