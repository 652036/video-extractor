package com.videoextractor.app.a11y

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import com.videoextractor.app.engine.ImageError
import com.videoextractor.app.engine.ImageFile
import com.videoextractor.app.engine.ImagePage
import com.videoextractor.app.ui.IMAGE_PAGINATION_FOCUS_TIMEOUT_MS
import com.videoextractor.app.ui.ImageDialog
import com.videoextractor.app.ui.ImageDialogContent
import com.videoextractor.app.ui.VideoExtractorTheme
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
class ImageDialogA11yTest {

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

    private fun sampleImage(
        index: Int = 1,
        width: Int = 1080,
        height: Int = 1920,
        mime: String = "image/png",
    ): ImageFile = ImageFile(
        url = "https://cdn.example.invalid/image-$index.png",
        mime = mime,
        bytes = byteArrayOf(1, 2, 3, 4),
        preview = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888),
        width = width,
        height = height,
    )

    @Test
    fun loadingStateExposesHeadingProgressAndMountedDisabledControls() {
        composeRule.setContent {
            VideoExtractorTheme {
                ImageDialogContent(
                    index = 0,
                    count = 0,
                    image = null,
                    isLoading = true,
                    saving = false,
                    statusMessage = "正在读取图片…",
                )
            }
        }

        composeRule.onNodeWithText("提取图片")
            .assertIsDisplayed()
            .assert(hasHeading())

        composeRule.onNodeWithContentDescription("图片加载进度")
            .assertIsDisplayed()
            .assert(hasStateDescription("正在读取图片…"))

        composeRule.onNodeWithText("正在读取图片…")
            .assertIsDisplayed()
            .assert(hasLiveRegion(LiveRegionMode.Polite))

        val copyNode = composeRule.onNodeWithText("复制图片直链")
            .assertIsDisplayed()
            .assertIsNotEnabled()
            .fetchSemanticsNode()
        val saveNode = composeRule.onNodeWithContentDescription("保存图片")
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
    fun loadedStateExposesHeadingPreviewAndControlsOutsideLiveRegions() {
        composeRule.setContent {
            VideoExtractorTheme {
                ImageDialogContent(
                    index = 0,
                    count = 3,
                    image = sampleImage(1),
                    isLoading = false,
                    saving = false,
                    statusMessage = "PNG · 1080 × 1920",
                )
            }
        }

        composeRule.onNodeWithText("图片 1 / 3")
            .assertIsDisplayed()
            .assert(hasHeading())

        composeRule.onNodeWithContentDescription("第 1 张图片预览")
            .assertIsDisplayed()

        composeRule.onNodeWithContentDescription("图片加载进度")
            .assertDoesNotExist()

        composeRule.onNodeWithText("PNG · 1080 × 1920")
            .assertIsDisplayed()
            .assert(hasLiveRegion(LiveRegionMode.Polite))

        val prevNode = composeRule.onNodeWithText("上一张")
            .assertIsDisplayed()
            .assertIsNotEnabled()
            .fetchSemanticsNode()
        val nextNode = composeRule.onNodeWithText("下一张")
            .assertIsDisplayed()
            .assertIsEnabled()
            .fetchSemanticsNode()
        val copyNode = composeRule.onNodeWithText("复制图片直链")
            .assertIsDisplayed()
            .assertIsEnabled()
            .fetchSemanticsNode()
        val saveNode = composeRule.onNodeWithContentDescription("保存图片")
            .assertIsDisplayed()
            .assertIsEnabled()
            .fetchSemanticsNode()
        val closeNode = composeRule.onNodeWithText("关闭")
            .assertIsDisplayed()
            .assertIsEnabled()
            .fetchSemanticsNode()

        listOf(prevNode, nextNode, copyNode, saveNode, closeNode).forEach(::assertNotInsideLiveRegion)
    }

    @Test
    fun extractionSaveAndPermissionErrorsExposeAssertiveLiveRegionAndHeading() {
        var errorText by mutableStateOf<String?>("页面未发现可提取图片")
        var loadedImage by mutableStateOf<ImageFile?>(null)
        var count by mutableIntStateOf(0)

        composeRule.setContent {
            VideoExtractorTheme {
                ImageDialogContent(
                    index = 0,
                    count = count,
                    image = loadedImage,
                    isLoading = false,
                    saving = false,
                    statusMessage = "",
                    errorMessage = errorText,
                )
            }
        }

        // Extraction failure
        composeRule.onNodeWithText("提取图片")
            .assertIsDisplayed()
            .assert(hasHeading())
        composeRule.onNodeWithText("页面未发现可提取图片")
            .assertIsDisplayed()
            .assert(hasLiveRegion(LiveRegionMode.Assertive))
        composeRule.onNodeWithContentDescription("图片加载进度")
            .assertDoesNotExist()
        assertNotInsideLiveRegion(composeRule.onNodeWithText("复制图片直链").fetchSemanticsNode())
        assertNotInsideLiveRegion(composeRule.onNodeWithContentDescription("保存图片").fetchSemanticsNode())
        assertNotInsideLiveRegion(composeRule.onNodeWithText("关闭").fetchSemanticsNode())

        // Save failure
        composeRule.runOnIdle {
            loadedImage = sampleImage(1)
            count = 1
            errorText = "保存失败，请检查相册权限和剩余空间"
        }
        composeRule.onNodeWithText("图片 1 / 1")
            .assertIsDisplayed()
            .assert(hasHeading())
        composeRule.onNodeWithText("保存失败，请检查相册权限和剩余空间")
            .assertIsDisplayed()
            .assert(hasLiveRegion(LiveRegionMode.Assertive))

        // Storage permission denial
        composeRule.runOnIdle {
            errorText = "需要存储权限才能保存图片到相册"
        }
        composeRule.onNodeWithText("需要存储权限才能保存图片到相册")
            .assertIsDisplayed()
            .assert(hasLiveRegion(LiveRegionMode.Assertive))
    }

    @Test
    fun savingStateExposesBusyStateDescriptionPoliteStatusAndDisablesConflictingControls() {
        composeRule.setContent {
            VideoExtractorTheme {
                ImageDialogContent(
                    index = 1,
                    count = 3,
                    image = sampleImage(2),
                    isLoading = false,
                    saving = true,
                    statusMessage = "正在保存图片…",
                )
            }
        }

        composeRule.onNodeWithText("正在保存图片…")
            .assertIsDisplayed()
            .assert(hasLiveRegion(LiveRegionMode.Polite))

        composeRule.onNodeWithContentDescription("保存图片")
            .assertIsDisplayed()
            .assertIsNotEnabled()
            .assert(hasStateDescription("正在保存图片"))

        composeRule.onNodeWithText("复制图片直链")
            .assertIsDisplayed()
            .assertIsNotEnabled()
        composeRule.onNodeWithText("上一张")
            .assertIsDisplayed()
            .assertIsNotEnabled()
        composeRule.onNodeWithText("下一张")
            .assertIsDisplayed()
            .assertIsNotEnabled()
        composeRule.onNodeWithText("关闭")
            .assertIsDisplayed()
            .assertIsNotEnabled()
    }

    @Test
    fun repeatCopyAndSaveActionsClearAndReEmitMountedLiveAnnouncerWithoutFlicker() {
        var statusMessage by mutableStateOf("PNG · 1080 × 1920")
        var feedbackAnnouncement by mutableStateOf("")
        var feedbackEventId by mutableIntStateOf(0)

        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            VideoExtractorTheme {
                ImageDialogContent(
                    index = 0,
                    count = 1,
                    image = sampleImage(1),
                    isLoading = false,
                    saving = false,
                    statusMessage = statusMessage,
                    feedbackAnnouncement = feedbackAnnouncement,
                    feedbackEventId = feedbackEventId,
                    onCopy = {
                        statusMessage = "已复制图片直链"
                        feedbackAnnouncement = "已复制图片直链"
                        feedbackEventId += 1
                    },
                    onSave = {
                        statusMessage = "已保存至相册 Pictures/VideoExtractor"
                        feedbackAnnouncement = "已保存至相册 Pictures/VideoExtractor"
                        feedbackEventId += 1
                    },
                )
            }
        }
        composeRule.mainClock.advanceTimeByFrame()

        // First copy click emits polite announcement via MountedLiveAnnouncer
        composeRule.onNodeWithText("复制图片直链").performClick()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithText("已复制图片直链")
            .assertIsDisplayed()
            .assert(hasNoLiveRegion())
        composeRule.onNode(hasLiveRegion(LiveRegionMode.Polite))
            .assert(hasContentDescription("已复制图片直链"))

        // Second identical copy click clears the announcer for one frame, then re-emits
        composeRule.onNodeWithText("复制图片直链").performClick()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithText("已复制图片直链")
            .assertIsDisplayed()
        composeRule.onNode(hasLiveRegion(LiveRegionMode.Polite))
            .assert(hasContentDescription(""))

        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithText("已复制图片直链")
            .assertIsDisplayed()
        composeRule.onNode(hasLiveRegion(LiveRegionMode.Polite))
            .assert(hasContentDescription("已复制图片直链"))

        // Repeat save confirmation also clears and re-emits across frames
        composeRule.onNodeWithContentDescription("保存图片").performClick()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNode(hasLiveRegion(LiveRegionMode.Polite))
            .assert(hasContentDescription("已保存至相册 Pictures/VideoExtractor"))

        composeRule.onNodeWithContentDescription("保存图片").performClick()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithText("已保存至相册 Pictures/VideoExtractor")
            .assertIsDisplayed()
        composeRule.onNode(hasLiveRegion(LiveRegionMode.Polite))
            .assert(hasContentDescription(""))

        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithText("已保存至相册 Pictures/VideoExtractor")
            .assertIsDisplayed()
        composeRule.onNode(hasLiveRegion(LiveRegionMode.Polite))
            .assert(hasContentDescription("已保存至相册 Pictures/VideoExtractor"))
    }

    @Test
    fun pageSwitchKeepsControlsMountedAndDisabledWhileLoadingNextImage() {
        var index by mutableIntStateOf(0)
        var image by mutableStateOf<ImageFile?>(sampleImage(1))
        var isLoading by mutableStateOf(false)
        var statusMessage by mutableStateOf("PNG · 1080 × 1920")

        composeRule.setContent {
            VideoExtractorTheme {
                ImageDialogContent(
                    index = index,
                    count = 3,
                    image = image,
                    isLoading = isLoading,
                    saving = false,
                    statusMessage = statusMessage,
                    onNext = {
                        index += 1
                        image = null
                        isLoading = true
                        statusMessage = "正在读取图片…"
                    },
                )
            }
        }

        composeRule.onNodeWithText("下一张").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("图片 2 / 3")
            .assertIsDisplayed()
            .assert(hasHeading())
        composeRule.onNodeWithContentDescription("图片加载进度")
            .assertIsDisplayed()
            .assert(hasStateDescription("正在读取图片…"))
        composeRule.onNodeWithText("上一张")
            .assertIsDisplayed()
            .assertIsEnabled()
        composeRule.onNodeWithText("下一张")
            .assertIsDisplayed()
            .assertIsEnabled()
        composeRule.onNodeWithText("复制图片直链")
            .assertIsDisplayed()
            .assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("保存图片")
            .assertIsDisplayed()
            .assertIsNotEnabled()
    }

    @Test
    fun paginationBoundaryMovesFocusToOppositeEnabledButton() {
        var index by mutableIntStateOf(1)

        composeRule.setContent {
            VideoExtractorTheme {
                ImageDialogContent(
                    index = index,
                    count = 3,
                    image = sampleImage(index + 1),
                    isLoading = false,
                    saving = false,
                    statusMessage = "PNG · 1080 × 1920",
                    onPrevious = { if (index > 0) index -= 1 },
                    onNext = { if (index + 1 < 3) index += 1 },
                )
            }
        }

        // Navigating to the first image (0) disables "上一张" and moves focus to "下一张"
        composeRule.onNodeWithText("上一张").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("上一张").assertIsNotEnabled()
        composeRule.onNodeWithText("下一张")
            .assertIsEnabled()
            .assertIsFocused()

        // Move to middle page, then to the last image (2): disables "下一张" and moves focus to "上一张"
        composeRule.onNodeWithText("下一张").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("下一张").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("下一张").assertIsNotEnabled()
        composeRule.onNodeWithText("上一张")
            .assertIsEnabled()
            .assertIsFocused()
    }

    @Test
    fun noOpPaginationCallbackDoesNotLeaveStickyFocusRequest() {
        var index by mutableIntStateOf(1)

        composeRule.setContent {
            VideoExtractorTheme {
                ImageDialogContent(
                    index = index,
                    count = 3,
                    image = sampleImage(index + 1),
                    isLoading = false,
                    saving = false,
                    statusMessage = "PNG · 1080 × 1920",
                    onPrevious = {}, // Intentionally does not change index
                    onNext = {},
                )
            }
        }

        composeRule.onNodeWithText("上一张").performClick()
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(IMAGE_PAGINATION_FOCUS_TIMEOUT_MS + 50L)
        composeRule.waitForIdle()

        // Move focus to "关闭", then change index programmatically; timed-out request must not steal focus to "下一张"
        composeRule.onNodeWithText("关闭").performSemanticsAction(SemanticsActions.RequestFocus)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("关闭").assertIsFocused()

        composeRule.runOnIdle { index = 0 }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("关闭").assertIsFocused()
        composeRule.onNodeWithText("下一张")
            .assertIsDisplayed()
            .assertIsNotFocused()
    }

    @Test
    fun statefulImageDialogWithInjectedLambdasCoversLoadCopySaveAndErrorOffline() {
        val pageDeferred = CompletableDeferred<ImagePage>()
        val img1Deferred = CompletableDeferred<ImageFile>()
        val img2Deferred = CompletableDeferred<ImageFile>()
        val save1Deferred = CompletableDeferred<Unit>()
        var failNextSave = false
        val copiedUrls = mutableListOf<String>()

        composeRule.setContent {
            VideoExtractorTheme {
                ImageDialog(
                    input = "https://example.invalid/post/1",
                    onDismiss = {},
                    onCopy = { copiedUrls += it },
                    extractPage = { pageDeferred.await() },
                    loadImage = { url ->
                        if (url.endsWith("1.png")) img1Deferred.await() else img2Deferred.await()
                    },
                    saveImageFile = { _, _ ->
                        if (failNextSave) {
                            throw IOException("disk full")
                        }
                        save1Deferred.await()
                    },
                )
            }
        }

        // Initial loading state
        composeRule.onNodeWithText("提取图片")
            .assertIsDisplayed()
            .assert(hasHeading())
        composeRule.onNodeWithContentDescription("图片加载进度")
            .assertIsDisplayed()
            .assert(hasStateDescription("正在读取图片…"))
        composeRule.onNodeWithText("复制图片直链").assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("保存图片").assertIsNotEnabled()

        // Complete extraction + first image load
        pageDeferred.complete(
            ImagePage(
                urls = listOf(
                    "https://cdn.example.invalid/image-1.png",
                    "https://cdn.example.invalid/image-2.png",
                ),
            ),
        )
        img1Deferred.complete(sampleImage(1, width = 800, height = 600))
        composeRule.waitForIdle()

        composeRule.onNodeWithText("图片 1 / 2")
            .assertIsDisplayed()
            .assert(hasHeading())
        composeRule.onNodeWithText("PNG · 800 × 600")
            .assertIsDisplayed()
            .assert(hasLiveRegion(LiveRegionMode.Polite))
        composeRule.onNodeWithText("复制图片直链").assertIsEnabled()
        composeRule.onNodeWithContentDescription("保存图片").assertIsEnabled()

        // Copy direct URL
        composeRule.onNodeWithText("复制图片直链").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("https://cdn.example.invalid/image-1.png"), copiedUrls)
        composeRule.onNodeWithText("已复制图片直链").assertIsDisplayed()
        composeRule.onNode(hasLiveRegion(LiveRegionMode.Polite))
            .assert(hasContentDescription("已复制图片直链"))

        // Start save -> in-progress state
        composeRule.onNodeWithContentDescription("保存图片").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("正在保存图片…")
            .assertIsDisplayed()
            .assert(hasLiveRegion(LiveRegionMode.Polite))
        composeRule.onNodeWithContentDescription("保存图片")
            .assertIsNotEnabled()
            .assert(hasStateDescription("正在保存图片"))
        composeRule.onNodeWithText("复制图片直链").assertIsNotEnabled()
        composeRule.onNodeWithText("下一张").assertIsNotEnabled()

        // Complete save -> polite confirmation
        save1Deferred.complete(Unit)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("已保存至相册 Pictures/VideoExtractor").assertIsDisplayed()
        composeRule.onNode(hasLiveRegion(LiveRegionMode.Polite))
            .assert(hasContentDescription("已保存至相册 Pictures/VideoExtractor"))

        // Second save fails -> assertive error
        failNextSave = true
        composeRule.onNodeWithContentDescription("保存图片").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("保存失败，请检查相册权限和剩余空间")
            .assertIsDisplayed()
            .assert(hasLiveRegion(LiveRegionMode.Assertive))

        // Navigate to last page (2 / 2): focus moves to "上一张" and controls remain mounted while loading
        composeRule.onNodeWithText("下一张").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("图片 2 / 2")
            .assertIsDisplayed()
            .assert(hasHeading())
        composeRule.onNodeWithContentDescription("图片加载进度")
            .assertIsDisplayed()
        composeRule.onNodeWithText("上一张")
            .assertIsEnabled()
            .assertIsFocused()
        composeRule.onNodeWithText("复制图片直链").assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("保存图片").assertIsNotEnabled()

        // Complete second image load
        img2Deferred.complete(sampleImage(2, width = 1200, height = 900))
        composeRule.waitForIdle()
        composeRule.onNodeWithText("PNG · 1200 × 900")
            .assertIsDisplayed()
            .assert(hasLiveRegion(LiveRegionMode.Polite))
    }

    @Test
    fun statefulImageDialogAnnouncesExtractionImageErrorAssertively() {
        composeRule.setContent {
            VideoExtractorTheme {
                ImageDialog(
                    input = "https://example.invalid/empty",
                    onDismiss = {},
                    onCopy = {},
                    extractPage = { throw ImageError("页面未包含可提取图片") },
                    loadImage = { error("Should not load image when extraction fails") },
                    saveImageFile = { _, _ -> error("Should not save when extraction fails") },
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("提取图片")
            .assertIsDisplayed()
            .assert(hasHeading())
        composeRule.onNodeWithText("页面未包含可提取图片")
            .assertIsDisplayed()
            .assert(hasLiveRegion(LiveRegionMode.Assertive))
        composeRule.onNodeWithContentDescription("图片加载进度")
            .assertDoesNotExist()
    }
}
