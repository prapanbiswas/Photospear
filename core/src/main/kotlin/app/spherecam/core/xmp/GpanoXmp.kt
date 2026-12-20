package app.spherecam.core.xmp

import app.spherecam.core.viewer.GPANO_NAMESPACE_URI
import app.spherecam.core.viewer.GpanoMetadata
import app.spherecam.core.viewer.GpanoParser
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Pure-Kotlin builder and verifier for Google GPano equirectangular XMP packets
 * embedded in JPEG APP1 markers.
 */
object GpanoXmp {

    // Standard Adobe XMP APP1 namespace header including trailing NUL byte (29 bytes).
    const val XMP_APP1_HEADER = "http://ns.adobe.com/xap/1.0/\u0000"

    // Maximum allowed XMP packet/APP1 payload size in bytes per JPEG APP1 constraint and spec.
    const val MAX_XMP_PACKET_BYTES = 65_502

    private const val FULL_CIRCLE_DEG = 360.0
    private const val EQUIRECTANGULAR = "equirectangular"
    private const val RDF_NS = "http://www.w3.org/1999/02/22-rdf-syntax-ns#"
    private const val X_NS = "adobe:ns:meta/"
    private const val XMP_NS = "http://ns.adobe.com/xap/1.0/"

    val headerBytes: ByteArray = XMP_APP1_HEADER.toByteArray(StandardCharsets.US_ASCII)

    fun buildEquirectangularPacket(
        fullPanoWidthPixels: Int,
        fullPanoHeightPixels: Int,
        croppedAreaImageWidthPixels: Int = fullPanoWidthPixels,
        croppedAreaImageHeightPixels: Int = fullPanoHeightPixels,
        croppedAreaLeftPixels: Int = 0,
        croppedAreaTopPixels: Int = 0,
        initialViewHeadingDegrees: Double? = null,
        poseHeadingDegrees: Double? = null,
        software: String? = null
    ): String {
        require(fullPanoWidthPixels > 0 && fullPanoHeightPixels > 0) {
            "Full pano dimensions must be positive: ${fullPanoWidthPixels}x$fullPanoHeightPixels"
        }
        require(croppedAreaImageWidthPixels > 0 && croppedAreaImageHeightPixels > 0) {
            "Cropped dimensions must be positive: ${croppedAreaImageWidthPixels}x$croppedAreaImageHeightPixels"
        }
        require(croppedAreaLeftPixels >= 0 && croppedAreaTopPixels >= 0) {
            "Cropped offsets must be non-negative: ($croppedAreaLeftPixels, $croppedAreaTopPixels)"
        }
        require(croppedAreaLeftPixels + croppedAreaImageWidthPixels <= fullPanoWidthPixels) {
            "Cropped width exceeds full pano width"
        }
        require(croppedAreaTopPixels + croppedAreaImageHeightPixels <= fullPanoHeightPixels) {
            "Cropped height exceeds full pano height"
        }

        val optionalTags = buildString {
            initialViewHeadingDegrees?.let { heading ->
                append("      <GPano:InitialViewHeadingDegrees>")
                append(formatDegrees(heading))
                append("</GPano:InitialViewHeadingDegrees>\n")
            }
            poseHeadingDegrees?.let { heading ->
                append("      <GPano:PoseHeadingDegrees>")
                append(formatDegrees(heading))
                append("</GPano:PoseHeadingDegrees>\n")
            }
            val cleanSoftware = software?.trim().orEmpty()
            if (cleanSoftware.isNotEmpty()) {
                append("      <xmp:CreatorTool>")
                append(escapeXml(cleanSoftware))
                append("</xmp:CreatorTool>\n")
            }
        }

        val packet = buildPacketString(
            fullPanoWidthPixels = fullPanoWidthPixels,
            fullPanoHeightPixels = fullPanoHeightPixels,
            croppedAreaImageWidthPixels = croppedAreaImageWidthPixels,
            croppedAreaImageHeightPixels = croppedAreaImageHeightPixels,
            croppedAreaLeftPixels = croppedAreaLeftPixels,
            croppedAreaTopPixels = croppedAreaTopPixels,
            optionalTags = optionalTags
        )

        val packetBytes = packet.toByteArray(StandardCharsets.UTF_8)
        if (packetBytes.size + headerBytes.size > MAX_XMP_PACKET_BYTES) {
            // Drop optional metadata first if a long CreatorTool pushes the packet near the limit.
            val minimalTags = buildString {
                initialViewHeadingDegrees?.let { heading ->
                    append("      <GPano:InitialViewHeadingDegrees>")
                    append(formatDegrees(heading))
                    append("</GPano:InitialViewHeadingDegrees>\n")
                }
                poseHeadingDegrees?.let { heading ->
                    append("      <GPano:PoseHeadingDegrees>")
                    append(formatDegrees(heading))
                    append("</GPano:PoseHeadingDegrees>\n")
                }
            }
            val minimalPacket = buildPacketString(
                fullPanoWidthPixels = fullPanoWidthPixels,
                fullPanoHeightPixels = fullPanoHeightPixels,
                croppedAreaImageWidthPixels = croppedAreaImageWidthPixels,
                croppedAreaImageHeightPixels = croppedAreaImageHeightPixels,
                croppedAreaLeftPixels = croppedAreaLeftPixels,
                croppedAreaTopPixels = croppedAreaTopPixels,
                optionalTags = minimalTags
            )
            val minimalSize = minimalPacket.toByteArray(StandardCharsets.UTF_8).size + headerBytes.size
            require(minimalSize <= MAX_XMP_PACKET_BYTES) {
                "XMP APP1 payload ($minimalSize bytes) exceeds $MAX_XMP_PACKET_BYTES byte limit"
            }
            return minimalPacket
        }
        return packet
    }

