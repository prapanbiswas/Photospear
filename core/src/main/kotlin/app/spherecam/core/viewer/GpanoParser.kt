package app.spherecam.core.viewer

import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.abs
import kotlin.math.max

const val GPANO_NAMESPACE_URI = "http://ns.google.com/photos/1.0/panorama/"
private const val XMP_APP1_HEADER = "http://ns.adobe.com/xap/1.0/\u0000"
private const val JPEG_MARKER_PREFIX = 0xFF
private const val JPEG_SOI = 0xD8
private const val JPEG_EOI = 0xD9
private const val JPEG_SOS = 0xDA
private const val JPEG_APP1 = 0xE1
private const val JPEG_RST0 = 0xD0
private const val JPEG_RST7 = 0xD7
private const val JPEG_TEM = 0x01
private const val EQUIRECTANGULAR = "equirectangular"
private const val ASPECT_TWO_TO_ONE = 2.0f
private const val ASPECT_TOLERANCE = 0.02f

data class GpanoMetadata(
    val projectionType: String? = null,
    val fullPanoWidthPixels: Int? = null,
    val fullPanoHeightPixels: Int? = null,
    val croppedAreaImageWidthPixels: Int? = null,
    val croppedAreaImageHeightPixels: Int? = null,
    val croppedAreaLeftPixels: Int? = null,
    val croppedAreaTopPixels: Int? = null,
    val poseHeadingDegrees: Float? = null,
    val initialViewHeadingDegrees: Float? = null,
    val initialViewPitchDegrees: Float? = null
) {
    fun hasAnyTag(): Boolean =
        projectionType != null ||
            fullPanoWidthPixels != null ||
            fullPanoHeightPixels != null ||
            croppedAreaImageWidthPixels != null ||
            croppedAreaImageHeightPixels != null ||
            croppedAreaLeftPixels != null ||
            croppedAreaTopPixels != null ||
            poseHeadingDegrees != null ||
            initialViewHeadingDegrees != null ||
            initialViewPitchDegrees != null
}

sealed interface CropResolution {
    data class Supported(
        val originU: Float,
        val originV: Float,
        val scaleU: Float,
        val scaleV: Float,
        val initialYawDeg: Float,
        val initialPitchDeg: Float
    ) : CropResolution

    data object Unsupported : CropResolution
}

object GpanoParser {

    private val xmpHeaderBytes = XMP_APP1_HEADER.toByteArray(Charsets.US_ASCII)

    fun parseFromBytes(bytes: ByteArray): GpanoMetadata? {
        return parseFromStream(ByteArrayInputStream(bytes))
    }

    fun parseFromStream(input: InputStream): GpanoMetadata? {
        return runCatching { scanJpegForGpano(input) }.getOrNull()
    }

    fun parseFromXmpXml(xml: String): GpanoMetadata? {
        if (xml.isBlank()) return null
        return runCatching { parseXmlDocument(xml) }.getOrNull()
    }

    fun resolveCrop(
        meta: GpanoMetadata?,
        imageWidth: Int,
        imageHeight: Int
    ): CropResolution {
        if (imageWidth <= 0 || imageHeight <= 0) return CropResolution.Unsupported

        val initialYaw = ViewerMath.normalizeYaw(meta?.initialViewHeadingDegrees ?: VIEWER_DEFAULT_YAW_DEG)
        val initialPitch = ViewerMath.clampPitch(meta?.initialViewPitchDegrees ?: VIEWER_DEFAULT_PITCH_DEG)

        val proj = meta?.projectionType?.trim()
        val isEquirect = proj != null && proj.equals(EQUIRECTANGULAR, ignoreCase = true)

        if (!isEquirect) {
            return if (isAspectTwoToOne(imageWidth, imageHeight)) {
                CropResolution.Supported(
                    originU = 0f,
                    originV = 0f,
                    scaleU = 1f,
                    scaleV = 1f,
                    initialYawDeg = initialYaw,
                    initialPitchDeg = initialPitch
                )
            } else {
                CropResolution.Unsupported
            }
        }

        val fullW = meta.fullPanoWidthPixels
        val fullH = meta.fullPanoHeightPixels
        if (fullW != null && fullH != null && fullW > 0 && fullH > 0) {
            val cropW = (meta.croppedAreaImageWidthPixels ?: imageWidth).coerceAtLeast(1)
            val cropH = (meta.croppedAreaImageHeightPixels ?: imageHeight).coerceAtLeast(1)
            val left = (meta.croppedAreaLeftPixels ?: 0).coerceAtLeast(0)
            val top = (meta.croppedAreaTopPixels ?: 0).coerceAtLeast(0)

            return CropResolution.Supported(
                originU = left.toFloat() / fullW.toFloat(),
                originV = top.toFloat() / fullH.toFloat(),
                scaleU = (cropW.toFloat() / fullW.toFloat()).coerceIn(1e-4f, 1f),
                scaleV = (cropH.toFloat() / fullH.toFloat()).coerceIn(1e-4f, 1f),
                initialYawDeg = initialYaw,
                initialPitchDeg = initialPitch
            )
        }

        return if (isAspectTwoToOne(imageWidth, imageHeight)) {
            CropResolution.Supported(
                originU = 0f,
                originV = 0f,
                scaleU = 1f,
                scaleV = 1f,
                initialYawDeg = initialYaw,
                initialPitchDeg = initialPitch
            )
        } else {
            CropResolution.Unsupported
        }
    }

