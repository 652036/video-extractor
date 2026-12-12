package com.videoextractor.app

import com.videoextractor.app.core.IsoBmffValidator
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

class IsoBmffValidatorTest {

    private fun box(type: String, payload: ByteArray): ByteArray {
        val buf = ByteBuffer.allocate(8 + payload.size).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(8 + payload.size)
        buf.put(type.toByteArray(Charsets.US_ASCII))
        buf.put(payload)
        return buf.array()
    }

    private fun largeBox(type: String, payload: ByteArray): ByteArray {
        val buf = ByteBuffer.allocate(16 + payload.size).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(1)
        buf.put(type.toByteArray(Charsets.US_ASCII))
        buf.putLong(16L + payload.size)
        buf.put(payload)
        return buf.array()
    }

    private fun ftypBox(brand: String = "isom"): ByteArray {
        val payload = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
            .put(brand.toByteArray(Charsets.US_ASCII))
            .putInt(0)
            .put(brand.toByteArray(Charsets.US_ASCII))
            .putInt(0)
            .array()
        return box("ftyp", payload)
    }

    private fun moovWithTrak(): ByteArray {
        val mvhd = box("mvhd", ByteArray(32))
        val trak = box("trak", ByteArray(24))
        return box("moov", mvhd + trak)
    }

    private fun withTempFile(bytes: ByteArray, block: (File) -> Unit) {
        val file = File.createTempFile("isobmff_test_", ".mp4")
        try {
            file.writeBytes(bytes)
            block(file)
        } finally {
            file.delete()
        }
    }

    @Test
    fun acceptsValidFastStartMp4() {
        val mp4 = ftypBox() + moovWithTrak() + box("mdat", ByteArray(64) { 1 })
        withTempFile(mp4) { file ->
            assertTrue(IsoBmffValidator.validate(file, expectedLength = mp4.size.toLong()).isValid)
        }
    }

    @Test
    fun acceptsValidTrailingMoovMp4() {
        val mp4 = ftypBox() + box("free", ByteArray(8)) + box("mdat", ByteArray(128) { 2 }) + moovWithTrak()
        withTempFile(mp4) { file ->
            assertTrue(IsoBmffValidator.validate(file, expectedLength = mp4.size.toLong()).isValid)
        }
    }

    @Test
    fun acceptsValid64BitLargesizeBox() {
        val mp4 = ftypBox() + moovWithTrak() + largeBox("mdat", ByteArray(64) { 3 })
        withTempFile(mp4) { file ->
            assertTrue(IsoBmffValidator.validate(file, expectedLength = mp4.size.toLong()).isValid)
        }
    }

    @Test
    fun acceptsValidQuickTimeMovAndFragmentedMp4() {
        val mov = ftypBox("qt  ") + box("wide", ByteArray(0)) + box("mdat", ByteArray(32) { 4 }) + moovWithTrak()
        withTempFile(mov) { file ->
            assertTrue(IsoBmffValidator.validate(file).isValid)
        }

        val fmp4 = ftypBox("iso5") + moovWithTrak() + box("moof", ByteArray(16)) + box("mdat", ByteArray(32) { 5 })
        withTempFile(fmp4) { file ->
            assertTrue(IsoBmffValidator.validate(file).isValid)
        }
    }

    @Test
    fun rejectsFtypOnlyAndInitOnlyFmp4() {
        val ftypOnly = ftypBox()
        withTempFile(ftypOnly) { file ->
            assertFalse(IsoBmffValidator.validate(file).isValid)
        }

        val initOnly = ftypBox() + moovWithTrak()
        withTempFile(initOnly) { file ->
            assertFalse(IsoBmffValidator.validate(file).isValid)
        }
    }

    @Test
    fun rejectsEmptyMdatAndMissingMoov() {
        val emptyMdat = ftypBox() + moovWithTrak() + box("mdat", ByteArray(0))
        withTempFile(emptyMdat) { file ->
            assertFalse(IsoBmffValidator.validate(file).isValid)
        }

        val missingMoov = ftypBox() + box("mdat", ByteArray(64) { 1 })
        withTempFile(missingMoov) { file ->
            assertFalse(IsoBmffValidator.validate(file).isValid)
        }
    }

