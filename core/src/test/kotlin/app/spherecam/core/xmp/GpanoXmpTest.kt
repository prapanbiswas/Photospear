package app.spherecam.core.xmp

import app.spherecam.core.viewer.GpanoParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

class GpanoXmpTest {

    @Test
    fun buildEquirectangularPacket_containsConsistentFullPanoAndCropTags() {
        val packet = GpanoXmp.buildEquirectangularPacket(
            fullPanoWidthPixels = 8192,
            fullPanoHeightPixels = 4096,
            initialViewHeadingDegrees = 123.45,
            poseHeadingDegrees = 270.0,
            software = "SphereCam 1.0 & Test"
        )

        assertTrue(packet.contains("<GPano:ProjectionType>equirectangular</GPano:ProjectionType>"))
        assertTrue(packet.contains("<GPano:UsePanoramaViewer>True</GPano:UsePanoramaViewer>"))
        assertTrue(packet.contains("<GPano:FullPanoWidthPixels>8192</GPano:FullPanoWidthPixels>"))
        assertTrue(packet.contains("<GPano:FullPanoHeightPixels>4096</GPano:FullPanoHeightPixels>"))
        assertTrue(packet.contains("<GPano:CroppedAreaImageWidthPixels>8192</GPano:CroppedAreaImageWidthPixels>"))
        assertTrue(packet.contains("<GPano:CroppedAreaImageHeightPixels>4096</GPano:CroppedAreaImageHeightPixels>"))
        assertTrue(packet.contains("<GPano:CroppedAreaLeftPixels>0</GPano:CroppedAreaLeftPixels>"))
        assertTrue(packet.contains("<GPano:CroppedAreaTopPixels>0</GPano:CroppedAreaTopPixels>"))
        assertTrue(packet.contains("<GPano:InitialViewHeadingDegrees>123.45</GPano:InitialViewHeadingDegrees>"))
        assertTrue(packet.contains("<GPano:PoseHeadingDegrees>270.00</GPano:PoseHeadingDegrees>"))
        assertTrue(packet.contains("SphereCam 1.0 &amp; Test"))

        val parsed = GpanoParser.parseFromXmpXml(packet)
        assertNotNull(parsed)
        assertEquals("equirectangular", parsed?.projectionType)
        assertEquals(8192, parsed?.fullPanoWidthPixels)
        assertEquals(4096, parsed?.fullPanoHeightPixels)
        assertEquals(8192, parsed?.croppedAreaImageWidthPixels)
        assertEquals(4096, parsed?.croppedAreaImageHeightPixels)
        assertEquals(0, parsed?.croppedAreaLeftPixels)
        assertEquals(0, parsed?.croppedAreaTopPixels)
    }

    @Test
    fun packetSizeLimit_staysUnderMaxApp1BytesEvenWithLongSoftwareString() {
        val oversizedSoftware = "S".repeat(70_000)
        val packet = GpanoXmp.buildEquirectangularPacket(
            fullPanoWidthPixels = 12288,
            fullPanoHeightPixels = 6144,
            software = oversizedSoftware
        )

        val xmlBytes = GpanoXmp.encodePacketBytes(packet)
        assertTrue(
            "XMP APP1 payload must be <= ${GpanoXmp.MAX_XMP_PACKET_BYTES} bytes",
            xmlBytes.size + GpanoXmp.headerBytes.size <= GpanoXmp.MAX_XMP_PACKET_BYTES
        )
    }

