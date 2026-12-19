package com.videoextractor.app.download

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.videoextractor.app.core.IsoBmffValidator
import com.videoextractor.app.model.DownloadState
import com.videoextractor.app.model.ExtractedVideo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class MediaDownloaderMediaStoreTest {
    private lateinit var context: Context
    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient
    private val createdUris = mutableListOf<Uri>()
    private val registeredActivePendingUris = mutableListOf<String>()

    @Before
    fun setUp() {
        assumeTrue("MediaStore IS_PENDING tests require Android API 29+", Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        context = InstrumentationRegistry.getInstrumentation().targetContext
        MediaDownloader.cleanupStaleTempFiles(context, minAgeMs = 0L)
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        client = OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    @After
    fun tearDown() {
        if (::server.isInitialized) {
            runCatching { server.shutdown() }
        }
        for (uriString in registeredActivePendingUris) {
            MediaDownloader.unregisterActivePendingUri(uriString)
        }
        registeredActivePendingUris.clear()
        if (::context.isInitialized) {
            for (uri in createdUris) {
                runCatching { context.contentResolver.delete(uri, null, null) }
            }
            createdUris.clear()
            MediaDownloader.cleanupStaleTempFiles(context, minAgeMs = 0L)
        }
    }

    private fun newEngine(
        galleryStore: GalleryStore = AndroidMediaStoreGalleryStore(context),
    ): MediaDownloaderEngine = MediaDownloaderEngine(
        httpClient = client,
        cookieProvider = { null },
        availableBytesProvider = MediaDownloader::availableBytesAt,
        tempDirProvider = { context.cacheDir },
        galleryStore = galleryStore,
        retryDelayMs = { 0L },
    )

    private fun uniquePrefix(tag: String): String =
        "VE_${tag}_${UUID.randomUUID().toString().take(8)}"

    private fun videoFor(
        titlePrefix: String,
        path: String = "/video.mp4",
        ext: String = "mp4",
        downloadRestriction: String? = null,
    ): ExtractedVideo {
        val url = "http://127.0.0.1:${server.port}$path"
        return ExtractedVideo(
            title = titlePrefix,
            directUrl = url,
            pageUrl = url,
            platform = "AndroidTest",
            engine = "mock",
            ext = ext,
            downloadRestriction = downloadRestriction,
        )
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

    private fun corruptMp4MissingMoov(totalBytes: Int): ByteArray {
        require(totalBytes >= 40)
        return ByteBuffer.allocate(totalBytes)
            .putInt(24).put("ftypisom".toByteArray()).putInt(0).put("isommp42".toByteArray())
            .putInt(totalBytes - 24).put("mdat".toByteArray())
            .array().also { bytes ->
                for (i in 32 until totalBytes) bytes[i] = ((i * 19 + 7) and 0xFF).toByte()
            }
    }

    private fun rangeDispatcher(payload: ByteArray): Dispatcher = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val range = request.getHeader("Range")
            if (range != null) {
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

    private fun leakedTempFiles(): List<File> =
        context.cacheDir.listFiles()?.filter { it.isFile && it.name.startsWith(MediaDownloader.TMP_PREFIX) }.orEmpty()

    private fun primaryVideoCollection(): Uri =
        MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    private fun queryRowsForPrefix(titlePrefix: String, pendingFilter: Int?): Int {
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.IS_PENDING,
        )
        val selection = if (pendingFilter == null) {
            "${MediaStore.Video.Media.DISPLAY_NAME} LIKE ?"
        } else {
            "${MediaStore.Video.Media.DISPLAY_NAME} LIKE ? AND ${MediaStore.Video.Media.IS_PENDING} = $pendingFilter"
        }
        val selectionArgs = arrayOf("${titlePrefix}%")
        val collection = primaryVideoCollection()

        val cursor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val queryArgs = Bundle().apply {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, selectionArgs)
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            }
            context.contentResolver.query(collection, projection, queryArgs, null)
        } else {
            @Suppress("DEPRECATION")
            val pendingUri = MediaStore.setIncludePending(collection)
            context.contentResolver.query(pendingUri, projection, selection, selectionArgs, null)
        }
        return cursor?.use { it.count } ?: 0
    }

    private fun countPendingRowsForPrefix(titlePrefix: String): Int =
        queryRowsForPrefix(titlePrefix, pendingFilter = 1)

    private fun countPublishedRowsForPrefix(titlePrefix: String): Int =
        queryRowsForPrefix(titlePrefix, pendingFilter = 0)

    private fun countAllRowsForPrefix(titlePrefix: String): Int =
        queryRowsForPrefix(titlePrefix, pendingFilter = null)

    private fun queryPendingFlag(uri: Uri): Int? {
        val projection = arrayOf(MediaStore.Video.Media.IS_PENDING)
        val cursor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val queryArgs = Bundle().apply {
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            }
            context.contentResolver.query(uri, projection, queryArgs, null)
        } else {
            @Suppress("DEPRECATION")
            context.contentResolver.query(MediaStore.setIncludePending(uri), projection, null, null, null)
        }
        return cursor?.use { c ->
            if (c.moveToFirst()) c.getInt(c.getColumnIndexOrThrow(MediaStore.Video.Media.IS_PENDING)) else null
        }
    }

    private fun seedMediaStoreVideoRow(
        displayName: String,
        isPending: Boolean,
        payload: ByteArray = fixtureMp4(64),
    ): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/VideoExtractor")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(primaryVideoCollection(), values)
            ?: error("Failed to insert MediaStore seed row $displayName")
        createdUris.add(uri)
        resolver.openOutputStream(uri)?.use { it.write(payload) }
            ?: error("Failed to open output stream for MediaStore seed row $uri")
        if (!isPending) {
            val publishValues = ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
            }
            assertEquals("Expected to publish seeded row $uri", 1, resolver.update(uri, publishValues, null, null))
        }
        return uri
    }

    @Test
    fun completeParallelMp4PublishesToMediaStoreWithIsPendingZero() = runBlocking {
        val payload = fixtureMp4(700_000)
        server.dispatcher = rangeDispatcher(payload)

        val uniquePrefix = uniquePrefix("ParallelComplete")
        val video = videoFor(uniquePrefix, path = "/complete.mp4")

        val state = newEngine().downloadToGallery(video) {}
        assertTrue("Expected Saved, got $state", state is DownloadState.Saved)
        val saved = state as DownloadState.Saved
        val uri = Uri.parse(saved.uriString)
        createdUris.add(uri)

        val projection = arrayOf(
            MediaStore.Video.Media.IS_PENDING,
            MediaStore.Video.Media.RELATIVE_PATH,
        )
        context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
            assertTrue("Expected MediaStore row for $uri", cursor.moveToFirst())
            val isPending = cursor.getInt(cursor.getColumnIndexOrThrow(MediaStore.Video.Media.IS_PENDING))
            val relPath = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Video.Media.RELATIVE_PATH))
            assertEquals("Expected IS_PENDING = 0 after completion", 0, isPending)
            assertTrue("Expected Movies/VideoExtractor relative path, got $relPath", relPath.contains("VideoExtractor"))
        } ?: fail("MediaStore query returned null for $uri")

        val storedBytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: error("Failed to read published MediaStore entry $uri")
        assertArrayEquals(payload, storedBytes)
        assertEquals("Expected zero IS_PENDING = 1 rows after publish", 0, countPendingRowsForPrefix(uniquePrefix))
        assertTrue("Expected zero ve_dl_* temp files, found ${leakedTempFiles()}", leakedTempFiles().isEmpty())
    }

    @Test
    fun midDownloadCancelLeavesZeroTempFilesAndZeroPendingMediaStoreRows() = runBlocking {
        val payload = fixtureMp4(256 * 1024)
        val firstWriteStarted = CountDownLatch(1)
        val cancelDispatched = CountDownLatch(1)
        val firstWriteIntercepted = AtomicBoolean(false)
        val openedTargetRef = AtomicReference<MediaDownloader.OutputTarget?>(null)
        val store = ObservingGalleryStore(
            context = context,
            onOpen = { target -> openedTargetRef.set(target) },
            onWrite = {
                if (firstWriteIntercepted.compareAndSet(false, true)) {
                    firstWriteStarted.countDown()
                    cancelDispatched.await(5, TimeUnit.SECONDS)
                }
            },
        )
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "video/mp4")
                    .addHeader("Content-Length", payload.size.toString())
                    .setBody(Buffer().write(payload))
            }
        }

        val uniquePrefix = uniquePrefix("SingleCancel")
        val video = videoFor(uniquePrefix, path = "/cancel.mp4")

        val job = async(Dispatchers.IO) {
            newEngine(galleryStore = store).downloadToGallery(video) {}
        }
        val openedTarget: MediaDownloader.OutputTarget?
        try {
            assertTrue("Timed out waiting for first MediaStore write", firstWriteStarted.await(5, TimeUnit.SECONDS))
            openedTarget = openedTargetRef.get()
            assertNotNull("Expected ObservingGalleryStore.open() to create a pending target", openedTarget)
            assertEquals(
                "Expected pending MediaStore row to exist before cancelling",
                1,
                countPendingRowsForPrefix(uniquePrefix),
            )
            job.cancel()
        } finally {
            cancelDispatched.countDown()
        }

        try {
            job.await()
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // Expected
        }

        assertEquals("Expected markComplete not to be called on cancel", 0, store.markCompleteCount.get())
        assertFalse(
            "Expected active pending URI to be unregistered after cancel",
            MediaDownloader.isActivePendingUri(openedTarget!!.uriString),
        )
        assertTrue("Expected zero ve_dl_* temp files after cancel, found ${leakedTempFiles()}", leakedTempFiles().isEmpty())
        assertEquals(
            "Expected zero IS_PENDING = 1 MediaStore rows after cancel",
            0,
            countPendingRowsForPrefix(uniquePrefix),
        )
        assertEquals(
            "Expected zero published MediaStore rows after cancel",
            0,
            countPublishedRowsForPrefix(uniquePrefix),
        )
    }

    @Test
    fun singleStreamCompleteMp4ValidatesPendingPfdAndPublishes() = runBlocking {
        val payload = fixtureMp4(128 * 1024)
        val store = ObservingGalleryStore(context)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                // Ignore Range and return HTTP 200 to force threads = 1 single-stream path.
                return MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "video/mp4")
                    .addHeader("Content-Length", payload.size.toString())
                    .setBody(Buffer().write(payload))
            }
        }

        val uniquePrefix = uniquePrefix("SingleComplete")
        val video = videoFor(uniquePrefix, path = "/single.mp4")

        val state = newEngine(galleryStore = store).downloadToGallery(video) {}
        assertTrue("Expected Saved, got $state", state is DownloadState.Saved)
        val saved = state as DownloadState.Saved
        val uri = Uri.parse(saved.uriString)
        createdUris.add(uri)

        assertEquals("Expected exactly one MediaStore open", 1, store.openCount.get())
        assertEquals("Expected validateWrittenIsoBmff to run once via pending PFD", 1, store.validateCount.get())
        assertEquals(IsoBmffValidator.ValidationResult.Valid, store.lastValidationResult.get())
        assertEquals("Expected markComplete to run once", 1, store.markCompleteCount.get())

        val projection = arrayOf(
            MediaStore.Video.Media.IS_PENDING,
            MediaStore.Video.Media.RELATIVE_PATH,
        )
        context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
            assertTrue("Expected MediaStore row for $uri", cursor.moveToFirst())
            val isPending = cursor.getInt(cursor.getColumnIndexOrThrow(MediaStore.Video.Media.IS_PENDING))
            val relPath = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Video.Media.RELATIVE_PATH))
            assertEquals("Expected IS_PENDING = 0 after completion", 0, isPending)
            assertTrue("Expected Movies/VideoExtractor relative path, got $relPath", relPath.contains("VideoExtractor"))
        } ?: fail("MediaStore query returned null for $uri")

        val storedBytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: error("Failed to read published MediaStore entry $uri")
        assertArrayEquals(payload, storedBytes)
        assertEquals("Expected zero IS_PENDING = 1 rows after publish", 0, countPendingRowsForPrefix(uniquePrefix))
        assertTrue("Expected zero ve_dl_* temp files, found ${leakedTempFiles()}", leakedTempFiles().isEmpty())
    }

    @Test
    fun singleStreamCorruptMp4FailsValidationAndDeletesPendingRow() = runBlocking {
        val corruptPayload = corruptMp4MissingMoov(64 * 1024)
        val store = ObservingGalleryStore(context)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "video/mp4")
                    .addHeader("Content-Length", corruptPayload.size.toString())
                    .setBody(Buffer().write(corruptPayload))
            }
        }

        val uniquePrefix = uniquePrefix("CorruptMp4")
        val video = videoFor(uniquePrefix, path = "/corrupt.mp4")

        val state = newEngine(galleryStore = store).downloadToGallery(video) {}
        assertTrue("Expected Failed for corrupt MP4, got $state", state is DownloadState.Failed)
        assertEquals("Expected MediaStore row to be opened before validation", 1, store.openCount.get())
        assertEquals("Expected validateWrittenIsoBmff to run once", 1, store.validateCount.get())
        assertTrue(
            "Expected ISO-BMFF validation to return Invalid, got ${store.lastValidationResult.get()}",
            store.lastValidationResult.get() is IsoBmffValidator.ValidationResult.Invalid,
        )
        assertEquals("Expected markComplete not to be called for corrupt MP4", 0, store.markCompleteCount.get())
        assertEquals("Expected zero pending MediaStore rows after rejection", 0, countPendingRowsForPrefix(uniquePrefix))
        assertEquals("Expected zero published MediaStore rows after rejection", 0, countPublishedRowsForPrefix(uniquePrefix))
        assertTrue("Expected zero ve_dl_* temp files, found ${leakedTempFiles()}", leakedTempFiles().isEmpty())
    }

    @Test
    fun fakeMp4PrefixesAreRejectedWithoutOpeningMediaStore() = runBlocking {
        val fakePayloads = listOf(
            "<html><body>Login required</body></html>".toByteArray(),
            """{"error":"expired"}""".toByteArray(),
            "#EXTM3U\n#EXTINF:2.0,\nseg0.ts\n".toByteArray(),
            fixtureMp4(1024).also { "moof".toByteArray(Charsets.US_ASCII).copyInto(it, 4) },
        )
        val store = ObservingGalleryStore(context)
        val uniquePrefix = uniquePrefix("FakePrefix")

        for ((idx, fake) in fakePayloads.withIndex()) {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "video/mp4")
                        .addHeader("Content-Length", fake.size.toString())
                        .setBody(Buffer().write(fake))
            }

            val state = newEngine(galleryStore = store).downloadToGallery(
                videoFor("${uniquePrefix}_$idx", path = "/fake_$idx.mp4"),
            ) {}
            assertTrue("Expected fake payload #$idx to fail, got $state", state is DownloadState.Failed)
        }

        assertEquals("Fake prefixes must never open MediaStore rows", 0, store.openCount.get())
        assertEquals("Fake prefixes must never open random-access MediaStore rows", 0, store.openRandomAccessCount.get())
        assertEquals("Fake prefixes must never publish MediaStore rows", 0, store.markCompleteCount.get())
        assertEquals("Expected zero MediaStore rows for fake prefixes", 0, countAllRowsForPrefix(uniquePrefix))
        assertTrue("Expected zero ve_dl_* temp files, found ${leakedTempFiles()}", leakedTempFiles().isEmpty())
    }

    @Test
    fun previewOnlyItemsAreRejectedWithoutNetworkOrMediaStore() = runBlocking {
        val store = ObservingGalleryStore(context)
        val uniquePrefix = uniquePrefix("PreviewOnly")
        val previewOnlyItems = listOf(
            videoFor("${uniquePrefix}_hls", path = "/stream/master.m3u8", ext = "m3u8"),
            videoFor("${uniquePrefix}_dash", path = "/stream/manifest.mpd", ext = "mpd"),
            videoFor("${uniquePrefix}_restricted", path = "/video.mp4", ext = "mp4", downloadRestriction = "Video-only preview"),
        )

        for (item in previewOnlyItems) {
            val state = newEngine(galleryStore = store).downloadToGallery(item) {}
            assertTrue("Expected preview-only item to fail: $item, got $state", state is DownloadState.Failed)
        }

        assertEquals("Preview-only items must not make HTTP requests", 0, server.requestCount)
        assertEquals("Preview-only items must not open MediaStore rows", 0, store.openCount.get())
        assertEquals("Preview-only items must not open random-access MediaStore rows", 0, store.openRandomAccessCount.get())
        assertEquals("Expected zero MediaStore rows for preview-only items", 0, countAllRowsForPrefix(uniquePrefix))
        assertTrue("Expected zero ve_dl_* temp files, found ${leakedTempFiles()}", leakedTempFiles().isEmpty())
    }

    @Test
    fun truncatedSingleStreamIsRejectedAndDeletesPendingRow() = runBlocking {
        val payload = fixtureMp4(64 * 1024)
        val truncated = payload.copyOf(payload.size / 2)
        val store = ObservingGalleryStore(context)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "video/mp4")
                    .setBody(Buffer().write(truncated))
                    .setHeader("Content-Length", payload.size.toString())
                    .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
            }
        }

        val uniquePrefix = uniquePrefix("Truncated")
        val state = newEngine(galleryStore = store).downloadToGallery(
            videoFor(uniquePrefix, path = "/truncated.mp4"),
        ) {}

        assertTrue("Expected Failed for truncated stream, got $state", state is DownloadState.Failed)
        assertEquals("Truncated stream must not be marked complete", 0, store.markCompleteCount.get())
        assertEquals("Expected zero pending MediaStore rows after truncation", 0, countPendingRowsForPrefix(uniquePrefix))
        assertEquals("Expected zero published MediaStore rows after truncation", 0, countPublishedRowsForPrefix(uniquePrefix))
        assertTrue("Expected zero ve_dl_* temp files, found ${leakedTempFiles()}", leakedTempFiles().isEmpty())
    }

    @Test
    fun badContentRangeIsRejectedWithoutOpeningOrPublishingMediaStoreRows() = runBlocking {
        val singlePayload = fixtureMp4(128 * 1024)
        val store = ObservingGalleryStore(context)
        val singlePrefix = uniquePrefix("BadRangeSingle")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (request.getHeader("Range") != null) {
                    MockResponse()
                        .setResponseCode(206)
                        .addHeader("Content-Type", "video/mp4")
                        .addHeader("Content-Range", "bytes 0-${MediaDownloader.MEDIA_PREFIX_BYTES - 1}/${singlePayload.size}")
                        .addHeader("Content-Length", MediaDownloader.MEDIA_PREFIX_BYTES.toString())
                        .setBody(Buffer().write(singlePayload, 0, MediaDownloader.MEDIA_PREFIX_BYTES))
                } else {
                    MockResponse()
                        .setResponseCode(206)
                        .addHeader("Content-Type", "video/mp4")
                        .addHeader("Content-Range", "bytes 0-1023/${singlePayload.size}")
                        .addHeader("Content-Length", "1024")
                        .setBody(Buffer().write(singlePayload, 0, 1024))
                }
            }
        }

        val singleState = newEngine(galleryStore = store).downloadToGallery(
            videoFor(singlePrefix, path = "/bad_range_single.mp4"),
        ) {}
        assertTrue("Expected Failed for partial 206 single response, got $singleState", singleState is DownloadState.Failed)
        assertEquals("Single-stream bad Content-Range must not open sequential MediaStore rows", 0, store.openCount.get())
        assertEquals("Single-stream bad Content-Range must not open random-access MediaStore rows", 0, store.openRandomAccessCount.get())

        val parallelPayload = fixtureMp4(700_000)
        val parallelPrefix = uniquePrefix("BadRangeParallel")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                if (range == "bytes=0-${MediaDownloader.MEDIA_PREFIX_BYTES - 1}") {
                    return MockResponse()
                        .setResponseCode(206)
                        .addHeader("Content-Type", "video/mp4")
                        .addHeader("Content-Range", "bytes 0-${MediaDownloader.MEDIA_PREFIX_BYTES - 1}/${parallelPayload.size}")
                        .addHeader("Content-Length", MediaDownloader.MEDIA_PREFIX_BYTES.toString())
                        .setBody(Buffer().write(parallelPayload, 0, MediaDownloader.MEDIA_PREFIX_BYTES))
                }
                if (range != null) {
                    return MockResponse()
                        .setResponseCode(206)
                        .addHeader("Content-Type", "video/mp4")
                        .addHeader("Content-Range", "bytes 0-100/${parallelPayload.size}")
                        .addHeader("Content-Length", "101")
                        .setBody(Buffer().write(parallelPayload, 0, 101))
                }
                return MockResponse()
                    .setResponseCode(206)
                    .addHeader("Content-Type", "video/mp4")
                    .addHeader("Content-Range", "bytes 10-100/${parallelPayload.size}")
                    .addHeader("Content-Length", "91")
                    .setBody(Buffer().write(parallelPayload, 10, 91))
            }
        }

        val parallelState = newEngine(galleryStore = store).downloadToGallery(
            videoFor(parallelPrefix, path = "/bad_range_parallel.mp4"),
        ) {}
        assertTrue("Expected Failed for bad parallel Content-Range, got $parallelState", parallelState is DownloadState.Failed)

        assertEquals("Bad Content-Range responses must never open sequential MediaStore rows", 0, store.openCount.get())
        assertEquals("Parallel direct-write path opens one pending target before segment mismatch cleanup", 1, store.openRandomAccessCount.get())
        assertEquals("Parallel bad Content-Range must clean up its pending target", 1, store.cleanupCount.get())
        assertEquals("Bad Content-Range responses must never publish MediaStore rows", 0, store.markCompleteCount.get())
        assertEquals("Expected zero MediaStore rows for single bad range", 0, countAllRowsForPrefix(singlePrefix))
        assertEquals("Expected zero MediaStore rows for parallel bad range", 0, countAllRowsForPrefix(parallelPrefix))
        assertTrue("Expected zero ve_dl_* temp files, found ${leakedTempFiles()}", leakedTempFiles().isEmpty())
    }

    @Test
    fun cancelDuringParallelDownloadLeavesZeroTempFilesAndZeroPendingRows() = runBlocking {
        val payload = fixtureMp4(1_200_000)
        val firstChunkStarted = CountDownLatch(1)
        val openedTargetRef = AtomicReference<MediaDownloader.RandomAccessTarget?>(null)
        val store = ObservingGalleryStore(
            context = context,
            onOpenRandomAccess = { target -> openedTargetRef.set(target) },
        )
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
                    response.throttleBody(4096, 150, TimeUnit.MILLISECONDS)
                }
                return response
            }
        }

        val uniquePrefix = uniquePrefix("ParallelCancel")
        val video = videoFor(uniquePrefix, path = "/parallel_cancel.mp4")

        val job = async(Dispatchers.IO) {
            newEngine(galleryStore = store).downloadToGallery(video) {}
        }
        assertTrue("Timed out waiting for parallel chunk to start", firstChunkStarted.await(5, TimeUnit.SECONDS))
        job.cancel()
        try {
            job.await()
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // Expected
        }

        val openedTarget = openedTargetRef.get()
        assertNotNull("Expected direct parallel write to open a pending random-access target", openedTarget)
        assertEquals("Parallel direct-write cancel should open one random-access target", 1, store.openRandomAccessCount.get())
        assertEquals("Parallel mid-transfer cancel should not open sequential MediaStore rows", 0, store.openCount.get())
        assertEquals("Parallel mid-transfer cancel should clean up its pending target", 1, store.cleanupCount.get())
        assertEquals("Parallel mid-transfer cancel should never publish", 0, store.markCompleteCount.get())
        assertFalse(
            "Expected active pending URI to be unregistered after parallel cancel",
            MediaDownloader.isActivePendingUri(openedTarget!!.uriString),
        )
        assertEquals("Expected zero MediaStore rows after parallel cancel", 0, countAllRowsForPrefix(uniquePrefix))
        assertTrue("Expected zero ve_dl_* temp files after parallel cancel, found ${leakedTempFiles()}", leakedTempFiles().isEmpty())
    }

    @Test
    fun cancelDuringParallelBeforePublishCleansPendingRow() = runBlocking {
        val payload = fixtureMp4(700_000)
        server.dispatcher = rangeDispatcher(payload)

        val validationReached = CountDownLatch(1)
        val cancelDispatched = CountDownLatch(1)
        val openedTargetRef = AtomicReference<MediaDownloader.RandomAccessTarget?>(null)
        val store = ObservingGalleryStore(
            context = context,
            onOpenRandomAccess = { target -> openedTargetRef.set(target) },
            onValidateIsoBmff = { _, _, _ ->
                validationReached.countDown()
                cancelDispatched.await(5, TimeUnit.SECONDS)
            },
        )

        val uniquePrefix = uniquePrefix("ParallelValidateCancel")
        val video = videoFor(uniquePrefix, path = "/parallel_validate_cancel.mp4")

        val job = async(Dispatchers.IO) {
            newEngine(galleryStore = store).downloadToGallery(video) {}
        }
        try {
            assertTrue("Timed out waiting for parallel validation before publish", validationReached.await(10, TimeUnit.SECONDS))
            val pendingTarget = openedTargetRef.get()
            assertNotNull("Expected pending random-access MediaStore target before publish", pendingTarget)
            assertTrue(
                "Expected pending URI to be registered as active before cancellation",
                MediaDownloader.isActivePendingUri(pendingTarget!!.uriString),
            )
            assertEquals(
                "Expected pending MediaStore row to exist before publish cancellation",
                1,
                countPendingRowsForPrefix(uniquePrefix),
            )
            assertTrue(
                "Direct FileChannel parallel writes must not create ve_dl_* temp files, found ${leakedTempFiles()}",
                leakedTempFiles().isEmpty(),
            )
            job.cancel()
        } finally {
            cancelDispatched.countDown()
        }

        try {
            job.await()
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // Expected
        }

        val openedTarget = openedTargetRef.get()!!
        assertEquals("Expected exactly one random-access MediaStore open", 1, store.openRandomAccessCount.get())
        assertEquals("Expected zero sequential MediaStore opens for direct parallel write", 0, store.openCount.get())
        assertEquals("Expected validateIsoBmff to run once before publish cancellation", 1, store.validateCount.get())
        assertEquals(IsoBmffValidator.ValidationResult.Valid, store.lastValidationResult.get())
        assertEquals("Expected markComplete not to be called when cancelled before publish", 0, store.markCompleteCount.get())
        assertEquals("Expected NonCancellable cleanup to delete the pending target", 1, store.cleanupCount.get())
        assertFalse(
            "Expected active pending URI to be unregistered after cancel",
            MediaDownloader.isActivePendingUri(openedTarget.uriString),
        )
        assertEquals(
            "Expected zero IS_PENDING = 1 MediaStore rows after cancel",
            0,
            countPendingRowsForPrefix(uniquePrefix),
        )
        assertEquals(
            "Expected zero published MediaStore rows after cancel",
            0,
            countPublishedRowsForPrefix(uniquePrefix),
        )
        assertTrue(
            "Expected zero ve_dl_* temp files after cancel, found ${leakedTempFiles()}",
            leakedTempFiles().isEmpty(),
        )
    }

    @Test
    fun recoverOrphanedArtifactsDeletesOnlyOrphanedPendingRowAndTempFile() = runBlocking {
        val uniquePrefix = uniquePrefix("OrphanRecovery")
        val publishedBytes = fixtureMp4(1024)

        val orphanedPendingUri = seedMediaStoreVideoRow("${uniquePrefix}_orphan.mp4", isPending = true)
        val activePendingUri = seedMediaStoreVideoRow("${uniquePrefix}_active.mp4", isPending = true)
        val publishedUri = seedMediaStoreVideoRow("${uniquePrefix}_published.mp4", isPending = false, payload = publishedBytes)

        MediaDownloader.registerActivePendingUri(activePendingUri.toString())
        registeredActivePendingUris.add(activePendingUri.toString())

        val orphanedTempFile = File(
            context.cacheDir,
            "${MediaDownloader.TMP_PREFIX}${uniquePrefix}_orphan.mp4.tmp",
        ).apply {
            writeBytes(byteArrayOf(0x00, 0x01, 0x02, 0x03))
        }
        assertTrue("Expected orphaned temp file to exist before recovery", orphanedTempFile.isFile)

        MediaDownloader.recoverOrphanedArtifacts(context)

        assertNull("Expected orphaned IS_PENDING = 1 row to be deleted", queryPendingFlag(orphanedPendingUri))
        assertFalse("Expected orphaned ve_dl_*.tmp file to be deleted", orphanedTempFile.exists())
        assertEquals("Expected active IS_PENDING = 1 row to remain intact", 1, queryPendingFlag(activePendingUri))
        assertEquals("Expected published IS_PENDING = 0 row to remain intact", 0, queryPendingFlag(publishedUri))
        val storedPublishedBytes = context.contentResolver.openInputStream(publishedUri)?.use { it.readBytes() }
            ?: error("Failed to read published MediaStore row $publishedUri")
        assertArrayEquals(publishedBytes, storedPublishedBytes)
    }
}
