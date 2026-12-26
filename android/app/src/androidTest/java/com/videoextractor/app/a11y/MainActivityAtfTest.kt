package com.videoextractor.app.a11y

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.compose.ui.test.ComposeTimeoutException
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
        auditCurrentScreen(
            checkId = "atf-flow1-initial",
            expectedText = "视频提取",
            successDetails = "Initial MainActivity root passed ATF checks"
        )

        // Trigger offline validation error (empty input -> local failure card, no network)
        composeRule.onNodeWithText("提取视频").performScrollTo().performClick()
        composeRule.onNodeWithText("解析未成功").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("请先粘贴分享口令或视频链接").performScrollTo().assertIsDisplayed()
        auditCurrentScreen(
            checkId = "atf-flow1-empty-error",
            expectedText = "解析未成功",
            successDetails = "Empty-input inline error card passed ATF checks"
        )
    }

    @Test
    fun flow2_overflowMenuAndClearCookiesKeepAccessibleHierarchy() {
        composeRule.onNodeWithContentDescription("更多操作").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("清除登录态").assertIsDisplayed().performClick()
        val confirmation = "已清除本地 WebView 登录 Cookie"
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithText(confirmation).fetchSemanticsNodes().isNotEmpty()
        }
        auditCurrentScreen(
            checkId = "atf-flow2-cookies",
            expectedText = confirmation,
            successDetails = "Clear cookies snackbar state passed ATF checks"
        )
    }

    private fun AccessibilityNodeInfo.containsLabel(label: String): Boolean =
        text?.contains(label) == true ||
            contentDescription?.contains(label) == true ||
            (0 until childCount).any { getChild(it)?.containsLabel(label) == true }

    private fun AccessibilityNodeInfo.collectSampleLabels(
        limit: Int = 12,
        maxVisited: Int = 200
    ): List<String> {
        val labels = LinkedHashSet<String>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(this)
        var visited = 0
        while (queue.isNotEmpty() && labels.size < limit && visited < maxVisited) {
            val node = queue.removeFirst()
            visited++
            node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { labels.add(it) }
            if (labels.size < limit) {
                node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { labels.add(it) }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return labels.toList()
    }

    private fun windowTypeName(type: Int): String = when (type) {
        AccessibilityWindowInfo.TYPE_APPLICATION -> "APPLICATION"
        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "INPUT_METHOD"
        AccessibilityWindowInfo.TYPE_SYSTEM -> "SYSTEM"
        AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "ACCESSIBILITY_OVERLAY"
        AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> "SPLIT_SCREEN_DIVIDER"
        else -> "UNKNOWN($type)"
    }

    private fun findMatchingRoot(
        automation: UiAutomation,
        expectedPackage: String,
        expectedText: String
    ): AccessibilityNodeInfo? {
        for (window in automation.windows.orEmpty()) {
            if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val root = window.root ?: continue
            if (root.packageName?.toString() == expectedPackage && root.containsLabel(expectedText)) {
                return root
            }
        }
        val activeRoot = automation.rootInActiveWindow
        if (activeRoot?.packageName?.toString() == expectedPackage && activeRoot.containsLabel(expectedText)) {
            return activeRoot
        }
        return null
    }

    private fun buildWindowDiagnostics(
        automation: UiAutomation,
        expectedPackage: String,
        expectedText: String
    ): String {
        val windowsSummary = automation.windows.orEmpty().mapIndexed { index, window ->
            val root = window.root
            val pkg = root?.packageName?.toString() ?: "<null>"
            val labels = root?.collectSampleLabels().orEmpty()
            "#$index[type=${windowTypeName(window.type)}, pkg=$pkg, active=${window.isActive}, focused=${window.isFocused}, labels=$labels]"
        }
        val activeRoot = automation.rootInActiveWindow
        val activeSummary = if (activeRoot != null) {
            "pkg=${activeRoot.packageName?.toString() ?: "<null>"}, labels=${activeRoot.collectSampleLabels()}"
        } else {
            "<null>"
        }
        return "Timed out after $WINDOW_WAIT_TIMEOUT_MS ms waiting for interactive app window " +
            "(package=$expectedPackage, expectedText='$expectedText'). " +
            "windows(${windowsSummary.size})=${windowsSummary.joinToString("; ")}; " +
            "rootInActiveWindow=$activeSummary"
    }

    private fun auditCurrentScreen(
        checkId: String,
        expectedText: String,
        successDetails: String
    ) {
        try {
            composeRule.waitForIdle()
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val automation = instrumentation.uiAutomation
            val context = instrumentation.targetContext
            // Compose controls are virtual accessibility nodes, not child Android Views.
            // Wait for the accessibility service to observe this state before running ATF.
            var matchedRoot: AccessibilityNodeInfo? = null
            try {
                composeRule.waitUntil(timeoutMillis = WINDOW_WAIT_TIMEOUT_MS) {
                    val candidate = findMatchingRoot(automation, context.packageName, expectedText)
                    if (candidate != null) {
                        matchedRoot = candidate
                        true
                    } else {
                        false
                    }
                }
            } catch (e: ComposeTimeoutException) {
                throw AssertionError(
                    buildWindowDiagnostics(automation, context.packageName, expectedText),
                    e
                )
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
            recordCheck(checkId, "passed", successDetails)
        } catch (t: Throwable) {
            recordCheck(checkId, "failed", t.message ?: t.javaClass.simpleName)
            throw t
        }
    }

    companion object {
        private const val WINDOW_WAIT_TIMEOUT_MS = 15_000L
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
        fun setUpUiAutomationAndResetReport() {
            checkResults.clear()
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            automation.serviceInfo?.let { info ->
                info.flags = info.flags or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
                automation.serviceInfo = info
            }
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
