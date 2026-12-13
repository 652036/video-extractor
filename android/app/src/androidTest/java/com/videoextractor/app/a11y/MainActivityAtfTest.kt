package com.videoextractor.app.a11y

import android.Manifest
import android.content.Intent
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.annotation.OptIn
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.google.android.apps.common.testing.accessibility.framework.AccessibilityCheckPreset
import com.google.android.apps.common.testing.accessibility.framework.AccessibilityCheckResult.AccessibilityCheckResultType.ERROR
import com.google.android.apps.common.testing.accessibility.framework.Parameters
import com.google.android.apps.common.testing.accessibility.framework.uielement.AccessibilityHierarchyAndroid
import com.google.android.apps.common.testing.accessibility.framework.utils.contrast.BitmapImage
import com.videoextractor.app.DebugA11yFixtureIntent
import com.videoextractor.app.MainActivity
import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.download.DownloadBus
import com.videoextractor.app.download.DownloadService
import com.videoextractor.app.download.MediaDownloader
import com.videoextractor.app.model.DownloadState
import com.videoextractor.app.ui.PreviewAccessibilityPolicy
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetAddress
import java.nio.ByteBuffer
import java.time.Instant
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Instrumented Android Accessibility Test Framework (ATF) checks on MainActivity.
 * Verifies touch target sizes (SC 2.5.8), contrast (SC 1.4.3), and speakable text (SC 4.1.2)
 * across all three TalkBack flows offline using MockWebServer loopback fixtures.
 */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class MainActivityAtfTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private var server: MockWebServer? = null

    @Before
    fun setUp() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                instrumentation.uiAutomation.grantRuntimePermission(
                    context.packageName,
                    Manifest.permission.POST_NOTIFICATIONS,
                )
            }
        }
        PreviewAccessibilityPolicy.touchExplorationOverrideForTest = null
        DownloadService.cancel(context, emitCancelledState = false)
    }

    @After
    fun tearDown() {
        PreviewAccessibilityPolicy.touchExplorationOverrideForTest = null
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        DownloadService.cancel(context, emitCancelledState = false)
        MediaDownloader.cleanupStaleTempFiles(context, minAgeMs = 0L)
        runCatching { server?.shutdown() }
        server = null
    }

    @Test
    fun flow1_initialEmptyErrorClearAndCookiesPassAtfAudit() {
        composeRule.onNodeWithText("公开视频提取").assertIsDisplayed()
        auditCurrentScreen("公开视频提取")
        recordCheck("atf-flow1-initial", "passed", "Initial MainActivity root passed ATF checks")

        // Trigger offline validation error (empty input -> local failure card, no network)
        composeRule.onNodeWithText("提取视频").performScrollTo().performClick()
        composeRule.onNodeWithText("解析未成功").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("请先粘贴分享口令或视频链接").performScrollTo().assertIsDisplayed()
        auditCurrentScreen("解析未成功")
        recordCheck("atf-flow1-empty-error", "passed", "Empty-input inline error card passed ATF checks")

        composeRule.onNodeWithText("清空").performScrollTo().assertIsDisplayed().performClick()
        auditCurrentScreen("清空")
        recordCheck("atf-flow1-clear", "passed", "Clear action kept accessible root hierarchy")

        composeRule.onNodeWithText("清除登录态").performScrollTo().assertIsDisplayed().performClick()
        val confirmation = "已清除本地 WebView 登录 Cookie"
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithText(confirmation).fetchSemanticsNodes().isNotEmpty()
        }
        auditCurrentScreen(confirmation)
        recordCheck("atf-flow1-cookies", "passed", "Clear cookies snackbar state passed ATF checks")
    }

    @Test
    fun flow2_media3PreviewWithTouchExplorationKeepsControlsVisibleAndPassesAtf() {
        val mp4Bytes = InstrumentationRegistry.getInstrumentation().context.assets
            .open("fixtures/sample_720p.mp4")
            .use { it.readBytes() }
        val fixtureUrl = startRangeServer(mp4Bytes)

        PreviewAccessibilityPolicy.touchExplorationOverrideForTest = true
        dispatchFixtureIntent(
            state = DebugA11yFixtureIntent.STATE_FLOW2_PREVIEW,
            fixtureUrl = fixtureUrl,
            title = "离线无障碍预览测试视频",
        )

        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithText("点击在线预览").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("点击在线预览").performScrollTo().assertIsDisplayed().performClick()

        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithText("关闭预览").fetchSemanticsNodes().isNotEmpty() &&
                findPlayerView() != null
        }

        val playerView = requireNotNull(findPlayerView()) { "Expected Media3 PlayerView to be attached" }
        composeRule.waitUntil(timeoutMillis = 10_000) {
            var visible = false
            composeRule.runOnUiThread {
                visible = playerView.isControllerFullyVisible
            }
            visible
        }

        var useController = false
        var timeoutMs = -1
        var hideOnTouch = true
        var controllerVisible = false
        composeRule.runOnUiThread {
            useController = playerView.useController
            timeoutMs = playerView.controllerShowTimeoutMs
            hideOnTouch = playerView.controllerHideOnTouch
            controllerVisible = playerView.isControllerFullyVisible
        }
        assertTrue("PlayerView should enable playback controller", useController)
        assertEquals(
            "PlayerView should disable controller auto-hide under touch exploration",
            PreviewAccessibilityPolicy.TOUCH_EXPLORATION_CONTROLLER_TIMEOUT_MS,
            timeoutMs,
        )
        assertFalse("PlayerView should not hide controller on touch under touch exploration", hideOnTouch)
        assertTrue("PlayerView controls should remain visible under touch exploration", controllerVisible)

        auditCurrentScreen("关闭预览")
        recordCheck(
            "atf-flow2-media3-preview",
            "passed",
            "Media3 PlayerView kept controls visible under touch exploration and passed ATF checks",
        )
    }

    @Test
    fun flow3_foregroundDownloadAndNotificationCancelPassesAtf() {
        val payload = syntheticMp4Payload(256 * 1024)
        val fixtureUrl = startThrottledDownloadServer(payload)
        val fixtureTitle = "离线无障碍下载测试"

        dispatchFixtureIntent(
            state = DebugA11yFixtureIntent.STATE_FLOW2_PREVIEW,
            fixtureUrl = fixtureUrl,
            title = fixtureTitle,
        )

        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithText("多线程保存到相册").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("多线程保存到相册").performScrollTo().assertIsDisplayed().performClick()

        composeRule.waitUntil(timeoutMillis = 10_000) {
            DownloadBus.state.value is DownloadState.Downloading &&
                composeRule.onAllNodesWithText("取消下载").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("取消下载").performScrollTo().assertIsDisplayed()
        auditCurrentScreen("取消下载")
        recordCheck("atf-flow3-downloading", "passed", "Active foreground download card passed ATF checks")

        // Verify real Android foreground notification cancel action via UIAutomator
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        assertTrue("Failed to open Android notification shade", device.openNotification())
        try {
            var cancelAction = device.wait(Until.findObject(By.text("取消下载")), 4_000L)
            if (cancelAction == null) {
                // On API 34, IMPORTANCE_LOW notifications may appear collapsed in the Silent section.
                val notifRow = device.wait(Until.findObject(By.textContains(fixtureTitle)), 5_000L)
                assertNotNull("Expected foreground download notification for '$fixtureTitle'", notifRow)
                val expandBtn = device.findObject(By.res("android:id/expand_button"))
                if (expandBtn != null) {
                    expandBtn.click()
                } else {
                    val bounds = notifRow!!.visibleBounds
                    device.swipe(
                        bounds.centerX(),
                        bounds.centerY(),
                        bounds.centerX(),
                        bounds.bottom + 240,
                        10,
                    )
                }
                cancelAction = device.wait(Until.findObject(By.text("取消下载")), 8_000L)
            }
            assertNotNull("Expected '取消下载' action node in foreground notification shade", cancelAction)
            cancelAction!!.click()
        } finally {
            device.pressBack()
            device.waitForIdle(2_000L)
        }

        composeRule.waitUntil(timeoutMillis = 10_000) {
            val state = DownloadBus.state.value
            state is DownloadState.Cancelled || state is DownloadState.Idle
        }
        val postCancelState = DownloadBus.state.value
        assertTrue(
            "Expected download state to return to Cancelled or Idle after notification cancel, got $postCancelState",
            postCancelState is DownloadState.Cancelled || postCancelState is DownloadState.Idle,
        )

        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithText("多线程保存到相册").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("多线程保存到相册").performScrollTo().assertIsDisplayed()
        auditCurrentScreen("多线程保存到相册")
        recordCheck(
            "atf-flow3-notification-cancel",
            "passed",
            "Notification shade '取消下载' action cancelled DownloadService and post-cancel UI passed ATF checks",
        )
    }

    private fun dispatchFixtureIntent(
        state: String,
        fixtureUrl: String? = null,
        title: String? = null,
    ) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val intent = Intent(DebugA11yFixtureIntent.ACTION_A11Y_FIXTURE).apply {
            setClass(context, MainActivity::class.java)
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(DebugA11yFixtureIntent.EXTRA_STATE, state)
            if (fixtureUrl != null) {
                putExtra(DebugA11yFixtureIntent.EXTRA_FIXTURE_URL, fixtureUrl)
            }
            if (title != null) {
                putExtra(DebugA11yFixtureIntent.EXTRA_TITLE, title)
            }
        }
        composeRule.runOnUiThread {
            composeRule.activity.startActivity(intent)
        }
        composeRule.waitForIdle()
    }

    private fun findPlayerView(): PlayerView? {
        var found: PlayerView? = null
        composeRule.runOnUiThread {
            found = findViewOfType(composeRule.activity.window.decorView, PlayerView::class.java)
        }
        return found
    }

    private fun <T : View> findViewOfType(root: View, clazz: Class<T>): T? {
        if (clazz.isInstance(root)) return clazz.cast(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findViewOfType(root.getChildAt(i), clazz)?.let { return it }
            }
        }
        return null
    }

    private fun startRangeServer(payload: ByteArray): String {
        val mockServer = MockWebServer()
        mockServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path?.substringBefore('?')
                if (path != HttpClients.BENCHMARK_MP4_PATH) {
                    return MockResponse().setResponseCode(404)
                }
                val rangeHeader = request.getHeader("Range")
                if (!rangeHeader.isNullOrBlank()) {
                    val match = RANGE_RE.matchEntire(rangeHeader.trim())
                    if (match != null) {
                        val start = match.groupValues[1].toLongOrNull() ?: 0L
                        val endRaw = match.groupValues[2].toLongOrNull()
                        val end = (endRaw ?: (payload.size - 1L)).coerceAtMost(payload.size - 1L)
                        if (start in 0L..end && start < payload.size) {
                            val sliceLen = (end - start + 1L).toInt()
                            return MockResponse()
                                .setResponseCode(206)
                                .addHeader("Content-Type", "video/mp4")
                                .addHeader("Accept-Ranges", "bytes")
                                .addHeader("Content-Range", "bytes $start-$end/${payload.size}")
                                .addHeader("Content-Length", sliceLen.toString())
                                .setBody(Buffer().write(payload, start.toInt(), sliceLen))
                        }
                    }
                }
                return MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "video/mp4")
                    .addHeader("Accept-Ranges", "bytes")
                    .addHeader("Content-Length", payload.size.toString())
                    .setBody(Buffer().write(payload))
            }
        }
        mockServer.start(InetAddress.getByName("127.0.0.1"), 0)
        server = mockServer
        return "http://127.0.0.1:${mockServer.port}${HttpClients.BENCHMARK_MP4_PATH}"
    }

    private fun startThrottledDownloadServer(payload: ByteArray): String {
        val mockServer = MockWebServer()
        mockServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path?.substringBefore('?')
                if (path != HttpClients.BENCHMARK_MP4_PATH) {
                    return MockResponse().setResponseCode(404)
                }
                return if (request.getHeader("Range") != null) {
                    // Respond with 200 (no Range support) so probe finishes quickly and triggers single-stream download.
                    MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "video/mp4")
                        .addHeader("Content-Length", payload.size.toString())
                        .setBody(Buffer().write(payload, 0, MediaDownloader.MEDIA_PREFIX_BYTES))
                } else {
                    MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "video/mp4")
                        .addHeader("Content-Length", payload.size.toString())
                        .setBody(Buffer().write(payload))
                        .throttleBody(4096, 250, TimeUnit.MILLISECONDS)
                }
            }
        }
        mockServer.start(InetAddress.getByName("127.0.0.1"), 0)
        server = mockServer
        return "http://127.0.0.1:${mockServer.port}${HttpClients.BENCHMARK_MP4_PATH}"
    }

    private fun syntheticMp4Payload(totalBytes: Int): ByteArray {
        require(totalBytes >= 49)
        return ByteBuffer.allocate(totalBytes)
            .putInt(24).put("ftypisom".toByteArray()).putInt(0).put("isommp42".toByteArray())
            .putInt(16).put("moov".toByteArray()).putInt(8).put("trak".toByteArray())
            .putInt(totalBytes - 40).put("mdat".toByteArray())
            .array().also { bytes ->
                for (i in 48 until totalBytes) bytes[i] = ((i * 31 + 17) and 0xFF).toByte()
            }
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
        composeRule.waitUntil(timeoutMillis = 5_000) {
            val root = automation.rootInActiveWindow
            root?.packageName == context.packageName &&
                root.containsLabel(expectedText)
        }
        val root = requireNotNull(automation.rootInActiveWindow)
        check(root.packageName == context.packageName)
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
            errors.joinToString("\n") { "${it.sourceCheckClass.simpleName}: ${it.getMessage(Locale.US)}" }
        }
    }

    companion object {
        private val RANGE_RE = Regex("""bytes=(\d+)-(\d*)""", RegexOption.IGNORE_CASE)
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
