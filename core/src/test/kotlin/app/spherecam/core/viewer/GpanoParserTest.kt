package app.spherecam.core.viewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class GpanoParserTest {

    private val eps = 1e-4f

    @Test
    fun parsesAttributeStyleGpanoXmp() {
        val xmp = """
            <x:xmpmeta xmlns:x="adobe:ns:meta/">
              <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
                <rdf:Description rdf:about=""
                  xmlns:GPano="http://ns.google.com/photos/1.0/panorama/"
                  GPano:ProjectionType="equirectangular"
                  GPano:FullPanoWidthPixels="12000"
                  GPano:FullPanoHeightPixels="6000"
                  GPano:CroppedAreaImageWidthPixels="4000"
                  GPano:CroppedAreaImageHeightPixels="3000"
                  GPano:CroppedAreaLeftPixels="4000"
                  GPano:CroppedAreaTopPixels="1500"
                  GPano:PoseHeadingDegrees="120.5"
                  GPano:InitialViewHeadingDegrees="90.0"
                  GPano:InitialViewPitchDegrees="-10.0"/>
              </rdf:RDF>
            </x:xmpmeta>
        """.trimIndent()

        val jpeg = buildJpeg(listOf(app1Xmp(xmp)))
        val meta = GpanoParser.parseFromBytes(jpeg)
        assertNotNull(meta)
        meta!!
        assertEquals("equirectangular", meta.projectionType)
        assertEquals(12000, meta.fullPanoWidthPixels)
        assertEquals(6000, meta.fullPanoHeightPixels)
        assertEquals(4000, meta.croppedAreaImageWidthPixels)
        assertEquals(3000, meta.croppedAreaImageHeightPixels)
        assertEquals(4000, meta.croppedAreaLeftPixels)
        assertEquals(1500, meta.croppedAreaTopPixels)
        assertEquals(120.5f, meta.poseHeadingDegrees!!, eps)
        assertEquals(90f, meta.initialViewHeadingDegrees!!, eps)
        assertEquals(-10f, meta.initialViewPitchDegrees!!, eps)

        val crop = GpanoParser.resolveCrop(meta, imageWidth = 4000, imageHeight = 3000)
        assertTrue(crop is CropResolution.Supported)
        crop as CropResolution.Supported
        assertEquals(4000f / 12000f, crop.originU, eps)
        assertEquals(1500f / 6000f, crop.originV, eps)
        assertEquals(4000f / 12000f, crop.scaleU, eps)
        assertEquals(3000f / 6000f, crop.scaleV, eps)
        assertEquals(90f, crop.initialYawDeg, eps)
        assertEquals(-10f, crop.initialPitchDeg, eps)
    }

    @Test
    fun parsesElementStyleWithExifBeforeXmpAndSecondApp1() {
        val exifPayload = "Exif\u0000\u0000MM\u0000*".toByteArray(Charsets.US_ASCII)
        val nonGpanoXmp = """
            <x:xmpmeta xmlns:x="adobe:ns:meta/">
              <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
                <rdf:Description xmlns:dc="http://purl.org/dc/elements/1.1/">
                  <dc:creator>Test</dc:creator>
                </rdf:Description>
              </rdf:RDF>
            </x:xmpmeta>
        """.trimIndent()
        val gpanoElementXmp = """
            <x:xmpmeta xmlns:x="adobe:ns:meta/">
              <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
                <rdf:Description xmlns:GPano="http://ns.google.com/photos/1.0/panorama/">
                  <GPano:ProjectionType>equirectangular</GPano:ProjectionType>
                  <GPano:FullPanoWidthPixels>8000</GPano:FullPanoWidthPixels>
                  <GPano:FullPanoHeightPixels>4000</GPano:FullPanoHeightPixels>
                  <GPano:CroppedAreaImageWidthPixels>2667</GPano:CroppedAreaImageWidthPixels>
                  <GPano:CroppedAreaImageHeightPixels>4000</GPano:CroppedAreaImageHeightPixels>
                  <GPano:CroppedAreaLeftPixels>2666</GPano:CroppedAreaLeftPixels>
                  <GPano:CroppedAreaTopPixels>0</GPano:CroppedAreaTopPixels>
                  <GPano:InitialViewHeadingDegrees>270</GPano:InitialViewHeadingDegrees>
                </rdf:Description>
              </rdf:RDF>
            </x:xmpmeta>
        """.trimIndent()

        val jpeg = buildJpeg(
            listOf(
                0xE1 to exifPayload,
                app1Xmp(nonGpanoXmp),
                app1Xmp(gpanoElementXmp)
            )
        )
        val meta = GpanoParser.parseFromBytes(jpeg)
        assertNotNull(meta)
        assertEquals("equirectangular", meta!!.projectionType)
        assertEquals(8000, meta.fullPanoWidthPixels)
        assertEquals(2667, meta.croppedAreaImageWidthPixels)
        assertEquals(2666, meta.croppedAreaLeftPixels)
        assertNull(meta.poseHeadingDegrees)

        val crop = GpanoParser.resolveCrop(meta, 2667, 4000) as CropResolution.Supported
        // 270 deg normalizes to -90 deg.
        assertEquals(-90f, crop.initialYawDeg, eps)
    }

    @Test
    fun handlesMissingTagsTruncatedBytesAndAspectValidation() {
        // Empty/non-JPEG/truncated data never throw and return null.
        assertNull(GpanoParser.parseFromBytes(byteArrayOf()))
        assertNull(GpanoParser.parseFromBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE1.toByte(), 0x00)))
        val fullJpeg = buildJpeg(listOf(app1Xmp("<bad-xml")))
        assertNull(GpanoParser.parseFromBytes(fullJpeg))

        // Truncated before payload finishes.
        val truncated = fullJpeg.copyOf(12)
        assertNull(GpanoParser.parseFromBytes(truncated))

        // No GPano metadata: 2:1 image accepted, 4:3 image rejected.
        val twoToOne = GpanoParser.resolveCrop(null, 4096, 2048)
        assertTrue(twoToOne is CropResolution.Supported)
        val fourToThree = GpanoParser.resolveCrop(null, 4000, 3000)
        assertTrue(fourToThree is CropResolution.Unsupported)

        // Non-equirectangular projection on non-2:1 image rejected.
        val cyl = GpanoMetadata(projectionType = "cylindrical")
        assertTrue(GpanoParser.resolveCrop(cyl, 4000, 1500) is CropResolution.Unsupported)
    }

    private fun app1Xmp(xml: String): Pair<Int, ByteArray> {
        val header = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.US_ASCII)
        val body = xml.toByteArray(Charsets.UTF_8)
        return 0xE1 to (header + body)
    }

    private fun buildJpeg(segments: List<Pair<Int, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0xFF)
        out.write(0xD8) // SOI
        segments.forEach { (marker, payload) ->
            val segLen = payload.size + 2
            out.write(0xFF)
            out.write(marker)
            out.write((segLen ushr 8) and 0xFF)
            out.write(segLen and 0xFF)
            out.write(payload)
        }
        out.write(0xFF)
        out.write(0xDA) // SOS
        out.write(0x00)
        out.write(0x02)
        out.write(0x00)
        out.write(0xFF)
        out.write(0xD9) // EOI
        return out.toByteArray()
    }
}