    @Test
    fun rejectsMoovWithoutTrakOrWithTruncatedChild() {
        val moovNoTrak = box("moov", box("mvhd", ByteArray(32)))
        val mp4NoTrak = ftypBox() + moovNoTrak + box("mdat", ByteArray(32) { 1 })
        withTempFile(mp4NoTrak) { file ->
            assertFalse(IsoBmffValidator.validate(file).isValid)
        }

        // Declared trak child extends beyond moov boundary
        val badTrak = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
            .putInt(64) // declares 64 bytes, only 16 present inside moov
            .put("trak".toByteArray(Charsets.US_ASCII))
            .put(ByteArray(8))
            .array()
        val truncatedChildMoov = box("moov", badTrak)
        val mp4BadMoov = ftypBox() + truncatedChildMoov + box("mdat", ByteArray(32) { 1 })
        withTempFile(mp4BadMoov) { file ->
            assertFalse(IsoBmffValidator.validate(file).isValid)
        }
    }

    @Test
    fun rejectsTruncatedMdatAndTrailingGarbage() {
        val valid = ftypBox() + moovWithTrak() + box("mdat", ByteArray(64) { 1 })
        val truncatedMdat = valid.copyOf(valid.size - 10)
        withTempFile(truncatedMdat) { file ->
            assertFalse(IsoBmffValidator.validate(file).isValid)
        }

        val trailingPartialHeader = valid + byteArrayOf(0, 0, 0, 12)
        withTempFile(trailingPartialHeader) { file ->
            assertFalse(IsoBmffValidator.validate(file).isValid)
        }

        val trailingZeros = valid + ByteArray(16)
        withTempFile(trailingZeros) { file ->
            assertFalse(IsoBmffValidator.validate(file).isValid)
        }
    }

    @Test
    fun rejectsInvalidBoxSizesAndExpectedLengthMismatch() {
        val valid = ftypBox() + moovWithTrak() + box("mdat", ByteArray(32) { 1 })
        withTempFile(valid) { file ->
            assertFalse(IsoBmffValidator.validate(file, expectedLength = valid.size.toLong() + 1L).isValid)
        }

        // Box with invalid size = 4
        val badSizeBox = byteArrayOf(0, 0, 0, 4, 'f'.code.toByte(), 'r'.code.toByte(), 'e'.code.toByte(), 'e'.code.toByte())
        withTempFile(valid + badSizeBox) { file ->
            assertFalse(IsoBmffValidator.validate(file).isValid)
        }

        // 64-bit largesize box with largesize < 16
        val badLargeBox = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
            .putInt(1)
            .put("free".toByteArray(Charsets.US_ASCII))
            .putLong(8L)
            .array()
        withTempFile(valid + badLargeBox) { file ->
            assertFalse(IsoBmffValidator.validate(file).isValid)
        }
    }

    @Test
    fun validates800MbSyntheticSparseMp4InUnder5Ms() {
        val ftyp = ftypBox()
        val moov = moovWithTrak()
        val mdatPayloadSize = 800L * 1024L * 1024L
        val mdatTotalSize = 16L + mdatPayloadSize
        val totalSize = ftyp.size.toLong() + mdatTotalSize + moov.size.toLong()

        val file = File.createTempFile("sparse_800mb_", ".mp4")
        try {
            RandomAccessFile(file, "rw").use { raf ->
                raf.setLength(totalSize)
                raf.seek(0L)
                raf.write(ftyp)
                val mdatHeader = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
                    .putInt(1)
                    .put("mdat".toByteArray(Charsets.US_ASCII))
                    .putLong(mdatTotalSize)
                    .array()
                raf.write(mdatHeader)
                raf.seek(ftyp.size.toLong() + mdatTotalSize)
                raf.write(moov)
            }

            // Warm up JVM/JIT once before measuring steady-state validation latency
            assertTrue(IsoBmffValidator.validate(file, expectedLength = totalSize).isValid)

            val startNs = System.nanoTime()
            val result = IsoBmffValidator.validate(file, expectedLength = totalSize)
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0

            assertTrue("Expected valid 800 MB sparse MP4, got $result", result.isValid)
            assertTrue(
                "Expected ISO-BMFF validation of 800 MB MP4 in < 5 ms, took ${"%.3f".format(elapsedMs)} ms",
                elapsedMs < 5.0,
            )
        } finally {
            file.delete()
        }
    }
}
