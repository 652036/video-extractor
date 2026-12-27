package com.videoextractor.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.videoextractor.app.engine.AudioError
import com.videoextractor.app.engine.AudioExtractor
import com.videoextractor.app.engine.VideoExtractorEngine
import com.videoextractor.app.model.ExtractResult
import com.videoextractor.app.model.ExtractedVideo
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AudioExtractorTest {

    private fun id3Prefix(size: Int = 64): ByteArray {
        val header = "ID3\u0004\u0000\u0000\u0000\u0000\u0000\u0000".toByteArray(Charsets.ISO_8859_1)
        return ByteArray(size) { idx -> if (idx < header.size) header[idx] else 0 }
    }

    private fun countingSource(
        prefix: ByteArray,
        totalBytes: Long,
        bytesRead: AtomicLong,
        reachedEof: AtomicBoolean,
    ): Source = object : Source {
        private var emitted = 0L
        override fun read(sink: Buffer, byteCount: Long): Long {
            if (emitted >= totalBytes) {
                reachedEof.set(true)
                return -1L
            }
            val toEmit = minOf(byteCount, totalBytes - emitted).toInt()
            val chunk = ByteArray(toEmit) { idx ->
                val pos = emitted + idx
                if (pos < prefix.size) prefix[pos.toInt()] else 0
            }
            sink.write(chunk)
            emitted += toEmit
            bytesRead.addAndGet(toEmit.toLong())
            return toEmit.toLong()
        }

        override fun timeout(): Timeout = Timeout.NONE
        override fun close() = Unit
    }

    @Test
    fun directAudioExtensionRecognizesSupportedExtensions() {
        assertEquals("mp3", AudioExtractor.directAudioExtension("https://cdn.example.com/song.mp3?token=1#t=5"))
        assertEquals("m4a", AudioExtractor.directAudioExtension("https://cdn.example.com/AUDIO.M4A"))
        assertEquals("opus", AudioExtractor.directAudioExtension("https://cdn.example.com/voice.opus"))
        assertEquals("flac", AudioExtractor.directAudioExtension("https://cdn.example.com/track.flac"))
        assertEquals("wav", AudioExtractor.directAudioExtension("https://cdn.example.com/sound.wav"))
        assertNull(AudioExtractor.directAudioExtension("https://cdn.example.com/video.mp4"))
        assertNull(AudioExtractor.directAudioExtension("https://cdn.example.com/page.html"))
    }

    @Test
    fun mimeForExtensionMapsAudioTypes() {
        assertEquals("audio/mpeg", AudioExtractor.mimeForExtension("mp3"))
        assertEquals("audio/mp4", AudioExtractor.mimeForExtension(".m4a"))
        assertEquals("audio/ogg", AudioExtractor.mimeForExtension("opus"))
        assertEquals("audio/flac", AudioExtractor.mimeForExtension("flac"))
        assertEquals("audio/wav", AudioExtractor.mimeForExtension("wav"))
    }

    @Test
    fun classifyAudioPrefixAcceptsValidFormatsAndRejectsNonAudio() {
        val id3 = "ID3\u0004\u0000\u0000\u0000\u0000\u0000\u0000".toByteArray(Charsets.ISO_8859_1) + ByteArray(32)
        assertEquals("mp3" to "audio/mpeg", AudioExtractor.classifyAudioPrefix(id3, "audio/mpeg"))

        val mp3Frame = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x64.toByte()) + ByteArray(16)
        assertEquals("mp3" to "audio/mpeg", AudioExtractor.classifyAudioPrefix(mp3Frame, null))

        val flac = "fLaC".toByteArray(Charsets.US_ASCII) + ByteArray(16)
        assertEquals("flac" to "audio/flac", AudioExtractor.classifyAudioPrefix(flac, "audio/flac"))

        val ogg = "OggS".toByteArray(Charsets.US_ASCII) + ByteArray(16)
        assertEquals("ogg" to "audio/ogg", AudioExtractor.classifyAudioPrefix(ogg, "audio/ogg"))

        val wav = "RIFF\u0024\u0000\u0000\u0000WAVE".toByteArray(Charsets.ISO_8859_1) + ByteArray(16)
        assertEquals("wav" to "audio/wav", AudioExtractor.classifyAudioPrefix(wav, "audio/wav"))

        val m4a = byteArrayOf(0, 0, 0, 0x18) + "ftypM4A ".toByteArray(Charsets.US_ASCII) + ByteArray(16)
        assertEquals("m4a" to "audio/mp4", AudioExtractor.classifyAudioPrefix(m4a, null))

        val videoMp4 = byteArrayOf(0, 0, 0, 0x18) + "ftypisom".toByteArray(Charsets.US_ASCII) + ByteArray(16)
        assertEquals("m4a" to "audio/mp4", AudioExtractor.classifyAudioPrefix(videoMp4, "audio/mp4"))
        assertNull(AudioExtractor.classifyAudioPrefix(videoMp4, "video/mp4"))

        val weba = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + ByteArray(16)
        assertEquals("weba" to "audio/webm", AudioExtractor.classifyAudioPrefix(weba, "audio/webm"))
        assertNull(AudioExtractor.classifyAudioPrefix(weba, "video/webm"))

        val aac = byteArrayOf(0xFF.toByte(), 0xF1.toByte(), 0x50, 0x80.toByte()) + ByteArray(16)
        assertNotNull(AudioExtractor.classifyAudioPrefix(aac, "audio/aac"))

        assertNull(AudioExtractor.classifyAudioPrefix("<!doctype html>".toByteArray(), "text/html"))
        assertNull(AudioExtractor.classifyAudioPrefix("{\"ok\":false}".toByteArray(), "application/json"))
        assertNull(AudioExtractor.classifyAudioPrefix("#EXTM3U\n".toByteArray(), null))
        assertNull(AudioExtractor.classifyAudioPrefix(id3, "text/html"))
        assertNull(AudioExtractor.classifyAudioPrefix(id3, "image/png"))
    }

    @Test
    fun probeDirectAudioSendsBoundedRangeParses206ContentRangeAndDrainsToEof() {
        val requestCount = AtomicInteger(0)
        val bytesRead = AtomicLong(0L)
        val reachedEof = AtomicBoolean(false)
        val observedRanges = mutableListOf<String?>()

        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requestCount.incrementAndGet()
            observedRanges.add(chain.request().header("Range"))
            assertEquals("identity", chain.request().header("Accept-Encoding"))
            val src = countingSource(id3Prefix(), 4096L, bytesRead, reachedEof)
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(206)
                .message("Partial Content")
                .header("Content-Type", "audio/mpeg")
                .header("Content-Length", "4096")
                .header("Content-Range", "bytes 0-4095/5242880")
                .body(src.buffer().asResponseBody("audio/mpeg".toMediaType(), 4096L))
                .build()
        }.build()

        val result = AudioExtractor.probeDirectAudio("https://cdn.example.com/song.mp3", client)
        assertNotNull(result)
        assertEquals(1, requestCount.get())
        assertEquals(listOf("bytes=0-4095"), observedRanges)
        assertEquals("mp3", result!!.extension)
        assertEquals("audio/mpeg", result.mime)
        assertEquals(5_242_880L, result.filesizeBytes)
        assertEquals(4096L, bytesRead.get())
        assertTrue("Expected 206 probe body to drain to EOF for connection reuse", reachedEof.get())
    }

    @Test
    fun probeDirectAudioHandlesSmall206AndUnknownTotalContentRange() {
        // Small file (< 4096 bytes)
        run {
            val bytesRead = AtomicLong(0L)
            val reachedEof = AtomicBoolean(false)
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                assertEquals("bytes=0-4095", chain.request().header("Range"))
                val src = countingSource(id3Prefix(), 128L, bytesRead, reachedEof)
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(206)
                    .message("Partial Content")
                    .header("Content-Type", "audio/mpeg")
                    .header("Content-Length", "128")
                    .header("Content-Range", "bytes 0-127/128")
                    .body(src.buffer().asResponseBody("audio/mpeg".toMediaType(), 128L))
                    .build()
            }.build()

            val result = AudioExtractor.probeDirectAudio("https://cdn.example.com/short.mp3", client)
            assertNotNull(result)
            assertEquals(128L, result!!.filesizeBytes)
            assertEquals(128L, bytesRead.get())
            assertTrue(reachedEof.get())
        }

        // Unknown total length ("bytes 0-4095/*")
        run {
            val bytesRead = AtomicLong(0L)
            val reachedEof = AtomicBoolean(false)
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                assertEquals("bytes=0-4095", chain.request().header("Range"))
                val src = countingSource(id3Prefix(), 4096L, bytesRead, reachedEof)
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(206)
                    .message("Partial Content")
                    .header("Content-Type", "audio/mpeg")
                    .header("Content-Length", "4096")
                    .header("Content-Range", "bytes 0-4095/*")
                    .body(src.buffer().asResponseBody("audio/mpeg".toMediaType(), 4096L))
                    .build()
            }.build()

            val result = AudioExtractor.probeDirectAudio("https://cdn.example.com/stream.mp3", client)
            assertNotNull(result)
            assertNull(result!!.filesizeBytes)
            assertEquals(4096L, bytesRead.get())
            assertTrue(reachedEof.get())
        }
    }

    @Test
    fun probeDirectAudioRejectsInvalidContentRangeAndNon200Or206Status() {
        fun clientWith(code: Int, contentRange: String?): OkHttpClient =
            OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("synthetic")
                    .header("Content-Type", "audio/mpeg")
                    .apply { if (contentRange != null) header("Content-Range", contentRange) }
                    .body(id3Prefix().toResponseBody("audio/mpeg".toMediaType()))
                    .build()
            }.build()

        assertThrows(AudioError::class.java) {
            AudioExtractor.probeDirectAudio("https://cdn.example.com/a.mp3", clientWith(206, "bytes 100-4095/5242880"))
        }
        assertThrows(AudioError::class.java) {
            AudioExtractor.probeDirectAudio("https://cdn.example.com/a.mp3", clientWith(206, null))
        }
        assertThrows(AudioError::class.java) {
            AudioExtractor.probeDirectAudio("https://cdn.example.com/a.mp3", clientWith(206, "bytes 0-4095/4095"))
        }
        for (invalid in listOf("bytes 0-4096/*", "bytes 0-0/10", "bytes 0-4094/9000")) {
            assertThrows(AudioError::class.java) {
                AudioExtractor.probeDirectAudio("https://cdn.example.com/a.mp3", clientWith(206, invalid))
            }
        }
        for (status in listOf(204, 403, 416)) {
            assertThrows(AudioError::class.java) {
                AudioExtractor.probeDirectAudio("https://cdn.example.com/a.mp3", clientWith(status, null))
            }
        }
    }

    @Test
    fun probeDirectAudio200FallbackReadsContentLengthAndBoundsTransfer() {
        val totalBytes = 2L * 1024L * 1024L
        val bytesRead = AtomicLong(0L)
        val reachedEof = AtomicBoolean(false)

        val client = OkHttpClient.Builder().addInterceptor { chain ->
            assertEquals("bytes=0-4095", chain.request().header("Range"))
            val src = countingSource(id3Prefix(), totalBytes, bytesRead, reachedEof)
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Type", "audio/mpeg")
                .header("Content-Length", totalBytes.toString())
                .body(src.buffer().asResponseBody("audio/mpeg".toMediaType(), totalBytes))
                .build()
        }.build()

        val result = AudioExtractor.probeDirectAudio("https://cdn.example.com/full.mp3", client)
        assertNotNull(result)
        assertEquals("mp3", result!!.extension)
        assertEquals(totalBytes, result.filesizeBytes)
        assertTrue(
            "Expected bounded probe read <= 16384 bytes on 200 fallback, got ${bytesRead.get()}",
            bytesRead.get() in 4096L..16384L,
        )
    }

    @Test
    fun extractExpandsShareLinkOnceAndPassesResolvedUrlToVideoExtractor() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val shortUrl = "https://v.douyin.com/Example/"
        val redirectLocation = "https://www.iesdouyin.com/share/video/7321000000000000001/"
        val expectedResolvedUrl = "https://www.douyin.com/video/7321000000000000001"
        val rawInput = "分享一个视频 $shortUrl 复制打开"

        val redirectRequests = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val reqUrl = chain.request().url.toString()
            redirectRequests.add(reqUrl)
            if (reqUrl == shortUrl) {
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .header("Location", redirectLocation)
                    .body("".toResponseBody())
                    .build()
            } else {
                throw AssertionError("Unexpected second request for $reqUrl")
            }
        }.build()

        val receivedResolvedUrls = mutableListOf<String>()
        val audio = AudioExtractor.extract(
            appContext = context,
            rawInput = rawInput,
            httpClient = client,
            videoExtractor = { resolved ->
                receivedResolvedUrls.add(resolved)
                ExtractResult.Success(
                    ExtractedVideo(
                        title = "Demo Track",
                        directUrl = "https://cdn.example.com/media/clip.mp4",
                        pageUrl = resolved,
                        platform = "抖音",
                        engine = "douyin-share",
                        ext = "mp4",
                        filesizeBytes = 1_234_567L,
                    )
                )
            },
        )

        assertEquals(listOf(shortUrl), redirectRequests)
        assertEquals(listOf(expectedResolvedUrl), receivedResolvedUrls)
        assertEquals("Demo Track", audio.title)
        assertEquals("m4a", audio.extension)
        assertEquals("audio/mp4", audio.mime)
        assertEquals(1_234_567L, audio.filesizeBytes)
    }

    @Test
    fun videoExtractorEngineExtractResolvedEnforcesHttpsAndBlocklist() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = VideoExtractorEngine(context)

        val httpResult = engine.extractResolved("http://example.com/video/1")
        assertTrue(httpResult is ExtractResult.Failure)

        val blockedResult = engine.extractResolved("https://www.netflix.com/title/12345")
        assertTrue(blockedResult is ExtractResult.Blocked)
    }
}
