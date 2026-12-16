package com.videoextractor.app

import com.videoextractor.app.core.IsoBmffValidator
import com.videoextractor.app.core.PolicyRedirectInterceptor
import com.videoextractor.app.download.GalleryStore
import com.videoextractor.app.download.MediaDownloader
import com.videoextractor.app.download.MediaDownloaderEngine
import com.videoextractor.app.model.DownloadState
import com.videoextractor.app.model.ExtractedVideo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ProtocolException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class MediaDownloaderEngineTest {
    private lateinit var server: MockWebServer
    private lateinit var tempDir: File
    private lateinit var galleryStore: FakeGalleryStore
    private lateinit var client: OkHttpClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        tempDir = Files.createTempDirectory("ve_downloader_test_").toFile()
        galleryStore = FakeGalleryStore(tempDir)
        client = OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
        tempDir.deleteRecursively()
    }

    private fun newEngine(
        httpClient: OkHttpClient = client,
        cookieProvider: (String) -> String? = { null },
        availableBytesProvider: (File) -> Long = { 2L * 1024L * 1024L * 1024L },
        store: GalleryStore = galleryStore,
    ): MediaDownloaderEngine = MediaDownloaderEngine(
        httpClient = httpClient,
        cookieProvider = cookieProvider,
        availableBytesProvider = availableBytesProvider,
        tempDirProvider = { tempDir },
        galleryStore = store,
        retryDelayMs = { 0L },
    )

    private fun fixtureMp4(totalBytes: Int): ByteArray {
        require(totalBytes >= 49)
        return java.nio.ByteBuffer.allocate(totalBytes)
            .putInt(24).put("ftypisom".toByteArray()).putInt(0).put("isommp42".toByteArray())
            .putInt(16).put("moov".toByteArray()).putInt(8).put("trak".toByteArray())
            .putInt(totalBytes - 40).put("mdat".toByteArray())
            .array().also { bytes ->
                for (i in 48 until totalBytes) bytes[i] = ((i * 31 + 17) and 0xFF).toByte()
            }
    }

    private fun videoFor(
        path: String = "/video.mp4",
        ext: String = "mp4",
        headers: Map<String, String> = emptyMap(),
        downloadRestriction: String? = null,
    ): ExtractedVideo {
        val url = server.url(path).toString()
        return ExtractedVideo(
            title = "Fixture Video",
            directUrl = url,
            pageUrl = url,
            platform = "Test",
            engine = "mock",
            ext = ext,
            headers = headers,
            downloadRestriction = downloadRestriction,
        )
    }

    private fun tempFiles(): List<File> =
        tempDir.listFiles()?.filter { it.name.startsWith(MediaDownloader.TMP_PREFIX) }.orEmpty()

    @Test
    fun singleStreamCompleteMp4DownloadSavesExactBytesWithNoTempLeaks() = runBlocking {
        val payload = fixtureMp4(128 * 1024)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                // Ignore Range and serve full 200 to force single-stream path
                return MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "video/mp4")
                    .addHeader("Content-Length", payload.size.toString())
                    .setBody(Buffer().write(payload))
            }
        }

        val state = newEngine().downloadToGallery(videoFor()) {}
        assertTrue("Expected Saved, got $state", state is DownloadState.Saved)
        assertEquals("Expected single HTTP request when probe returns 200 OK", 1, server.requestCount)
        assertEquals(1, galleryStore.entries.size)
        val entry = galleryStore.entries.single()
        assertTrue(entry.completed.get())
        assertFalse(entry.cleanedUp.get())
        assertArrayEquals(payload, entry.bytes())
        assertTrue("Expected zero leaked ve_dl_* temp files", tempFiles().isEmpty())
    }

    @Test
    fun singleUseSignedUrl200DownloadSucceedsOnFirstRequest() = runBlocking {
        val payload = fixtureMp4(128 * 1024)
        val requests = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (requests.incrementAndGet() == 1) {
                    MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "video/mp4")
                        .addHeader("Content-Length", payload.size.toString())
                        .setBody(Buffer().write(payload))
                } else {
                    MockResponse().setResponseCode(403)
                }
            }
        }

        val state = newEngine().downloadToGallery(videoFor("/signed.mp4?token=one-time")) {}
        assertTrue("Expected Saved on first GET, got $state", state is DownloadState.Saved)
        assertEquals("Single-use signed URL must only be requested once", 1, server.requestCount)
        assertEquals(1, galleryStore.entries.size)
        val entry = galleryStore.entries.single()
        assertTrue(entry.completed.get())
        assertFalse(entry.cleanedUp.get())
        assertArrayEquals(payload, entry.bytes())
        assertTrue("Expected zero leaked ve_dl_* temp files", tempFiles().isEmpty())
    }

    @Test
    fun parallelRangeCompleteMp4DownloadSavesExactBytesAndCleansTempFile() = runBlocking {
        val payload = fixtureMp4(1_600_000) // > 512 KB -> 4 parallel workers
        val rangeRequests = AtomicInteger(0)
        server.dispatcher = rangeDispatcher(payload, rangeRequests)

        val state = newEngine().downloadToGallery(videoFor()) {}
        assertTrue("Expected Saved, got $state", state is DownloadState.Saved)
        assertTrue("Expected multiple Range requests (probe + parallel segments), got ${rangeRequests.get()}", rangeRequests.get() >= 3)
        assertEquals(1, galleryStore.entries.size)
        val entry = galleryStore.entries.single()
        assertTrue(entry.completed.get())
        assertFalse(entry.cleanedUp.get())
        assertArrayEquals(payload, entry.bytes())
        assertTrue("Expected zero leaked ve_dl_* temp files", tempFiles().isEmpty())
    }

    @Test
    fun truncatedSingleStreamIsRejectedAndCleanedUp() = runBlocking {
        val payload = fixtureMp4(64 * 1024)
        val truncated = payload.copyOf(payload.size / 2)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                // Single 200 OK response declares full length but disconnects early
                return MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "video/mp4")
                    .setBody(Buffer().write(truncated))
                    .setHeader("Content-Length", payload.size.toString())
                    .setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AT_END)
            }
        }

        val state = newEngine().downloadToGallery(videoFor()) {}
        assertTrue("Expected Failed for truncated stream, got $state", state is DownloadState.Failed)
        assertEquals("Expected single HTTP request for truncated 200 OK stream", 1, server.requestCount)
        assertTrue(galleryStore.entries.none { it.completed.get() })
        assertTrue(galleryStore.entries.all { it.cleanedUp.get() })
        assertTrue(tempFiles().isEmpty())
    }

    @Test
    fun badContentRangeOnSingleAndParallelRequestsIsRejected() = runBlocking {
        val payload = fixtureMp4(128 * 1024)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (request.getHeader("Range") != null) {
                    // Valid 206 probe for a small file (< MIN_PARALLEL_BYTES) so downloader falls back to single-stream GET
                    MockResponse()
                        .setResponseCode(206)
                        .addHeader("Content-Type", "video/mp4")
                        .addHeader("Content-Range", "bytes 0-${MediaDownloader.MEDIA_PREFIX_BYTES - 1}/${payload.size}")
                        .addHeader("Content-Length", MediaDownloader.MEDIA_PREFIX_BYTES.toString())
                        .setBody(Buffer().write(payload, 0, MediaDownloader.MEDIA_PREFIX_BYTES))
                } else {
                    // Partial 206 response on full GET with mismatched Content-Range
                    MockResponse()
                        .setResponseCode(206)
                        .addHeader("Content-Type", "video/mp4")
                        .addHeader("Content-Range", "bytes 0-1023/${payload.size}")
                        .addHeader("Content-Length", "1024")
                        .setBody(Buffer().write(payload, 0, 1024))
                }
            }
        }

        val state = newEngine().downloadToGallery(videoFor()) {}
        assertTrue("Expected Failed for partial Content-Range, got $state", state is DownloadState.Failed)
        assertTrue(galleryStore.entries.isEmpty())
        assertTrue(tempFiles().isEmpty())
    }

    @Test
    fun badContentRangeOnParallelSegmentsNeverSavesCorruptData() = runBlocking {
        val payload = fixtureMp4(700_000)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                if (range == "bytes=0-${MediaDownloader.MEDIA_PREFIX_BYTES - 1}") {
                    return MockResponse()
                        .setResponseCode(206)
                        .addHeader("Content-Type", "video/mp4")
                        .addHeader("Content-Range", "bytes 0-${MediaDownloader.MEDIA_PREFIX_BYTES - 1}/${payload.size}")
                        .addHeader("Content-Length", MediaDownloader.MEDIA_PREFIX_BYTES.toString())
                        .setBody(Buffer().write(payload, 0, MediaDownloader.MEDIA_PREFIX_BYTES))
                }
                if (range != null) {
                    // Return corrupted Content-Range mismatch for parallel chunks
                    return MockResponse()
                        .setResponseCode(206)
                        .addHeader("Content-Type", "video/mp4")
                        .addHeader("Content-Range", "bytes 0-100/${payload.size}")
                        .addHeader("Content-Length", "101")
                        .setBody(Buffer().write(payload, 0, 101))
                }
                // Fallback single-stream also returns bad partial 206
                return MockResponse()
                    .setResponseCode(206)
                    .addHeader("Content-Type", "video/mp4")
                    .addHeader("Content-Range", "bytes 10-100/${payload.size}")
                    .addHeader("Content-Length", "91")
                    .setBody(Buffer().write(payload, 10, 91))
            }
        }

        val state = newEngine().downloadToGallery(videoFor()) {}
        assertTrue("Expected Failed, got $state", state is DownloadState.Failed)
        assertTrue(galleryStore.entries.none { it.completed.get() })
        assertTrue(tempFiles().isEmpty())
    }

    @Test
    fun fakeMp4PrefixesAreRejected() = runBlocking {
        val fakePayloads = listOf(
            "<html><body>Login required</body></html>".toByteArray(),
            """{"error":"expired"}""".toByteArray(),
            "#EXTM3U\n#EXTINF:2.0,\nseg0.ts\n".toByteArray(),
            fixtureMp4(1024).also { "moof".toByteArray(Charsets.US_ASCII).copyInto(it, 4) },
        )

        for ((idx, fake) in fakePayloads.withIndex()) {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "video/mp4")
                        .addHeader("Content-Length", fake.size.toString())
                        .setBody(Buffer().write(fake))
            }

            val state = newEngine().downloadToGallery(videoFor("/fake_$idx.mp4")) {}
            assertTrue("Expected fake payload #$idx to fail, got $state", state is DownloadState.Failed)
        }
        assertTrue("Fake payloads must never open or save gallery entries", galleryStore.entries.isEmpty())
        assertTrue(tempFiles().isEmpty())
    }

    @Test
    fun previewOnlyHlsDashAndRestrictedVideosAreRejectedWithoutNetworkCalls() = runBlocking {
        val previewOnlyItems = listOf(
            videoFor("/stream/master.m3u8", ext = "m3u8"),
            videoFor("/stream/manifest.mpd", ext = "mpd"),
            videoFor("/video.mp4", ext = "mp4", downloadRestriction = "Video-only preview"),
        )

        for (item in previewOnlyItems) {
            val state = newEngine().downloadToGallery(item) {}
            assertTrue("Expected preview-only item to fail: $item, got $state", state is DownloadState.Failed)
        }
        assertEquals("Preview-only items must not make HTTP requests", 0, server.requestCount)
        assertTrue(galleryStore.entries.isEmpty())
    }

    @Test
    fun cancelDuringParallelDownloadCleansTempFilesAndLeavesNoGalleryEntries() = runBlocking {
        val payload = fixtureMp4(1_200_000)
        val firstChunkStarted = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range") ?: return MockResponse().setResponseCode(400)
                val match = Regex("""bytes=(\d+)-(\d+)""").matchEntire(range) ?: return MockResponse().setResponseCode(400)
                val start = match.groupValues[1].toInt()
                val end = match.groupValues[2].toInt().coerceAtMost(payload.size - 1)
                val len = end - start + 1
                val response = MockResponse()
                    .setResponseCode(206)
                    .addHeader("Content-Type", "video/mp4")
                    .addHeader("Content-Range", "bytes $start-$end/${payload.size}")
                    .addHeader("Content-Length", len.toString())
                    .setBody(Buffer().write(payload, start, len))
                if (len > MediaDownloader.MEDIA_PREFIX_BYTES) {
                    firstChunkStarted.countDown()
                    // Throttle body so we can deterministically cancel mid-transfer
                    response.throttleBody(4096, 100, TimeUnit.MILLISECONDS)
                }
                return response
            }
        }

        val job = async(Dispatchers.IO) {
            newEngine().downloadToGallery(videoFor()) {}
        }
        assertTrue("Timed out waiting for parallel chunk to start", firstChunkStarted.await(5, TimeUnit.SECONDS))
        job.cancel()
        try {
            job.await()
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // Expected
        }

        assertTrue("Expected zero leaked ve_dl_* temp files after cancel, found: ${tempFiles()}", tempFiles().isEmpty())
        assertTrue("Expected no completed gallery entries after cancel", galleryStore.entries.none { it.completed.get() })
        assertTrue("Expected any opened gallery entries to be cleaned up", galleryStore.entries.all { it.cleanedUp.get() })
    }

    @Test
    fun cancelDuringSingleStreamDownloadCleansUpGalleryEntryAndTempFiles() = runBlocking {
        val payload = fixtureMp4(256 * 1024)
        val streamStarted = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                streamStarted.countDown()
                return MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "video/mp4")
                    .addHeader("Content-Length", payload.size.toString())
                    .setBody(Buffer().write(payload))
                    .throttleBody(4096, 100, TimeUnit.MILLISECONDS)
            }
        }

        val job = async(Dispatchers.IO) {
            newEngine().downloadToGallery(videoFor()) {}
        }
        assertTrue("Timed out waiting for single-stream download to start", streamStarted.await(5, TimeUnit.SECONDS))
        // Allow enough time for prefix check + galleryStore.open() to run before cancelling
        val deadline = System.currentTimeMillis() + 3_000L
        while (galleryStore.entries.isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        assertTrue("Expected gallery entry to be opened before cancellation", galleryStore.entries.isNotEmpty())

        job.cancel()
        try {
            job.await()
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // Expected
        }

        assertEquals("Expected single HTTP request for cancelled 200 OK stream", 1, server.requestCount)
        assertTrue("Expected gallery entry to be cleaned up on cancel", galleryStore.entries.all { it.cleanedUp.get() })
        assertTrue("Expected gallery entry not marked complete on cancel", galleryStore.entries.none { it.completed.get() })
        assertTrue(tempFiles().isEmpty())
    }

    @Test
    fun cookieAndStorageSeamsAreHonored() = runBlocking {
        val payload = fixtureMp4(64 * 1024)
        val seenCookies = CopyOnWriteArrayList<String?>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seenCookies.add(request.getHeader("Cookie"))
                return MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "video/mp4")
                    .addHeader("Content-Length", payload.size.toString())
                    .setBody(Buffer().write(payload))
            }
        }

        val released = AtomicInteger(0)
        val observedClient = client.newBuilder().eventListener(object : okhttp3.EventListener() {
            override fun connectionReleased(call: okhttp3.Call, connection: okhttp3.Connection) {
                released.incrementAndGet()
            }
        }).build()
        // Insufficient storage rejects before writing to gallery
        val lowSpaceState = newEngine(
            httpClient = observedClient,
            cookieProvider = { "scoped_cookie=ok" },
            availableBytesProvider = { 1024L },
        ).downloadToGallery(
            videoFor(headers = mapOf("Cookie" to "unscoped=must_ignore")),
        ) {}
        assertTrue("Expected low-storage failure, got $lowSpaceState", lowSpaceState is DownloadState.Failed)
        assertTrue(galleryStore.entries.isEmpty())
        assertEquals("The reused probe must be closed on early return", 1, released.get())
        assertTrue("Expected injected scoped cookie to be sent", seenCookies.isNotEmpty() && seenCookies.all { it == "scoped_cookie=ok" })
    }

    @Test
    fun releasePolicyRedirectInterceptorRejectsPlainHttpIncludingLoopback() {
        val strictClient = OkHttpClient.Builder()
            .addInterceptor(PolicyRedirectInterceptor())
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        for (url in listOf("http://example.invalid/video.mp4", server.url("/video.mp4").toString())) {
            try {
                strictClient.newCall(Request.Builder().url(url).build()).execute().close()
                fail("Expected ProtocolException for $url under strict release policy")
            } catch (e: ProtocolException) {
                assertNotNull(e.message)
            }
        }
    }

    private fun rangeDispatcher(payload: ByteArray, rangeCounter: AtomicInteger): Dispatcher =
        object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                if (range != null) {
                    rangeCounter.incrementAndGet()
                    val match = Regex("""bytes=(\d+)-(\d*)""").matchEntire(range.trim())
                    if (match != null) {
                        val start = match.groupValues[1].toInt()
                        val end = match.groupValues[2].toIntOrNull()?.coerceAtMost(payload.size - 1) ?: (payload.size - 1)
                        val len = end - start + 1
                        return MockResponse()
                            .setResponseCode(206)
                            .addHeader("Content-Type", "video/mp4")
                            .addHeader("Accept-Ranges", "bytes")
                            .addHeader("Content-Range", "bytes $start-$end/${payload.size}")
                            .addHeader("Content-Length", len.toString())
                            .setBody(Buffer().write(payload, start, len))
                    }
                }
                return MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "video/mp4")
                    .addHeader("Content-Length", payload.size.toString())
                    .setBody(Buffer().write(payload))
            }
        }

    private class FakeGalleryStore(private val tempDir: File) : GalleryStore {
        val entries = CopyOnWriteArrayList<FakeEntry>()

        override fun open(displayName: String, mimeType: String): MediaDownloader.OutputTarget {
            val entry = FakeEntry(displayName)
            entries.add(entry)
            return MediaDownloader.OutputTarget(
                stream = entry.stream,
                uri = null,
                uriString = entry.uriString,
                cleanup = { entry.cleanedUp.set(true) },
            )
        }

        override fun validateIsoBmff(
            target: MediaDownloader.OutputTarget,
            expectedLength: Long,
        ): IsoBmffValidator.ValidationResult {
            val output = File.createTempFile("ve_gallery_test_", ".mp4", tempDir)
            return try {
                output.writeBytes(entryFor(target).bytes())
                IsoBmffValidator.validate(output, expectedLength)
            } finally {
                output.delete()
            }
        }

        override fun markComplete(target: MediaDownloader.OutputTarget, mimeType: String) {
            entryFor(target).completed.set(true)
        }

        private fun entryFor(target: MediaDownloader.OutputTarget) =
            entries.single { it.uriString == target.uriString }

        class FakeEntry(displayName: String) {
            val stream = ByteArrayOutputStream()
            val completed = AtomicBoolean(false)
            val cleanedUp = AtomicBoolean(false)
            val uriString = "content://fake.mediastore/video/$displayName"

            fun bytes(): ByteArray = stream.toByteArray()
        }
    }
}
