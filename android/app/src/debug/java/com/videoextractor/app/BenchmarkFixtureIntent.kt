package com.videoextractor.app

import android.content.Intent
import com.videoextractor.app.model.ExtractedVideo
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal object BenchmarkFixtureIntent {
    const val EXTRA_FIXTURE_URL = "com.videoextractor.app.benchmark.FIXTURE_URL"
    const val EXTRA_FIXTURE_TITLE = "com.videoextractor.app.benchmark.FIXTURE_TITLE"
    const val EXTRA_FIXTURE_EXT = "com.videoextractor.app.benchmark.FIXTURE_EXT"
    const val EXTRA_FIXTURE_SIZE_BYTES = "com.videoextractor.app.benchmark.FIXTURE_SIZE_BYTES"

    fun extract(intent: Intent?): ExtractedVideo? {
        if (!BuildConfig.ALLOW_LOOPBACK_FIXTURES) return null
        val rawUrl = intent?.getStringExtra(EXTRA_FIXTURE_URL)?.trim().orEmpty()
        if (rawUrl.isEmpty()) return null
        val parsed = rawUrl.toHttpUrlOrNull() ?: return null
        if (parsed.scheme != "http" || parsed.host != "127.0.0.1") return null

        val title = intent?.getStringExtra(EXTRA_FIXTURE_TITLE)
            ?.takeIf { it.isNotBlank() }
            ?: "Local 720p Benchmark Fixture"
        val ext = intent?.getStringExtra(EXTRA_FIXTURE_EXT)
            ?.takeIf { it.isNotBlank() }
            ?: if (rawUrl.lowercase().contains(".m3u8")) "m3u8" else "mp4"
        val sizeBytes = intent?.getLongExtra(EXTRA_FIXTURE_SIZE_BYTES, -1L)
            ?.takeIf { it > 0L }

        return ExtractedVideo(
            title = title,
            directUrl = rawUrl,
            pageUrl = rawUrl,
            platform = "Benchmark",
            engine = "local-fixture",
            ext = ext,
            filesizeBytes = sizeBytes,
        )
    }
}
