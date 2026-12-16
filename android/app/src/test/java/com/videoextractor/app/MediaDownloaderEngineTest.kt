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
                return if (request.getHeader("Range") != null) {
                    // Probe succeeds as 200 (no Range) so downloader uses single-stream
                    MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "video/mp4")
                        .addHeader("Content-Length", payload.size.toString())
                        .setBody(Buffer().write(payload))
                } else {
                    // Actual single-stream download declares full length but disconnects early
                    MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "video/mp4")
                        .setBody(Buffer().write(truncated))
                        .setHeader("Content-Length", payload.size.toString())
                        .setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AT_END)
                }
            }
        }

        val state = newEngine().downloadToGallery(videoFor()) {}
        assertTrue("Expected Failed for truncated stream, got $state", state is DownloadState.Failed)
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
                    MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "video/mp4")
                        .addHeader("Content-Length", payload.size.toString())
                        .setBody(Buffer().write(payload))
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
                return if (request.getHeader("Range") != null) {
                    MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "video/mp4")
                        .setBody(Buffer().write(payload, 0, MediaDownloader.MEDIA_PREFIX_BYTES))
                        .setHeader("Content-Length", payload.size.toString())
                } else {
                    streamStarted.countDown()
                    MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "video/mp4")
                        .addHeader("Content-Length", payload.size.toString())
                        .setBody(Buffer().write(payload))
                        .throttleBody(4096, 100, TimeUnit.MILLISECONDS)
                }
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

        // Insufficient storage rejects before writing to gallery
        val lowSpaceState = newEngine(
            cookieProvider = { "scoped_cookie=ok" },
            availableBytesProvider = { 1024L },
        ).downloadToGallery(
            videoFor(headers = mapOf("Cookie" to "unscoped=must_ignore")),
        ) {}
        assertTrue("Expected low-storage failure, got $lowSpaceState", lowSpaceState is DownloadState.Failed)
        assertTrue(galleryStore.entries.isEmpty())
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

    private class FakeGalleryStore(
        private val tempDir: File,
        private val openRandomAccessOverride: ((String, String) -> MediaDownloader.RandomAccessTarget?)? = null,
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
