package com.videoextractor.app.download

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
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
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class MediaDownloaderMediaStoreTest {
    private lateinit var context: Context
    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient
    private val createdUris = mutableListOf<Uri>()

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
        if (::context.isInitialized) {
            for (uri in createdUris) {
                runCatching { context.contentResolver.delete(uri, null, null) }
            }
            createdUris.clear()
            MediaDownloader.cleanupStaleTempFiles(context, minAgeMs = 0L)
        }
    }

    private fun newEngine(): MediaDownloaderEngine = MediaDownloaderEngine(
        httpClient = client,
        cookieProvider = { null },
        availableBytesProvider = MediaDownloader::availableBytesAt,
        tempDirProvider = { context.cacheDir },
        galleryStore = AndroidMediaStoreGalleryStore(context),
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

    private fun leakedTempFiles(): List<File> =
        context.cacheDir.listFiles()?.filter { it.isFile && it.name.startsWith(MediaDownloader.TMP_PREFIX) }.orEmpty()

    private fun countPendingRowsForPrefix(titlePrefix: String): Int {
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.IS_PENDING,
        )
        val selection = "${MediaStore.Video.Media.DISPLAY_NAME} LIKE ? AND ${MediaStore.Video.Media.IS_PENDING} = 1"
        val selectionArgs = arrayOf("${titlePrefix}%")

        val cursor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val queryArgs = Bundle().apply {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, selectionArgs)
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            }
            context.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                queryArgs,
                null,
            )
        } else {
            context.contentResolver.query(
                MediaStore.setIncludePending(MediaStore.Video.Media.EXTERNAL_CONTENT_URI),
                projection,
                selection,
                selectionArgs,
                null,
            )
        }
        return cursor?.use { it.count } ?: 0
    }

    @Test
    fun completeParallelMp4PublishesToMediaStoreWithIsPendingZero() = runBlocking {
        val payload = fixtureMp4(700_000)
        server.dispatcher = object : Dispatcher() {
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

        val url = "http://127.0.0.1:${server.port}/complete.mp4"
        val video = ExtractedVideo(
            title = "VE_AndroidTest_Complete_${UUID.randomUUID().toString().take(8)}",
            directUrl = url,
            pageUrl = url,
            platform = "AndroidTest",
            engine = "mock",
            ext = "mp4",
        )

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
        assertTrue("Expected zero ve_dl_* temp files, found ${leakedTempFiles()}", leakedTempFiles().isEmpty())
    }

    @Test
    fun midDownloadCancelLeavesZeroTempFilesAndZeroPendingMediaStoreRows() = runBlocking {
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
                        .throttleBody(4096, 150, TimeUnit.MILLISECONDS)
                }
            }
        }

        val uniquePrefix = "VE_Cancel_${UUID.randomUUID().toString().take(8)}"
        val url = "http://127.0.0.1:${server.port}/cancel.mp4"
        val video = ExtractedVideo(
            title = uniquePrefix,
            directUrl = url,
            pageUrl = url,
            platform = "AndroidTest",
            engine = "mock",
            ext = "mp4",
        )

        val job = async(Dispatchers.IO) {
            newEngine().downloadToGallery(video) {}
        }
        assertTrue("Timed out waiting for stream start", streamStarted.await(5, TimeUnit.SECONDS))
        Thread.sleep(300)
        job.cancel()
        try {
            job.await()
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // Expected
        }

        assertTrue("Expected zero ve_dl_* temp files after cancel, found ${leakedTempFiles()}", leakedTempFiles().isEmpty())
        assertEquals(
            "Expected zero IS_PENDING = 1 MediaStore rows after cancel",
            0,
            countPendingRowsForPrefix(uniquePrefix),
        )
    }

    @Test
    fun midParallelDownloadCancelLeavesZeroTempFilesAndZeroPendingMediaStoreRows() = runBlocking {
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
                    .addHeader("Accept-Ranges", "bytes")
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

        val uniquePrefix = "VE_ParallelCancel_${UUID.randomUUID().toString().take(8)}"
        val url = "http://127.0.0.1:${server.port}/parallel_cancel.mp4"
        val video = ExtractedVideo(
            title = uniquePrefix,
            directUrl = url,
            pageUrl = url,
            platform = "AndroidTest",
            engine = "mock",
            ext = "mp4",
        )

        val job = async(Dispatchers.IO) {
            newEngine().downloadToGallery(video) {}
        }
        assertTrue("Timed out waiting for parallel chunk start", firstChunkStarted.await(5, TimeUnit.SECONDS))
        Thread.sleep(300)
        job.cancel()
        try {
            job.await()
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // Expected
        }

        assertTrue("Expected zero ve_dl_* temp files after parallel cancel, found ${leakedTempFiles()}", leakedTempFiles().isEmpty())
        assertEquals(
            "Expected zero IS_PENDING = 1 MediaStore rows after parallel cancel",
            0,
            countPendingRowsForPrefix(uniquePrefix),
        )
    }
}
