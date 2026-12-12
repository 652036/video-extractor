package com.videoextractor.macrobenchmark

import android.content.res.AssetManager
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import java.io.Closeable
import java.net.InetAddress

/**
 * Serves bundled local 720p MP4 and HLS fixtures over loopback (127.0.0.1) with HTTP Range support
 * so macrobenchmarks never depend on external hosts or third-party CDNs.
 */
internal class LocalFixtureServer(
    assets: AssetManager,
) : Closeable {
    private val server = MockWebServer()
    private val assetCache: Map<String, ByteArray> = mapOf(
        MP4_PATH to assets.open("fixtures/sample_720p.mp4").use { it.readBytes() },
        HLS_MANIFEST_PATH to assets.open("fixtures/hls/master.m3u8").use { it.readBytes() },
        HLS_SEGMENT_0_PATH to assets.open("fixtures/hls/segment_000.ts").use { it.readBytes() },
        HLS_SEGMENT_1_PATH to assets.open("fixtures/hls/segment_001.ts").use { it.readBytes() },
    )

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path?.substringBefore('?') ?: return MockResponse().setResponseCode(404)
                val payload = assetCache[path] ?: return MockResponse().setResponseCode(404)
                val contentType = when {
                    path.endsWith(".mp4") -> "video/mp4"
                    path.endsWith(".m3u8") -> "application/vnd.apple.mpegurl"
                    path.endsWith(".ts") -> "video/mp2t"
                    else -> "application/octet-stream"
                }

                val rangeHeader = request.getHeader("Range")
                if (!rangeHeader.isNullOrBlank()) {
                    val match = RANGE_RE.matchEntire(rangeHeader.trim())
                    if (match != null) {
                        val start = match.groupValues[1].toLongOrNull() ?: 0L
                        val endRaw = match.groupValues[2].toLongOrNull()
                        val end = (endRaw ?: (payload.size - 1L)).coerceAtMost(payload.size - 1L)
                        if (start in 0L..end && start < payload.size) {
                            val sliceLen = (end - start + 1L).toInt()
                            val buf = Buffer().write(payload, start.toInt(), sliceLen)
                            return MockResponse()
                                .setResponseCode(206)
                                .addHeader("Content-Type", contentType)
                                .addHeader("Accept-Ranges", "bytes")
                                .addHeader("Content-Range", "bytes $start-$end/${payload.size}")
                                .addHeader("Content-Length", sliceLen.toString())
                                .setBody(buf)
                        }
                        return MockResponse()
                            .setResponseCode(416)
                            .addHeader("Content-Range", "bytes */${payload.size}")
                    }
                }

                return MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", contentType)
                    .addHeader("Accept-Ranges", "bytes")
                    .addHeader("Content-Length", payload.size.toString())
                    .setBody(Buffer().write(payload))
            }
        }
    }

    fun start() {
        server.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    fun urlFor(path: String): String = "http://127.0.0.1:${server.port}$path"

    fun sizeOf(path: String): Long = assetCache[path]?.size?.toLong() ?: -1L

    override fun close() {
        server.shutdown()
    }

    companion object {
        const val MP4_PATH = "/fixtures/sample_720p.mp4"
        const val HLS_MANIFEST_PATH = "/fixtures/hls/master.m3u8"
        const val HLS_SEGMENT_0_PATH = "/fixtures/hls/segment_000.ts"
        const val HLS_SEGMENT_1_PATH = "/fixtures/hls/segment_001.ts"
        private val RANGE_RE = Regex("""bytes=(\d+)-(\d*)""", RegexOption.IGNORE_CASE)
    }
}
