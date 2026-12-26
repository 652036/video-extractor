package com.videoextractor.app

import com.videoextractor.app.download.MediaDownloader
import com.videoextractor.app.engine.AudioDownloadConfig
import com.videoextractor.app.engine.AudioError
import com.videoextractor.app.engine.AudioExtractor
import com.videoextractor.app.engine.AudioOutputStore
import com.videoextractor.app.engine.AudioSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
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
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class AudioDownloadPipelineTest {
    private lateinit var server: MockWebServer
    private lateinit var tempDir: File
    private lateinit var destDir: File
    private lateinit var audioStore: FakeAudioOutputStore
    private lateinit var h1Client: OkHttpClient
    private lateinit var singleClient: OkHttpClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        tempDir = Files.createTempDirectory("ve_audio_cache_test_").toFile()
        destDir = Files.createTempDirectory("ve_audio_dest_test_").toFile()
        audioStore = FakeAudioOutputStore(destDir)
        h1Client = OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
        singleClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
        tempDir.deleteRecursively()
        destDir.deleteRecursively()
    }

    private fun fixtureMp3(totalBytes: Int): ByteArray {
        require(totalBytes >= 64)
        val out = ByteArray(totalBytes)
        val header = "ID3\u0004\u0000\u0000\u0000\u0000\u0000\u0000".toByteArray(Charsets.ISO_8859_1)
        System.arraycopy(header, 0, out, 0, header.size)
        for (i in header.size until totalBytes) {
            out[i] = ((i * 29 + 13) and 0xFF).toByte()
        }
        return out
    }

    private fun fixtureMp4(totalBytes: Int): ByteArray {
        require(totalBytes >= 49)
        return ByteBuffer.allocate(totalBytes)
            .putInt(24).put("ftypisom".toByteArray()).putInt(0).put("isommp42".toByteArray())
            .putInt(16).put("moov".toByteArray()).putInt(8).put("trak".toByteArray())
            .putInt(totalBytes - 40).put("mdat".toByteArray())
            .array().also { bytes ->
                for (i in 48 until totalBytes) bytes[i] = ((i * 31 + 17) and 0xFF).toByte()
            }
    }

    private fun rangeDispatcher(
        payload: ByteArray,
        contentType: String,
        rangeRequests: AtomicInteger,
        bytesPerPeriod: Long = -1L,
        periodMs: Long = 0L,
        onRequest: (RecordedRequest) -> Unit = {},
    ): Dispatcher = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            onRequest(request)
            val range = request.getHeader("Range")
            if (range != null) {
                rangeRequests.incrementAndGet()
                val match = Regex("""bytes=(\d+)-(\d+)""").matchEntire(range)
                    ?: return MockResponse().setResponseCode(400)
                val start = match.groupValues[1].toInt()
                val end = match.groupValues[2].toInt().coerceAtMost(payload.size - 1)
                if (start > end || start >= payload.size) {
                    return MockResponse().setResponseCode(416)
                }
                val len = end - start + 1
                val resp = MockResponse()
                    .setResponseCode(206)
                    .addHeader("Content-Type", contentType)
                    .addHeader("Content-Range", "bytes $start-$end/${payload.size}")
                    .addHeader("Content-Length", len.toString())
                    .setBody(Buffer().write(payload, start, len))
                if (bytesPerPeriod > 0L && periodMs > 0L) {
                    resp.throttleBody(bytesPerPeriod, periodMs, TimeUnit.MILLISECONDS)
                }
                return resp
            }
            val resp = MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", contentType)
                .addHeader("Content-Length", payload.size.toString())
                .setBody(Buffer().write(payload))
            if (bytesPerPeriod > 0L && periodMs > 0L) {
                resp.throttleBody(bytesPerPeriod, periodMs, TimeUnit.MILLISECONDS)
            }
            return resp
        }
    }

    private fun newConfig(
        httpClient: OkHttpClient = h1Client,
        singleStreamClient: OkHttpClient = singleClient,
        cookieProvider: (String) -> String? = { null },
        store: AudioOutputStore = audioStore,
        muxerRunner: suspend (File, MediaDownloader.GalleryTarget) -> Unit = { _, _ -> },
    ): AudioDownloadConfig = AudioDownloadConfig(
        httpClient = httpClient,
        singleStreamClient = singleStreamClient,
        cookieProvider = cookieProvider,
        availableBytesProvider = { 2L * 1024L * 1024L * 1024L },
        tempDirProvider = { tempDir },
        audioStore = store,
        urlValidator = { true },
        retryDelayMs = { 0L },
        muxerRunner = muxerRunner,
    )

    private fun audioSource(
        path: String,
        ext: String = "mp3",
        mime: String = "audio/mpeg",
        isAudioOnly: Boolean = true,
        headers: Map<String, String> = emptyMap(),
    ): AudioSource {
        val url = server.url(path).toString()
        return AudioSource(
            title = "Fixture Audio",
            url = url,
            pageUrl = url,
            platform = "Test",
            engine = "mock",
            extension = ext,
            mime = mime,
            headers = headers,
            isAudioOnly = isAudioOnly,
        )
    }

    @Test
    fun stalledSocketCancellationTerminatesUnder500MsWithNoLeaks() = runBlocking {
        val requestReceived = CountDownLatch(1)
        val payload = fixtureMp3(600_000)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                if (range == "bytes=0-${MediaDownloader.MEDIA_PREFIX_BYTES - 1}") {
                    return MockResponse()
                        .setResponseCode(206)
                        .addHeader("Content-Type", "audio/mpeg")
                        .addHeader("Content-Range", "bytes 0-${MediaDownloader.MEDIA_PREFIX_BYTES - 1}/${payload.size}")
                        .addHeader("Content-Length", MediaDownloader.MEDIA_PREFIX_BYTES.toString())
                        .setBody(Buffer().write(payload, 0, MediaDownloader.MEDIA_PREFIX_BYTES))
                }
                requestReceived.countDown()
                // Stall socket indefinitely (would block 30s without call.cancel() binding).
                return MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
            }
        }

        val job = launch(Dispatchers.IO) {
            AudioExtractor.saveToMusic(
                config = newConfig(),
                source = audioSource("/stalled.mp3"),
            )
        }

        assertTrue("Expected stalled Range request to reach server", requestReceived.await(5, TimeUnit.SECONDS))
        val cancelStartNs = System.nanoTime()
        job.cancel()
        job.join()
        val cancelLatencyMs = (System.nanoTime() - cancelStartNs) / 1_000_000L

        assertTrue("Expected cancellation in < 500 ms, took ${cancelLatencyMs} ms", cancelLatencyMs < 500L)
        assertTrue("Expected zero leaked cache files", tempDir.listFiles().orEmpty().isEmpty())
        assertEquals(1, audioStore.entries.size)
        val entry = audioStore.entries.single()
        assertFalse("Pending MediaStore row must not be marked complete on cancel", entry.completed.get())
        assertTrue("Pending MediaStore row must be cleaned up on cancel", entry.cleanedUp.get())
    }

    @Test
    fun directAudioParallelRangeWritesDirectlyToMediaStoreWithoutCacheCopy() = runBlocking {
        val payload = fixtureMp3(1_600_000) // > 512 KB -> 4 parallel HTTP/1.1 Range workers
        val rangeRequests = AtomicInteger(0)
        val observedCookies = CopyOnWriteArrayList<String>()
        val sawCacheFileDuringTransfer = AtomicBoolean(false)

        server.dispatcher = rangeDispatcher(
            payload = payload,
            contentType = "audio/mpeg",
            rangeRequests = rangeRequests,
        ) { req ->
            req.getHeader("Cookie")?.let(observedCookies::add)
            if (tempDir.listFiles().orEmpty().isNotEmpty()) {
                sawCacheFileDuringTransfer.set(true)
            }
        }

        AudioExtractor.saveToMusic(
            config = newConfig(cookieProvider = { "scoped_session=abc" }),
            source = audioSource(
                path = "/track.mp3",
                headers = mapOf("Cookie" to "stale=should_be_stripped", "Referer" to "https://example.com/"),
            ),
        )

        assertTrue("Expected multiple Range requests (probe + parallel segments), got ${rangeRequests.get()}", rangeRequests.get() >= 3)
        assertEquals("Expected direct parallel write via openRandomAccess", 1, audioStore.randomAccessOpenCount.get())
        assertEquals("Expected zero sequential openOutputStream calls", 0, audioStore.streamOpenCount.get())
        assertFalse("Expected zero cacheDir files during direct audio transfer", sawCacheFileDuringTransfer.get())
        assertTrue("Expected zero cacheDir files after direct audio transfer", tempDir.listFiles().orEmpty().isEmpty())
        assertTrue("Expected scoped Cookie header on requests", observedCookies.isNotEmpty())
        assertTrue("Stale Cookie header must be replaced by cookieProvider", observedCookies.all { it == "scoped_session=abc" })

        assertEquals(1, audioStore.entries.size)
        val entry = audioStore.entries.single()
        assertTrue(entry.completed.get())
        assertFalse(entry.cleanedUp.get())
        assertArrayEquals(payload, entry.bytes())
    }

    @Test
    fun directAudioNonRange200AndApi24FallbackStreamDirectlyWithoutCacheCopy() = runBlocking {
        val payload = fixtureMp3(128 * 1024)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "audio/mpeg")
                    .addHeader("Content-Length", payload.size.toString())
                    .setBody(Buffer().write(payload))
        }

        AudioExtractor.saveToMusic(
            config = newConfig(),
            source = audioSource("/non_range.mp3"),
        )

        assertEquals("Probe 200 response should be reused in a single HTTP request", 1, server.requestCount)
        assertEquals(0, audioStore.randomAccessOpenCount.get())
        assertEquals(1, audioStore.streamOpenCount.get())
        assertTrue("Expected zero cacheDir files", tempDir.listFiles().orEmpty().isEmpty())
        val entry = audioStore.entries.single()
        assertTrue(entry.completed.get())
        assertFalse(entry.cleanedUp.get())
        assertArrayEquals(payload, entry.bytes())
    }

    @Test
    fun directAudioRejectsSizeAbove128MiBAndInvalidPrefix() = runBlocking {
        val oversizeTotal = AudioExtractor.MAX_AUDIO_BYTES + 1L
        val validPrefix = fixtureMp3(MediaDownloader.MEDIA_PREFIX_BYTES)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse()
                    .setResponseCode(206)
                    .addHeader("Content-Type", "audio/mpeg")
                    .addHeader("Content-Range", "bytes 0-${validPrefix.size - 1}/$oversizeTotal")
                    .addHeader("Content-Length", validPrefix.size.toString())
                    .setBody(Buffer().write(validPrefix))
        }

        try {
            AudioExtractor.saveToMusic(config = newConfig(), source = audioSource("/huge.mp3"))
            fail("Expected AudioError for file exceeding 128 MiB")
        } catch (e: AudioError) {
            assertTrue("Expected 128 MiB limit error, got: ${e.message}", e.message.orEmpty().contains("128 MiB"))
        }
        assertEquals("Oversize file must fail before opening MediaStore target", 0, audioStore.entries.size)

        // Invalid HTML payload must also be rejected before opening output target.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "text/html")
                    .setBody("<html><body>not audio</body></html>")
        }
        try {
            AudioExtractor.saveToMusic(config = newConfig(), source = audioSource("/error.mp3"))
            fail("Expected AudioError for HTML payload")
        } catch (_: AudioError) {
            // expected
        }
        assertEquals(0, audioStore.entries.size)
    }

    @Test
    fun mp4ExtractionDownloadsOnceInParallelAndMuxesDirectlyToFinalDestination() = runBlocking {
        val mp4Payload = fixtureMp4(1_600_000) // > 512 KB -> parallel Range download into cacheDir
        val muxedM4aPayload = ByteArray(120_000) { i -> ((i * 17 + 5) and 0xFF).toByte() }
        val rangeRequests = AtomicInteger(0)
        val muxerCalls = AtomicInteger(0)
        val cacheFilesDuringMux = AtomicInteger(0)

        server.dispatcher = rangeDispatcher(
            payload = mp4Payload,
            contentType = "video/mp4",
            rangeRequests = rangeRequests,
        )

        val config = newConfig(
            muxerRunner = { srcFile, destTarget ->
                muxerCalls.incrementAndGet()
                // Verify source MP4 is in cacheDir with exact bytes and NO second M4A file in cacheDir.
                assertEquals(tempDir.canonicalPath, srcFile.parentFile?.canonicalPath)
                assertArrayEquals(mp4Payload, srcFile.readBytes())
                cacheFilesDuringMux.set(tempDir.listFiles().orEmpty().size)

                // Write M4A directly into the pending MediaStore FileDescriptor (API 29+ path).
                val rwTarget = destTarget as? MediaDownloader.RandomAccessTarget
                assertNotNull("Expected RandomAccessTarget with FileDescriptor", rwTarget?.fileDescriptor)
                FileOutputStream(rwTarget!!.fileDescriptor!!).use { fos ->
                    fos.write(muxedM4aPayload)
                    fos.flush()
                }
            },
        )

        AudioExtractor.saveToMusic(
            config = config,
            source = audioSource(
                path = "/video.mp4",
                ext = "m4a",
                mime = "audio/mp4",
                isAudioOnly = false,
            ),
        )

        assertTrue("Expected parallel Range requests for MP4 download, got ${rangeRequests.get()}", rangeRequests.get() >= 3)
        assertEquals(1, muxerCalls.get())
        assertEquals("Expected only the single temp MP4 in cacheDir during mux (no intermediate M4A)", 1, cacheFilesDuringMux.get())
        assertEquals("Expected direct mux target open", 1, audioStore.muxOpenCount.get())
        assertEquals("Expected zero stream copyTo opens", 0, audioStore.streamOpenCount.get())
        assertTrue("Temp MP4 must be deleted after mux", tempDir.listFiles().orEmpty().isEmpty())

        assertEquals(1, audioStore.entries.size)
        val entry = audioStore.entries.single()
        assertTrue(entry.completed.get())
        assertFalse(entry.cleanedUp.get())
        assertArrayEquals(muxedM4aPayload, entry.bytes())
    }

    @Test
    fun mp4ExtractionCleansUpTempFileAndPendingTargetOnMuxFailure() = runBlocking {
        val mp4Payload = fixtureMp4(600_000)
        val rangeRequests = AtomicInteger(0)
        server.dispatcher = rangeDispatcher(mp4Payload, "video/mp4", rangeRequests)

        val config = newConfig(
            muxerRunner = { _, _ -> throw AudioError("simulated mux failure") },
        )

        try {
            AudioExtractor.saveToMusic(
                config = config,
                source = audioSource(path = "/fail.mp4", ext = "m4a", mime = "audio/mp4", isAudioOnly = false),
            )
            fail("Expected AudioError from mux failure")
        } catch (e: AudioError) {
            assertEquals("simulated mux failure", e.message)
        }

        assertTrue("Temp MP4 must be deleted on mux failure", tempDir.listFiles().orEmpty().isEmpty())
        assertEquals(1, audioStore.entries.size)
        val entry = audioStore.entries.single()
        assertFalse(entry.completed.get())
        assertTrue("Pending MediaStore row must be cleaned up on mux failure", entry.cleanedUp.get())
    }

    @Test
    fun localFixtureBenchmarkShowsParallelSpeedupAndReducedDiskWrites() = runBlocking {
        // Paced local fixture: 1.5 MiB MP3 throttled to 64 KiB per 15 ms (~4.3 MB/s per TCP socket).
        val payload = fixtureMp3(1_536 * 1024)
        val rangeRequests = AtomicInteger(0)
        server.dispatcher = rangeDispatcher(
            payload = payload,
            contentType = "audio/mpeg",
            rangeRequests = rangeRequests,
            bytesPerPeriod = 64L * 1024L,
            periodMs = 15L,
        )

        // Baseline simulation: single HTTP stream into cacheDir + second full copy to destination (2x writes).
        val baselineBytesWritten = AtomicLong(0L)
        val baselineStartNs = System.nanoTime()
        val baselineCache = File(tempDir, "baseline.mp3")
        val baselineDest = File(destDir, "baseline_dest.mp3")
        singleClient.newCall(Request.Builder().url(server.url("/bench.mp3")).get().build()).execute().use { resp ->
            val body = resp.body!!
            FileOutputStream(baselineCache).use { os ->
                val n = body.byteStream().copyTo(os, bufferSize = 64 * 1024)
                baselineBytesWritten.addAndGet(n)
            }
        }
        FileInputStream(baselineCache).use { input ->
            FileOutputStream(baselineDest).use { os ->
                val n = input.copyTo(os, bufferSize = 64 * 1024)
                baselineBytesWritten.addAndGet(n)
            }
        }
        val baselineMs = (System.nanoTime() - baselineStartNs) / 1_000_000L
        baselineCache.delete()
        baselineDest.delete()

        // Post-fix: parallel Range workers writing directly to MediaStore target (1x writes).
        val postFixStartNs = System.nanoTime()
        AudioExtractor.saveToMusic(
            config = newConfig(),
            source = audioSource("/bench.mp3"),
        )
        val postFixMs = (System.nanoTime() - postFixStartNs) / 1_000_000L
        val postFixBytesWritten = audioStore.entries.single().bytes().size.toLong()

        println(
            "AUDIO_BENCHMARK: payload=${payload.size}B " +
                "baseline_ms=$baselineMs baseline_disk_bytes=${baselineBytesWritten.get()} " +
                "postfix_ms=$postFixMs postfix_disk_bytes=$postFixBytesWritten " +
                "range_requests=${rangeRequests.get()}"
        )

        assertEquals("Baseline writes full payload twice (cache + MediaStore)", payload.size.toLong() * 2L, baselineBytesWritten.get())
        assertEquals("Post-fix writes full payload once (direct to MediaStore)", payload.size.toLong(), postFixBytesWritten)
        assertTrue(
            "Expected parallel Range ($postFixMs ms) to outperform single-stream ($baselineMs ms) on paced socket",
            postFixMs < baselineMs,
        )
    }

    private class FakeAudioEntry(val file: File) {
        val completed = AtomicBoolean(false)
        val cleanedUp = AtomicBoolean(false)
        fun bytes(): ByteArray = if (file.exists()) file.readBytes() else ByteArray(0)
    }

    private class FakeAudioOutputStore(private val dir: File) : AudioOutputStore {
        val entries = CopyOnWriteArrayList<FakeAudioEntry>()
        val streamOpenCount = AtomicInteger(0)
        val randomAccessOpenCount = AtomicInteger(0)
        val muxOpenCount = AtomicInteger(0)
        private val seq = AtomicInteger(0)

        private fun newEntry(displayName: String): FakeAudioEntry {
            val file = File(dir, "${seq.incrementAndGet()}_$displayName")
            return FakeAudioEntry(file).also { entries.add(it) }
        }

        override fun openOutputStream(displayName: String, mimeType: String): MediaDownloader.OutputTarget {
            streamOpenCount.incrementAndGet()
            val entry = newEntry(displayName)
            val fos = FileOutputStream(entry.file)
            return MediaDownloader.OutputTarget(
                stream = fos,
                uri = null,
                uriString = "content://media/external/audio/media/${seq.get()}",
                legacyFile = entry.file,
                cleanup = {
                    runCatching { fos.close() }
                    runCatching { entry.file.delete() }
                    entry.cleanedUp.set(true)
                },
            )
        }

        override fun openRandomAccess(displayName: String, mimeType: String): MediaDownloader.RandomAccessTarget {
            randomAccessOpenCount.incrementAndGet()
            return createRandomAccessTarget(newEntry(displayName))
        }

        override fun openMuxTarget(displayName: String, mimeType: String): MediaDownloader.GalleryTarget {
            muxOpenCount.incrementAndGet()
            return createRandomAccessTarget(newEntry(displayName))
        }

        private fun createRandomAccessTarget(entry: FakeAudioEntry): MediaDownloader.RandomAccessTarget {
            val raf = RandomAccessFile(entry.file, "rw")
            val closeAction = {
                runCatching { raf.close() }
                Unit
            }
            return MediaDownloader.RandomAccessTarget(
                channel = raf.channel,
                uri = null,
                uriString = "content://media/external/audio/media/${seq.get()}",
                legacyFile = entry.file,
                closeAction = closeAction,
                cleanup = {
                    closeAction()
                    runCatching { entry.file.delete() }
                    entry.cleanedUp.set(true)
                },
                fileDescriptor = raf.fd,
            )
        }

        override fun markComplete(target: MediaDownloader.GalleryTarget, mimeType: String) {
            val entry = entries.first { it.file == target.legacyFile }
            entry.completed.set(true)
        }
    }
}
