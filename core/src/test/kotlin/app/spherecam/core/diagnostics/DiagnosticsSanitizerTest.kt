package app.spherecam.core.diagnostics

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsSanitizerTest {

    @Test
    fun `sanitizeSessionJson removes capture gps, output mediaUri, and absolute paths while preserving unknown fields`() {
        val raw = """
            {
              "schemaVersion": 1,
              "sessionId": "2026-12-17_100000_abcd",
              "createdAtEpochMs": 1700000000000,
              "status": "DONE",
              "customDebugBlock": {
                "vendorNote": "keep-me",
                "leakPath": "/data/user/0/com.example/files/secret.jpg"
              },
              "capture": {
                "awbLocked": true,
                "hdr": false,
                "jpegQuality": 92,
                "gps": {
                  "lat": 23.8103,
                  "lon": 90.4125,
                  "altM": 12.5
                },
                "extraTempUri": "content://media/external/images/media/1234"
              },
              "frames": [
                {
                  "id": 0,
                  "file": "frames/f000.jpg",
                  "rawDump": "file:///storage/emulated/0/raw.dng",
                  "quat": { "w": 1.0, "x": 0.0, "y": 0.0, "z": 0.0 }
                }
              ],
              "output": {
                "mediaUri": "content://media/external/images/media/9999",
                "width": 8192,
                "height": 4096,
                "viewerProxy": "out/pano_view.jpg",
                "thumb": "out/pano_thumb.jpg",
                "extraExportPath": "/sdcard/Pictures/SphereCam/pano.jpg"
              }
            }
        """.trimIndent()

        val sanitizedText = DiagnosticsSanitizer.sanitizeSessionJson(raw)
        val obj = Json.parseToJsonElement(sanitizedText).jsonObject

        // capture.gps removed
        val capture = obj["capture"]!!.jsonObject
        assertNull(capture["gps"])
        assertEquals("[REDACTED_PATH]", capture["extraTempUri"]!!.jsonPrimitive.content)

        // output.mediaUri removed, relative paths preserved
        val output = obj["output"]!!.jsonObject
        assertNull(output["mediaUri"])
        assertEquals("out/pano_view.jpg", output["viewerProxy"]!!.jsonPrimitive.content)
        assertEquals("out/pano_thumb.jpg", output["thumb"]!!.jsonPrimitive.content)
        assertEquals("[REDACTED_PATH]", output["extraExportPath"]!!.jsonPrimitive.content)

        // Relative frame path preserved, absolute file URI redacted
        val frame0 = obj["frames"]!!.jsonArray[0].jsonObject
        assertEquals("frames/f000.jpg", frame0["file"]!!.jsonPrimitive.content)
        assertEquals("[REDACTED_PATH]", frame0["rawDump"]!!.jsonPrimitive.content)

        // Unknown fields preserved
        val custom = obj["customDebugBlock"]!!.jsonObject
        assertEquals("keep-me", custom["vendorNote"]!!.jsonPrimitive.content)
        assertEquals("[REDACTED_PATH]", custom["leakPath"]!!.jsonPrimitive.content)

        // Ensure GPS numbers or absolute paths never appear in text
        assertFalse(sanitizedText.contains("23.8103"))
        assertFalse(sanitizedText.contains("90.4125"))
        assertFalse(sanitizedText.contains("content://media/"))
        assertFalse(sanitizedText.contains("/data/user/0"))
        assertTrue(sanitizedText.contains("frames/f000.jpg"))
    }
}
