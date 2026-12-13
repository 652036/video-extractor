package com.videoextractor.app

import android.content.Intent
import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.model.DownloadState
import com.videoextractor.app.model.ExtractResult
import com.videoextractor.app.model.ExtractedVideo
import com.videoextractor.app.ui.ExtractorUiState
import com.videoextractor.app.ui.ExtractorViewModel
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Debug-only intent hook modeled on [BenchmarkFixtureIntent] so instrumented ATF tests
 * and `android/scripts/verify_talkback_flows.sh` can deterministically drive all three
 * TalkBack flows offline without contacting external video platforms.
 */
internal object DebugA11yFixtureIntent {
    const val ACTION_A11Y_FIXTURE = "com.videoextractor.app.debug.A11Y_FIXTURE"
    const val EXTRA_STATE = "state"
    const val EXTRA_FIXTURE_URL = "fixture_url"
    const val EXTRA_PREVIEW_ENABLED = "preview_enabled"
    const val EXTRA_TITLE = "title"

    const val STATE_FLOW1_ERROR = "flow1_error"
    const val STATE_FLOW2_PREVIEW = "flow2_preview"
    const val STATE_FLOW3_DOWNLOADING = "flow3_downloading"
    const val STATE_FLOW3_CANCELLED = "flow3_cancelled"

    private const val OFFLINE_PAGE_URL = "https://example.invalid/video/123"
    private const val OFFLINE_DIRECT_URL = "https://cdn.example.invalid/sample.mp4"
    private const val DEFAULT_FIXTURE_TITLE = "离线无障碍测试示例视频"

    fun apply(intent: Intent?, viewModel: ExtractorViewModel): Boolean {
        if (!BuildConfig.DEBUG || !BuildConfig.ALLOW_LOOPBACK_FIXTURES) return false
        if (intent?.action != ACTION_A11Y_FIXTURE) return false

        val stateName = intent.getStringExtra(EXTRA_STATE) ?: return false
        val rawFixtureUrl = intent.getStringExtra(EXTRA_FIXTURE_URL)
        val validatedLoopbackUrl = rawFixtureUrl?.toHttpUrlOrNull()?.takeIf(HttpClients::isBenchmarkFixtureUrl)?.toString()
        if (rawFixtureUrl != null && validatedLoopbackUrl == null) return false

        val title = intent.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() } ?: DEFAULT_FIXTURE_TITLE
        val previewEnabled = intent.getBooleanExtra(EXTRA_PREVIEW_ENABLED, false)
        val sampleVideo = buildSampleVideo(title = title, loopbackUrl = validatedLoopbackUrl)

        val uiState = when (stateName) {
            STATE_FLOW1_ERROR -> ExtractorUiState(
                inputText = OFFLINE_PAGE_URL,
                result = ExtractResult.Failure(
                    message = "离线示例解析失败",
                    pageUrl = OFFLINE_PAGE_URL,
                    allowBrowserFallback = true,
                ),
            )

            STATE_FLOW2_PREVIEW -> ExtractorUiState(
                inputText = sampleVideo.pageUrl,
                elapsedSeconds = 0.4,
                result = ExtractResult.Success(sampleVideo),
                previewEnabled = previewEnabled && validatedLoopbackUrl != null,
            )

            STATE_FLOW3_DOWNLOADING -> ExtractorUiState(
                inputText = sampleVideo.pageUrl,
                elapsedSeconds = 0.4,
                result = ExtractResult.Success(sampleVideo),
                downloadState = DownloadState.Downloading(
                    progress = 0.45f,
                    bytesRead = 1_890_000L,
                    totalBytes = 4_200_000L,
                    speedBytesPerSec = 512_000L,
                    threads = 4,
                    stage = "下载中",
                ),
            )

            STATE_FLOW3_CANCELLED -> ExtractorUiState(
                inputText = sampleVideo.pageUrl,
                elapsedSeconds = 0.4,
                result = ExtractResult.Success(sampleVideo),
                downloadState = DownloadState.Cancelled(),
            )

            else -> return false
        }

        viewModel.setStateForTesting(uiState)
        return true
    }

    private fun buildSampleVideo(title: String, loopbackUrl: String?): ExtractedVideo {
        val url = loopbackUrl ?: OFFLINE_DIRECT_URL
        val ext = if (loopbackUrl?.endsWith(".m3u8") == true) "m3u8" else "mp4"
        return ExtractedVideo(
            title = title,
            directUrl = url,
            pageUrl = if (loopbackUrl != null) url else OFFLINE_PAGE_URL,
            platform = "演示平台",
            engine = if (loopbackUrl != null) "local-fixture" else "fixture",
            ext = ext,
            filesizeBytes = 4_200_000L,
        )
    }
}
