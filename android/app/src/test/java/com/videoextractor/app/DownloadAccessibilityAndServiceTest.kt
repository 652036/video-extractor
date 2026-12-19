package com.videoextractor.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import com.videoextractor.app.download.DownloadBus
import com.videoextractor.app.download.DownloadNotificationThrottle
import com.videoextractor.app.download.DownloadService
import com.videoextractor.app.model.DownloadState
import com.videoextractor.app.model.ExtractedVideo
import com.videoextractor.app.ui.DownloadMilestoneTracker
import com.videoextractor.app.ui.ExtractorViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DownloadAccessibilityAndServiceTest {

    private fun sampleVideo() = ExtractedVideo(
        title = "测试视频标题",
        directUrl = "https://cdn.example.invalid/video.mp4",
        pageUrl = "https://example.invalid/post/1",
        platform = "YouTube",
        engine = "direct",
    )

    @Before
    fun setUp() {
        DownloadService.pendingQueue.clear()
        DownloadBus.setActive(null, DownloadState.Idle)
    }

    @Test
    fun milestoneTrackerBuckets25PercentAndStageTransitions() {
        val tracker = DownloadMilestoneTracker()

        assertEquals(
            "正在启动后台下载…",
            tracker.update(DownloadState.Downloading(-1f, 0L, -1L, 0L, 1, "正在启动后台下载…")),
        )
        assertEquals(
            "多线程下载中",
            tracker.update(DownloadState.Downloading(0.05f, 50L, 1000L, 100L, 4, "多线程下载中")),
        )
        // Raw byte-rate tick below 25% does not change announcement.
        assertEquals(
            "多线程下载中",
            tracker.update(DownloadState.Downloading(0.24f, 240L, 1000L, 200L, 4, "多线程下载中")),
        )
        assertEquals(
            "多线程下载中 25%",
            tracker.update(DownloadState.Downloading(0.25f, 250L, 1000L, 200L, 4, "多线程下载中")),
        )
        assertEquals(
            "多线程下载中 25%",
            tracker.update(DownloadState.Downloading(0.49f, 490L, 1000L, 300L, 4, "多线程下载中")),
        )
        assertEquals(
            "多线程下载中 50%",
            tracker.update(DownloadState.Downloading(0.50f, 500L, 1000L, 300L, 4, "多线程下载中")),
        )
        assertEquals(
            "多线程下载中 75%",
            tracker.update(DownloadState.Downloading(0.76f, 760L, 1000L, 300L, 4, "多线程下载中")),
        )
        assertEquals(
            "多线程下载中 100%",
            tracker.update(DownloadState.Downloading(1.0f, 1000L, 1000L, 300L, 4, "多线程下载中")),
        )
        assertEquals(
            "正在写入系统相册… 100%",
            tracker.update(DownloadState.Downloading(1.0f, 1000L, 1000L, 0L, 1, "正在写入系统相册…")),
        )
    }

    @Test
    fun adaptiveNotificationThrottleEnforces2000msDefaultAnd5000msTalkBack() {
        val throttle = DownloadNotificationThrottle()

        // First notification is always allowed.
        assertTrue(throttle.shouldNotify(1000L, 5, "多线程下载中", isTouchExplorationEnabled = false))
        // Within 2000ms on same stage -> throttled.
        assertFalse(throttle.shouldNotify(2500L, 20, "多线程下载中", isTouchExplorationEnabled = false))
        // At 2000ms -> allowed.
        assertTrue(throttle.shouldNotify(3000L, 30, "多线程下载中", isTouchExplorationEnabled = false))

        // With TalkBack enabled, 4999ms is still throttled; 5000ms is allowed.
        assertFalse(throttle.shouldNotify(7999L, 60, "多线程下载中", isTouchExplorationEnabled = true))
        assertTrue(throttle.shouldNotify(8000L, 65, "多线程下载中", isTouchExplorationEnabled = true))

        // Stage change bypasses throttle immediately.
        assertTrue(throttle.shouldNotify(8100L, 65, "正在写入系统相册…", isTouchExplorationEnabled = true))

        // 100% completion bypasses throttle immediately.
        assertTrue(throttle.shouldNotify(8200L, 100, "正在写入系统相册…", isTouchExplorationEnabled = true))
    }

    @Test
    fun cancelSynchronouslyAdvancesGenClearsQueueAndEmitsCancelledState() {
        val video = sampleVideo()
        val initialGen = DownloadBus.currentGen.incrementAndGet()
        DownloadService.pendingQueue[initialGen] = video
        DownloadBus.setActive(video, DownloadState.Downloading(0.4f, 400L, 1000L))

        val cancelResult = DownloadService.cancelSynchronously(emitCancelledState = true)

        assertEquals(video.title, cancelResult.cancelledTitle)
        assertEquals(DownloadBus.currentGen.get(), cancelResult.generation)
        assertTrue(cancelResult.generation > initialGen)
        assertTrue(DownloadService.pendingQueue.isEmpty())
        assertTrue(DownloadBus.state.value is DownloadState.Cancelled)
        assertEquals(video, DownloadBus.activeVideo.value)

        // Stale progress updates for the old generation are ignored.
        DownloadBus.updateStateIfGen(initialGen, DownloadState.Downloading(0.5f, 500L, 1000L))
        assertTrue(DownloadBus.state.value is DownloadState.Cancelled)
    }

    @Test
    fun actionCancelFromNotificationSynchronouslyCancelsAndPostsConfirmation() {
        val video = sampleVideo()
        val gen = DownloadBus.currentGen.incrementAndGet()
        DownloadService.pendingQueue[gen] = video
        DownloadBus.setActive(video, DownloadState.Downloading(0.3f, 300L, 1000L))

        val controller = Robolectric.buildService(DownloadService::class.java).create()
        val service = controller.get()

        val cancelIntent = Intent(RuntimeEnvironment.getApplication(), DownloadService::class.java).apply {
            action = DownloadService.ACTION_CANCEL
        }
        service.onStartCommand(cancelIntent, 0, 1)

        assertTrue(DownloadBus.currentGen.get() > gen)
        assertTrue(DownloadService.pendingQueue.isEmpty())
        assertTrue(DownloadBus.state.value is DownloadState.Cancelled)

        val cancelledNotification = service.buildCancelledNotification(video.title)
        assertNotNull(cancelledNotification.contentIntent)
        val shadowPi = shadowOf(cancelledNotification.contentIntent)
        assertEquals(MainActivity::class.java.name, shadowPi.savedIntent.component?.className)
        assertEquals(
            Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP,
            shadowPi.savedIntent.flags,
        )
    }

    @Test
    fun failedNotificationAttachesMainActivityContentIntent() {
        val service = Robolectric.buildService(DownloadService::class.java).create().get()
        val failedNotification = service.buildFailedNotification("测试视频", "网络超时")

        assertNotNull(failedNotification.contentIntent)
        val shadowPi = shadowOf(failedNotification.contentIntent)
        assertEquals(MainActivity::class.java.name, shadowPi.savedIntent.component?.className)
        assertEquals(
            Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP,
            shadowPi.savedIntent.flags,
        )
    }

    @Test
    fun progressNotificationIncludesCancelActionTargetingDownloadService() {
        val service = Robolectric.buildService(DownloadService::class.java).create().get()
        val notification = service.buildProgressNotification(
            title = "测试视频标题",
            text = "多线程下载中 45%",
            progressPercent = 45,
        )

        assertNotNull(notification.contentIntent)
        val contentShadow = shadowOf(notification.contentIntent)
        assertEquals(MainActivity::class.java.name, contentShadow.savedIntent.component?.className)
        assertEquals(
            Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP,
            contentShadow.savedIntent.flags,
        )

        val actions = notification.actions
        assertNotNull("Expected progress notification to expose actions", actions)
        val cancelAction = actions!!.firstOrNull { it.title?.toString() == "取消下载" }
        assertNotNull("Expected '取消下载' action on progress notification", cancelAction)
        assertNotNull("Expected cancel action PendingIntent", cancelAction!!.actionIntent)

        val cancelShadow = shadowOf(cancelAction.actionIntent)
        assertTrue("Expected cancel PendingIntent to target a Service", cancelShadow.isServiceIntent)
        assertEquals(DownloadService::class.java.name, cancelShadow.savedIntent.component?.className)
        assertEquals(DownloadService.ACTION_CANCEL, cancelShadow.savedIntent.action)
    }

    @Test
    fun areDownloadNotificationsEnabledChecksPermissionAndSystemToggleOnApi33Plus() {
        val app = RuntimeEnvironment.getApplication()
        val shadowApp = shadowOf(app)
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val shadowNm = shadowOf(nm)

        shadowNm.setNotificationsEnabled(true)
        shadowApp.denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertFalse(DownloadService.areDownloadNotificationsEnabled(app))

        shadowApp.grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(DownloadService.areDownloadNotificationsEnabled(app))

        shadowNm.setNotificationsEnabled(false)
        assertFalse(DownloadService.areDownloadNotificationsEnabled(app))
    }

    @Test
    fun blockedProgressChannelDisablesDownloadNotificationPromise() {
        val app = RuntimeEnvironment.getApplication()
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(nm).setNotificationsEnabled(true)
        assertTrue(DownloadService.areDownloadNotificationsEnabled(app))
        nm.createNotificationChannel(
            NotificationChannel("video_extractor_progress", "下载进度", NotificationManager.IMPORTANCE_NONE),
        )
        assertFalse(DownloadService.areDownloadNotificationsEnabled(app))
    }

    @Test
    fun blockedResultChannelDisablesDownloadNotificationPromise() {
        val app = RuntimeEnvironment.getApplication()
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(nm).setNotificationsEnabled(true)
        nm.createNotificationChannel(
            NotificationChannel("video_extractor_done", "下载结果", NotificationManager.IMPORTANCE_NONE),
        )
        assertFalse(DownloadService.areDownloadNotificationsEnabled(app))
    }

    @Test
    fun extractorViewModelUpdatesDownloadNotificationsEnabledState() {
        val app = RuntimeEnvironment.getApplication()
        val viewModel = ExtractorViewModel(
            application = app,
            extractAction = { _, _ -> error("extractAction should not be called") },
            observeDownloads = false,
        )

        assertTrue(viewModel.state.value.downloadNotificationsEnabled)

        viewModel.setDownloadNotificationsEnabled(false)
        assertFalse(viewModel.state.value.downloadNotificationsEnabled)

        viewModel.setDownloadNotificationsEnabled(true)
        assertTrue(viewModel.state.value.downloadNotificationsEnabled)
    }
}
