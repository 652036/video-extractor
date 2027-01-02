package com.videoextractor.app

import com.videoextractor.app.core.BlockedUrlException
import com.videoextractor.app.core.IsoBmffValidator
import com.videoextractor.app.core.PolicyRedirectInterceptor
import com.videoextractor.app.download.GalleryStore
import com.videoextractor.app.download.MediaDownloader
import com.videoextractor.app.download.MediaDownloaderEngine
import com.videoextractor.app.model.DownloadState
import com.videoextractor.app.model.ExtractedVideo
import com.videoextractor.app.model.VerifiedProbeMetadata
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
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
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ProtocolException
import java.nio.ByteBuffer
import java.nio.ByteOrder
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

    @Test
    fun directParallelTargetsRequirePendingMediaStoreRows() {
        for (sdk in 24..28) assertFalse(MediaDownloader.supportsPendingGalleryWrites(sdk))
        assertTrue(MediaDownloader.supportsPendingGalleryWrites(29))
    }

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
        singleStreamClient: OkHttpClient = httpClient,
        cookieProvider: (String) -> String? = { null },
        availableBytesProvider: (File) -> Long = { 2L * 1024L * 1024L * 1024L },
        store: GalleryStore = galleryStore,
        retryDelayMs: (Int) -> Long = { 0L },
        nowNanos: () -> Long = System::nanoTime,
    ): MediaDownloaderEngine = MediaDownloaderEngine(
        httpClient = httpClient,
        singleStreamClient = singleStreamClient,
        cookieProvider = cookieProvider,
        availableBytesProvider = availableBytesProvider,
        tempDirProvider = { tempDir },
        galleryStore = store,
        retryDelayMs = retryDelayMs,
        nowNanos = nowNanos,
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
        verifiedProbe: VerifiedProbeMetadata? = null,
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
            verifiedProbe = verifiedProbe,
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
        val sawTempFileDuringTransfer = AtomicBoolean(false)
        server.dispatcher = rangeDispatcher(payload, rangeRequests)

        val state = newEngine().downloadToGallery(videoFor()) {
            if (tempFiles().isNotEmpty()) {
                sawTempFileDuringTransfer.set(true)
            }
        }
        assertTrue("Expected Saved, got $state", state is DownloadState.Saved)
        assertTrue("Expected multiple Range requests (probe + parallel segments), got ${rangeRequests.get()}", rangeRequests.get() >= 3)
        assertEquals("Expected direct parallel write via openRandomAccess", 1, galleryStore.randomAccessOpenCount.get())
        assertEquals("Expected zero sequential open() calls for direct parallel write", 0, galleryStore.streamOpenCount.get())
        assertFalse("Expected zero ve_dl_* temp files during parallel transfer", sawTempFileDuringTransfer.get())
        assertEquals(1, galleryStore.entries.size)
        val entry = galleryStore.entries.single()
        assertTrue(entry.completed.get())
        assertFalse(entry.cleanedUp.get())
        assertArrayEquals(payload, entry.bytes())
        assertTrue("Expected zero leaked ve_dl_* temp files", tempFiles().isEmpty())
    }

    @Test
    fun parallelModeStaysActiveWhenFreeSpaceIsTotalBytesPlus15Mb() = runBlocking {
        val payload = fixtureMp4(1_600_000) // > 512 KB -> 4 parallel workers
        val rangeRequests = AtomicInteger(0)
        server.dispatcher = rangeDispatcher(payload, rangeRequests)

        val tightButSufficientSpace = payload.size.toLong() + 15L * 1024L * 1024L
        val state = newEngine(availableBytesProvider = { tightButSufficientSpace }).downloadToGallery(videoFor()) {}
        assertTrue("Expected Saved, got $state", state is DownloadState.Saved)
        assertEquals("Expected parallel mode via openRandomAccess at totalBytes + 15 MB", 1, galleryStore.randomAccessOpenCount.get())
        assertEquals("Expected no fallback to single-stream", 0, galleryStore.streamOpenCount.get())
        assertTrue("Expected multiple Range requests, got ${rangeRequests.get()}", rangeRequests.get() >= 3)
        val entry = galleryStore.entries.single()
        assertTrue(entry.completed.get())
        assertFalse(entry.cleanedUp.get())
        assertArrayEquals(payload, entry.bytes())
        assertTrue(tempFiles().isEmpty())
    }

    @Test
    fun truncatedParallelSegmentFailsAndCleansUpPendingTarget() = runBlocking {
        val payload = fixtureMp4(700_000)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range") ?: return MockResponse().setResponseCode(500)
                if (range == "bytes=0-${MediaDownloader.MEDIA_PREFIX_BYTES - 1}") {
                    return MockResponse()
                        .setResponseCode(206)
                        .addHeader("Content-Type", "video/mp4")
                        .addHeader("Content-Range", "bytes 0-${MediaDownloader.MEDIA_PREFIX_BYTES - 1}/${payload.size}")
                        .addHeader("Content-Length", MediaDownloader.MEDIA_PREFIX_BYTES.toString())
                        .setBody(Buffer().write(payload, 0, MediaDownloader.MEDIA_PREFIX_BYTES))
                }
                val match = Regex("""bytes=(\d+)-(\d+)""").matchEntire(range) ?: return MockResponse().setResponseCode(400)
                val start = match.groupValues[1].toInt()
                val end = match.groupValues[2].toInt().coerceAtMost(payload.size - 1)
                val fullLen = end - start + 1
                val truncatedLen = (fullLen / 2).coerceAtLeast(1)
                return MockResponse()
                    .setResponseCode(206)
                    .addHeader("Content-Type", "video/mp4")
                    .addHeader("Content-Range", "bytes $start-$end/${payload.size}")
                    .addHeader("Content-Length", truncatedLen.toString())
                    .setBody(Buffer().write(payload, start, truncatedLen))
            }
        }

        val state = newEngine().downloadToGallery(videoFor()) {}
        assertTrue("Expected Failed for truncated parallel segment, got $state", state is DownloadState.Failed)
        assertEquals(1, galleryStore.randomAccessOpenCount.get())
        assertEquals(0, galleryStore.streamOpenCount.get())
        assertTrue(galleryStore.entries.isNotEmpty())
        assertTrue(galleryStore.entries.none { it.completed.get() })
        assertTrue(galleryStore.entries.all { it.cleanedUp.get() })
        assertTrue(tempFiles().isEmpty())
    }

    @Test
    fun initOnlyMp4ParallelDownloadFailsIsoBmffValidationAndCleansUp() = runBlocking {
        val totalBytes = 700_000
        // Valid ftyp + moov(trak) + free padding, but NO mdat box -> ISO-BMFF validation must reject.
        val payload = ByteBuffer.allocate(totalBytes).order(ByteOrder.BIG_ENDIAN)
            .putInt(24).put("ftypisom".toByteArray()).putInt(0).put("isommp42".toByteArray())
            .putInt(16).put("moov".toByteArray()).putInt(8).put("trak".toByteArray())
            .putInt(totalBytes - 40).put("free".toByteArray())
            .array()
        val rangeRequests = AtomicInteger(0)
        server.dispatcher = rangeDispatcher(payload, rangeRequests)

        val state = newEngine().downloadToGallery(videoFor()) {}
        assertTrue("Expected Failed for init-only MP4, got $state", state is DownloadState.Failed)
        assertEquals(1, galleryStore.randomAccessOpenCount.get())
        assertEquals(0, galleryStore.streamOpenCount.get())
        assertEquals(1, galleryStore.entries.size)
        val entry = galleryStore.entries.single()
        assertFalse("Init-only MP4 must never call markComplete", entry.completed.get())
        assertTrue("Init-only MP4 must clean up pending target", entry.cleanedUp.get())
        assertTrue(tempFiles().isEmpty())
    }

    @Test
    fun parallelDownloadSupersededBeforePublishThrowsCancellationAndCleansUp() = runBlocking {
        val payload = fixtureMp4(700_000)
        val rangeRequests = AtomicInteger(0)
        val sawValidatingStage = AtomicBoolean(false)
        server.dispatcher = rangeDispatcher(payload, rangeRequests)

        var threwCancel = false
        try {
            newEngine().downloadToGallery(
                video = videoFor("/superseded_parallel.mp4"),
                onProgress = { progress ->
                    if (progress.stage.contains("校验")) {
                        sawValidatingStage.set(true)
                    }
                },
                publishIfAllowed = { false },
            )
        } catch (_: CancellationException) {
            threwCancel = true
        }

        assertTrue("Expected CancellationException when publishIfAllowed returns false", threwCancel)
        assertTrue("Expected validating progress update before publish", sawValidatingStage.get())
        assertEquals(1, galleryStore.randomAccessOpenCount.get())
        assertEquals(0, galleryStore.streamOpenCount.get())
        assertEquals(1, galleryStore.entries.size)
        val entry = galleryStore.entries.single()
        assertFalse("Superseded parallel download must never call markComplete", entry.completed.get())
        assertTrue("Superseded parallel download must clean up pending target", entry.cleanedUp.get())
        assertTrue(tempFiles().isEmpty())
    }

    @Test
    fun parallelMarkCompleteIoExceptionReturnsFailedWithoutSingleStreamFallback() = runBlocking {
        val payload = fixtureMp4(700_000)
        val rangeRequests = AtomicInteger(0)
        val fullGetRequests = AtomicInteger(0)
        val delegate = rangeDispatcher(payload, rangeRequests)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.getHeader("Range") == null) {
                    fullGetRequests.incrementAndGet()
                }
                return delegate.dispatch(request)
            }
        }
        val failingStore = FakeGalleryStore(
            tempDir = tempDir,
            markCompleteOverride = { _, _ -> throw IOException("MediaStore update returned 0") },
        )

        val state = newEngine(store = failingStore).downloadToGallery(videoFor("/parallel_publish_fail.mp4")) {}
        assertTrue("Expected Failed when markComplete throws IOException, got $state", state is DownloadState.Failed)
        val failureMessage = (state as DownloadState.Failed).error
        assertTrue("Expected gallery write failure message, got: $failureMessage", failureMessage.contains("写入相册失败"))
        assertTrue("Expected root cause in failure message, got: $failureMessage", failureMessage.contains("MediaStore update returned 0"))
        assertEquals("Expected parallel write via openRandomAccess", 1, failingStore.randomAccessOpenCount.get())
        assertEquals("markComplete IOException must not fall back to single-stream open()", 0, failingStore.streamOpenCount.get())
        assertEquals("markComplete IOException must not issue single-stream GET request", 0, fullGetRequests.get())
        assertEquals(1, failingStore.entries.size)
        val entry = failingStore.entries.single()
        assertFalse("Failed publish must not mark entry complete", entry.completed.get())
        assertTrue("Failed publish must clean up pending target", entry.cleanedUp.get())
        assertTrue(tempFiles().isEmpty())
    }

    @Test
    fun openRandomAccessNullOrUnsupportedFallsBackToSingleStream() = runBlocking {
        val payload = fixtureMp4(700_000)
        val cases: List<(String, String) -> MediaDownloader.RandomAccessTarget?> = listOf(
            { _, _ -> null },
            { _, _ -> throw UnsupportedOperationException("rw descriptor unsupported") },
        )

        for ((idx, override) in cases.withIndex()) {
            val fallbackStore = FakeGalleryStore(tempDir, openRandomAccessOverride = override)
            val rangeRequests = AtomicInteger(0)
            server.dispatcher = rangeDispatcher(payload, rangeRequests)

            val state = newEngine(store = fallbackStore).downloadToGallery(videoFor("/fallback_$idx.mp4")) {}
            assertTrue("Expected Saved via single-stream fallback #$idx, got $state", state is DownloadState.Saved)
            assertEquals(1, fallbackStore.randomAccessOpenCount.get())
            assertEquals(1, fallbackStore.streamOpenCount.get())
            val entry = fallbackStore.entries.single()
            assertTrue(entry.completed.get())
            assertFalse(entry.cleanedUp.get())
            assertArrayEquals(payload, entry.bytes())
            assertTrue(tempFiles().isEmpty())
        }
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
        assertEquals("The reused probe counts as the first of three attempts", 3, server.requestCount)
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
        assertTrue(galleryStore.entries.all { it.cleanedUp.get() })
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
        assertTrue("Expected direct gallery entry to have been opened", galleryStore.entries.isNotEmpty())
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

    // These tests exercise a fresh single-stream GET, not a reusable HTTP 200 probe.
    private fun smallRangeProbe(payload: ByteArray): MockResponse {
        val count = MediaDownloader.MEDIA_PREFIX_BYTES
        return MockResponse()
            .setResponseCode(206)
            .addHeader("Content-Type", "video/mp4")
            .addHeader("Content-Range", "bytes 0-${count - 1}/${payload.size}")
            .setBody(Buffer().write(payload, 0, count))
    }

    @Test
    fun routesParallelDownloadsToHttpClientAndSingleStreamToSingleStreamClient() = runBlocking {
        val h1Calls = AtomicInteger(0)
        val singleStreamCalls = AtomicInteger(0)
        val h1Client = client.newBuilder()
            .readTimeout(150, TimeUnit.MILLISECONDS)
            .addInterceptor { chain ->
                h1Calls.incrementAndGet()
                chain.proceed(chain.request())
            }
            .build()
        val longTimeoutSingleClient = client.newBuilder()
            .readTimeout(2, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                singleStreamCalls.incrementAndGet()
                chain.proceed(chain.request())
            }
            .build()

        // 1. Parallel Range download probes on singleStreamClient and runs parallel segments on httpClient
        val parallelPayload = fixtureMp4(1_200_000)
        val rangeCounter = AtomicInteger(0)
        server.dispatcher = rangeDispatcher(parallelPayload, rangeCounter)
        val parallelState = newEngine(
            httpClient = h1Client,
            singleStreamClient = longTimeoutSingleClient,
        ).downloadToGallery(videoFor("/parallel.mp4")) {}
        assertTrue("Expected Saved for parallel download, got $parallelState", parallelState is DownloadState.Saved)
        assertTrue("Expected httpClient to handle parallel segments", h1Calls.get() >= 2)
        assertEquals("Expected only probe on singleStreamClient for parallel download", 1, singleStreamCalls.get())

        // 2. Reused 200 OK probe streams on singleStreamClient and survives slow body exceeding h1Client timeout
        h1Calls.set(0)
        singleStreamCalls.set(0)
        val reusedPayload = fixtureMp4(64 * 1024)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "video/mp4")
                    .addHeader("Content-Length", reusedPayload.size.toString())
                    .setBodyDelay(350, TimeUnit.MILLISECONDS)
                    .setBody(Buffer().write(reusedPayload))
            }
        }
        val reusedState = newEngine(
            httpClient = h1Client,
            singleStreamClient = longTimeoutSingleClient,
        ).downloadToGallery(videoFor("/reused_single.mp4")) {}
        assertTrue("Expected Saved for slow reused 200 OK download, got $reusedState", reusedState is DownloadState.Saved)
        assertEquals("Expected httpClient not to be used for reused 200 OK download", 0, h1Calls.get())
        assertEquals("Expected single reused 200 OK request on singleStreamClient", 1, singleStreamCalls.get())

        // 3. Fallback single-stream download (after small 206 probe) also uses singleStreamClient
        h1Calls.set(0)
        singleStreamCalls.set(0)
        val singlePayload = fixtureMp4(64 * 1024)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (request.getHeader("Range") != null) {
                    smallRangeProbe(singlePayload)
                } else {
                    // Delayed longer than h1Client's 150ms timeout, within longTimeoutSingleClient's 2s timeout
                    MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "video/mp4")
                        .addHeader("Content-Length", singlePayload.size.toString())
                        .setHeadersDelay(350, TimeUnit.MILLISECONDS)
                        .setBody(Buffer().write(singlePayload))
                }
            }
        }
        val singleState = newEngine(
            httpClient = h1Client,
            singleStreamClient = longTimeoutSingleClient,
        ).downloadToGallery(videoFor("/single.mp4")) {}
        assertTrue("Expected Saved for slow single-stream download, got $singleState", singleState is DownloadState.Saved)
        assertEquals("Expected httpClient not to be used for single-stream fallback", 0, h1Calls.get())
        assertEquals("Expected probe + single-stream GET on singleStreamClient", 2, singleStreamCalls.get())
    }

    @Test
    fun reusedProbeDisposableHandleIsDisposedBeforeRetryBackoff() = runBlocking {
        val payload = fixtureMp4(64 * 1024)
        val truncated = payload.copyOf(payload.size / 2)
        val requests = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (requests.incrementAndGet() == 1) {
                    MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "video/mp4")
                        .setBody(Buffer().write(truncated))
                        .setHeader("Content-Length", payload.size.toString())
                        .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
                } else {
                    MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "video/mp4")
                        .addHeader("Content-Length", payload.size.toString())
                        .setBody(Buffer().write(payload))
                }
            }
        }

        val url = server.url("/retry_handle_dispose.mp4").toString()
        val initialRawResponse = client.newCall(Request.Builder().url(url).get().build()).execute()
        val disposed = AtomicBoolean(false)
        val disposedBeforeBackoff = AtomicBoolean(false)
        val firstCancellable = MediaDownloader.CancellableResponse(
            response = initialRawResponse,
            cancellationHandle = DisposableHandle { disposed.set(true) },
        )

        val state = MediaDownloader.downloadSingleStreamWithTarget(
            targetUrl = url,
            headers = emptyMap(),
            cookieHeader = null,
            displayName = "retry_handle_dispose.mp4",
            expectedTotalBytes = payload.size.toLong(),
            client = client,
            openOutput = { galleryStore.open("retry_handle_dispose.mp4", "video/mp4") },
            validateIsoBmff = galleryStore::validateIsoBmff,
            markComplete = { galleryStore.markComplete(it, "video/mp4") },
            onProgress = {},
            retryDelayMs = { attempt ->
                if (attempt == 1) {
                    disposedBeforeBackoff.set(disposed.get())
                }
                0L
            },
            firstResponse = firstCancellable,
        )

        assertTrue("Expected Saved on retry attempt 1, got $state", state is DownloadState.Saved)
        assertTrue("Attempt 0 DisposableHandle must be disposed before retry backoff", disposedBeforeBackoff.get())
        assertTrue("Attempt 0 DisposableHandle must be disposed", disposed.get())
        assertEquals(2, server.requestCount)
        assertEquals(2, galleryStore.entries.size)
        assertTrue(galleryStore.entries[0].cleanedUp.get())
        assertFalse(galleryStore.entries[0].completed.get())
        assertTrue(galleryStore.entries[1].completed.get())
        assertArrayEquals(payload, galleryStore.entries[1].bytes())
    }

    @Test
    fun singleStreamRetriesTransient5xxAndSavesExactBytes() = runBlocking {
        val payload = fixtureMp4(64 * 1024)
        val singleGets = AtomicInteger(0)
        val observedAttempts = CopyOnWriteArrayList<Int>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.getHeader("Range") != null) {
                    return smallRangeProbe(payload)
                }
                val attempt = singleGets.incrementAndGet()
                return if (attempt <= 2) {
                    MockResponse().setResponseCode(if (attempt == 1) 503 else 429)
                } else {
                    MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "video/mp4")
                        .addHeader("Content-Length", payload.size.toString())
                        .setBody(Buffer().write(payload))
                }
            }
        }

        val state = newEngine(
            retryDelayMs = { attempt ->
                observedAttempts.add(attempt)
                0L
            },
        ).downloadToGallery(videoFor("/retry_5xx.mp4")) {}
        assertTrue("Expected Saved after 2 retries, got $state", state is DownloadState.Saved)
        assertEquals(3, singleGets.get())
        assertEquals(listOf(1, 2), observedAttempts)
        assertEquals(1, galleryStore.entries.size)
        val entry = galleryStore.entries.single()
        assertTrue(entry.completed.get())
        assertFalse(entry.cleanedUp.get())
        assertArrayEquals(payload, entry.bytes())
    }

    @Test
    fun singleStreamRetriesTransientIoExceptionAndPrematureEofWithPerAttemptCleanup() = runBlocking {
        val payload = fixtureMp4(64 * 1024)
        val truncated = payload.copyOf(payload.size / 2)
        val singleGets = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.getHeader("Range") != null) {
                    return smallRangeProbe(payload)
                }
                return when (singleGets.incrementAndGet()) {
                    1 -> MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                    2 -> MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "video/mp4")
                        .setBody(Buffer().write(truncated))
                        .setHeader("Content-Length", payload.size.toString())
                        .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
                    else -> MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "video/mp4")
                        .addHeader("Content-Length", payload.size.toString())
                        .setBody(Buffer().write(payload))
                }
            }
        }

        val state = newEngine().downloadToGallery(videoFor("/retry_io_eof.mp4")) {}
        assertTrue("Expected Saved after transient IOException and premature EOF, got $state", state is DownloadState.Saved)
        assertEquals(3, singleGets.get())
        // Attempt 1 failed before openOutput; attempt 2 opened a target and cleaned it up on EOF; attempt 3 succeeded
        assertEquals(2, galleryStore.entries.size)
        assertTrue("First opened target must be cleaned up before retry", galleryStore.entries[0].cleanedUp.get())
        assertFalse("First opened target must not be completed", galleryStore.entries[0].completed.get())
        assertTrue("Final target must be completed", galleryStore.entries[1].completed.get())
        assertFalse("Final target must not be cleaned up", galleryStore.entries[1].cleanedUp.get())
        assertArrayEquals(payload, galleryStore.entries[1].bytes())
        assertTrue(tempFiles().isEmpty())
    }

    @Test
    fun singleStreamFailsImmediatelyWithoutRetryOnNonRetryableErrors() = runBlocking {
        val payload = fixtureMp4(64 * 1024)
        val retryCalls = AtomicInteger(0)

        // 1. HTTP 403 and 404 fail immediately without retry
        for (status in listOf(403, 404)) {
            val singleGets = AtomicInteger(0)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.getHeader("Range") != null) {
                        return smallRangeProbe(payload)
                    }
                    singleGets.incrementAndGet()
                    return MockResponse().setResponseCode(status)
                }
            }
            val state = newEngine(retryDelayMs = { retryCalls.incrementAndGet(); 0L })
                .downloadToGallery(videoFor("/non_retryable_$status.mp4")) {}
            assertTrue("Expected Failed for HTTP $status, got $state", state is DownloadState.Failed)
            assertEquals("HTTP $status must not be retried", 1, singleGets.get())
        }

        // 2. Invalid media Content-Type fails immediately without retry
        val badCtGets = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.getHeader("Range") != null) {
                    return smallRangeProbe(payload)
                }
                badCtGets.incrementAndGet()
                return MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "text/html")
                    .setBody("<html>error</html>")
            }
        }
        val badCtState = newEngine(retryDelayMs = { retryCalls.incrementAndGet(); 0L })
            .downloadToGallery(videoFor("/bad_ct.mp4")) {}
        assertTrue("Expected Failed for bad Content-Type, got $badCtState", badCtState is DownloadState.Failed)
        assertEquals("Bad Content-Type must not be retried", 1, badCtGets.get())

        // 3. BlockedUrlException and ProtocolException fail immediately without retry
        for (error in listOf(
            BlockedUrlException("blocked"),
            ProtocolException("bad protocol"),
            javax.net.ssl.SSLPeerUnverifiedException("unverified"),
            javax.net.ssl.SSLHandshakeException("handshake failed"),
        )) {
            val attempts = AtomicInteger(0)
            val failingClient = client.newBuilder()
                .addInterceptor {
                    attempts.incrementAndGet()
                    throw error
                }
                .build()
            val state = MediaDownloader.downloadSingleStreamWithTarget(
                targetUrl = "https://cdn.example.invalid/video.mp4",
                headers = emptyMap(),
                cookieHeader = null,
                displayName = "blocked.mp4",
                expectedTotalBytes = payload.size.toLong(),
                client = failingClient,
                openOutput = { galleryStore.open("blocked.mp4", "video/mp4") },
                validateIsoBmff = { _, _ -> IsoBmffValidator.ValidationResult.Valid },
                markComplete = {},
                onProgress = {},
                retryDelayMs = { retryCalls.incrementAndGet(); 0L },
            )
            assertTrue("Expected Failed for $error, got $state", state is DownloadState.Failed)
            assertEquals("${error.javaClass.simpleName} must not be retried", 1, attempts.get())
        }

        // 4. Storage errors are not transient network failures, even without ENOSPC.
        for (writeError in listOf("write failed: ENOSPC (No space left on device)", "EACCES", "EIO")) {
            val writeGets = AtomicInteger(0)
            val writeCleaned = AtomicBoolean(false)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    writeGets.incrementAndGet()
                    return MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "video/mp4")
                        .addHeader("Content-Length", payload.size.toString())
                        .setBody(Buffer().write(payload))
                }
            }
            val writeState = MediaDownloader.downloadSingleStreamWithTarget(
                targetUrl = server.url("/enospc.mp4").toString(),
                headers = emptyMap(),
                cookieHeader = null,
                displayName = "enospc.mp4",
                expectedTotalBytes = payload.size.toLong(),
                client = client,
                openOutput = {
                    MediaDownloader.OutputTarget(
                        stream = object : OutputStream() {
                            override fun write(b: Int) {
                                throw IOException(writeError)
                            }
                        },
                        uri = null,
                        uriString = "content://fake.mediastore/video/enospc",
                        cleanup = { writeCleaned.set(true) },
                    )
                },
                validateIsoBmff = { _, _ -> IsoBmffValidator.ValidationResult.Valid },
                markComplete = {},
                onProgress = {},
                retryDelayMs = { retryCalls.incrementAndGet(); 0L },
            )
            assertTrue("Expected Failed for $writeError, got $writeState", writeState is DownloadState.Failed)
            assertEquals("$writeError must not be retried", 1, writeGets.get())
            assertTrue("$writeError target must be cleaned up", writeCleaned.get())
        }
        assertEquals("Non-retryable errors must never invoke retryDelayMs", 0, retryCalls.get())
    }

    @Test
    fun cancelDuringSingleStreamRetryBackoffPropagatesCancellationWithoutNextAttempt() = runBlocking {
        val payload = fixtureMp4(64 * 1024)
        val truncated = payload.copyOf(payload.size / 2)
        val singleGets = AtomicInteger(0)
        val inBackoff = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.getHeader("Range") != null) {
                    return smallRangeProbe(payload)
                }
                singleGets.incrementAndGet()
                return MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "video/mp4")
                    .setBody(Buffer().write(truncated))
                    .setHeader("Content-Length", payload.size.toString())
                    .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
            }
        }

        val job = async(Dispatchers.IO) {
            newEngine(
                retryDelayMs = {
                    inBackoff.countDown()
                    60_000L
                },
            ).downloadToGallery(videoFor("/cancel_backoff.mp4")) {}
        }

        assertTrue("Timed out waiting to enter retry backoff", inBackoff.await(5, TimeUnit.SECONDS))
        assertEquals("First failed target must already be cleaned up before backoff", 1, galleryStore.entries.size)
        assertTrue(galleryStore.entries.single().cleanedUp.get())

        job.cancel()
        try {
            job.await()
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // Expected
        }

        assertEquals("Must not start another attempt after cancellation during backoff", 1, singleGets.get())
        assertTrue(galleryStore.entries.none { it.completed.get() })
        assertTrue(galleryStore.entries.all { it.cleanedUp.get() })
    }

    @Test
    fun reused200ProbeForwardsPublishIfAllowedGateAndCleansUpWhenSuperseded() = runBlocking {
        val payload = fixtureMp4(64 * 1024)
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "video/mp4")
                .addHeader("Content-Length", payload.size.toString())
                .setBody(Buffer().write(payload))
        )

        val publishGateCalls = AtomicInteger(0)
        try {
            newEngine().downloadToGallery(
                video = videoFor("/reused_200_fenced.mp4"),
                onProgress = {},
                publishIfAllowed = {
                    publishGateCalls.incrementAndGet()
                    false
                },
            )
            fail("Expected CancellationException when publishIfAllowed denies publication")
        } catch (_: CancellationException) {
            // Expected
        }

        assertEquals("Reused 200 OK download must issue only 1 HTTP request", 1, server.requestCount)
        assertEquals("publishIfAllowed must be invoked for reused 200 OK downloads", 1, publishGateCalls.get())
        assertEquals(1, galleryStore.entries.size)
        val entry = galleryStore.entries.single()
        assertFalse("Superseded download must not be marked complete", entry.completed.get())
        assertTrue("Superseded download must clean up its gallery entry", entry.cleanedUp.get())
        assertTrue(tempFiles().isEmpty())
    }

    @Test
    fun freshVerifiedProbeSkipsProbeAndSingleStreamClientAndReevaluatesCookiesForResolvedUrl() = runBlocking {
        val payload = fixtureMp4(1_200_000)
        val originUrl = server.url("/origin.mp4").toString()
        val resolvedUrl = server.url("/cdn/resolved.mp4").toString()
        val h1Calls = AtomicInteger(0)
        val singleStreamCalls = AtomicInteger(0)
        val probeRequests = AtomicInteger(0)
        val seenPathsAndCookies = CopyOnWriteArrayList<Pair<String, String?>>()
        val rangeCounter = AtomicInteger(0)
        val delegate = rangeDispatcher(payload, rangeCounter)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.getHeader("Range") == "bytes=0-${MediaDownloader.MEDIA_PREFIX_BYTES - 1}") {
                    probeRequests.incrementAndGet()
                }
                seenPathsAndCookies.add(request.path.orEmpty() to request.getHeader("Cookie"))
                return delegate.dispatch(request)
            }
        }

        val h1Client = client.newBuilder()
            .addInterceptor { chain ->
                h1Calls.incrementAndGet()
                chain.proceed(chain.request())
            }
            .build()
        val singleClient = client.newBuilder()
            .addInterceptor { chain ->
                singleStreamCalls.incrementAndGet()
                chain.proceed(chain.request())
            }
            .build()

        val verifiedAt = 10_000_000_000L
        val video = videoFor(
            path = "/origin.mp4",
            headers = mapOf("Cookie" to "unscoped=must_ignore"),
            verifiedProbe = VerifiedProbeMetadata(
                originUrl = originUrl,
                resolvedUrl = resolvedUrl,
                totalBytes = payload.size.toLong(),
                supportsRange = true,
                contentType = "video/mp4",
                verifiedAtNanos = verifiedAt,
            ),
        )

        val state = newEngine(
            httpClient = h1Client,
            singleStreamClient = singleClient,
            cookieProvider = { url ->
                when {
                    url.contains("/cdn/resolved.mp4") -> "cdn_cookie=valid"
                    url.contains("/origin.mp4") -> "origin_cookie=do_not_leak"
                    else -> null
                }
            },
            nowNanos = { verifiedAt + TimeUnit.SECONDS.toNanos(15) },
        ).downloadToGallery(video) {}

        assertTrue("Expected Saved, got $state", state is DownloadState.Saved)
        assertEquals("Fresh verifiedProbe must issue zero 0-4095 probe requests", 0, probeRequests.get())
        assertEquals("Fresh verifiedProbe must issue zero singleStreamClient requests", 0, singleStreamCalls.get())
        assertTrue("Expected parallel requests on httpClient, got ${h1Calls.get()}", h1Calls.get() >= 2)
        assertTrue(
            "Expected all parallel requests to target resolvedUrl with re-evaluated cookie",
            seenPathsAndCookies.isNotEmpty() &&
                seenPathsAndCookies.all { (path, cookie) -> path == "/cdn/resolved.mp4" && cookie == "cdn_cookie=valid" },
        )
        assertEquals(1, galleryStore.entries.size)
        val entry = galleryStore.entries.single()
        assertTrue(entry.completed.get())
        assertFalse(entry.cleanedUp.get())
        assertArrayEquals(payload, entry.bytes())
        assertTrue(tempFiles().isEmpty())
    }

    @Test
    fun staleOrMismatchedOrIneligibleVerifiedProbeRunsLiveProbe() = runBlocking {
        val payload = fixtureMp4(1_200_000)
        val verifiedAt = 100_000_000_000L
        val originUrl = server.url("/origin.mp4").toString()
        val resolvedUrl = server.url("/cdn/resolved.mp4").toString()

        data class Case(
            val name: String,
            val nowNanos: Long,
            val meta: VerifiedProbeMetadata,
        )

        val cases = listOf(
            Case(
                name = "stale_60s",
                nowNanos = verifiedAt + MediaDownloader.VERIFIED_PROBE_MAX_AGE_NANOS,
                meta = VerifiedProbeMetadata(originUrl, resolvedUrl, payload.size.toLong(), true, "video/mp4", verifiedAt),
            ),
            Case(
                name = "mismatched_origin",
                nowNanos = verifiedAt + TimeUnit.SECONDS.toNanos(5),
                meta = VerifiedProbeMetadata(
                    server.url("/other.mp4").toString(),
                    resolvedUrl,
                    payload.size.toLong(),
                    true,
                    "video/mp4",
                    verifiedAt,
                ),
            ),
            Case(
                name = "non_range",
                nowNanos = verifiedAt + TimeUnit.SECONDS.toNanos(5),
                meta = VerifiedProbeMetadata(originUrl, resolvedUrl, payload.size.toLong(), false, "video/mp4", verifiedAt),
            ),
            Case(
                name = "below_min_parallel_bytes",
                nowNanos = verifiedAt + TimeUnit.SECONDS.toNanos(5),
                meta = VerifiedProbeMetadata(originUrl, resolvedUrl, 128 * 1024L, true, "video/mp4", verifiedAt),
            ),
            Case(
                name = "invalid_content_type",
                nowNanos = verifiedAt + TimeUnit.SECONDS.toNanos(5),
                meta = VerifiedProbeMetadata(originUrl, resolvedUrl, payload.size.toLong(), true, "text/html", verifiedAt),
            ),
        )

        for (c in cases) {
            val probeRequests = AtomicInteger(0)
            val singleStreamCalls = AtomicInteger(0)
            val rangeCounter = AtomicInteger(0)
            val delegate = rangeDispatcher(payload, rangeCounter)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.getHeader("Range") == "bytes=0-${MediaDownloader.MEDIA_PREFIX_BYTES - 1}") {
                        probeRequests.incrementAndGet()
                    }
                    return delegate.dispatch(request)
                }
            }
            val singleClient = client.newBuilder()
                .addInterceptor { chain ->
                    singleStreamCalls.incrementAndGet()
                    chain.proceed(chain.request())
                }
                .build()
            val caseStore = FakeGalleryStore(tempDir)
            val state = newEngine(
                httpClient = client,
                singleStreamClient = singleClient,
                store = caseStore,
                nowNanos = { c.nowNanos },
            ).downloadToGallery(videoFor(path = "/origin.mp4", verifiedProbe = c.meta)) {}

            assertTrue("Expected Saved for ${c.name}, got $state", state is DownloadState.Saved)
            assertEquals("Expected live probe on singleStreamClient for ${c.name}", 1, singleStreamCalls.get())
            assertEquals("Expected 1 0-4095 probe request for ${c.name}", 1, probeRequests.get())
            assertArrayEquals(payload, caseStore.entries.single().bytes())
        }
    }

    @Test
    fun verifiedProbeParallelHttp403410416AndRangeMismatchFallBackToLiveProbe() = runBlocking {
        val payload = fixtureMp4(1_200_000)
        val verifiedAt = 50_000_000_000L
        val originUrl = server.url("/origin.mp4").toString()
        val expiredUrl = server.url("/cdn/expired.mp4").toString()
        val freshUrl = server.url("/cdn/fresh.mp4").toString()

        val failureModes = listOf("http_403", "http_410", "http_416", "range_mismatch", "http_403_to_200_single")
        for (mode in failureModes) {
            val expiredHits = AtomicInteger(0)
            val liveProbeHits = AtomicInteger(0)
            val singleStreamCalls = AtomicInteger(0)
            val rangeCounter = AtomicInteger(0)
            val delegate = rangeDispatcher(payload, rangeCounter)

            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    if (path == "/cdn/expired.mp4") {
                        expiredHits.incrementAndGet()
                        return when (mode) {
                            "http_403", "http_403_to_200_single" -> MockResponse().setResponseCode(403)
                            "http_410" -> MockResponse().setResponseCode(410)
                            "http_416" -> MockResponse().setResponseCode(416)
                            else -> MockResponse()
                                .setResponseCode(206)
                                .addHeader("Content-Type", "video/mp4")
                                .addHeader("Content-Range", "bytes 0-100/${payload.size}")
                                .addHeader("Content-Length", "101")
                                .setBody(Buffer().write(payload, 0, 101))
                        }
                    }
                    if (path == "/origin.mp4") {
                        if (request.getHeader("Range") == "bytes=0-${MediaDownloader.MEDIA_PREFIX_BYTES - 1}") {
                            liveProbeHits.incrementAndGet()
                        }
                        return if (mode == "http_403_to_200_single") {
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "video/mp4")
                                .addHeader("Content-Length", payload.size.toString())
                                .setBody(Buffer().write(payload))
                        } else {
                            MockResponse()
                                .setResponseCode(302)
                                .addHeader("Location", freshUrl)
                        }
                    }
                    return delegate.dispatch(request)
                }
            }

            val singleClient = client.newBuilder()
                .addInterceptor { chain ->
                    singleStreamCalls.incrementAndGet()
                    chain.proceed(chain.request())
                }
                .build()
            val caseStore = FakeGalleryStore(tempDir)
            val video = videoFor(
                path = "/origin.mp4",
                verifiedProbe = VerifiedProbeMetadata(
                    originUrl = originUrl,
                    resolvedUrl = expiredUrl,
                    totalBytes = payload.size.toLong(),
                    supportsRange = true,
                    contentType = "video/mp4",
                    verifiedAtNanos = verifiedAt,
                ),
            )

            val state = newEngine(
                httpClient = client,
                singleStreamClient = singleClient,
                store = caseStore,
                nowNanos = { verifiedAt + TimeUnit.SECONDS.toNanos(5) },
            ).downloadToGallery(video) {}

            assertTrue("Expected Saved after fallback for $mode, got $state", state is DownloadState.Saved)
            assertTrue("Expected cached expired URL to be attempted first for $mode", expiredHits.get() >= 1)
            assertEquals("Expected live probe against origin URL after $mode", 1, liveProbeHits.get())
            assertTrue("Expected singleStreamClient to run live probe for $mode", singleStreamCalls.get() >= 1)
            val completedEntries = caseStore.entries.filter { it.completed.get() }
            assertEquals("Expected exactly one completed entry for $mode", 1, completedEntries.size)
            assertTrue(
                "Expected failed parallel target to be cleaned up for $mode",
                caseStore.entries.filterNot { it.completed.get() }.all { it.cleanedUp.get() },
            )
            assertArrayEquals(payload, completedEntries.single().bytes())
            assertTrue(tempFiles().isEmpty())
        }
    }

    @Test
    fun freshVerifiedProbeStillEnforcesStorageCapacityWithoutNetworkRequests() = runBlocking {
        val verifiedAt = 10_000_000_000L
        val originUrl = server.url("/origin.mp4").toString()
        val video = videoFor(
            path = "/origin.mp4",
            verifiedProbe = VerifiedProbeMetadata(
                originUrl = originUrl,
                resolvedUrl = server.url("/cdn/resolved.mp4").toString(),
                totalBytes = 1_200_000L,
                supportsRange = true,
                contentType = "video/mp4",
                verifiedAtNanos = verifiedAt,
            ),
        )

        val state = newEngine(
            availableBytesProvider = { 1024L },
            nowNanos = { verifiedAt + TimeUnit.SECONDS.toNanos(5) },
        ).downloadToGallery(video) {}

        assertTrue("Expected low-storage failure, got $state", state is DownloadState.Failed)
        assertEquals("Insufficient storage must reject before any network request", 0, server.requestCount)
        assertTrue(galleryStore.entries.isEmpty())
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

    private class FakeGalleryStore(
        private val tempDir: File,
        private val openRandomAccessOverride: ((String, String) -> MediaDownloader.RandomAccessTarget?)? = null,
        private val markCompleteOverride: ((MediaDownloader.GalleryTarget, String) -> Unit)? = null,
    ) : GalleryStore {
        private val galleryDir = File(tempDir, "fake_gallery").apply { mkdirs() }
        private val entrySeq = AtomicInteger(0)
        val entries = CopyOnWriteArrayList<FakeEntry>()
        val streamOpenCount = AtomicInteger(0)
        val randomAccessOpenCount = AtomicInteger(0)

        override fun open(displayName: String, mimeType: String): MediaDownloader.OutputTarget {
            streamOpenCount.incrementAndGet()
            val entry = FakeEntry(displayName, id = entrySeq.incrementAndGet())
            entries.add(entry)
            return MediaDownloader.OutputTarget(
                stream = entry.stream,
                uri = null,
                uriString = entry.uriString,
                cleanup = { entry.cleanedUp.set(true) },
            )
        }

        override fun openRandomAccess(displayName: String, mimeType: String): MediaDownloader.RandomAccessTarget? {
            randomAccessOpenCount.incrementAndGet()
            openRandomAccessOverride?.let { return it(displayName, mimeType) }
            val id = entrySeq.incrementAndGet()
            val backingFile = File(galleryDir, "${id}_$displayName")
            val raf = RandomAccessFile(backingFile, "rw")
            val entry = FakeEntry(displayName, id = id, backingFile = backingFile)
            entries.add(entry)
            val closeAction = {
                runCatching { raf.close() }
                Unit
            }
            return MediaDownloader.RandomAccessTarget(
                channel = raf.channel,
                uri = null,
                uriString = entry.uriString,
                legacyFile = backingFile,
                closeAction = closeAction,
                cleanup = {
                    closeAction()
                    runCatching { backingFile.delete() }
                    entry.cleanedUp.set(true)
                },
            )
        }

        override fun validateIsoBmff(
            target: MediaDownloader.GalleryTarget,
            expectedLength: Long,
        ): IsoBmffValidator.ValidationResult {
            target.legacyFile?.let { file ->
                return IsoBmffValidator.validate(file, expectedLength)
            }
            val output = File.createTempFile("ve_gallery_test_", ".mp4", galleryDir)
            return try {
                output.writeBytes(entryFor(target).bytes())
                IsoBmffValidator.validate(output, expectedLength)
            } finally {
                output.delete()
            }
        }

        override fun markComplete(target: MediaDownloader.GalleryTarget, mimeType: String) {
            markCompleteOverride?.let {
                it(target, mimeType)
                return
            }
            entryFor(target).completed.set(true)
        }

        private fun entryFor(target: MediaDownloader.GalleryTarget) =
            entries.single { it.uriString == target.uriString }

        class FakeEntry(
            displayName: String,
            id: Int,
            private val backingFile: File? = null,
        ) {
            val stream = ByteArrayOutputStream()
            val completed = AtomicBoolean(false)
            val cleanedUp = AtomicBoolean(false)
            val uriString = "content://fake.mediastore/video/${id}_$displayName"

            fun bytes(): ByteArray =
                backingFile?.let { if (it.exists()) it.readBytes() else byteArrayOf() }
                    ?: stream.toByteArray()
        }
    }
}
