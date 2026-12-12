package com.videoextractor.app.a11y

import android.view.View
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.UiController
import androidx.test.espresso.ViewAction
import androidx.test.espresso.accessibility.AccessibilityChecks
import androidx.test.espresso.action.ViewActions.actionWithAssertions
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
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
        composeRule.onNodeWithText("公开视频提取").assertIsDisplayed()
        auditCurrentScreen()
        recordCheck("atf-flow1-initial", "passed", "Initial MainActivity root passed ATF checks")

        // Trigger offline validation error (empty input -> local failure card, no network)
        composeRule.onNodeWithText("提取视频").performClick()
        composeRule.onNodeWithText("解析未成功").assertIsDisplayed()
        composeRule.onNodeWithText("请先粘贴分享口令或视频链接").assertIsDisplayed()
        auditCurrentScreen()
        recordCheck("atf-flow1-empty-error", "passed", "Empty-input inline error card passed ATF checks")
    }

    @Test
    fun flow2_clearAndCookiesActionKeepAccessibleHierarchy() {
        composeRule.onNodeWithText("清空").assertIsDisplayed().performClick()
        auditCurrentScreen()
        recordCheck("atf-flow2-clear", "passed", "Clear action kept accessible root hierarchy")

        composeRule.onNodeWithText("清除登录态").assertIsDisplayed().performClick()
        auditCurrentScreen()
        recordCheck("atf-flow2-cookies", "passed", "Clear cookies snackbar state passed ATF checks")
    }

    private fun auditCurrentScreen() {
        onView(isRoot()).perform(
            actionWithAssertions(
                object : ViewAction {
                    override fun getConstraints() = isDisplayed()
                    override fun getDescription() = "Audit the current screen with ATF"
                    override fun perform(uiController: UiController, view: View) {
                        uiController.loopMainThreadUntilIdle()
                    }
                },
            ),
        )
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
        fun enableAccessibilityChecks() {
            checkResults.clear()
            AccessibilityChecks.enable()
                .setRunChecksFromRootView(true)
                .setThrowExceptionFor(
                    com.google.android.apps.common.testing.accessibility.framework.AccessibilityCheckResult.AccessibilityCheckResultType.ERROR
                )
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
