package com.videoextractor.app

import android.content.Intent
import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.model.ExtractedVideo
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal object BenchmarkFixtureIntent {
    private const val ACTION_FIXTURE = "com.videoextractor.app.benchmark.PREVIEW_FIXTURE"
    private const val EXTRA_FIXTURE_URL = "com.videoextractor.app.benchmark.FIXTURE_URL"

    fun extract(intent: Intent?): ExtractedVideo? {
        if (intent?.action != ACTION_FIXTURE) return null
        val parsed = intent.getStringExtra(EXTRA_FIXTURE_URL)?.toHttpUrlOrNull() ?: return null
        if (!HttpClients.isBenchmarkFixtureUrl(parsed)) return null
        val ext = when (parsed.encodedPath) {
            HttpClients.BENCHMARK_MP4_PATH -> "mp4"
            HttpClients.BENCHMARK_HLS_PATH -> "m3u8"
            else -> return null
        }
        val url = parsed.toString()
        return ExtractedVideo(
            title = "Local 720p Benchmark Fixture",
            directUrl = url,
            pageUrl = url,
            platform = "Benchmark",
            engine = "local-fixture",
            ext = ext,
            headers = mapOf(
                "User-Agent" to HttpClients.MOBILE_UA,
                "Referer" to url,
                "Accept" to "*/*",
            ),
            downloadRestriction = "基准测试视频仅用于预览",
        )
    }
}
