package com.videoextractor.app.a11y

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.videoextractor.app.engine.AudioError
import com.videoextractor.app.engine.AudioSource
import com.videoextractor.app.ui.AudioDialog
import com.videoextractor.app.ui.AudioDialogContent
import com.videoextractor.app.ui.VideoExtractorTheme
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h915dp-xxhdpi")
class AudioDialogA11yTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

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

    private fun sampleAudioSource(
        title: String = "测试公开音频",
        isAudioOnly: Boolean = true,
        extension: String = "m4a",
    ): AudioSource = AudioSource(
        title = title,
        url = "https://cdn.example.invalid/audio.$extension",
        pageUrl = "https://example.invalid/post/1",
        platform = "demo",
        engine = "fixture",
        extension = extension,
        mime = "audio/mp4",
        isAudioOnly = isAudioOnly,
    )

    @Test
    fun loadingStateExposesHeadingProgressAndMountedDisabledControls() {
        composeRule.setContent {
            VideoExtractorTheme {
                AudioDialogContent(
                    source = null,
                    isLoading = true,
                    saving = false,
                    playing = false,
                    statusMessage = "正在解析音频…",
                )
            }
        }

        composeRule.onNodeWithText("提取音频")
            .assertIsDisplayed()
            .assert(hasHeading())

        composeRule.onNodeWithContentDescription("音频解析进度")
            .assertIsDisplayed()
            .assert(hasStateDescription("正在解析音频…"))

        composeRule.onNodeWithText("正在解析音频…")
            .assertIsDisplayed()
            .assert(hasLiveRegion(LiveRegionMode.Polite))

        val copyNode = composeRule.onNodeWithText("复制音频直链")
            .assertIsDisplayed()
            .assertIsNotEnabled()
            .fetchSemanticsNode()
        val saveNode = composeRule.onNodeWithContentDescription("保存音频")
            .assertIsDisplayed()
            .assertIsNotEnabled()
            .fetchSemanticsNode()
        val closeNode = composeRule.onNodeWithText("关闭")
            .assertIsDisplayed()
            .assertIsEnabled()
            .fetchSemanticsNode()

        assertNotInsideLiveRegion(copyNode)
        assertNotInsideLiveRegion(saveNode)
        assertNotInsideLiveRegion(closeNode)
    }

    @Test
    fun loadedStateExposesHeadingPreviewStateTouchTargetsAndControlsOutsideLiveRegions() {
        var playing by mutableStateOf(false)

        composeRule.setContent {
            VideoExtractorTheme {
                AudioDialogContent(
                    source = sampleAudioSource(),
                    isLoading = false,
                    saving = false,
                    playing = playing,
                    statusMessage = "demo · M4A · 纯音频直链",
                    onTogglePreview = { playing = !playing },
                )
            }
        }

        composeRule.onNodeWithText("测试公开音频")
            .assertIsDisplayed()
            .assert(hasHeading())

        composeRule.onNodeWithContentDescription("音频解析进度")
            .assertDoesNotExist()

        composeRule.onNodeWithText("demo · M4A · 纯音频直链")
            .assertIsDisplayed()
            .assert(hasLiveRegion(LiveRegionMode.Polite))

        val previewInteraction = composeRule.onNodeWithText("试听音频")
            .assertIsDisplayed()
            .assertIsEnabled()
            .assert(hasStateDescription("未播放"))
        val copyInteraction = composeRule.onNodeWithText("复制音频直链")
            .assertIsDisplayed()
            .assertIsEnabled()
        val saveInteraction = composeRule.onNodeWithContentDescription("保存音频")
            .assertIsDisplayed()
            .assertIsEnabled()
        val closeInteraction = composeRule.onNodeWithText("关闭")
            .assertIsDisplayed()
            .assertIsEnabled()

        ComposeA11yTestHelper.assertMinimumTouchTarget(previewInteraction, "试听音频", "audio-dialog")
        ComposeA11yTestHelper.assertMinimumTouchTarget(copyInteraction, "复制音频直链", "audio-dialog")
        ComposeA11yTestHelper.assertMinimumTouchTarget(saveInteraction, "保存音频", "audio-dialog")
        ComposeA11yTestHelper.assertMinimumTouchTarget(closeInteraction, "关闭", "audio-dialog")

        listOf(
            previewInteraction.fetchSemanticsNode(),
            copyInteraction.fetchSemanticsNode(),
            saveInteraction.fetchSemanticsNode(),
            closeInteraction.fetchSemanticsNode(),
        ).forEach(::assertNotInsideLiveRegion)

        // Toggling preview updates both label and stateDescription
        previewInteraction.performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("停止试听")
            .assertIsDisplayed()
            .assertIsEnabled()
            .assert(hasStateDescription("正在试听"))
    }

    @Test
    fun extractionPreviewSaveAndPermissionErrorsExposeAssertiveLiveRegionAndHeading() {
        var errorText by mutableStateOf<String?>("音频解析失败，请检查链接或网络")
        var currentSource by mutableStateOf<AudioSource?>(null)

        composeRule.setContent {
            VideoExtractorTheme {
                AudioDialogContent(
                    source = currentSource,
                    isLoading = false,
                    saving = false,
                    playing = false,
                    statusMessage = "",
                    errorMessage = errorText,
                )
            }
        }

        // Extraction failure
        composeRule.onNodeWithText("提取音频")
            .assertIsDisplayed()
            .assert(hasHeading())
        composeRule.onNodeWithText("音频解析失败，请检查链接或网络")
            .assertIsDisplayed()
            .assert(hasLiveRegion(LiveRegionMode.Assertive))
        composeRule.onNodeWithContentDescription("音频解析进度")
            .assertDoesNotExist()
        assertNotInsideLiveRegion(composeRule.onNodeWithText("复制音频直链").fetchSemanticsNode())
        assertNotInsideLiveRegion(composeRule.onNodeWithContentDescription("保存音频").fetchSemanticsNode())
        assertNotInsideLiveRegion(composeRule.onNodeWithText("关闭").fetchSemanticsNode())

        // Preview failure
        composeRule.runOnIdle {
            currentSource = sampleAudioSource()
            errorText = "无法在线试听，可直接点击保存音频"
        }
        composeRule.onNodeWithText("测试公开音频")
            .assertIsDisplayed()
            .assert(hasHeading())
        composeRule.onNodeWithText("无法在线试听，可直接点击保存音频")
            .assertIsDisplayed()
            .assert(hasLiveRegion(LiveRegionMode.Assertive))

        // Save failure
        composeRule.runOnIdle {
            errorText = "保存失败，请检查存储权限和剩余空间"
        }
        composeRule.onNodeWithText("保存失败，请检查存储权限和剩余空间")
            .assertIsDisplayed()
            .assert(hasLiveRegion(LiveRegionMode.Assertive))

        // Storage permission denial
        composeRule.runOnIdle {
            errorText = "需要存储权限才能保存音频"
        }
        composeRule.onNodeWithText("需要存储权限才能保存音频")
            .assertIsDisplayed()
            .assert(hasLiveRegion(LiveRegionMode.Assertive))
    }

    @Test
    fun savingStateExposesBusyStateDescriptionPoliteStatusAndDisablesConflictingControls() {
        composeRule.setContent {
            VideoExtractorTheme {
                AudioDialogContent(
                    source = sampleAudioSource(),
                    isLoading = false,
                    saving = true,
                    playing = false,
                    statusMessage = "正在提取并保存音频…",
                )
            }
        }

        composeRule.onNodeWithText("正在提取并保存音频…")
            .assertIsDisplayed()
            .assert(hasLiveRegion(LiveRegionMode.Polite))

        composeRule.onNodeWithContentDescription("保存音频")
            .assertIsDisplayed()
            .assertIsNotEnabled()
            .assert(hasStateDescription("正在提取并保存音频"))

        composeRule.onNodeWithText("试听音频")
            .assertIsDisplayed()
            .assertIsNotEnabled()
        composeRule.onNodeWithText("复制音频直链")
            .assertIsDisplayed()
            .assertIsNotEnabled()
        composeRule.onNodeWithText("关闭")
            .assertIsDisplayed()
            .assertIsNotEnabled()
    }

    @Test
    fun repeatCopyAndSaveActionsClearAndReEmitMountedLiveAnnouncerWithoutFlicker() {
        var statusMessage by mutableStateOf("demo · M4A · 纯音频直链")
        var feedbackAnnouncement by mutableStateOf("")
        var feedbackEventId by mutableIntStateOf(0)

        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            VideoExtractorTheme {
                AudioDialogContent(
                    source = sampleAudioSource(),
                    isLoading = false,
                    saving = false,
                    playing = false,
                    statusMessage = statusMessage,
                    feedbackAnnouncement = feedbackAnnouncement,
                    feedbackEventId = feedbackEventId,
                    onCopy = {
                        statusMessage = "已复制音频直链"
                        feedbackAnnouncement = "已复制音频直链"
                        feedbackEventId += 1
                    },
                    onSave = {
                        statusMessage = "已保存至音乐目录 Music/VideoExtractor"
                        feedbackAnnouncement = "已保存至音乐目录 Music/VideoExtractor"
                        feedbackEventId += 1
                    },
                )
            }
        }
        composeRule.mainClock.advanceTimeByFrame()

        // First copy emits polite announcement via MountedLiveAnnouncer
        composeRule.onNodeWithText("复制音频直链").performClick()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithText("已复制音频直链")
            .assertIsDisplayed()
            .assert(hasNoLiveRegion())
        composeRule.onNode(hasLiveRegion(LiveRegionMode.Polite))
            .assert(hasContentDescription("已复制音频直链"))

        // Second identical copy clears for one frame then re-emits
        composeRule.onNodeWithText("复制音频直链").performClick()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithText("已复制音频直链").assertIsDisplayed()
        composeRule.onNode(hasLiveRegion(LiveRegionMode.Polite))
            .assert(hasContentDescription(""))

        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithText("已复制音频直链").assertIsDisplayed()
        composeRule.onNode(hasLiveRegion(LiveRegionMode.Polite))
            .assert(hasContentDescription("已复制音频直链"))

        // Repeat save confirmation also clears and re-emits
        composeRule.onNodeWithContentDescription("保存音频").performClick()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNode(hasLiveRegion(LiveRegionMode.Polite))
            .assert(hasContentDescription("已保存至音乐目录 Music/VideoExtractor"))

        composeRule.onNodeWithContentDescription("保存音频").performClick()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNode(hasLiveRegion(LiveRegionMode.Polite))
            .assert(hasContentDescription(""))

        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNode(hasLiveRegion(LiveRegionMode.Polite))
            .assert(hasContentDescription("已保存至音乐目录 Music/VideoExtractor"))
    }

    @Test
    fun statefulAudioDialogWithInjectedLambdasCoversLoadCopySaveAndErrorOffline() {
        val extractDeferred = CompletableDeferred<AudioSource>()
        val downloadDeferred = CompletableDeferred<File>()
        var failNextSave = false
        val copiedUrls = mutableListOf<String>()

        composeRule.setContent {
            VideoExtractorTheme {
                AudioDialog(
                    input = "https://example.invalid/audio/1",
                    onDismiss = {},
                    onCopy = { copiedUrls += it },
                    extractAudio = { _, _ -> extractDeferred.await() },
                    downloadAudio = { _, _, onStage ->
                        onStage("正在下载音频…")
                        if (failNextSave) {
                            throw IOException("disk full")
                        }
                        downloadDeferred.await()
                    },
                    saveAudioFile = { _, _, _ -> },
                )
            }
        }

        // Initial loading state
        composeRule.onNodeWithText("提取音频")
            .assertIsDisplayed()
            .assert(hasHeading())
        composeRule.onNodeWithContentDescription("音频解析进度")
            .assertIsDisplayed()
            .assert(hasStateDescription("正在解析音频…"))
        composeRule.onNodeWithText("复制音频直链").assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("保存音频").assertIsNotEnabled()

        // Complete extraction
        extractDeferred.complete(sampleAudioSource(title = "离线音频示例"))
        composeRule.waitForIdle()

        composeRule.onNodeWithText("离线音频示例")
            .assertIsDisplayed()
            .assert(hasHeading())
        composeRule.onNodeWithContentDescription("音频解析进度")
            .assertDoesNotExist()
        composeRule.onNodeWithText("demo · M4A · 纯音频直链")
            .assertIsDisplayed()
            .assert(hasLiveRegion(LiveRegionMode.Polite))
        composeRule.onNodeWithText("试听音频")
            .assertIsDisplayed()
            .assertIsEnabled()
            .assert(hasStateDescription("未播放"))
        composeRule.onNodeWithText("复制音频直链").assertIsEnabled()
        composeRule.onNodeWithContentDescription("保存音频").assertIsEnabled()

        // Copy direct URL
        composeRule.onNodeWithText("复制音频直链").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("https://cdn.example.invalid/audio.m4a"), copiedUrls)
        composeRule.onNodeWithText("已复制音频直链").assertIsDisplayed()
        composeRule.onNode(hasLiveRegion(LiveRegionMode.Polite))
            .assert(hasContentDescription("已复制音频直链"))

        // Start save -> in-progress state
        composeRule.onNodeWithContentDescription("保存音频").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("正在下载音频…")
            .assertIsDisplayed()
            .assert(hasLiveRegion(LiveRegionMode.Polite))
        composeRule.onNodeWithContentDescription("保存音频")
            .assertIsNotEnabled()
            .assert(hasStateDescription("正在提取并保存音频"))
        composeRule.onNodeWithText("试听音频").assertIsNotEnabled()
        composeRule.onNodeWithText("复制音频直链").assertIsNotEnabled()
        composeRule.onNodeWithText("关闭").assertIsNotEnabled()

        // Complete save -> polite confirmation
        val tempAudio = File.createTempFile("audio_a11y_test_", ".m4a")
        downloadDeferred.complete(tempAudio)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("已保存至音乐目录 Music/VideoExtractor").assertIsDisplayed()
        composeRule.onNode(hasLiveRegion(LiveRegionMode.Polite))
            .assert(hasContentDescription("已保存至音乐目录 Music/VideoExtractor"))

        // Second save fails -> assertive error
        failNextSave = true
        composeRule.onNodeWithContentDescription("保存音频").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("保存失败，请检查存储权限和剩余空间")
            .assertIsDisplayed()
            .assert(hasLiveRegion(LiveRegionMode.Assertive))
    }

    @Test
    fun statefulAudioDialogAnnouncesExtractionAudioErrorAssertively() {
        composeRule.setContent {
            VideoExtractorTheme {
                AudioDialog(
                    input = "https://example.invalid/no-audio",
                    onDismiss = {},
                    onCopy = {},
                    extractAudio = { _, _ -> throw AudioError("未发现可提取的公开音频") },
                    downloadAudio = { _, _, _ -> error("Should not download when extraction fails") },
                    saveAudioFile = { _, _, _ -> error("Should not save when extraction fails") },
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("提取音频")
            .assertIsDisplayed()
            .assert(hasHeading())
        composeRule.onNodeWithText("未发现可提取的公开音频")
            .assertIsDisplayed()
            .assert(hasLiveRegion(LiveRegionMode.Assertive))
        composeRule.onNodeWithContentDescription("音频解析进度")
            .assertDoesNotExist()
    }
}
