package com.videoextractor.app.a11y

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.videoextractor.app.MainActivity
import com.videoextractor.app.R
import com.videoextractor.app.core.AppUpdate
import com.videoextractor.app.model.DownloadState
import com.videoextractor.app.model.ExtractResult
import com.videoextractor.app.model.ExtractedVideo
import com.videoextractor.app.ui.ExtractorUiState
import com.videoextractor.app.ui.ExtractorViewModel
import com.videoextractor.app.ui.InteractiveWebViewDialogContent
import com.videoextractor.app.ui.MainScreen
import com.videoextractor.app.ui.MainScreenContent
import com.videoextractor.app.ui.VideoExtractorTheme
import com.videoextractor.app.ui.VideoPlaybackDisplay
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Fast JVM Robolectric Compose semantics tests covering all 3 Android TalkBack flows
 * on MainScreen using offline fixture ExtractorUiState values.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h915dp-xxhdpi")
class MainScreenA11yTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private fun createViewModel(state: ExtractorUiState): ExtractorViewModel {
        val app = ApplicationProvider.getApplicationContext<Application>()
        return ExtractorViewModel(app).apply {
            setStateForTesting(state)
        }
    }

    private fun hasLiveRegion(mode: LiveRegionMode): SemanticsMatcher =
        SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, mode)

    private fun hasStateDescription(expected: String): SemanticsMatcher =
        SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, expected)

    private fun assertNotInsideLiveRegion(node: SemanticsNode) {
        var current: SemanticsNode? = node
        while (current != null) {
            assertNull(
                "Fallback button should not be a descendant of a liveRegion semantics node",
                current.config.getOrNull(SemanticsProperties.LiveRegion),
            )
            current = current.parent
        }
    }

    private fun sampleVideo(
        downloadRestriction: String? = null,
        ext: String = "mp4",
        thumbnailUrl: String? = null,
    ): ExtractedVideo = ExtractedVideo(
        title = "离线无障碍测试示例视频",
        directUrl = "https://cdn.example.invalid/sample.$ext",
        pageUrl = "https://example.invalid/video/123",
        platform = "演示平台",
        engine = "fixture",
        ext = ext,
        thumbnailUrl = thumbnailUrl,
        filesizeBytes = 4_200_000L,
        downloadRestriction = downloadRestriction,
    )

    private fun hasHeading(): SemanticsMatcher =
        SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)

    private fun hasNoLiveRegion(): SemanticsMatcher =
        SemanticsMatcher("has no LiveRegion") { node ->
            node.config.getOrNull(SemanticsProperties.LiveRegion) == null
        }

    @Test
    fun flow1_parseInputProgressAndErrorStatesExposeAccessibleSemantics() {
        val vm = createViewModel(ExtractorUiState(inputText = "https://example.invalid/video/123"))

        composeRule.setContent {
            VideoExtractorTheme {
                MainScreen(viewModel = vm)
            }
        }

        // Initial input controls
        composeRule.onNodeWithText("视频提取").assertIsDisplayed()
        ComposeA11yTestHelper.assertEditableInputPresent(composeRule, flowId = "android-flow1")
        ComposeA11yTestHelper.assertAccessibleButton(composeRule, "粘贴", flowId = "android-flow1")
        val clearBtn = composeRule.onNodeWithContentDescription("清空").assertIsDisplayed().assertHasClickAction()
        ComposeA11yTestHelper.assertMinimumTouchTarget(clearBtn, label = "清空", flowId = "android-flow1")
        ComposeA11yTestHelper.assertAccessibleButton(composeRule, "提取视频", flowId = "android-flow1")
        val moreBtn = composeRule.onNodeWithContentDescription("更多操作").assertIsDisplayed().assertHasClickAction()
        ComposeA11yTestHelper.assertMinimumTouchTarget(moreBtn, label = "更多操作", flowId = "android-flow1")
        ComposeA11yTestHelper.auditTraversalAndHeadings(composeRule, flowId = "android-flow1", stateName = "initial")
        composeRule.runOnIdle {
            ComposeA11yTestHelper.auditViewHierarchyWithAtf(
                rootView = composeRule.activity.window.decorView,
                flowId = "android-flow1",
                stateName = "initial",
                allowlist = setOf("SpeakableTextPresentCheck" to "AndroidComposeView"),
            )
        }

        // Parsing in-progress state
        composeRule.runOnIdle {
            vm.setStateForTesting(
                ExtractorUiState(
                    inputText = "https://example.invalid/video/123",
                    isParsing = true,
                    stageMessage = "正在识别链接…",
                )
            )
        }
        composeRule.onNodeWithContentDescription("视频解析进度")
            .assertIsDisplayed()
            .assert(hasStateDescription("正在识别链接…"))
        composeRule.onNodeWithText("正在识别链接…").assertIsDisplayed()
        composeRule.onNode(hasLiveRegion(LiveRegionMode.Polite))
            .assert(hasContentDescription("正在识别链接…"))
        ComposeA11yTestHelper.auditLiveRegions(composeRule, flowId = "android-flow1", stateName = "parsing")

        // Stage transition updates both progress stateDescription and mounted polite announcer
        composeRule.runOnIdle {
            vm.setStateForTesting(
                ExtractorUiState(
                    inputText = "https://example.invalid/video/123",
                    isParsing = true,
                    stageMessage = "正在获取视频流…",
                )
            )
        }
        composeRule.onNodeWithContentDescription("视频解析进度")
            .assertIsDisplayed()
            .assert(hasStateDescription("正在获取视频流…"))
        composeRule.onNode(hasLiveRegion(LiveRegionMode.Polite))
            .assert(hasContentDescription("正在获取视频流…"))

        // Failure state with browser fallback action
        composeRule.runOnIdle {
            vm.setStateForTesting(
                ExtractorUiState(
                    inputText = "https://example.invalid/video/123",
                    result = ExtractResult.Failure(
                        message = "离线示例解析失败",
                        pageUrl = "https://example.invalid/video/123",
                        allowBrowserFallback = true,
                    ),
                )
            )
        }
        composeRule.onNodeWithText("解析未成功").assertIsDisplayed()
        composeRule.onNodeWithText("离线示例解析失败").assertIsDisplayed()
        val failureFallback = ComposeA11yTestHelper.assertAccessibleButton(composeRule, "在内置浏览器打开嗅探", flowId = "android-flow1")
        assertNotInsideLiveRegion(failureFallback.fetchSemanticsNode())
        ComposeA11yTestHelper.auditLiveRegions(composeRule, flowId = "android-flow1", stateName = "failure")

        // NeedsAuth state
        composeRule.runOnIdle {
            vm.setStateForTesting(
                ExtractorUiState(
                    result = ExtractResult.NeedsAuth(
                        platform = "抖音",
                        pageUrl = "https://example.invalid/auth",
                        message = "需要完成风控验证",
                    ),
                )
            )
        }
        composeRule.onNodeWithText("抖音 需要登录或风控验证").assertIsDisplayed()
        val authFallback = ComposeA11yTestHelper.assertAccessibleButton(composeRule, "在内置浏览器打开", flowId = "android-flow1")
        assertNotInsideLiveRegion(authFallback.fetchSemanticsNode())

        // Blocked state
        composeRule.runOnIdle {
            vm.setStateForTesting(
                ExtractorUiState(
                    result = ExtractResult.Blocked("不支持会员/DRM 平台"),
                )
            )
        }
        composeRule.onNodeWithText("不支持该平台").assertIsDisplayed()
        composeRule.onNodeWithText("不支持会员/DRM 平台").assertIsDisplayed()
    }

    @Test
    fun flow1_shareAndPasteConfirmViaSnackbarWithoutStealingFocus() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = ExtractorViewModel(
            application = app,
            extractAction = { _, _ -> error("Should not auto-start extraction") },
            observeDownloads = false,
        )

        composeRule.setContent {
            VideoExtractorTheme {
                MainScreen(viewModel = vm)
            }
        }

        // Share intent confirmation without moving focus
        composeRule.runOnIdle {
            vm.onSharedTextReceived("  https://example.invalid/shared/1  ")
        }
        composeRule.waitForIdle()
        assertEquals("https://example.invalid/shared/1", vm.state.value.inputText)
        composeRule.onNodeWithText("已接收分享链接").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("视频、图片链接或分享口令").assertIsNotFocused()

        // Clipboard paste confirmation
        val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("url", "https://example.invalid/pasted/2"))
        composeRule.onNodeWithText("粘贴").performClick()
        composeRule.waitForIdle()
        assertEquals("https://example.invalid/pasted/2", vm.state.value.inputText)
        composeRule.onNodeWithText("已粘贴剪贴板内容").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("视频、图片链接或分享口令").assertIsNotFocused()
    }

    @Test
    fun updateCheckIsReachableFromMainMenuAndShowsAvailableVersion() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = ExtractorViewModel(
            application = app,
            extractAction = { _, _ -> error("Update checking should not start extraction") },
            observeDownloads = false,
            checkForUpdate = {
                AppUpdate("1.3.3", "https://github.com/652036/video-extractor/releases/download/v1.3.3/video-extractor-android.apk")
            },
        )
        composeRule.setContent {
            VideoExtractorTheme { MainScreen(viewModel = vm) }
        }

        composeRule.onNodeWithContentDescription("更多操作").performClick()
        composeRule.onNodeWithText("清除登录态").assertIsDisplayed()
        composeRule.onNodeWithText("检查更新").performClick()
        composeRule.onNodeWithText("可下载新版 v1.3.3。", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("下载更新").assertIsDisplayed()
        composeRule.onNodeWithText("关闭").performClick()
        composeRule.onNodeWithText("视频提取").assertIsDisplayed()
    }

    @Test
    fun flow2_previewControlsAndPreviewOnlyRestrictionsExposeAccessibleLabels() {
        val video = sampleVideo(thumbnailUrl = "https://cdn.example.invalid/thumb.jpg")
        val vm = createViewModel(
            ExtractorUiState(
                inputText = video.pageUrl,
                elapsedSeconds = 0.8,
                result = ExtractResult.Success(video),
                previewEnabled = false,
            )
        )

        composeRule.setContent {
            VideoExtractorTheme {
                MainScreen(viewModel = vm)
            }
        }

        // Metadata and on-demand preview trigger
        composeRule.onNodeWithText("提取成功").assertIsDisplayed()
        composeRule.onNode(hasLiveRegion(LiveRegionMode.Polite))
            .assert(hasContentDescription("提取成功，${video.platform}，${video.title}"))
        composeRule.onAllNodesWithText(video.title).assertCountEquals(1)
        composeRule.onAllNodesWithContentDescription(video.title).assertCountEquals(0)
        composeRule.onNodeWithText(video.title).assertIsDisplayed()
        composeRule.onNodeWithText("演示平台 · MP4", substring = true).assertIsDisplayed()
        ComposeA11yTestHelper.assertAccessibleButton(composeRule, "在线播放", flowId = "android-flow2")
        ComposeA11yTestHelper.assertAccessibleButton(composeRule, "保存到相册", flowId = "android-flow2")
        ComposeA11yTestHelper.assertAccessibleButton(composeRule, "复制直链", flowId = "android-flow2")
        ComposeA11yTestHelper.auditTraversalAndHeadings(composeRule, flowId = "android-flow2", stateName = "preview-ready")

        // Preview-only HLS stream disables download button and announces restriction reason
        val hlsVideo = sampleVideo(ext = "m3u8")
        composeRule.runOnIdle {
            vm.setStateForTesting(
                ExtractorUiState(
                    inputText = hlsVideo.pageUrl,
                    result = ExtractResult.Success(hlsVideo),
                    previewEnabled = false,
                )
            )
        }
        composeRule.onNodeWithText("当前资源仅供预览").assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithText("HLS 分段流", substring = true).assertIsDisplayed()
        ComposeA11yTestHelper.recordFinding(
            flowId = "android-flow2",
            checkName = "Preview-only HLS resource announces disabled download state",
            wcagCriteria = listOf("SC 4.1.2"),
            status = "passed",
            details = "Verified disabled '当前资源仅供预览' button and HLS explanation text",
        )
    }

    @Test
    fun flow2_previewEnabledInflatesVideoPlaybackDisplayWithAccessibleControls() {
        val offlineVideo = sampleVideo().copy(
            directUrl = "file:///nonexistent/offline_a11y_fixture.mp4",
        )
        val vm = createViewModel(
            ExtractorUiState(
                inputText = offlineVideo.pageUrl,
                elapsedSeconds = 0.6,
                result = ExtractResult.Success(offlineVideo),
                previewEnabled = true,
            )
        )

        composeRule.setContent {
            VideoExtractorTheme {
                MainScreen(viewModel = vm)
            }
        }

        ComposeA11yTestHelper.assertAccessibleButton(composeRule, "关闭预览", flowId = "android-flow2-preview")

        composeRule.runOnIdle {
            val playerView = composeRule.activity.findViewById<PlayerView>(R.id.video_player)
            assertNotNull("Expected PlayerView to be inflated when previewEnabled = true", playerView)
            playerView.showController()

            val speedButton = playerView.findViewById<Button>(R.id.playback_speed)
            val fullscreenButton = playerView.findViewById<ImageButton>(R.id.playback_fullscreen)
            assertNotNull("Expected playback_speed button in video_playback_controls.xml", speedButton)
            assertNotNull("Expected playback_fullscreen button in video_playback_controls.xml", fullscreenButton)

            assertEquals("播放速度 1×", speedButton.contentDescription?.toString())
            assertEquals("全屏", fullscreenButton.contentDescription?.toString())
            ComposeA11yTestHelper.recordFinding(
                flowId = "android-flow2-preview",
                checkName = "VideoPlaybackDisplay playback_speed and playback_fullscreen expose content descriptions",
                wcagCriteria = listOf("SC 4.1.2"),
                status = "passed",
                details = "Verified playback_speed='播放速度 1×' and playback_fullscreen='全屏'",
            )

            ComposeA11yTestHelper.assertViewMinimumTouchTarget(
                view = speedButton,
                label = "playback_speed",
                flowId = "android-flow2-preview",
            )
            ComposeA11yTestHelper.assertViewMinimumTouchTarget(
                view = fullscreenButton,
                label = "playback_fullscreen",
                flowId = "android-flow2-preview",
            )

            // Media3 internal timebar/seek controls populate labels dynamically or via AccessibilityNodeInfo.
            ComposeA11yTestHelper.auditViewHierarchyWithAtf(
                rootView = playerView,
                flowId = "android-flow2-preview",
                stateName = "video-playback-controls",
                allowlist = setOf(
                    "SpeakableTextPresentCheck" to "exo_progress",
                    "SpeakableTextPresentCheck" to "exo_rew_with_amount",
                    "SpeakableTextPresentCheck" to "exo_ffwd_with_amount",
                ),
            )
        }
    }

    @Test
    fun flow2_playbackErrorExposesAssertiveLiveRegionAndHidesPlayerFromA11y() {
        val player = composeRule.runOnIdle { ExoPlayer.Builder(composeRule.activity).build() }
        val errorMessage = "预览加载失败 (ERROR_CODE_IO_UNSPECIFIED)。离线无障碍测试错误"

        composeRule.setContent {
            DisposableEffect(player) { onDispose { player.release() } }
            VideoExtractorTheme {
                VideoPlaybackDisplay(
                    player = player,
                    videoSize = VideoSize.UNKNOWN,
                    speed = 1f,
                    isFullscreen = false,
                    isTouchExplorationEnabled = true,
                    playbackError = errorMessage,
                    onSpeedChange = {},
                    onFullscreenChange = {},
                    modifier = Modifier.size(360.dp, 202.dp),
                )
            }
        }

        composeRule.onNodeWithText(errorMessage).assertIsDisplayed()
        composeRule.onNode(hasLiveRegion(LiveRegionMode.Assertive)).assertIsDisplayed()
        ComposeA11yTestHelper.auditLiveRegions(
            rule = composeRule,
            flowId = "android-flow2-preview",
            stateName = "playback-error",
        )
        composeRule.runOnIdle {
            val playerView = composeRule.activity.findViewById<PlayerView>(R.id.video_player)
            assertNotNull("Expected PlayerView to remain attached under error overlay", playerView)
            assertEquals(
                View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS,
                playerView.importantForAccessibility,
            )
            ComposeA11yTestHelper.recordFinding(
                flowId = "android-flow2-preview",
                checkName = "Playback error exposes assertive live region and hides underlying PlayerView",
                wcagCriteria = listOf("SC 4.1.3", "SC 4.1.2"),
                status = "passed",
                details = "Verified LiveRegionMode.Assertive and IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS",
            )
        }
    }

    @Test
    fun flow1_shareIntentPopulatesInputAndPreservesAccessibleSemantics() {
        val sharedUrl = "https://example.invalid/shared/video/42"
        val context = ApplicationProvider.getApplicationContext<Application>()
        val shareIntent = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_SEND
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "  $sharedUrl  ")
        }

        ActivityScenario.launch<MainActivity>(shareIntent).use { scenario ->
            scenario.onActivity { activity ->
                val vm = ViewModelProvider(activity)[ExtractorViewModel::class.java]
                assertEquals(sharedUrl, vm.state.value.inputText)
                assertNull("Expected MainActivity to consume ACTION_SEND intent action", activity.intent.action)
                ComposeA11yTestHelper.auditViewHierarchyWithAtf(
                    rootView = activity.window.decorView,
                    flowId = "android-share-intent",
                    stateName = "action-send-launch",
                    allowlist = setOf("SpeakableTextPresentCheck" to "AndroidComposeView"),
                )
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithText(sharedUrl).assertIsDisplayed()
            ComposeA11yTestHelper.assertEditableInputPresent(composeRule, flowId = "android-share-intent")
            val clearBtn = composeRule.onNodeWithContentDescription("清空").assertIsDisplayed().assertHasClickAction()
            ComposeA11yTestHelper.assertMinimumTouchTarget(clearBtn, label = "清空", flowId = "android-share-intent")
            ComposeA11yTestHelper.assertAccessibleButton(composeRule, "提取视频", flowId = "android-share-intent")
        }
        ComposeA11yTestHelper.recordFinding(
            flowId = "android-share-intent",
            checkName = "Intent.ACTION_SEND (text/plain) populates input and preserves accessible controls",
            wcagCriteria = listOf("SC 4.1.2"),
            status = "passed",
            details = "Launched MainActivity with ACTION_SEND and verified populated URL and controls",
        )
    }

    @Test
    fun flow3_downloadProgressCompletionAndFailureStatesExposeAccessibleStatus() {
        // This flow asserts the enabled notification copy after MainScreen's first resume.
        val app = ApplicationProvider.getApplicationContext<Application>()
        org.robolectric.Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val video = sampleVideo()
        val vm = createViewModel(
            ExtractorUiState(
                inputText = video.pageUrl,
                result = ExtractResult.Success(video),
                downloadState = DownloadState.Downloading(
                    progress = 0.45f,
                    bytesRead = 1_890_000L,
                    totalBytes = 4_200_000L,
                    speedBytesPerSec = 512_000L,
                    threads = 4,
                    stage = "下载中",
                ),
            )
        )

        composeRule.setContent {
            VideoExtractorTheme {
                MainScreen(viewModel = vm)
            }
        }

        // Downloading state
        ComposeA11yTestHelper.assertAccessibleButton(composeRule, "取消下载", flowId = "android-flow3")
        composeRule.onNodeWithContentDescription("下载中 25%")
            .assert(hasLiveRegion(LiveRegionMode.Polite))
        composeRule.onAllNodesWithText("下载中 25%")
            .assertCountEquals(0)
        composeRule.onNodeWithText("下载中 45%", substring = true)
            .assertIsDisplayed()
            .assert(hasNoLiveRegion())
        composeRule.onNodeWithText("已开启前台保活服务", substring = true).assertIsDisplayed()
        ComposeA11yTestHelper.auditLiveRegions(composeRule, flowId = "android-flow3", stateName = "downloading")

        // Saved completion state
        composeRule.runOnIdle {
            vm.setStateForTesting(
                ExtractorUiState(
                    inputText = video.pageUrl,
                    result = ExtractResult.Success(video),
                    downloadState = DownloadState.Saved(
                        displayName = "sample_accessible_video.mp4",
                        uriString = "content://media/external/video/media/42",
                    ),
                )
            )
        }
        composeRule.onNodeWithText("已保存到相册 (Movies/VideoExtractor)")
            .assertIsDisplayed()
            .assert(hasLiveRegion(LiveRegionMode.Polite))
        composeRule.onNodeWithText("sample_accessible_video.mp4").assertIsDisplayed()
        ComposeA11yTestHelper.assertAccessibleButton(composeRule, "打开", flowId = "android-flow3")
            .assert(hasNoLiveRegion())
        ComposeA11yTestHelper.auditLiveRegions(composeRule, flowId = "android-flow3", stateName = "saved")

        // Download failure state
        composeRule.runOnIdle {
            vm.setStateForTesting(
                ExtractorUiState(
                    inputText = video.pageUrl,
                    result = ExtractResult.Success(video),
                    downloadState = DownloadState.Failed("离线模拟下载失败"),
                )
            )
        }
        composeRule.onNodeWithText("离线模拟下载失败").assertIsDisplayed()
        ComposeA11yTestHelper.auditLiveRegions(composeRule, flowId = "android-flow3", stateName = "download-failed")

        // Download cancelled state (polite live region, WCAG 2.2 SC 4.1.3 / ARIA22)
        composeRule.runOnIdle {
            vm.setStateForTesting(
                ExtractorUiState(
                    inputText = video.pageUrl,
                    result = ExtractResult.Success(video),
                    downloadState = DownloadState.Cancelled(),
                )
            )
        }
        composeRule.onNodeWithText("已取消下载并清理临时文件")
            .assertIsDisplayed()
            .assert(hasLiveRegion(LiveRegionMode.Polite))
        ComposeA11yTestHelper.auditLiveRegions(composeRule, flowId = "android-flow3", stateName = "download-cancelled")
    }

    @Test
    fun flow2_downloadCurrentDisablingPreviewDoesNotStealFocusToPreviewButton() {
        val video = sampleVideo()
        val vm = createViewModel(
            ExtractorUiState(
                inputText = video.pageUrl,
                result = ExtractResult.Success(video),
                previewEnabled = false,
            )
        )

        composeRule.setContent {
            VideoExtractorTheme {
                MainScreen(viewModel = vm)
            }
        }

        // User explicitly opens inline preview.
        composeRule.onNodeWithText("在线播放").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("关闭预览").assertIsDisplayed()

        // Starting download disables preview programmatically; focus must NOT jump back to "在线播放".
        composeRule.runOnIdle {
            vm.downloadCurrent()
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("在线播放")
            .assertIsDisplayed()
            .assertIsNotFocused()

        // Explicitly opening and then closing preview via user taps still restores focus to "在线播放".
        composeRule.onNodeWithText("在线播放").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("关闭预览").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("在线播放")
            .assertIsDisplayed()
            .assertIsFocused()

        ComposeA11yTestHelper.recordFinding(
            flowId = "android-flow2",
            checkName = "downloadCurrent() disabling preview does not steal focus back to preview button",
            wcagCriteria = listOf("SC 2.4.3"),
            status = "passed",
            details = "Verified one-shot preview focus transition ignores programmatic preview shutdown during download",
        )
    }

    @Test
    fun flow3_downloadButtonRetainsFocusAcrossDownloadStateTransitions() {
        val video = sampleVideo()
        var uiState by mutableStateOf(
            ExtractorUiState(
                inputText = video.pageUrl,
                result = ExtractResult.Success(video),
                downloadState = DownloadState.Idle,
            )
        )
        val downloadingState = DownloadState.Downloading(
            progress = 0.35f,
            bytesRead = 1_470_000L,
            totalBytes = 4_200_000L,
            speedBytesPerSec = 512_000L,
            threads = 4,
            stage = "下载中",
        )

        composeRule.setContent {
            VideoExtractorTheme {
                MainScreenContent(
                    state = uiState,
                    onDownload = {
                        uiState = uiState.copy(downloadState = downloadingState)
                    },
                    onCancelDownload = {
                        uiState = uiState.copy(downloadState = DownloadState.Cancelled())
                    },
                )
            }
        }

        // Focus the download button and start downloading; focus must stay on the unified button.
        composeRule.onNodeWithText("保存到相册")
            .performScrollTo()
            .performSemanticsAction(SemanticsActions.RequestFocus)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("保存到相册").assertIsFocused()

        composeRule.onNodeWithText("保存到相册").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("取消下载")
            .assertIsDisplayed()
            .assertIsFocused()
        composeRule.onNodeWithText("在线播放").assertIsNotFocused()

        // Cancel downloading; focus must stay on the unified button as its label returns to "保存到相册".
        composeRule.onNodeWithText("取消下载").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("保存到相册")
            .assertIsDisplayed()
            .assertIsFocused()
        composeRule.onNodeWithText("在线播放").assertIsNotFocused()

        // Start downloading again and complete asynchronously (Saved); focus stays anchored.
        composeRule.onNodeWithText("保存到相册").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("取消下载").assertIsFocused()

        composeRule.runOnIdle {
            uiState = uiState.copy(
                downloadState = DownloadState.Saved(
                    displayName = "focus_test.mp4",
                    uriString = "content://media/external/video/media/99",
                )
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("保存到相册")
            .assertIsDisplayed()
            .assertIsFocused()
        composeRule.onNodeWithText("在线播放").assertIsNotFocused()

        // Start downloading again and fail asynchronously (Failed); focus stays anchored.
        composeRule.onNodeWithText("保存到相册").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("取消下载").assertIsFocused()

        composeRule.runOnIdle {
            uiState = uiState.copy(downloadState = DownloadState.Failed("离线模拟下载失败"))
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("保存到相册")
            .assertIsDisplayed()
            .assertIsFocused()
        composeRule.onNodeWithText("在线播放").assertIsNotFocused()

        ComposeA11yTestHelper.recordFinding(
            flowId = "android-flow3",
            checkName = "Unified download button retains focus across Idle, Downloading, Cancelled, Saved, and Failed transitions",
            wcagCriteria = listOf("SC 2.4.3"),
            status = "passed",
            details = "Verified persistent OutlinedButton retains focus across all download states without jumping to '在线播放'",
        )
    }

    @Test
    fun flow1_clearInputRestoresUrlFieldFocusAndAnnouncesClearedStateWhenIdle() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val video = sampleVideo()
        val vm = ExtractorViewModel(
            application = app,
            extractAction = { _, _ -> ExtractResult.Failure("离线测试未执行") },
            observeDownloads = false,
            cleanupStaleTempFilesAction = {},
        ).apply {
            setStateForTesting(
                ExtractorUiState(
                    inputText = video.pageUrl,
                    result = ExtractResult.Success(video),
                    downloadState = DownloadState.Idle,
                )
            )
        }

        composeRule.setContent {
            VideoExtractorTheme {
                MainScreen(viewModel = vm)
            }
        }

        // Focus and activate the trailing clear button while idle.
        composeRule.onNodeWithContentDescription("清空")
            .performSemanticsAction(SemanticsActions.RequestFocus)
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("清空").performClick()
        composeRule.waitForIdle()

        assertEquals("", vm.state.value.inputText)
        assertNull(vm.state.value.result)
        composeRule.onAllNodesWithContentDescription("清空").assertCountEquals(0)
        composeRule.onNodeWithContentDescription("视频、图片链接或分享口令").assertIsFocused()
        composeRule.onNode(hasLiveRegion(LiveRegionMode.Polite))
            .assert(hasContentDescription("已清空链接"))

        // Editing the URL input clears the idle clear announcement so it won't replay.
        composeRule.onNodeWithContentDescription("视频、图片链接或分享口令")
            .performTextInput("https://example.invalid/new")
        composeRule.waitForIdle()
        composeRule.onNode(hasLiveRegion(LiveRegionMode.Polite))
            .assert(hasContentDescription(""))

        // Clearing again re-emits the polite announcement, and starting extraction clears it.
        composeRule.onNodeWithContentDescription("清空").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("视频、图片链接或分享口令").assertIsFocused()
        composeRule.onNode(hasLiveRegion(LiveRegionMode.Polite))
            .assert(hasContentDescription("已清空链接"))

        composeRule.onNodeWithText("提取视频").performClick()
        composeRule.waitForIdle()
        composeRule.onNode(hasLiveRegion(LiveRegionMode.Polite))
            .assert(hasContentDescription(""))

        ComposeA11yTestHelper.recordFinding(
            flowId = "android-flow1",
            checkName = "Clear button restores URL input focus and announces cleared state politely when idle",
            wcagCriteria = listOf("SC 2.4.3", "SC 4.1.3"),
            status = "passed",
            details = "Verified focus moves to URL OutlinedTextField and MountedLiveAnnouncer exposes '已清空链接' until input edit or new extraction",
        )
    }

    @Test
    fun flow3_clearInputDuringActiveDownloadPreservesCancellationSnackbarWithoutDuplicateAnnouncement() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val video = sampleVideo()
        var cancelInvoked = false
        val vm = ExtractorViewModel(
            application = app,
            extractAction = { _, _ -> error("Should not start extraction") },
            observeDownloads = false,
            cancelDownloadAction = { cancelInvoked = true },
            cleanupStaleTempFilesAction = {},
        ).apply {
            setStateForTesting(
                ExtractorUiState(
                    inputText = video.pageUrl,
                    result = ExtractResult.Success(video),
                    downloadState = DownloadState.Downloading(
                        progress = 0.5f,
                        bytesRead = 2_100_000L,
                        totalBytes = 4_200_000L,
                        speedBytesPerSec = 512_000L,
                        threads = 4,
                        stage = "下载中",
                    ),
                )
            )
        }

        composeRule.setContent {
            VideoExtractorTheme {
                MainScreen(viewModel = vm)
            }
        }

        composeRule.onNodeWithContentDescription("清空").performClick()
        composeRule.waitForIdle()

        assertTrue("Expected clearInput() to cancel active download", cancelInvoked)
        assertEquals("", vm.state.value.inputText)
        assertNull(vm.state.value.result)
        assertEquals(DownloadState.Idle, vm.state.value.downloadState)
        composeRule.onNodeWithContentDescription("视频、图片链接或分享口令").assertIsFocused()
        composeRule.onNodeWithText("已取消未完成的下载并清理临时文件").assertIsDisplayed()
        composeRule.onAllNodesWithContentDescription("已清空链接").assertCountEquals(0)
        composeRule.onNode(hasLiveRegion(LiveRegionMode.Polite) and hasContentDescription(""))
            .assertExists()

        ComposeA11yTestHelper.recordFinding(
            flowId = "android-flow3",
            checkName = "Clear button during active download restores focus and preserves cancellation snackbar without duplicate polite announcement",
            wcagCriteria = listOf("SC 2.4.3", "SC 4.1.3"),
            status = "passed",
            details = "Verified URL field focus restoration and cancellation snackbar without emitting '已清空链接'",
        )
    }

    @Test
    fun flow4_interactiveWebViewDialogExposesHeadingProgressAndPoliteCaptureBanner() {
        val video = sampleVideo()
        composeRule.setContent {
            VideoExtractorTheme {
                InteractiveWebViewDialogContent(
                    currentTitle = "内置浏览器嗅探",
                    loadProgress = 42,
                    capturedVideo = video,
                    onClose = {},
                    onReload = {},
                    onRetryExtract = {},
                    onCaptured = {},
                )
            }
        }

        composeRule.onNodeWithText("内置浏览器嗅探")
            .assertIsDisplayed()
            .assert(hasHeading())
        composeRule.onNodeWithContentDescription("网页加载进度")
            .assertIsDisplayed()
            .assert(hasStateDescription("42%"))
        composeRule.onNodeWithText("已捕获 ${video.platform} 视频候选，请预览确认")
            .assertIsDisplayed()
            .assert(hasLiveRegion(LiveRegionMode.Polite))
        ComposeA11yTestHelper.assertAccessibleButton(composeRule, "立即提取", flowId = "android-flow4")
            .assert(hasNoLiveRegion())
        ComposeA11yTestHelper.auditLiveRegions(composeRule, flowId = "android-flow4", stateName = "webview-captured")
        ComposeA11yTestHelper.auditTraversalAndHeadings(composeRule, flowId = "android-flow4", stateName = "webview-captured")
    }

    companion object {
        @JvmStatic
        @BeforeClass
        fun beforeAll() {
            ComposeA11yTestHelper.resetReport()
        }

        @JvmStatic
        @AfterClass
        fun afterAll() {
            ComposeA11yTestHelper.writeReports()
        }
    }
}
