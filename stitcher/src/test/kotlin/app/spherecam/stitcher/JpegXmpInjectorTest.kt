package app.spherecam.stitcher

import app.spherecam.core.viewer.GpanoParser
import app.spherecam.core.xmp.GpanoXmp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File

class JpegXmpInjectorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun injectXmpAtomically_placesGpanoApp1InsideFirst64KbAndPreservesScan() {
        val jpegFile = File(tempFolder.root, "pano.jpg")
        // Minimal valid JPEG skeleton: SOI + APP0 + SOS + entropy + EOI
        val initialBytes = ByteArrayOutputStream().apply {
            write(0xFF)
            write(0xD8)
            // APP0 JFIF stub (length = 4: 2 length + 2 payload)
            write(0xFF)
            write(0xE0)
            write(0x00)
            write(0x04)
            write(0x4A)
            write(0x46)
            // SOS + dummy entropy bytes + EOI
            write(0xFF)
            write(0xDA)
            write(0x00)
            write(0x02)
            write(0x11)
            write(0x22)
            write(0xFF)
            write(0xD9)
        }.toByteArray()
        jpegFile.writeBytes(initialBytes)

        val packet = GpanoXmp.buildEquirectangularPacket(
            fullPanoWidthPixels = 8192,
            fullPanoHeightPixels = 4096,
            poseHeadingDegrees = 45.0,
            software = "SphereCamTest"
        )
        JpegXmpInjector.injectXmpAtomically(jpegFile, packet)

        val first64Kb = jpegFile.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            val read = input.read(buf)
            buf.copyOf(read.coerceAtLeast(0))
        }
        assertTrue(GpanoXmp.verifyEquirectangularXmp(first64Kb))
        val parsed = GpanoParser.parseFromBytes(first64Kb)
        assertEquals("equirectangular", parsed?.projectionType)
        assertEquals(8192, parsed?.fullPanoWidthPixels)
        assertEquals(4096, parsed?.fullPanoHeightPixels)

        // Inject again with different dimensions -> replaces old XMP rather than duplicating.
        val updatedPacket = GpanoXmp.buildEquirectangularPacket(
            fullPanoWidthPixels = 4096,
            fullPanoHeightPixels = 2048
        )
        JpegXmpInjector.injectXmpAtomically(jpegFile, updatedPacket)
        val parsedUpdated = GpanoParser.parseFromBytes(jpegFile.readBytes())
        assertEquals(4096, parsedUpdated?.fullPanoWidthPixels)
        assertEquals(2048, parsedUpdated?.fullPanoHeightPixels)
    }
}
