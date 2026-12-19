package com.videoextractor.app.a11y

import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.apps.common.testing.accessibility.framework.AccessibilityCheckPreset
import com.google.android.apps.common.testing.accessibility.framework.AccessibilityCheckResult.AccessibilityCheckResultType.ERROR
import com.google.android.apps.common.testing.accessibility.framework.Parameters
import com.google.android.apps.common.testing.accessibility.framework.uielement.AccessibilityHierarchyAndroid
import com.google.android.apps.common.testing.accessibility.framework.utils.contrast.BitmapImage
import com.videoextractor.app.MainActivity
import org.json.JSONArray
import org.json.JSONObject
import org.junit.AfterClass
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.Instant

/**
 * Instrumented Android Accessibility Test Framework (ATF) checks on MainActivity.
 * Verifies touch target sizes (SC 2.5.8), contrast (SC 1.4.3), and speakable text (SC 4.1.2)
 * on a real Android API 34 framework without calling external video platforms.
 */
@RunWith(AndroidJUnit4::class)
class MainActivityAtfTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun flow1_initialAndEmptyInputErrorPassAtfAudit() {
        composeRule.onNodeWithText("视频提取").assertIsDisplayed()
        auditCurrentScreen("视频提取")
        recordCheck("atf-flow1-initial", "passed", "Initial MainActivity root passed ATF checks")

        // Trigger offline validation error (empty input -> local failure card, no network)
        composeRule.onNodeWithText("提取视频").performScrollTo().performClick()
        composeRule.onNodeWithText("解析未成功").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("请先粘贴分享口令或视频链接").performScrollTo().assertIsDisplayed()
        auditCurrentScreen("解析未成功")
        recordCheck("atf-flow1-empty-error", "passed", "Empty-input inline error card passed ATF checks")
    }

    @Test
    fun flow2_overflowMenuAndClearCookiesKeepAccessibleHierarchy() {
        composeRule.onNodeWithContentDescription("更多操作").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("清除登录态").assertIsDisplayed().performClick()
        val confirmation = "已清除本地 WebView 登录 Cookie"
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithText(confirmation).fetchSemanticsNodes().isNotEmpty()
        }
        auditCurrentScreen(confirmation)
        recordCheck("atf-flow2-cookies", "passed", "Clear cookies snackbar state passed ATF checks")
    }

    private fun AccessibilityNodeInfo.containsLabel(label: String): Boolean =
        text?.contains(label) == true ||
            contentDescription?.contains(label) == true ||
            (0 until childCount).any { getChild(it)?.containsLabel(label) == true }

    private fun auditCurrentScreen(expectedText: String) {
        composeRule.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val automation = instrumentation.uiAutomation
        val context = instrumentation.targetContext
        // Compose controls are virtual accessibility nodes, not child Android Views.
        // Wait for the accessibility service to observe this state before running ATF.
        var matchedRoot: AccessibilityNodeInfo? = null
        composeRule.waitUntil(timeoutMillis = 5_000) {
            val candidate = automation.rootInActiveWindow
            if (candidate?.packageName == context.packageName && candidate.containsLabel(expectedText)) {
                matchedRoot = candidate
                true
            } else {
                false
            }
        }
        val root = requireNotNull(matchedRoot)
        val hierarchy = AccessibilityHierarchyAndroid.newBuilder(root, context)
            .setObtainCharacterLocations(true)
            .build()
        check(
            hierarchy.activeWindow.allViews.any {
                it.text?.toString()?.contains(expectedText) == true ||
                    it.contentDescription?.toString()?.contains(expectedText) == true
            }
        ) {
            "ATF hierarchy missing the expected Compose label: $expectedText"
        }
        val parameters = Parameters().apply {
            putScreenCapture(BitmapImage(requireNotNull(automation.takeScreenshot())))
        }
        val errors = AccessibilityCheckPreset.getAccessibilityHierarchyChecksForPreset(AccessibilityCheckPreset.LATEST)
            .flatMap { it.runCheckOnHierarchy(hierarchy, null, parameters) }
            .filter { it.type == ERROR }
        check(errors.isEmpty()) {
            errors.joinToString("\n") { "${it.sourceCheckClass.simpleName}: ${it.getMessage(java.util.Locale.US)}" }
        }
    }

    companion object {
        private val checkResults = mutableListOf<JSONObject>()

        private fun recordCheck(id: String, status: String, details: String) {
            checkResults.add(
                JSONObject().apply {
                    put("id", id)
                    put("status", status)
                    put("details", details)
                }
            )
        }

        @JvmStatic
        @BeforeClass
        fun resetReport() {
            checkResults.clear()
        }

        @JvmStatic
        @AfterClass
        fun writeAtfReport() {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val outDir = File(context.getExternalFilesDir(null), "a11y")
            outDir.mkdirs()
            val report = JSONObject().apply {
                put("surface", "android-instrumented-atf")
                put("generated_at", Instant.now().toString())
                put("checks", JSONArray(checkResults))
            }
            File(outDir, "android_atf_report.json").writeText(report.toString(2), Charsets.UTF_8)
        }
    }
}
