package com.videoextractor.app.core

import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * Pure-Kotlin ISO-BMFF (MP4/MOV) top-level box validator using seekable [FileChannel] reads.
 *
 * Walks top-level boxes in O(boxes) seeks without reading media payloads (`mdat`), requiring:
 * - A complete `ftyp` box (payload >= 8 bytes for major_brand + minor_version)
 * - A complete `moov` box whose direct child boxes align cleanly and include at least one `trak`
 * - A complete `mdat` box with non-zero payload
 * - Exact box-boundary alignment summing to the file length
 */
object IsoBmffValidator {
    private const val HEADER_SIZE = 8L
    private const val LARGE_HEADER_SIZE = 16L
    private const val UUID_EXTRA_SIZE = 16L
    private const val MIN_FTYP_PAYLOAD = 8L
    private const val MAX_BOXES = 100_000

    sealed class ValidationResult {
        data object Valid : ValidationResult()
        data class Invalid(val reason: String) : ValidationResult()

        val isValid: Boolean get() = this is Valid
    }

    private data class BoxHeader(
        val type: String,
        val boxEnd: Long,
        val payloadStart: Long,
        val payloadSize: Long,
    )

    fun validate(file: File, expectedLength: Long? = null): ValidationResult {
        if (!file.isFile) {
            return ValidationResult.Invalid("File does not exist")
        }
        return try {
            FileInputStream(file).use { fis ->
                validate(fis.channel, expectedLength)
            }
        } catch (e: Exception) {
            ValidationResult.Invalid("Failed to read file: ${e.message ?: "I/O error"}")
        }
    }

    fun validate(channel: FileChannel, expectedLength: Long? = null): ValidationResult {
        val fileLength = try {
            channel.size()
        } catch (e: Exception) {
            return ValidationResult.Invalid("Failed to determine file size: ${e.message ?: "I/O error"}")
        }
        if (fileLength <= 0L) {
            return ValidationResult.Invalid("Empty ISO-BMFF file")
        }
        if (expectedLength != null && fileLength != expectedLength) {
            return ValidationResult.Invalid("File size mismatch: actual=$fileLength expected=$expectedLength")
        }

        val headerBuf = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
        val largeSizeBuf = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)

        var offset = 0L
        var boxCount = 0
        var hasFtyp = false
        var hasValidMoov = false
        var hasNonEmptyMdat = false

        while (offset < fileLength) {
            if (++boxCount > MAX_BOXES) {
                return ValidationResult.Invalid("Exceeded maximum top-level box count")
            }
            val box = readBoxHeader(channel, offset, fileLength, headerBuf, largeSizeBuf)
                ?: return ValidationResult.Invalid("Malformed or truncated top-level box at offset $offset")

            when (box.type) {
                "ftyp" -> {
                    if (box.payloadSize < MIN_FTYP_PAYLOAD) {
                        return ValidationResult.Invalid("Incomplete ftyp box at offset $offset")
                    }
                    hasFtyp = true
                }
                "moov" -> {
                    val moovResult = validateMoovChildren(channel, box.payloadStart, box.boxEnd, headerBuf, largeSizeBuf)
                    if (moovResult != null) {
                        return ValidationResult.Invalid(moovResult)
                    }
                    hasValidMoov = true
                }
                "mdat" -> {
                    if (box.payloadSize > 0L) {
                        hasNonEmptyMdat = true
                    }
                }
            }
            offset = box.boxEnd
        }

        if (offset != fileLength) {
            return ValidationResult.Invalid("Box boundaries do not align with file length ($offset != $fileLength)")
        }
        if (!hasFtyp) {
            return ValidationResult.Invalid("Missing ftyp box")
        }
        if (!hasValidMoov) {
            return ValidationResult.Invalid("Missing moov box with trak")
        }
        if (!hasNonEmptyMdat) {
            return ValidationResult.Invalid("Missing non-empty mdat box")
        }
        return ValidationResult.Valid
    }

    /**
     * Validates direct child boxes inside a `moov` box and returns an error reason if invalid,
     * or `null` if all children align cleanly to [moovEnd] and at least one `trak` box is present.
     */
    private fun validateMoovChildren(
        channel: FileChannel,
        moovPayloadStart: Long,
        moovEnd: Long,
        headerBuf: ByteBuffer,
        largeSizeBuf: ByteBuffer,
    ): String? {
        var offset = moovPayloadStart
        var childCount = 0
        var hasTrak = false

        while (offset < moovEnd) {
            if (++childCount > MAX_BOXES) {
                return "Exceeded maximum child box count inside moov"
            }
            val child = readBoxHeader(channel, offset, moovEnd, headerBuf, largeSizeBuf)
                ?: return "Malformed or truncated child box inside moov at offset $offset"
            if (child.type == "trak") {
                hasTrak = true
            }
            offset = child.boxEnd
        }

        if (offset != moovEnd) {
            return "Child boxes inside moov do not align with moov boundary"
        }
        if (!hasTrak) {
            return "moov box contains no trak child box"
        }
        return null
    }

    private fun readBoxHeader(
        channel: FileChannel,
        offset: Long,
        containerEnd: Long,
        headerBuf: ByteBuffer,
        largeSizeBuf: ByteBuffer,
    ): BoxHeader? {
        val remaining = containerEnd - offset
        if (remaining < HEADER_SIZE) return null
        if (!readFully(channel, offset, headerBuf)) return null

        val rawSize = headerBuf.int.toLong() and 0xFFFF_FFFFL
        val b0 = headerBuf.get()
        val b1 = headerBuf.get()
        val b2 = headerBuf.get()
        val b3 = headerBuf.get()
        if (b0 == 0.toByte() && b1 == 0.toByte() && b2 == 0.toByte() && b3 == 0.toByte()) {
            return null
        }
        val type = String(byteArrayOf(b0, b1, b2, b3), Charsets.ISO_8859_1)

        var headerSize: Long
        val boxSize: Long
        when (rawSize) {
            0L -> {
                headerSize = HEADER_SIZE
                boxSize = remaining
            }
            1L -> {
                if (remaining < LARGE_HEADER_SIZE) return null
                if (!readFully(channel, offset + HEADER_SIZE, largeSizeBuf)) return null
                val largeSize = largeSizeBuf.long
                if (largeSize < LARGE_HEADER_SIZE) return null
                headerSize = LARGE_HEADER_SIZE
                boxSize = largeSize
            }
            in 2L..7L -> return null
            else -> {
                headerSize = HEADER_SIZE
                boxSize = rawSize
            }
        }

        if (type == "uuid") {
            headerSize += UUID_EXTRA_SIZE
            if (boxSize < headerSize) return null
        }

        if (boxSize > remaining) return null

        val boxEnd = offset + boxSize
        val payloadStart = offset + headerSize
        val payloadSize = boxSize - headerSize
        return BoxHeader(
            type = type,
            boxEnd = boxEnd,
            payloadStart = payloadStart,
            payloadSize = payloadSize,
        )
    }

    private fun readFully(channel: FileChannel, startOffset: Long, buf: ByteBuffer): Boolean {
        buf.clear()
        var pos = startOffset
        while (buf.hasRemaining()) {
            val n = channel.read(buf, pos)
            if (n <= 0) return false
            pos += n.toLong()
        }
        buf.flip()
        return true
    }
}
