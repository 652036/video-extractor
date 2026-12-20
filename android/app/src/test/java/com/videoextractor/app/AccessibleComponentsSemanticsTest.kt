package com.videoextractor.app

import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.videoextractor.app.model.DownloadState
import com.videoextractor.app.model.ExtractResult
import com.videoextractor.app.model.ExtractedVideo
import com.videoextractor.app.ui.AccessibleLinearProgress
import com.videoextractor.app.ui.DownloadStatusSection
import com.videoextractor.app.ui.ExtractorUiState
import com.videoextractor.app.ui.InteractiveWebViewDialogContent
import com.videoextractor.app.ui.LoadingActionButton
import com.videoextractor.app.ui.MainScreenContent
import com.videoextractor.app.ui.PREVIEW_FOCUS_REQUEST_TIMEOUT_MS
import com.videoextractor.app.ui.StatusCard
import com.videoextractor.app.ui.VideoExtractorTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    private fun hasNoLiveRegion(): SemanticsMatcher =
        SemanticsMatcher("has no LiveRegion") { node ->
            node.config.getOrNull(SemanticsProperties.LiveRegion) == null
        }

    private fun hasStateDescription(expected: String): SemanticsMatcher =
        SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, expected)

    private fun assertNotInsideLiveRegion(node: SemanticsNode) {
        var current: SemanticsNode? = node
        while (current != null) {
            assertNull(
                "Interactive node should not be inside a liveRegion semantics ancestor",
                current.config.getOrNull(SemanticsProperties.LiveRegion),
            )
            current = current.parent
        }
    }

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

        composeRule.onNodeWithContentDescription("视频、图片链接或分享口令")
            .assertIsDisplayed()
    }

    @Test
    fun imageActionDoesNotStartVideoExtraction() {
        var images = 0
        var videos = 0
        composeRule.setContent {
            VideoExtractorTheme {
                MainScreenContent(
                    state = ExtractorUiState(inputText = "https://example.org/image.png"),
                    onExtractImages = { images++ },
                    onStartExtract = { videos++ },
                )
            }
        }
        composeRule.onNodeWithContentDescription("提取图片").performClick()
        composeRule.runOnIdle {
            assertEquals(1, images)
            assertEquals(0, videos)
        }
    }

    @Test
    fun parsingStateExposesBusyButtonSemanticsAndPoliteStageLiveRegion() {
        var uiState by mutableStateOf(
            ExtractorUiState(
                inputText = "https://example.invalid/watch/1",
                isParsing = true,
                stageMessage = "正在识别链接…",
            )
        )
        composeRule.setContent {
            VideoExtractorTheme {
                MainScreenContent(state = uiState)
            }
        }

        composeRule.onNodeWithContentDescription("提取视频")
            .assertIsDisplayed()
            .assertIsNotEnabled()
            .assert(hasStateDescription("正在解析视频链接"))

        composeRule.onNodeWithContentDescription("视频解析进度")
            .assertIsDisplayed()
            .assert(hasStateDescription("正在识别链接…"))

        composeRule.onNodeWithText("正在识别链接…")
            .assertIsDisplayed()

        composeRule.onNode(hasLiveRegion(LiveRegionMode.Polite))
            .assertIsDisplayed()
            .assert(hasContentDescription("正在识别链接…"))

        composeRule.runOnIdle {
            uiState = uiState.copy(stageMessage = "正在解析页面媒体…")
        }

        composeRule.onNodeWithContentDescription("视频解析进度")
            .assertIsDisplayed()
            .assert(hasStateDescription("正在解析页面媒体…"))

        composeRule.onNode(hasLiveRegion(LiveRegionMode.Polite))
            .assertIsDisplayed()
            .assert(hasContentDescription("正在解析页面媒体…"))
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

        composeRule.onNodeWithText("提取成功")
            .assertIsDisplayed()
            .assert(hasHeading())

        composeRule.onNodeWithText(video.title)
            .assertIsDisplayed()
            .assert(hasHeading())

        composeRule.onNode(hasLiveRegion(LiveRegionMode.Polite))
            .assertIsDisplayed()
            .assert(hasContentDescription("提取成功，${video.platform}，${video.title}"))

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
            .assert(hasContentDescription("解析未成功，解析遇到网络错误"))

        val fallbackButton = composeRule.onNodeWithText("在内置浏览器打开嗅探")
            .performScrollTo()
            .assertIsDisplayed()
            .fetchSemanticsNode()
        assertNotInsideLiveRegion(fallbackButton)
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
            .assert(hasContentDescription("抖音 需要登录或风控验证，需要完成登录验证"))

        val fallbackButton = composeRule.onNodeWithText("在内置浏览器打开")
            .performScrollTo()
            .assertIsDisplayed()
            .fetchSemanticsNode()
        assertNotInsideLiveRegion(fallbackButton)
    }

    @Test
    fun statusCardKeepsInteractiveFallbackButtonOutsideLiveRegion() {
        composeRule.setContent {
            VideoExtractorTheme {
                StatusCard(
                    title = "解析未成功",
                    message = "需要手动嗅探",
                    accentColor = MaterialTheme.colorScheme.error,
                    liveRegionMode = LiveRegionMode.Assertive,
                    actionLabel = "在内置浏览器打开嗅探",
                    onAction = {},
                )
            }
        }

        composeRule.onNode(hasLiveRegion(LiveRegionMode.Assertive))
            .assertIsDisplayed()

        val buttonNode = composeRule.onNodeWithText("在内置浏览器打开嗅探")
            .assertIsDisplayed()
            .fetchSemanticsNode()
        assertNotInsideLiveRegion(buttonNode)
    }

    @Test
    fun accessibleLinearProgressExposesDeterminateAndIndeterminateSemantics() {
        composeRule.setContent {
            VideoExtractorTheme {
                androidx.compose.foundation.layout.Column {
                    AccessibleLinearProgress(
                        progress = { 0.65f },
                        contentDescription = "视频下载进度",
                        stateDescription = "65%",
                    )
                    AccessibleLinearProgress(
                        contentDescription = "视频解析进度",
                        stateDescription = "正在提取元数据",
                    )
                }
            }
        }

        composeRule.onNodeWithContentDescription("视频下载进度")
            .assertIsDisplayed()
            .assert(hasStateDescription("65%"))

        composeRule.onNodeWithContentDescription("视频解析进度")
            .assertIsDisplayed()
            .assert(hasStateDescription("正在提取元数据"))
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

        composeRule.onAllNodesWithText("多线程下载中 50%")
            .assertCountEquals(0)

        composeRule.onNodeWithText("512.0 KB / 1.0 MB", substring = true)
            .assertIsDisplayed()
            .assert(hasNoLiveRegion())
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

        composeRule.onNodeWithText("已保存到相册 (Movies/VideoExtractor)")
            .assertIsDisplayed()
            .assert(hasLiveRegion(LiveRegionMode.Polite))
        composeRule.onNodeWithText("打开")
            .assertIsDisplayed()
            .assert(hasNoLiveRegion())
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
    fun interactiveWebViewDialogContentExposesHeadingProgressAndIsolatedCaptureBanner() {
        val video = sampleVideo()
        composeRule.setContent {
            VideoExtractorTheme {
                InteractiveWebViewDialogContent(
                    currentTitle = "抖音视频页面",
                    loadProgress = 64,
                    capturedVideo = video,
                    onClose = {},
                    onReload = {},
                    onRetryExtract = {},
                    onCaptured = {},
                )
            }
        }

        composeRule.onNodeWithText("抖音视频页面")
            .assertIsDisplayed()
            .assert(hasHeading())

        composeRule.onNodeWithContentDescription("网页加载进度")
            .assertIsDisplayed()
            .assert(hasStateDescription("64%"))

        composeRule.onNodeWithText("已捕获 ${video.platform} 视频候选，请预览确认")
            .assertIsDisplayed()
            .assert(hasLiveRegion(LiveRegionMode.Polite))

        composeRule.onNodeWithText("立即提取")
            .assertIsDisplayed()
            .assert(hasNoLiveRegion())
    }

    @Test
    fun previewToggleCallbackNotFlippingStateDoesNotLeaveStickyFocusRequest() {
        val video = sampleVideo()
        var uiState by mutableStateOf(
            ExtractorUiState(
                result = ExtractResult.Success(video),
                previewEnabled = false,
            )
        )
        composeRule.setContent {
            VideoExtractorTheme {
                MainScreenContent(
                    state = uiState,
                    onEnablePreview = {}, // Intentionally does not flip previewEnabled
                    onDisablePreview = {}, // Intentionally does not flip previewEnabled
                )
            }
        }

        // Clicking "在线播放" when callback does not flip state must not leave a sticky focus move.
        composeRule.onNodeWithText("在线播放").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(PREVIEW_FOCUS_REQUEST_TIMEOUT_MS + 50L)
        composeRule.waitForIdle()

        // Later unrelated transition to previewEnabled = true must not steal focus to "关闭预览".
        composeRule.runOnIdle {
            uiState = uiState.copy(previewEnabled = true)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("关闭预览")
            .assertIsDisplayed()
            .assertIsNotFocused()

        // Clicking "关闭预览" when callback does not flip state must not leave a sticky focus move.
        composeRule.onNodeWithText("关闭预览").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(PREVIEW_FOCUS_REQUEST_TIMEOUT_MS + 50L)
        composeRule.waitForIdle()

        // Later unrelated transition to previewEnabled = false must not steal focus to "在线播放".
        composeRule.runOnIdle {
            uiState = uiState.copy(previewEnabled = false)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("在线播放")
            .assertIsDisplayed()
            .assertIsNotFocused()
    }

    @Test
    fun previewToggleAsyncStateFlipAfterClickStillMovesFocus() {
        val video = sampleVideo()
        var uiState by mutableStateOf(
            ExtractorUiState(
                result = ExtractResult.Success(video),
                previewEnabled = false,
            )
        )
        var enableRequests = 0
        var disableRequests = 0
        composeRule.setContent {
            VideoExtractorTheme {
                MainScreenContent(
                    state = uiState,
                    onEnablePreview = { enableRequests++ }, // Returns before previewEnabled flips
                    onDisablePreview = { disableRequests++ }, // Returns before previewEnabled flips
                )
            }
        }

        // Tap "在线播放": callback returns without flipping previewEnabled synchronously.
        composeRule.onNodeWithText("在线播放").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertEquals(1, enableRequests)

        // Simulate async ViewModel/StateFlow emission one frame later (within bounded timeout).
        composeRule.mainClock.advanceTimeBy(50L)
        composeRule.runOnIdle {
            uiState = uiState.copy(previewEnabled = true)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("关闭预览")
            .assertIsDisplayed()
            .assertIsFocused()

        // Tap "关闭预览": callback returns without flipping previewEnabled synchronously.
        composeRule.onNodeWithText("关闭预览").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertEquals(1, disableRequests)

        // Simulate async ViewModel/StateFlow emission one frame later (within bounded timeout).
        composeRule.mainClock.advanceTimeBy(50L)
        composeRule.runOnIdle {
            uiState = uiState.copy(previewEnabled = false)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("在线播放")
            .assertIsDisplayed()
            .assertIsFocused()
    }

    @Test
    fun thumbnailImageDoesNotDuplicateVideoTitleInSemanticsTree() {
        val video = sampleVideo().copy(thumbnailUrl = "https://cdn.example.invalid/thumb.jpg")
        composeRule.setContent {
            VideoExtractorTheme {
                MainScreenContent(
                    state = ExtractorUiState(
                        result = ExtractResult.Success(video),
                        previewEnabled = false,
                    ),
                )
            }
        }

        composeRule.onAllNodesWithText(video.title).assertCountEquals(1)
        composeRule.onAllNodesWithContentDescription(video.title).assertCountEquals(0)
        // Ensure the root tree still exposes the heading node for the video title.
        assertTrue(
            composeRule.onRoot().fetchSemanticsNode().children.isNotEmpty(),
        )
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
        composeRule.onNodeWithText("部分或全部下载通知已关闭，请在本页面查看进度、结果或取消下载")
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
        composeRule.onNodeWithText("部分或全部下载通知已关闭，请在本页面查看进度、结果或取消下载")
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

        composeRule.onNodeWithText("部分或全部下载通知已关闭，请在本页面查看进度、结果或取消下载")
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

        composeRule.onNodeWithText("部分或全部下载通知已关闭，请在本页面查看进度、结果或取消下载")
            .performScrollTo()
            .assertIsDisplayed()
            .assert(hasLiveRegion(LiveRegionMode.Polite))
        composeRule.onNodeWithText("去开启通知")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        composeRule.runOnIdle { assertEquals(1, openSettingsClicks) }
    }

    private fun resolveTextColor(text: String): Color {
        val node = composeRule.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode()
        val results = mutableListOf<TextLayoutResult>()
        val action = node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action
        assertTrue("Expected GetTextLayoutResult action on '$text'", action?.invoke(results) == true)
        assertTrue("Expected non-empty TextLayoutResult for '$text'", results.isNotEmpty())
        return results.first().layoutInput.style.color
    }

    @Test
    fun disabledLoadingActionButtonInheritsDisabledContentColorInsteadOfOnPrimary() {
        var expectedDisabledContentColor = Color.Unspecified
        var onPrimaryColor = Color.Unspecified
        composeRule.setContent {
            VideoExtractorTheme {
                val buttonColors = ButtonDefaults.buttonColors()
                expectedDisabledContentColor = buttonColors.disabledContentColor
                onPrimaryColor = MaterialTheme.colorScheme.onPrimary
                LoadingActionButton(
                    text = "提取图片",
                    isLoading = false,
                    enabled = false,
                    onClick = {},
                )
            }
        }

        composeRule.onNodeWithContentDescription("提取图片")
            .assertIsDisplayed()
            .assertIsNotEnabled()
        val actualColor = resolveTextColor("提取图片")
        assertNotEquals(onPrimaryColor, actualColor)
        assertEquals(expectedDisabledContentColor, actualColor)
    }

    @Test
    fun enabledLoadingActionButtonInheritsContentColorByDefault() {
        var expectedContentColor = Color.Unspecified
        composeRule.setContent {
            VideoExtractorTheme {
                expectedContentColor = ButtonDefaults.buttonColors().contentColor
                LoadingActionButton(
                    text = "提取图片",
                    isLoading = false,
                    enabled = true,
                    onClick = {},
                )
            }
        }

        composeRule.onNodeWithContentDescription("提取图片").assertIsDisplayed()
        assertEquals(expectedContentColor, resolveTextColor("提取图片"))
    }

    @Test
    fun loadingActionButtonRespectsExplicitTextColorOverride() {
        var explicitColor = Color.Unspecified
        composeRule.setContent {
            VideoExtractorTheme {
                explicitColor = MaterialTheme.colorScheme.primary
                androidx.compose.foundation.layout.Column {
                    LoadingActionButton(
                        text = "启用自定义色",
                        isLoading = false,
                        enabled = true,
                        textColor = explicitColor,
                        onClick = {},
                    )
                    LoadingActionButton(
                        text = "禁用自定义色",
                        isLoading = false,
                        enabled = false,
                        textColor = explicitColor,
                        onClick = {},
                    )
                }
            }
        }

        assertEquals(explicitColor, resolveTextColor("启用自定义色"))
        assertEquals(explicitColor, resolveTextColor("禁用自定义色"))
    }

    @Test
    fun loadingActionButtonWithDefaultColorRendersLoadingStateAndRetainsSemantics() {
        composeRule.setContent {
            VideoExtractorTheme {
                LoadingActionButton(
                    text = "保存图片",
                    isLoading = true,
                    loadingStateDescription = "正在保存图片",
                    onClick = {},
                )
            }
        }

        composeRule.onNodeWithContentDescription("保存图片")
            .assertIsDisplayed()
            .assertIsNotEnabled()
            .assert(hasStateDescription("正在保存图片"))
    }
}