    fun encodePacketBytes(packet: String): ByteArray {
        val xmlBytes = packet.toByteArray(StandardCharsets.UTF_8)
        require(xmlBytes.size + headerBytes.size <= MAX_XMP_PACKET_BYTES) {
            "XMP APP1 payload (${xmlBytes.size + headerBytes.size} bytes) exceeds $MAX_XMP_PACKET_BYTES byte limit"
        }
        return xmlBytes
    }

    fun parseEquirectangularMetadata(firstBytes: ByteArray): GpanoMetadata? {
        val parsed = GpanoParser.parseFromBytes(firstBytes) ?: return null
        val isEquirect = parsed.projectionType?.trim()?.equals(EQUIRECTANGULAR, ignoreCase = true) == true
        val hasValidSize = (parsed.fullPanoWidthPixels ?: 0) > 0 && (parsed.fullPanoHeightPixels ?: 0) > 0
        return if (isEquirect && hasValidSize) parsed else null
    }

    fun verifyEquirectangularXmp(firstBytes: ByteArray): Boolean =
        parseEquirectangularMetadata(firstBytes) != null

    private fun buildPacketString(
        fullPanoWidthPixels: Int,
        fullPanoHeightPixels: Int,
        croppedAreaImageWidthPixels: Int,
        croppedAreaImageHeightPixels: Int,
        croppedAreaLeftPixels: Int,
        croppedAreaTopPixels: Int,
        optionalTags: String
    ): String {
        return buildString {
            append("<?xpacket begin=\"\uFEFF\" id=\"W5M0MpCehiHzreSzNTczkc9d\"?>\n")
            append("<x:xmpmeta xmlns:x=\"").append(X_NS).append("\">\n")
            append("  <rdf:RDF xmlns:rdf=\"").append(RDF_NS).append("\">\n")
            append("    <rdf:Description rdf:about=\"\"\n")
            append("        xmlns:GPano=\"").append(GPANO_NAMESPACE_URI).append("\"\n")
            append("        xmlns:xmp=\"").append(XMP_NS).append("\">\n")
            append("      <GPano:ProjectionType>").append(EQUIRECTANGULAR).append("</GPano:ProjectionType>\n")
            append("      <GPano:UsePanoramaViewer>True</GPano:UsePanoramaViewer>\n")
            append("      <GPano:FullPanoWidthPixels>").append(fullPanoWidthPixels).append("</GPano:FullPanoWidthPixels>\n")
            append("      <GPano:FullPanoHeightPixels>").append(fullPanoHeightPixels).append("</GPano:FullPanoHeightPixels>\n")
            append("      <GPano:CroppedAreaImageWidthPixels>").append(croppedAreaImageWidthPixels).append("</GPano:CroppedAreaImageWidthPixels>\n")
            append("      <GPano:CroppedAreaImageHeightPixels>").append(croppedAreaImageHeightPixels).append("</GPano:CroppedAreaImageHeightPixels>\n")
            append("      <GPano:CroppedAreaLeftPixels>").append(croppedAreaLeftPixels).append("</GPano:CroppedAreaLeftPixels>\n")
            append("      <GPano:CroppedAreaTopPixels>").append(croppedAreaTopPixels).append("</GPano:CroppedAreaTopPixels>\n")
            append(optionalTags)
            append("    </rdf:Description>\n")
            append("  </rdf:RDF>\n")
            append("</x:xmpmeta>\n")
            append("<?xpacket end=\"w\"?>")
        }
    }

    private fun formatDegrees(deg: Double): String {
        val wrapped = ((deg % FULL_CIRCLE_DEG) + FULL_CIRCLE_DEG) % FULL_CIRCLE_DEG
        return String.format(Locale.US, "%.2f", wrapped)
    }

    private fun escapeXml(raw: String): String = buildString(raw.length) {
        for (ch in raw) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(ch)
            }
        }
    }
}