    private fun isAspectTwoToOne(width: Int, height: Int): Boolean {
        val ratio = width.toFloat() / height.toFloat()
        return abs(ratio - ASPECT_TWO_TO_ONE) <= ASPECT_TOLERANCE ||
            abs(width - 2 * height) <= max(2, height / 50)
    }

    private fun scanJpegForGpano(input: InputStream): GpanoMetadata? {
        val b0 = input.read()
        val b1 = input.read()
        if (b0 != JPEG_MARKER_PREFIX || b1 != JPEG_SOI) return null

        while (true) {
            var next = input.read()
            if (next < 0) return null
            if (next != JPEG_MARKER_PREFIX) continue

            var marker: Int
            do {
                marker = input.read()
                if (marker < 0) return null
            } while (marker == JPEG_MARKER_PREFIX)

            if (marker == JPEG_SOS || marker == JPEG_EOI) {
                return null
            }
            if (marker == 0 || marker == JPEG_TEM || marker in JPEG_RST0..JPEG_RST7) {
                continue
            }

            val lenHi = input.read()
            val lenLo = input.read()
            if (lenHi < 0 || lenLo < 0) return null
            val segmentLength = (lenHi shl 8) or lenLo
            if (segmentLength < 2) return null
            val payloadLength = segmentLength - 2

            if (marker == JPEG_APP1 && payloadLength > xmpHeaderBytes.size) {
                val payload = readExactOrNull(input, payloadLength) ?: return null
                if (startsWithXmpHeader(payload)) {
                    val xmlBytesLen = payload.size - xmpHeaderBytes.size
                    val xml = String(payload, xmpHeaderBytes.size, xmlBytesLen, Charsets.UTF_8)
                    val parsed = parseFromXmpXml(xml)
                    if (parsed != null && parsed.hasAnyTag()) {
                        return parsed
                    }
                }
            } else {
                if (!skipExact(input, payloadLength.toLong())) return null
            }
        }
    }

    private fun startsWithXmpHeader(payload: ByteArray): Boolean {
        if (payload.size < xmpHeaderBytes.size) return false
        for (i in xmpHeaderBytes.indices) {
            if (payload[i] != xmpHeaderBytes[i]) return false
        }
        return true
    }

    private fun readExactOrNull(input: InputStream, count: Int): ByteArray? {
        val out = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(out, offset, count - offset)
            if (read <= 0) return null
            offset += read
        }
        return out
    }

    private fun skipExact(input: InputStream, count: Long): Boolean {
        var remaining = count
        val scratch = ByteArray(1024)
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val read = input.read(scratch, 0, minOf(remaining, scratch.size.toLong()).toInt())
                if (read < 0) throw EOFException()
                remaining -= read
            }
        }
        return true
    }

    private fun parseXmlDocument(xml: String): GpanoMetadata? {
        val trimmedEnd = xml.indexOf('\u0000')
        val cleanXml = (if (trimmedEnd >= 0) xml.substring(0, trimmedEnd) else xml).trim()
        if (cleanXml.isEmpty()) return null

        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isExpandEntityReferences = false
            runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
        }
        val builder = factory.newDocumentBuilder()
        // Suppress default stderr error printing on truncated/invalid test fixtures.
        builder.setErrorHandler(null)
        val doc = builder.parse(InputSource(StringReader(cleanXml)))
        val values = LinkedHashMap<String, String>()

        fun collectFromElement(el: Element) {
            val attrs = el.attributes
            for (i in 0 until attrs.length) {
                val attr = attrs.item(i)
                if (attr.namespaceURI == GPANO_NAMESPACE_URI) {
                    val key = attr.localName ?: attr.nodeName.substringAfter(':')
                    values.putIfAbsent(key, attr.nodeValue.trim())
                }
            }
            if (el.namespaceURI == GPANO_NAMESPACE_URI) {
                val key = el.localName ?: el.nodeName.substringAfter(':')
                val text = el.textContent?.trim().orEmpty()
                if (text.isNotEmpty()) {
                    values.putIfAbsent(key, text)
                }
            }
            val children = el.childNodes
            for (i in 0 until children.length) {
                val child = children.item(i)
                if (child is Element) {
                    collectFromElement(child)
                }
            }
        }

        doc.documentElement?.let(::collectFromElement)
        if (values.isEmpty()) return null

        return GpanoMetadata(
            projectionType = values["ProjectionType"],
            fullPanoWidthPixels = values["FullPanoWidthPixels"]?.toIntOrNull(),
            fullPanoHeightPixels = values["FullPanoHeightPixels"]?.toIntOrNull(),
            croppedAreaImageWidthPixels = values["CroppedAreaImageWidthPixels"]?.toIntOrNull(),
            croppedAreaImageHeightPixels = values["CroppedAreaImageHeightPixels"]?.toIntOrNull(),
            croppedAreaLeftPixels = values["CroppedAreaLeftPixels"]?.toIntOrNull(),
            croppedAreaTopPixels = values["CroppedAreaTopPixels"]?.toIntOrNull(),
            poseHeadingDegrees = values["PoseHeadingDegrees"]?.toFloatOrNull(),
            initialViewHeadingDegrees = values["InitialViewHeadingDegrees"]?.toFloatOrNull(),
            initialViewPitchDegrees = values["InitialViewPitchDegrees"]?.toFloatOrNull()
        )
    }
}