    @Test
    fun verifyEquirectangularXmp_detectsInjectedApp1InFirst64Kb() {
        val packet = GpanoXmp.buildEquirectangularPacket(
            fullPanoWidthPixels = 4096,
            fullPanoHeightPixels = 2048
        )
        val xmlBytes = packet.toByteArray(StandardCharsets.UTF_8)
        val payloadLen = GpanoXmp.headerBytes.size + xmlBytes.size
        val segmentLen = payloadLen + 2

        val jpegPrefix = ByteArrayOutputStream().apply {
            // SOI
            write(0xFF)
            write(0xD8)
            // APP1 XMP
            write(0xFF)
            write(0xE1)
            write((segmentLen ushr 8) and 0xFF)
            write(segmentLen and 0xFF)
            write(GpanoXmp.headerBytes)
            write(xmlBytes)
            // SOS + dummy image data
            write(0xFF)
            write(0xDA)
            write(0x00)
            write(0x03)
            write(0x00)
        }.toByteArray()

        assertTrue(GpanoXmp.verifyEquirectangularXmp(jpegPrefix))
        assertFalse(GpanoXmp.verifyEquirectangularXmp(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())))
    }

    @Test
    fun goldenFile_matchesSharedCppAndKotlinContract() {
        val goldenFile = listOf(
            java.io.File("../tools/golden/gpano.xmp"),
            java.io.File("tools/golden/gpano.xmp")
        ).firstOrNull { it.isFile }
        assertNotNull("Expected tools/golden/gpano.xmp to exist", goldenFile)

        val xml = goldenFile!!.readText(StandardCharsets.UTF_8)
        val xmlBytes = xml.toByteArray(StandardCharsets.UTF_8)
        assertTrue(
            "Golden XMP APP1 payload must be <= ${GpanoXmp.MAX_XMP_PACKET_BYTES} bytes",
            xmlBytes.size + GpanoXmp.headerBytes.size <= GpanoXmp.MAX_XMP_PACKET_BYTES
        )

        assertTrue(xml.contains("<GPano:UsePanoramaViewer>True</GPano:UsePanoramaViewer>"))
        assertTrue(xml.contains("<GPano:StitchingSoftware>SphereCam 1.0.0</GPano:StitchingSoftware>"))
        assertTrue(xml.contains("<GPano:SourcePhotosCount>24</GPano:SourcePhotosCount>"))

        val parsed = GpanoParser.parseFromXmpXml(xml)
        assertNotNull(parsed)
        assertEquals("equirectangular", parsed?.projectionType)
        assertEquals(8192, parsed?.fullPanoWidthPixels)
        assertEquals(4096, parsed?.fullPanoHeightPixels)
        assertEquals(8192, parsed?.croppedAreaImageWidthPixels)
        assertEquals(4096, parsed?.croppedAreaImageHeightPixels)
        assertEquals(0, parsed?.croppedAreaLeftPixels)
        assertEquals(0, parsed?.croppedAreaTopPixels)
        assertEquals(0f, parsed?.initialViewHeadingDegrees ?: -1f, 1e-4f)
        assertEquals(0f, parsed?.initialViewPitchDegrees ?: -1f, 1e-4f)
        assertEquals(123.5f, parsed?.poseHeadingDegrees ?: -1f, 1e-4f)

        val crop = GpanoParser.resolveCrop(parsed, 8192, 4096)
        assertTrue(crop is app.spherecam.core.viewer.CropResolution.Supported)
        val supported = crop as app.spherecam.core.viewer.CropResolution.Supported
        assertEquals(0f, supported.initialYawDeg, 1e-4f)
        assertEquals(0f, supported.initialPitchDeg, 1e-4f)
        assertEquals(0f, supported.originU, 1e-5f)
        assertEquals(0f, supported.originV, 1e-5f)
        assertEquals(1f, supported.scaleU, 1e-5f)
        assertEquals(1f, supported.scaleV, 1e-5f)

        val payloadLen = GpanoXmp.headerBytes.size + xmlBytes.size
        val segmentLen = payloadLen + 2
        val jpegPrefix = ByteArrayOutputStream().apply {
            write(0xFF)
            write(0xD8)
            write(0xFF)
            write(0xE1)
            write((segmentLen ushr 8) and 0xFF)
            write(segmentLen and 0xFF)
            write(GpanoXmp.headerBytes)
            write(xmlBytes)
            write(0xFF)
            write(0xDA)
            write(0x00)
            write(0x03)
            write(0x00)
        }.toByteArray()
        assertTrue(GpanoXmp.verifyEquirectangularXmp(jpegPrefix))
    }
}
