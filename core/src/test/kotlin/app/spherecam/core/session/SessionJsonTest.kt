package app.spherecam.core.session

import app.spherecam.core.grid.GridPlanner
import app.spherecam.core.math.Quat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

private const val MAX_28_FRAME_JSON_BYTES = 40 * 1024

class SessionJsonTest {

    @Test
    fun fullContractExampleRoundTripsAndIgnoresUnknownFields() {
        val rawJson = """
            {
              "schemaVersion": 1,
              "sessionId": "20261122T101530Z_ab12cd",
              "createdAtEpochMs": 1795000000000,
              "appVersion": "1.0.0",
              "status": "DONE",
              "futureExperimentalTag": "ignore_me",
              "device": { "manufacturer": "Xiaomi", "model": "23049PCD8G", "androidSdk": 34 },
              "camera": {
                "cameraId": "0", "sensorOrientation": 90,
                "imageWidth": 4000, "imageHeight": 3000,
                "fxPx": 3080.0, "fyPx": 3080.0, "cxPx": 2000.0, "cyPx": 1500.0,
                "intrinsicsSource": "LENS_INTRINSIC_CALIBRATION",
                "hfovDeg": 66.0, "vfovDeg": 51.9
              },
              "imu": { "sensorType": "GAME_ROTATION_VECTOR", "worldFrame": "GAME", "gyroTrustworthy": true },
              "capture": {
                "awbLocked": true, "hdr": false, "jpegQuality": 95, "keepRawFrames": true,
                "overlapTarget": 0.30, "gridVersion": 1,
                "portraitHFovDeg": 51.9, "portraitVFovDeg": 66.0,
                "startHeadingDeg": 123.4, "plannedFrameCount": 28
              },
              "frames": [
                {
                  "id": 0, "nodeId": "r0c0", "ring": 0, "index": 0,
                  "plannedYawDeg": 0.0, "plannedPitchDeg": 0.0,
                  "file": "frames/f000.jpg",
                  "exposureFiles": null,
                  "quat": { "w": 1.0, "x": 0.0, "y": 0.0, "z": 0.0 },
                  "capturedAtElapsedNs": 123456789,
                  "exposureTimeNs": 8000000, "iso": 100, "focusDistanceDiopters": 0.0,
                  "neighbors": [ { "id": 1, "overlap": 0.31 }, { "id": 9, "overlap": 0.12 } ],
                  "extraNested": { "a": 1 }
                }
              ],
              "output": {
                "mediaUri": "content://media/external/images/media/42",
                "width": 8192, "height": 4096, "preset": "ULTRA", "jpegQuality": 98,
                "viewerProxy": "out/pano_view.jpg", "thumb": "out/pano_thumb.jpg",
                "stitchedAtEpochMs": 1795000999999,
                "heading": { "initialViewHeadingDeg": 12.5, "poseHeadingDeg": null }
              }
            }
        """.trimIndent()

        val decoded = SessionJson.decode(rawJson.toByteArray(StandardCharsets.UTF_8))
        assertEquals(1, decoded.schemaVersion)
        assertEquals("20261122T101530Z_ab12cd", decoded.sessionId)
        assertEquals(SessionStatus.DONE, decoded.status)
        assertEquals("ULTRA", decoded.output?.preset)
        assertNull(decoded.frames[0].exposureFiles)
        assertNull(decoded.output?.heading?.poseHeadingDeg)

        val reEncoded = SessionJson.encode(decoded)
        val reDecoded = SessionJson.decode(reEncoded)
        assertEquals(decoded, reDecoded)
    }

    @Test
    fun missingOptionalFieldsDecodeAsNull() {
        val minimalJson = """
            {
              "schemaVersion": 1,
              "sessionId": "20261122T101530Z_min001",
              "createdAtEpochMs": 1795000000000,
              "status": "CAPTURING"
            }
        """.trimIndent()

        val decoded = SessionJson.decode(minimalJson.toByteArray(StandardCharsets.UTF_8))
        assertNull(decoded.appVersion)
        assertNull(decoded.device)
        assertNull(decoded.camera)
        assertNull(decoded.imu)
        assertNull(decoded.capture)
        assertNull(decoded.output)
        assertTrue(decoded.frames.isEmpty())
    }

