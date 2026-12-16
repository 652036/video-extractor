package com.videoextractor.app.a11y

import android.app.Dialog
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.ComponentDialog
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import com.videoextractor.app.ui.InteractiveWebViewDialog
import com.videoextractor.app.ui.VideoExtractorTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class InteractiveWebViewDialogA11yTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun findLatestDialog(): Dialog {
        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull("Expected InteractiveWebViewDialog to show a Dialog", dialog)
        return dialog!!
    }

    private fun findWebView(root: View): WebView? {
        if (root is WebView) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val found = findWebView(root.getChildAt(i))
                if (found != null) return found
            }
        }
        return null
    }

    private fun requireDialogWebView(): WebView {
        val dialog = findLatestDialog()
        val decorView = dialog.window?.decorView
        assertNotNull("Expected dialog decorView", decorView)
        val webView = findWebView(decorView!!)
        assertNotNull("Expected WebView inside InteractiveWebViewDialog", webView)
        return webView!!
    }

    private fun triggerDialogBack(dialog: Dialog) {
        composeRule.runOnIdle {
            if (dialog is ComponentDialog) {
                dialog.onBackPressedDispatcher.onBackPressed()
            } else {
                @Suppress("DEPRECATION")
                dialog.onBackPressed()
            }
        }
    }

    @Test
    fun toolbarReflowsUnwrapsInstructionTextAndPreserves48dpTargetsAt360dp200PercentFontScale() {
        composeRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density = baseDensity.density, fontScale = 2.0f),
            ) {
                VideoExtractorTheme {
                    InteractiveWebViewDialog(
                        initialUrl = "https://example.invalid/login",
                        onCaptured = {},
                        onDismiss = {},
                    )
                }
            }
        }

        val density = composeRule.density.density

        // Title renders with heading semantics
        val titleNode = composeRule.onNodeWithText("内置浏览器嗅探")
        titleNode.assertIsDisplayed()
        titleNode.assert(
            SemanticsMatcher("has Heading semantics") { node ->
                node.config.contains(SemanticsProperties.Heading)
            },
        )

        // Page titles come from the website. Bound their layout so the WebView retains space.
        val titleLayouts = mutableListOf<TextLayoutResult>()
        val readTitleLayout = titleNode.fetchSemanticsNode().config
            .getOrNull(SemanticsActions.GetTextLayoutResult)?.action
        assertTrue(readTitleLayout?.invoke(titleLayouts) == true)
        assertEquals(2, titleLayouts.first().layoutInput.maxLines)
        assertEquals(TextOverflow.Ellipsis, titleLayouts.first().layoutInput.overflow)

        // Instruction text is displayed and wraps without visual overflow / ellipsis
        val instructionText = "本地登录 Cookie 仅存于本机；播放视频即可自动嗅探"
        val instructionNode = composeRule.onNodeWithText(instructionText)
        instructionNode.assertIsDisplayed()
        val layoutResults = mutableListOf<TextLayoutResult>()
        val getTextLayoutAction = instructionNode.fetchSemanticsNode()
            .config
            .getOrNull(SemanticsActions.GetTextLayoutResult)
            ?.action
        assertNotNull("Expected GetTextLayoutResult semantics action on instruction text", getTextLayoutAction)
        assertTrue(getTextLayoutAction!!.invoke(layoutResults))
        assertTrue("Expected at least one TextLayoutResult", layoutResults.isNotEmpty())
        val layoutResult = layoutResults.first()
        assertEquals(
            "Instruction text should not cap maxLines to 1",
            Int.MAX_VALUE,
            layoutResult.layoutInput.maxLines,
        )
        assertTrue(
            "Instruction text should allow soft wrapping",
            layoutResult.layoutInput.softWrap,
        )
        assertFalse(
            "Instruction text should not use TextOverflow.Ellipsis",
            layoutResult.layoutInput.overflow == TextOverflow.Ellipsis,
        )
        assertFalse(
            "Instruction text should not overflow vertically at 360dp and 2.0x fontScale",
            layoutResult.didOverflowHeight,
        )
        for (line in 0 until layoutResult.lineCount) {
            assertFalse(
                "Line $line of instruction text should not be ellipsized",
                layoutResult.isLineEllipsized(line),
            )
        }

        // All four toolbar controls are displayed and meet 48dp touch targets
        val closeButton = composeRule.onNodeWithContentDescription("关闭").assertIsDisplayed()
        val backButton = composeRule.onNodeWithContentDescription("返回上一页")
            .assertIsDisplayed()
            .assertIsNotEnabled()
        val refreshButton = composeRule.onNodeWithContentDescription("刷新").assertIsDisplayed()
        val retryButton = composeRule.onNodeWithText("重试解析").assertIsDisplayed()

        listOf(
            "关闭" to closeButton,
            "返回上一页" to backButton,
            "刷新" to refreshButton,
            "重试解析" to retryButton,
        ).forEach { (label, interaction) ->
            val touchBounds = interaction.fetchSemanticsNode().touchBoundsInRoot
            val widthDp = touchBounds.width / density
            val heightDp = touchBounds.height / density
            assertTrue(
                "Expected '$label' touch target width >= 48dp, got ${widthDp}dp",
                widthDp >= 47.5f,
            )
            assertTrue(
                "Expected '$label' touch target height >= 48dp, got ${heightDp}dp",
                heightDp >= 47.5f,
            )
            assertTrue(
                "Expected '$label' to stay within 360dp viewport, right=${touchBounds.right / density}dp",
                touchBounds.right / density <= 360.5f,
            )
        }
    }

    @Test
    fun webViewEnablesPinchZoomWithoutLegacyZoomControls() {
        composeRule.setContent {
            VideoExtractorTheme {
                InteractiveWebViewDialog(
                    initialUrl = "https://example.invalid/login",
                    onCaptured = {},
                    onDismiss = {},
                )
            }
        }
        composeRule.waitForIdle()

        val webView = requireDialogWebView()
        assertTrue("Expected WebView supportZoom to be enabled", webView.settings.supportZoom())
        assertTrue("Expected WebView builtInZoomControls to be enabled", webView.settings.builtInZoomControls)
        assertFalse("Expected legacy displayZoomControls to be disabled", webView.settings.displayZoomControls)
    }

    @Test
    fun backNavigatesWebViewHistoryBeforeDismissingAndCloseAlwaysDismisses() {
        val dismissCalls = mutableListOf<Boolean>()

        composeRule.setContent {
            VideoExtractorTheme {
                InteractiveWebViewDialog(
                    initialUrl = "https://example.invalid/page1",
                    onCaptured = {},
                    onDismiss = { reExtract -> dismissCalls.add(reExtract) },
                )
            }
        }
        composeRule.waitForIdle()

        val dialog = findLatestDialog()
        val webView = requireDialogWebView()
        val shadowWebView = Shadows.shadowOf(webView)
        val client = shadowWebView.webViewClient
        assertNotNull("Expected WebViewClient to be attached", client)

        // Initially no back history: Back button disabled
        composeRule.onNodeWithContentDescription("返回上一页").assertIsNotEnabled()

        // Navigate to page 2 and page 3 so WebView has history
        composeRule.runOnIdle {
            shadowWebView.pushEntryToHistory("https://example.invalid/page1")
            shadowWebView.pushEntryToHistory("https://example.invalid/page2")
            client.onPageStarted(webView, "https://example.invalid/page2", null)
            client.doUpdateVisitedHistory(webView, "https://example.invalid/page2", false)
            client.onPageFinished(webView, "https://example.invalid/page2")

            shadowWebView.pushEntryToHistory("https://example.invalid/page3")
            client.onPageFinished(webView, "https://example.invalid/page3")
        }
        composeRule.waitForIdle()

        assertTrue("Expected WebView to have back history", webView.canGoBack())
        composeRule.onNodeWithContentDescription("返回上一页").assertIsEnabled()

        // Clicking toolbar Back steps back in WebView history without dismissing
        composeRule.onNodeWithContentDescription("返回上一页").performClick()
        composeRule.waitForIdle()
        assertEquals(0, dismissCalls.size)
        assertEquals(1, shadowWebView.goBackInvocations)
        assertTrue("Expected WebView to still have page1 in history", webView.canGoBack())

        // Dialog back / onDismissRequest steps back in WebView history instead of dismissing
        triggerDialogBack(dialog)
        composeRule.waitForIdle()
        assertEquals(0, dismissCalls.size)
        assertEquals(2, shadowWebView.goBackInvocations)
        assertFalse("Expected WebView to be back at root page", webView.canGoBack())
        composeRule.onNodeWithContentDescription("返回上一页").assertIsNotEnabled()

        // Dialog back when at root page dismisses with reExtract = false
        triggerDialogBack(dialog)
        composeRule.waitForIdle()
        assertEquals(listOf(false), dismissCalls)

        // Even with back history present, Close button always dismisses with reExtract = false
        composeRule.runOnIdle {
            shadowWebView.pushEntryToHistory("https://example.invalid/page2")
            client.doUpdateVisitedHistory(webView, "https://example.invalid/page2", false)
        }
        composeRule.waitForIdle()
        assertTrue(webView.canGoBack())
        composeRule.onNodeWithContentDescription("返回上一页").assertIsEnabled()

        composeRule.onNodeWithContentDescription("关闭").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(false, false), dismissCalls)

        // Retry button calls onDismiss(true)
        composeRule.onNodeWithText("重试解析").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(false, false, true), dismissCalls)
    }
}
