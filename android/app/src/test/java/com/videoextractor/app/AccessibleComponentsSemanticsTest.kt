package com.videoextractor.app

import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.videoextractor.app.model.DownloadState
import com.videoextractor.app.model.ExtractResult
import com.videoextractor.app.model.ExtractedVideo
import com.videoextractor.app.ui.DownloadStatusSection
import com.videoextractor.app.ui.ExtractorUiState
import com.videoextractor.app.ui.MainScreenContent
import com.videoextractor.app.ui.VideoExtractorTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h915dp")
class AccessibleComponentsSemanticsTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun hasHeading(): SemanticsMatcher =
        SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)

    private fun hasLiveRegion(mode: LiveRegionMode): SemanticsMatcher =
        SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, mode)

    private fun hasStateDescription(expected: String): SemanticsMatcher =
        SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, expected)

    private fun sampleVideo() = ExtractedVideo(
        title = "示例公开视频",
        directUrl = "https://cdn.example.invalid/sample.mp4",
        pageUrl = "https://example.invalid/watch/1",
        platform = "YouTube",
        engine = "direct",
        filesizeBytes = 2L * 1024L * 1024L,
    )

    @Test
    fun idleAndSharedInputRetainPersistentLabelAndHeading() {
        composeRule.setContent {
            VideoExtractorTheme {
                MainScreenContent(
                    state = ExtractorUiState(
                        inputText = "https://example.invalid/watch/1",
                    ),
                )
            }
        }

        composeRule.onNodeWithText("视频提取")
            .assertIsDisplayed()
            .assert(hasHeading())

        composeRule.onNodeWithContentDescription("视频链接或分享口令")
            .assertIsDisplayed()
    }

    @Test
    fun parsingStateExposesBusyButtonSemanticsAndPoliteStageLiveRegion() {
        composeRule.setContent {
            VideoExtractorTheme {
                MainScreenContent(
                    state = ExtractorUiState(
                        inputText = "https://example.invalid/watch/1",
                        isParsing = true,
                        stageMessage = "正在识别链接…",
                    ),
                )
            }
        }

        composeRule.onNodeWithContentDescription("提取视频")
            .assertIsDisplayed()
            .assertIsNotEnabled()
            .assert(hasStateDescription("正在解析视频链接"))

        composeRule.onNodeWithText("正在识别链接…")
            .assertIsDisplayed()
            .assert(hasLiveRegion(LiveRegionMode.Polite))
    }

    @Test
    fun successStateExposesHeadingAndPoliteLiveRegionSummary() {
        val video = sampleVideo()
        var playbackRequests = 0
        composeRule.setContent {
            VideoExtractorTheme {
                MainScreenContent(
                    state = ExtractorUiState(
                        result = ExtractResult.Success(video),
                        elapsedSeconds = 1.2,
                    ),
                    onEnablePreview = { playbackRequests++ },
                )
            }
        }

        composeRule.onNodeWithText(video.title)
            .assertIsDisplayed()
            .assert(hasHeading())

        composeRule.onNode(hasLiveRegion(LiveRegionMode.Polite))
            .assertIsDisplayed()

        composeRule.onNodeWithText("在线播放").performClick()
        composeRule.runOnIdle { assertEquals(1, playbackRequests) }
    }

    @Test
    fun errorAndWarningStatusCardsExposeHeadingAndLiveRegions() {
        composeRule.setContent {
            VideoExtractorTheme {
                MainScreenContent(
                    state = ExtractorUiState(
                        result = ExtractResult.Failure(
                            message = "解析遇到网络错误",
                            pageUrl = "https://example.invalid/watch/1",
                        ),
                    ),
                )
            }
        }

        composeRule.onNodeWithText("解析未成功")
            .performScrollTo()
            .assertIsDisplayed()
            .assert(hasHeading())

        composeRule.onNode(hasLiveRegion(LiveRegionMode.Assertive))
            .assertIsDisplayed()
    }

    @Test
    fun warningStatusCardExposesHeadingAndPoliteLiveRegion() {
        composeRule.setContent {
            VideoExtractorTheme {
                MainScreenContent(
                    state = ExtractorUiState(
                        result = ExtractResult.NeedsAuth(
                            platform = "抖音",
                            pageUrl = "https://example.invalid/auth",
                            message = "需要完成登录验证",
                        ),
                    ),
                )
            }
        }

        composeRule.onNodeWithText("抖音 需要登录或风控验证")
            .performScrollTo()
            .assertIsDisplayed()
            .assert(hasHeading())

        composeRule.onNode(hasLiveRegion(LiveRegionMode.Polite))
            .assertIsDisplayed()
    }

    @Test
    fun downloadStatusSectionExposesProgressSemanticsAndLiveRegions() {
        composeRule.setContent {
            VideoExtractorTheme {
                DownloadStatusSection(
                    downloadState = DownloadState.Downloading(
                        progress = 0.5f,
                        bytesRead = 512L * 1024L,
                        totalBytes = 1024L * 1024L,
                        speedBytesPerSec = 256L * 1024L,
                        stage = "多线程下载中",
                    ),
                    onOpenSaved = {},
                )
            }
        }

        composeRule.onNodeWithContentDescription("视频下载进度")
            .assertIsDisplayed()
            .assert(hasStateDescription("50%"))

        composeRule.onNodeWithContentDescription("多线程下载中 50%")
            .assert(hasLiveRegion(LiveRegionMode.Polite))
    }

    @Test
    fun downloadStatusSectionExposesIndeterminateProgressSemantics() {
        composeRule.setContent {
            VideoExtractorTheme {
                DownloadStatusSection(
                    downloadState = DownloadState.Downloading(
                        progress = -1f,
                        bytesRead = 0L,
                        totalBytes = -1L,
                        stage = "正在启动后台下载…",
                    ),
                    onOpenSaved = {},
                )
            }
        }

        composeRule.onNodeWithContentDescription("视频下载进度")
            .assertIsDisplayed()
            .assert(hasStateDescription("正在启动后台下载…"))
    }

    @Test
    fun downloadStatusSectionAnnouncesSavedPolitely() {
        composeRule.setContent {
            VideoExtractorTheme {
                DownloadStatusSection(
                    downloadState = DownloadState.Saved(
                        displayName = "sample.mp4",
                        uriString = "content://media/external/video/media/1",
                    ),
                    onOpenSaved = {},
                )
            }
        }

        composeRule.onNode(hasLiveRegion(LiveRegionMode.Polite))
            .assertIsDisplayed()
        composeRule.onNodeWithText("打开")
            .assertIsDisplayed()
    }

    @Test
    fun downloadStatusSectionAnnouncesFailedAssertively() {
        composeRule.setContent {
            VideoExtractorTheme {
                DownloadStatusSection(
                    downloadState = DownloadState.Failed("下载连接超时"),
                    onOpenSaved = {},
                )
            }
        }

        composeRule.onNodeWithText("下载连接超时")
            .assertIsDisplayed()
            .assert(hasLiveRegion(LiveRegionMode.Assertive))
    }

    @Test
    fun downloadStatusSectionAnnouncesCancelledPolitely() {
        composeRule.setContent {
            VideoExtractorTheme {
                DownloadStatusSection(
                    downloadState = DownloadState.Cancelled(),
                    onOpenSaved = {},
                )
            }
        }

        composeRule.onNodeWithText("已取消下载并清理临时文件")
            .assertIsDisplayed()
            .assert(hasLiveRegion(LiveRegionMode.Polite))
    }

    @Test
    fun downloadStatusSectionShowsForegroundCopyWhenNotificationsEnabled() {
        composeRule.setContent {
            VideoExtractorTheme {
                DownloadStatusSection(
                    downloadState = DownloadState.Downloading(
                        progress = 0.4f,
                        bytesRead = 400L * 1024L,
                        totalBytes = 1000L * 1024L,
                        speedBytesPerSec = 200L * 1024L,
                        stage = "多线程下载中",
                    ),
                    onOpenSaved = {},
                    notificationsEnabled = true,
                    onOpenNotificationSettings = {},
                )
            }
        }

        composeRule.onNodeWithText("已开启前台保活服务：切到后台或锁屏仍会继续下载，通知栏可随时查看或取消")
            .assertIsDisplayed()
        composeRule.onNodeWithText("通知权限已关闭：后台不会显示下载进度或结果通知，请在本页面查看或取消下载")
            .assertDoesNotExist()
        composeRule.onNodeWithText("去开启通知")
            .assertDoesNotExist()
    }

    @Test
    fun downloadStatusSectionShowsPoliteWarningAndSettingsActionWhenNotificationsDisabled() {
        var openSettingsClicks = 0
        composeRule.setContent {
            VideoExtractorTheme {
                DownloadStatusSection(
                    downloadState = DownloadState.Downloading(
                        progress = 0.48f,
                        bytesRead = 480L * 1024L,
                        totalBytes = 1000L * 1024L,
                        speedBytesPerSec = 256L * 1024L,
                        stage = "多线程下载中",
                    ),
                    onOpenSaved = {},
                    notificationsEnabled = false,
                    onOpenNotificationSettings = { openSettingsClicks++ },
                )
            }
        }

        composeRule.onNodeWithText("已开启前台保活服务：切到后台或锁屏仍会继续下载，通知栏可随时查看或取消")
            .assertDoesNotExist()
        composeRule.onNodeWithText("通知权限已关闭：后台不会显示下载进度或结果通知，请在本页面查看或取消下载")
            .assertIsDisplayed()
            .assert(hasLiveRegion(LiveRegionMode.Polite))
        composeRule.onNodeWithText("去开启通知")
            .assertIsDisplayed()
            .performClick()
        composeRule.runOnIdle { assertEquals(1, openSettingsClicks) }
    }

    @Test
    fun downloadStatusSectionOmitsSettingsButtonWhenCallbackIsNull() {
        composeRule.setContent {
            VideoExtractorTheme {
                DownloadStatusSection(
                    downloadState = DownloadState.Downloading(
                        progress = 0.25f,
                        bytesRead = 250L * 1024L,
                        totalBytes = 1000L * 1024L,
                        stage = "多线程下载中",
                    ),
                    onOpenSaved = {},
                    notificationsEnabled = false,
                    onOpenNotificationSettings = null,
                )
            }
        }

        composeRule.onNodeWithText("通知权限已关闭：后台不会显示下载进度或结果通知，请在本页面查看或取消下载")
            .assertIsDisplayed()
            .assert(hasLiveRegion(LiveRegionMode.Polite))
        composeRule.onNodeWithText("去开启通知")
            .assertDoesNotExist()
    }

    @Test
    fun mainScreenContentWiresDisabledNotificationWarningAndSettingsCallback() {
        val video = sampleVideo()
        var openSettingsClicks = 0
        composeRule.setContent {
            VideoExtractorTheme {
                MainScreenContent(
                    state = ExtractorUiState(
                        result = ExtractResult.Success(video),
                        downloadState = DownloadState.Downloading(
                            progress = 0.5f,
                            bytesRead = 1024L * 1024L,
                            totalBytes = 2L * 1024L * 1024L,
                            speedBytesPerSec = 512L * 1024L,
                            stage = "多线程下载中",
                        ),
                        downloadNotificationsEnabled = false,
                    ),
                    onOpenNotificationSettings = { openSettingsClicks++ },
                )
            }
        }

        composeRule.onNodeWithText("通知权限已关闭：后台不会显示下载进度或结果通知，请在本页面查看或取消下载")
            .performScrollTo()
            .assertIsDisplayed()
            .assert(hasLiveRegion(LiveRegionMode.Polite))
        composeRule.onNodeWithText("去开启通知")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        composeRule.runOnIdle { assertEquals(1, openSettingsClicks) }
    }
}
