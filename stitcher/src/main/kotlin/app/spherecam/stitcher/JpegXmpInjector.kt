package app.spherecam.stitcher

import app.spherecam.core.session.AtomicFile
import app.spherecam.core.xmp.GpanoXmp
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

private const val STREAM_BUFFER_BYTES = 256 * 1024 // 256 KB streaming buffer for large panorama JPEGs.
private const val JPEG_MARKER_PREFIX = 0xFF
private const val JPEG_SOI = 0xD8
private const val JPEG_EOI = 0xD9
private const val JPEG_SOS = 0xDA
private const val JPEG_APP1 = 0xE1
private const val JPEG_RST0 = 0xD0
private const val JPEG_RST7 = 0xD7
private const val JPEG_TEM = 0x01
private const val SEGMENT_LENGTH_FIELD_BYTES = 2

/**
 * Inserts (or replaces) a JPEG APP1 XMP segment immediately after SOI (`FF D8`) using streaming
 * I/O so full-resolution panoramas never reside completely in RAM. Shared with native step 21.
 */
object JpegXmpInjector {

    fun injectXmpAtomically(jpegFile: File, xmpPacket: String) {
        require(jpegFile.exists() && jpegFile.isFile) {
            "Target JPEG does not exist: ${jpegFile.absolutePath}"
        }
        val xmlBytes = GpanoXmp.encodePacketBytes(xmpPacket)
        val app1PayloadLen = GpanoXmp.headerBytes.size + xmlBytes.size
        val app1SegmentLen = app1PayloadLen + SEGMENT_LENGTH_FIELD_BYTES
        require(app1SegmentLen <= 0xFFFF) {
            "XMP APP1 segment length $app1SegmentLen exceeds JPEG 64 KB marker limit"
        }

        val tmpFile = AtomicFile.tmpFileFor(jpegFile)
        try {
            BufferedInputStream(FileInputStream(jpegFile), STREAM_BUFFER_BYTES).use { input ->
                val b0 = input.read()
                val b1 = input.read()
                if (b0 != JPEG_MARKER_PREFIX || b1 != JPEG_SOI) {
                    throw IllegalArgumentException("Not a valid JPEG file (missing SOI): ${jpegFile.name}")
                }

                FileOutputStream(tmpFile).use { fos ->
                    val output = BufferedOutputStream(fos, STREAM_BUFFER_BYTES)
                    // Write SOI
                    output.write(JPEG_MARKER_PREFIX)
                    output.write(JPEG_SOI)

                    // Write APP1 XMP right after SOI so first 64 KB always contains GPano tags.
                    output.write(JPEG_MARKER_PREFIX)
                    output.write(JPEG_APP1)
                    output.write((app1SegmentLen ushr 8) and 0xFF)
                    output.write(app1SegmentLen and 0xFF)
                    output.write(GpanoXmp.headerBytes)
                    output.write(xmlBytes)

                    copyRemainingSegmentsAndScan(input, output)
                    output.flush()
                    fos.fd.sync()
                }
            }

            Files.move(
                tmpFile.toPath(),
                jpegFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } finally {
            if (tmpFile.exists()) {
                tmpFile.delete()
            }
        }
    }

    private fun copyRemainingSegmentsAndScan(input: InputStream, output: OutputStream) {
        while (true) {
            val first = input.read()
            if (first < 0) return
            if (first != JPEG_MARKER_PREFIX) {
                // Unexpected byte outside marker framing; copy remainder verbatim.
                output.write(first)
                copyStream(input, output)
                return
            }

            var marker = input.read()
            while (marker == JPEG_MARKER_PREFIX) {
                marker = input.read()
            }
            if (marker < 0) return

            if (marker == JPEG_SOS) {
                output.write(JPEG_MARKER_PREFIX)
                output.write(marker)
                copyStream(input, output)
                return
            }

            if (marker == JPEG_EOI) {
                output.write(JPEG_MARKER_PREFIX)
                output.write(marker)
                copyStream(input, output)
                return
            }

            if (marker == 0 || marker == JPEG_TEM || marker in JPEG_RST0..JPEG_RST7) {
                output.write(JPEG_MARKER_PREFIX)
                output.write(marker)
                continue
            }

            val lenHi = input.read()
            val lenLo = input.read()
            if (lenHi < 0 || lenLo < 0) throw EOFException("Truncated JPEG marker length")
            val segmentLength = (lenHi shl 8) or lenLo
            if (segmentLength < SEGMENT_LENGTH_FIELD_BYTES) {
                throw IllegalArgumentException("Invalid JPEG segment length: $segmentLength")
            }
            val payloadLength = segmentLength - SEGMENT_LENGTH_FIELD_BYTES

            if (marker == JPEG_APP1 && payloadLength >= GpanoXmp.headerBytes.size) {
                val headerProbe = readExact(input, GpanoXmp.headerBytes.size)
                val remaining = payloadLength - GpanoXmp.headerBytes.size
                if (headerProbe.contentEquals(GpanoXmp.headerBytes)) {
                    // Strip previous XMP APP1 packet so only our freshly built GPano packet remains.
                    skipExact(input, remaining.toLong())
                } else {
                    output.write(JPEG_MARKER_PREFIX)
                    output.write(marker)
                    output.write(lenHi)
                    output.write(lenLo)
                    output.write(headerProbe)
                    copyExactBytes(input, output, remaining)
                }
            } else {
                output.write(JPEG_MARKER_PREFIX)
                output.write(marker)
                output.write(lenHi)
                output.write(lenLo)
                copyExactBytes(input, output, payloadLength)
            }
        }
    }

    private fun readExact(input: InputStream, count: Int): ByteArray {
        val buf = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(buf, offset, count - offset)
            if (read < 0) throw EOFException("Unexpected EOF reading JPEG segment")
            offset += read
        }
        return buf
    }

    private fun skipExact(input: InputStream, count: Long) {
        var remaining = count
        val scratch = ByteArray(4096)
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val read = input.read(scratch, 0, minOf(remaining, scratch.size.toLong()).toInt())
                if (read < 0) throw EOFException("Unexpected EOF skipping JPEG segment")
                remaining -= read
            }
        }
    }

    private fun copyExactBytes(input: InputStream, output: OutputStream, count: Int) {
        val buffer = ByteArray(minOf(count.coerceAtLeast(1), STREAM_BUFFER_BYTES))
        var remaining = count
        while (remaining > 0) {
            val toRead = minOf(remaining, buffer.size)
            val read = input.read(buffer, 0, toRead)
            if (read < 0) throw EOFException("Unexpected EOF copying JPEG segment")
            output.write(buffer, 0, read)
            remaining -= read
        }
    }

    private fun copyStream(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            output.write(buffer, 0, read)
        }
    }
}