    @Test(expected = UnsupportedSchema::class)
    fun schemaVersionAbove1ThrowsUnsupportedSchema() {
        val futureJson = """
            {
              "schemaVersion": 2,
              "sessionId": "20261122T101530Z_fut001",
              "createdAtEpochMs": 1795000000000,
              "status": "CAPTURING"
            }
        """.trimIndent()
        SessionJson.decode(futureJson.toByteArray(StandardCharsets.UTF_8))
    }

    @Test
    fun full28FrameSessionRoundTripsUnder40Kb() {
        val plan = GridPlanner.plan(51.5, 66.0, 0.30)
        val frames = plan.nodes.map { node ->
            FrameRecord(
                id = node.id,
                nodeId = node.nodeId,
                ring = node.ring,
                index = node.index,
                plannedYawDeg = node.yawDeg,
                plannedPitchDeg = node.pitchDeg,
                file = "frames/f${node.id.toString().padStart(3, '0')}.jpg",
                quat = Quat.IDENTITY.toDto(),
                capturedAtElapsedNs = 1_000_000_000L + node.id * 500_000_000L,
                exposureTimeNs = 8_000_000L,
                iso = 100,
                focusDistanceDiopters = 0.0,
                neighbors = listOf(
                    NeighborDto(id = (node.id + 1) % 28, overlap = 0.32),
                    NeighborDto(id = (node.id + 27) % 28, overlap = 0.31)
                )
            )
        }
        val session = SessionFile(
            schemaVersion = 1,
            sessionId = "20261122T101530Z_ab12cd",
            createdAtEpochMs = 1_795_000_000_000L,
            appVersion = "0.1.0",
            status = SessionStatus.CAPTURED,
            device = DeviceSection("Google", "Pixel 8", 35),
            camera = CameraSection("0", 90, 4000, 3000, 3080.0, 3080.0, 2000.0, 1500.0, IntrinsicsSource.LENS_INTRINSIC_CALIBRATION, 66.0, 51.5),
            imu = ImuSection("GAME_ROTATION_VECTOR", WorldFrame.GAME, true),
            capture = CaptureSection(true, false, 92, true, 0.30, 1, 51.5, 66.0, 12.3, 28),
            frames = frames
        )

        val encoded = SessionJson.encode(session)
        assertTrue(
            "Expected encoded 28-frame JSON < 40 KB, was ${encoded.size} bytes",
            encoded.size < MAX_28_FRAME_JSON_BYTES
        )
        assertEquals(session, SessionJson.decode(encoded))
    }

    @Test(expected = IllegalArgumentException::class)
    fun nonFiniteDoubleIsRejectedBeforeSerialization() {
        val session = SessionFile(
            sessionId = "20261122T101530Z_nan001",
            createdAtEpochMs = 1_795_000_000_000L,
            frames = listOf(
                FrameRecord(
                    id = 0,
                    file = "frames/f000.jpg",
                    quat = QuatDto(Double.NaN, 0.0, 0.0, 0.0)
                )
            )
        )
        SessionJson.encode(session)
    }

    @Test
    fun headingOffsetDegIsOptionalAndRoundTrips() {
        val withoutOffsetJson = """
            {
              "schemaVersion": 1,
              "sessionId": "20261122T101530Z_nooff",
              "createdAtEpochMs": 1795000000000,
              "status": "CAPTURING",
              "capture": {
                "startHeadingDeg": 45.0,
                "plannedFrameCount": 28
              }
            }
        """.trimIndent()
        val decodedWithout = SessionJson.decode(withoutOffsetJson.toByteArray(StandardCharsets.UTF_8))
        assertNull(decodedWithout.capture?.headingOffsetDeg)

        val withOffset = decodedWithout.copy(
            capture = decodedWithout.capture!!.copy(headingOffsetDeg = -17.5)
        )
        val encoded = SessionJson.encode(withOffset)
        val reDecoded = SessionJson.decode(encoded)
        assertEquals(-17.5, reDecoded.capture?.headingOffsetDeg ?: Double.NaN, 1e-9)
        assertEquals(45.0, reDecoded.capture?.startHeadingDeg ?: Double.NaN, 1e-9)
    }
}
