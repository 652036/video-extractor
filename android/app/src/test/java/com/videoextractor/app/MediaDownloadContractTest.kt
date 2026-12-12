package com.videoextractor.app

import com.videoextractor.app.core.IsoBmffValidator
import com.videoextractor.app.download.MediaDownloader
import com.videoextractor.app.model.DownloadState
import com.videoextractor.app.model.ExtractedVideo
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MediaDownloadContractTest {
    private fun video(url: String = "https://media.example.invalid/full.mp4", ext: String = "mp4") =
        ExtractedVideo("Example", url, "https://example.invalid/post/1", "Example", "test", ext = ext)

    private fun mp4Prefix(): ByteArray = byteArrayOf(
        0, 0, 0, 24, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
        'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
        0, 0, 0, 0, 'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(), 0, 0, 0, 0,
    )

    private fun box(type: String, payload: ByteArray): ByteArray {
        val out = ByteBuffer.allocate(8 + payload.size).order(ByteOrder.BIG_ENDIAN)
        out.putInt(8 + payload.size)
        out.put(type.toByteArray(Charsets.US_ASCII))
        out.put(payload)
        return out.array()
    }

    private fun validMp4Bytes(): ByteArray {
        val ftyp = mp4Prefix()
        val trak = box("trak", ByteArray(16))
        val moov = box("moov", trak)
        val mdat = box("mdat", byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))
        return ftyp + moov + mdat
    }

    private fun initOnlyMp4Bytes(): ByteArray {
        val ftyp = mp4Prefix()
        val trak = box("trak", ByteArray(16))
        val moov = box("moov", trak)
        return ftyp + moov
    }

    @Test
    fun previewOnlyResultsNeverBecomeDownloadableByChangingExtension() {
        val restricted = video().copy(downloadRestriction = "Only video track, audio unavailable")
        assertFalse(restricted.canDownload)
        assertFalse(restricted.copy(ext = "mp4").canDownload)
        assertFalse(video("https://media.example.invalid/master.m3u8", "mp4").canDownload)
        assertFalse(video("https://media.example.invalid/play?token=demo", "m3u8").canDownload)
        assertFalse(video("https://media.example.invalid/manifest.mpd?token=demo").canDownload)
        assertTrue(video().canDownload)
    }

    @Test
    fun onlyCompleteSingleResponsesAreEligibleForSaving() {
        assertFalse(MediaDownloader.isCompleteSingleResponse(200, null, -1L))
        assertTrue(MediaDownloader.isCompleteSingleResponse(200, null, 1000L))
        assertTrue(MediaDownloader.isCompleteSingleResponse(200, null, -1L, expectedTotalBytes = 1000L))
        assertTrue(MediaDownloader.isCompleteSingleResponse(200, null, 1000L, expectedTotalBytes = 1000L))
        assertFalse(MediaDownloader.isCompleteSingleResponse(200, null, 0L))
        assertFalse(MediaDownloader.isCompleteSingleResponse(200, null, 0L, expectedTotalBytes = 1000L))
        assertFalse(MediaDownloader.isCompleteSingleResponse(200, null, MediaDownloader.MAX_DOWNLOAD_BYTES + 1L))
        assertFalse(MediaDownloader.isCompleteSingleResponse(200, null, 500L, expectedTotalBytes = 1000L))
        assertTrue(MediaDownloader.isCompleteSingleResponse(206, "bytes 0-999/1000", 1000L))
        assertTrue(MediaDownloader.isCompleteSingleResponse(206, "bytes 0-999/1000", -1L))
        assertFalse(MediaDownloader.isCompleteSingleResponse(206, "bytes 0-999/1000", 1000L, expectedTotalBytes = 2000L))
        assertFalse(MediaDownloader.isCompleteSingleResponse(206, "bytes 100-999/1000", 900L))
        assertFalse(MediaDownloader.isCompleteSingleResponse(206, "bytes 0-99/1000", 100L))
        assertFalse(MediaDownloader.isCompleteSingleResponse(206, "bytes 0-999/1000", 900L))
        assertFalse(MediaDownloader.isCompleteSingleResponse(206, null, 1000L))
        assertFalse(MediaDownloader.isCompleteSingleResponse(204, null, 0L))
    }

    @Test
    fun fakeMp4AndManifestResponsesAreRejectedByBytes() {
        // 4 KiB prefix check still classifies ftyp as MP4 for MediaVerifier probes
        assertNull(MediaDownloader.mediaPrefixError(mp4Prefix(), "application/octet-stream"))
        // But a 24-byte ftyp-only payload is rejected as a complete MP4
        val ftypOnlyFile = File.createTempFile("ftyp_only_", ".mp4")
        try {
            ftypOnlyFile.writeBytes(mp4Prefix())
            assertFalse(IsoBmffValidator.validate(ftypOnlyFile).isValid)
        } finally {
            ftypOnlyFile.delete()
        }

        assertNotNull(MediaDownloader.mediaPrefixError("<html>Sign in</html>".toByteArray(), "video/mp4"))
        assertNotNull(MediaDownloader.mediaPrefixError("{\"error\":\"expired\"}".toByteArray(), "video/mp4"))
        assertNotNull(MediaDownloader.mediaPrefixError("#EXTM3U\n#EXTINF:5\nsegment.ts".toByteArray(), "application/octet-stream"))
        assertNotNull(MediaDownloader.mediaPrefixError("<MPD type=\"static\"></MPD>".toByteArray(), null))
        assertNotNull(MediaDownloader.mediaPrefixError(byteArrayOf(), "video/mp4"))
        for (fragmentBox in listOf("styp", "mdat", "moof")) {
            val fragment = mp4Prefix().also { fragmentBox.toByteArray(Charsets.US_ASCII).copyInto(it, 4) }
            assertNotNull(MediaDownloader.mediaPrefixError(fragment, "video/mp4"))
        }
    }

    @Test
    fun saveTempFileRejectsSizeMismatchTruncatedMp4AndShortCopies() = runBlocking {
        val validBytes = validMp4Bytes()
        val srcFile = File.createTempFile("valid_mp4_", ".tmp")
        val outFile = File.createTempFile("out_mp4_", ".mp4")
        try {
            srcFile.writeBytes(validBytes)

            // 1. Exact size mismatch is rejected before opening gallery target
            var opened = false
            var markedComplete = false
            val sizeMismatch = MediaDownloader.saveTempFileWithTarget(
                srcFile = srcFile,
                displayName = "test.mp4",
                expectedTotalBytes = validBytes.size.toLong() + 10L,
                openOutput = {
                    opened = true
                    null
                },
                markComplete = { markedComplete = true },
            )
            assertTrue(sizeMismatch is DownloadState.Failed)
            assertFalse(opened)
            assertFalse(markedComplete)

            // 2. Short copy (copiedBytes != srcFile.length()) fails, cleans up, and never marks complete
            var cleanedUp = false
            markedComplete = false
            val shortCopy = MediaDownloader.saveTempFileWithTarget(
                srcFile = srcFile,
                displayName = "test.mp4",
                expectedTotalBytes = validBytes.size.toLong(),
                openOutput = {
                    MediaDownloader.OutputTarget(
                        stream = FileOutputStream(outFile),
                        uri = null,
                        uriString = "file://${outFile.absolutePath}",
                        legacyFile = outFile,
                        cleanup = {
                            cleanedUp = true
                            outFile.delete()
                        },
                    )
                },
                markComplete = { markedComplete = true },
                openSourceStream = { ByteArrayInputStream(validBytes.copyOf(validBytes.size - 4)) },
            )
            assertTrue(shortCopy is DownloadState.Failed)
            assertTrue(cleanedUp)
            assertFalse(markedComplete)

            // 3. Valid MP4 with full copy succeeds and marks complete
            cleanedUp = false
            markedComplete = false
            val saved = MediaDownloader.saveTempFileWithTarget(
                srcFile = srcFile,
                displayName = "test.mp4",
                expectedTotalBytes = validBytes.size.toLong(),
                openOutput = {
                    MediaDownloader.OutputTarget(
                        stream = FileOutputStream(outFile),
                        uri = null,
                        uriString = "file://${outFile.absolutePath}",
                        legacyFile = outFile,
                        cleanup = { cleanedUp = true },
                    )
                },
                markComplete = { markedComplete = true },
            )
            assertTrue(saved is DownloadState.Saved)
            assertTrue(markedComplete)
            assertFalse(cleanedUp)
            assertEquals(validBytes.size.toLong(), outFile.length())

            // 4. Init-only MP4 (missing mdat) is rejected before opening output
            val initBytes = initOnlyMp4Bytes()
            srcFile.writeBytes(initBytes)
            opened = false
            markedComplete = false
            val initRejected = MediaDownloader.saveTempFileWithTarget(
                srcFile = srcFile,
                displayName = "init.mp4",
                expectedTotalBytes = initBytes.size.toLong(),
                openOutput = {
                    opened = true
                    null
                },
                markComplete = { markedComplete = true },
            )
            assertTrue(initRejected is DownloadState.Failed)
            assertFalse(opened)
            assertFalse(markedComplete)
        } finally {
            srcFile.delete()
            outFile.delete()
        }
    }

    @Test
    fun singleStreamEnforcesExpectedTotalBytesAndIsoBmffValidation() = runBlocking {
        val validBytes = validMp4Bytes()

        fun clientReturning(bytes: ByteArray, declaredLength: Long, code: Int = 200): OkHttpClient =
            OkHttpClient.Builder().addInterceptor { chain ->
                val buffer = Buffer().write(bytes)
                val body = buffer.asResponseBody("video/mp4".toMediaType(), declaredLength)
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("OK")
                    .body(body)
                    .build()
            }.build()

        // 1. Lengthless HTTP 200 with unknown probe total is rejected immediately
        var opened = false
        val lengthless = MediaDownloader.downloadSingleStreamWithTarget(
            targetUrl = "https://cdn.example.invalid/video.mp4",
            headers = emptyMap(),
            cookieHeader = null,
            displayName = "video.mp4",
            expectedTotalBytes = -1L,
            client = clientReturning(validBytes, declaredLength = -1L),
            openOutput = {
                opened = true
                null
            },
            validateIsoBmff = { _, _ -> IsoBmffValidator.ValidationResult.Valid },
            markComplete = {},
            onProgress = {},
        )
        assertTrue(lengthless is DownloadState.Failed)
        assertFalse(opened)

        // 2. Parallel fallback forwarding probeInfo.totalBytes catches early EOF and cleans up pending target
        val outFile = File.createTempFile("single_stream_", ".mp4")
        try {
            var cleanedUp = false
            var markedComplete = false
            val truncatedStream = validBytes.copyOf(validBytes.size - 5)
            val earlyEof = MediaDownloader.downloadSingleStreamWithTarget(
                targetUrl = "https://cdn.example.invalid/video.mp4",
                headers = emptyMap(),
                cookieHeader = null,
                displayName = "video.mp4",
                expectedTotalBytes = validBytes.size.toLong(),
                client = clientReturning(truncatedStream, declaredLength = -1L),
                openOutput = {
                    MediaDownloader.OutputTarget(
                        stream = FileOutputStream(outFile),
                        uri = null,
                        uriString = "file://${outFile.absolutePath}",
                        legacyFile = outFile,
                        cleanup = {
                            cleanedUp = true
                            outFile.delete()
                        },
                    )
                },
                validateIsoBmff = { target, expected ->
                    IsoBmffValidator.validate(target.legacyFile!!, expectedLength = expected)
                },
                markComplete = { markedComplete = true },
                onProgress = {},
            )
            assertTrue(earlyEof is DownloadState.Failed)
            assertTrue(cleanedUp)
            assertFalse(markedComplete)

            // 3. Init-only MP4 with exact Content-Length fails ISO-BMFF validation and cleans up
            val initBytes = initOnlyMp4Bytes()
            cleanedUp = false
            markedComplete = false
            val initFailed = MediaDownloader.downloadSingleStreamWithTarget(
                targetUrl = "https://cdn.example.invalid/init.mp4",
                headers = emptyMap(),
                cookieHeader = null,
                displayName = "init.mp4",
                expectedTotalBytes = initBytes.size.toLong(),
                client = clientReturning(initBytes, declaredLength = initBytes.size.toLong()),
                openOutput = {
                    MediaDownloader.OutputTarget(
                        stream = FileOutputStream(outFile),
                        uri = null,
                        uriString = "file://${outFile.absolutePath}",
                        legacyFile = outFile,
                        cleanup = {
                            cleanedUp = true
                            outFile.delete()
                        },
                    )
                },
                validateIsoBmff = { target, expected ->
                    IsoBmffValidator.validate(target.legacyFile!!, expectedLength = expected)
                },
                markComplete = { markedComplete = true },
                onProgress = {},
            )
            assertTrue(initFailed is DownloadState.Failed)
            assertTrue(cleanedUp)
            assertFalse(markedComplete)

            // 4. Complete valid MP4 succeeds and calls markComplete
            cleanedUp = false
            markedComplete = false
            val saved = MediaDownloader.downloadSingleStreamWithTarget(
                targetUrl = "https://cdn.example.invalid/video.mp4",
                headers = emptyMap(),
                cookieHeader = null,
                displayName = "video.mp4",
                expectedTotalBytes = validBytes.size.toLong(),
                client = clientReturning(validBytes, declaredLength = validBytes.size.toLong()),
                openOutput = {
                    MediaDownloader.OutputTarget(
                        stream = FileOutputStream(outFile),
                        uri = null,
                        uriString = "file://${outFile.absolutePath}",
                        legacyFile = outFile,
                        cleanup = { cleanedUp = true },
                    )
                },
                validateIsoBmff = { target, expected ->
                    IsoBmffValidator.validate(target.legacyFile!!, expectedLength = expected)
                },
                markComplete = { markedComplete = true },
                onProgress = {},
            )
            assertTrue(saved is DownloadState.Saved)
            assertTrue(markedComplete)
            assertFalse(cleanedUp)
        } finally {
            outFile.delete()
        }
    }

    @Test
    fun unscopedExtractionCookieCannotOverrideCookiesForRequestedUrl() {
        val req = MediaDownloader.baseRequestBuilder(
            "https://cdn.example.invalid/video.mp4", mapOf("Cookie" to "origin_session=must_not_leak"), "cdn_session=allowed",
        ).build()
        assertEquals("cdn_session=allowed", req.header("Cookie"))
        val noMatch = MediaDownloader.baseRequestBuilder(
            "https://other.example.invalid/video.mp4", mapOf("cOoKiE" to "origin_session=must_not_leak"), null,
        ).build()
        assertNull(noMatch.header("Cookie"))
    }
}
