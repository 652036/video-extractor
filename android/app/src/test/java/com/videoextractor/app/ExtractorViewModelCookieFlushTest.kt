package com.videoextractor.app

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.videoextractor.app.model.ExtractResult
import com.videoextractor.app.model.ExtractedVideo
import com.videoextractor.app.ui.ExtractorUiState
import com.videoextractor.app.ui.ExtractorViewModel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExtractorViewModelCookieFlushTest {

    private fun awaitJobOnMainLooper(job: Job?, label: String) =
        awaitOnMainLooper(label) { job == null || job.isCompleted }

    private fun awaitOnMainLooper(label: String, timeoutMs: Long = 5_000L, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!done() && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Timed out waiting for $label to complete", done())
    }

    @Test
    fun closeInteractiveBrowserFlushesOffMainThreadWithoutBlockingAndRestartsExtraction() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val flushStarted = CountDownLatch(1)
        val releaseFlush = CountDownLatch(1)
        val extractStarted = CountDownLatch(1)
        val ranOnMainThread = AtomicBoolean(true)

        val vm = ExtractorViewModel(
            application = app,
            extractAction = { _, _ ->
                extractStarted.countDown()
                ExtractResult.Failure("done")
            },
            observeDownloads = false,
            ioDispatcher = Dispatchers.IO,
            flushCookiesAction = {
                ranOnMainThread.set(Looper.myLooper() == Looper.getMainLooper())
                flushStarted.countDown()
                assertTrue("Timed out waiting for test to release flush", releaseFlush.await(5, TimeUnit.SECONDS))
            },
        )
        vm.setStateForTesting(
            ExtractorUiState(
                inputText = "https://example.com/watch/1",
                interactiveBrowserUrl = "https://example.com/watch/1",
            )
        )

        try {
            vm.closeInteractiveBrowser(reExtractAfterClose = true)

            assertNull("Dialog should close immediately without waiting on flush()", vm.state.value.interactiveBrowserUrl)
            assertTrue("Extraction should have been invoked without waiting on flush()", extractStarted.await(5, TimeUnit.SECONDS))
            assertEquals(ExtractResult.Failure("done"), vm.state.value.result)
            assertTrue("Flush should start on background IO thread", flushStarted.await(5, TimeUnit.SECONDS))
            assertFalse("closeInteractiveBrowser flush must not run on main thread", ranOnMainThread.get())
        } finally {
            releaseFlush.countDown()
        }
        awaitJobOnMainLooper(vm.cookieFlushJob, "cookieFlushJob")
    }

    @Test
    fun repeatedFireAndForgetFlushesConflatePreviousJob() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val firstFlushStarted = CountDownLatch(1)
        val releaseFirstFlush = CountDownLatch(1)
        val flushCalls = AtomicInteger(0)

        val vm = ExtractorViewModel(
            application = app,
            extractAction = { _, _ -> ExtractResult.Failure("unused") },
            observeDownloads = false,
            ioDispatcher = Dispatchers.IO,
            flushCookiesAction = {
                if (flushCalls.incrementAndGet() == 1) {
                    firstFlushStarted.countDown()
                    assertTrue(
                        "Timed out waiting for test to release first flush",
                        releaseFirstFlush.await(5, TimeUnit.SECONDS),
                    )
                }
            },
        )

        try {
            vm.closeInteractiveBrowser()
            val firstJob = vm.cookieFlushJob
            assertNotNull(firstJob)
            assertTrue("First flush should start", firstFlushStarted.await(5, TimeUnit.SECONDS))

            vm.closeInteractiveBrowser()
            val secondJob = vm.cookieFlushJob
            assertNotNull(secondJob)
            assertTrue("Second fire-and-forget flush should cancel previous job", firstJob!!.isCancelled)
            assertFalse("Second flush job should replace first job", firstJob === secondJob)
        } finally {
            releaseFirstFlush.countDown()
        }
        awaitJobOnMainLooper(vm.cookieFlushJob, "cookieFlushJob")
    }

    @Test
    fun onInteractiveVideoCapturedFlushesOffMainThreadWithoutBlocking() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val flushStarted = CountDownLatch(1)
        val releaseFlush = CountDownLatch(1)
        val ranOnMainThread = AtomicBoolean(true)

        val vm = ExtractorViewModel(
            application = app,
            extractAction = { _, _ -> ExtractResult.Failure("unused") },
            observeDownloads = false,
            // The HTTP fixture is rejected immediately. Queue verification behind the
            // held flush so that the intermediate parsing state is deterministic.
            ioDispatcher = Dispatchers.IO.limitedParallelism(1),
            flushCookiesAction = {
                ranOnMainThread.set(Looper.myLooper() == Looper.getMainLooper())
                flushStarted.countDown()
                assertTrue("Timed out waiting for test to release flush", releaseFlush.await(5, TimeUnit.SECONDS))
            },
        )
        vm.setStateForTesting(
            ExtractorUiState(
                interactiveBrowserUrl = "https://example.com/watch/2",
            )
        )

        val video = ExtractedVideo(
            platform = "generic",
            title = "Sample",
            pageUrl = "https://example.com/watch/2",
            directUrl = "http://example.com/video.mp4",
            engine = "webview-interactive",
        )

        try {
            vm.onInteractiveVideoCaptured(video)

            assertNull("Dialog should close immediately without waiting on flush()", vm.state.value.interactiveBrowserUrl)
            assertTrue("Verification state should be active immediately", vm.state.value.isParsing)
            assertTrue("Flush should start on background IO thread", flushStarted.await(5, TimeUnit.SECONDS))
            assertFalse("onInteractiveVideoCaptured flush must not run on main thread", ranOnMainThread.get())
        } finally {
            releaseFlush.countDown()
        }
        awaitJobOnMainLooper(vm.cookieFlushJob, "cookieFlushJob")
        awaitOnMainLooper("captured video verification") {
            vm.state.value.let { !it.isParsing && it.result != null }
        }
        assertTrue("The HTTPS policy should block this URL", vm.state.value.result is ExtractResult.Blocked)
    }

    @Test
    fun clearLocalCookiesFlushesOffMainThreadWithoutBlockingAndShowsSuccessSnackbar() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val flushStarted = CountDownLatch(1)
        val releaseFlush = CountDownLatch(1)
        val ranOnMainThread = AtomicBoolean(true)

        val vm = ExtractorViewModel(
            application = app,
            extractAction = { _, _ -> ExtractResult.Failure("unused") },
            observeDownloads = false,
            ioDispatcher = Dispatchers.IO,
            flushCookiesAction = {
                ranOnMainThread.set(Looper.myLooper() == Looper.getMainLooper())
                flushStarted.countDown()
                assertTrue("Timed out waiting for test to release flush", releaseFlush.await(5, TimeUnit.SECONDS))
            },
            clearCookiesAction = { onComplete ->
                onComplete(true)
            },
        )

        try {
            vm.clearLocalCookies()

            assertNull("Success snackbar must wait for IO flush to finish", vm.state.value.snackbarMessage)
            assertTrue("Flush should start on background IO thread", flushStarted.await(5, TimeUnit.SECONDS))
            assertFalse("clearLocalCookies flush must not run on main thread", ranOnMainThread.get())
        } finally {
            releaseFlush.countDown()
        }

        awaitJobOnMainLooper(vm.clearCookiesFlushJob, "clearCookiesFlushJob")
        assertEquals("已清除本地 WebView 登录 Cookie", vm.state.value.snackbarMessage)
    }

    @Test
    fun clearLocalCookiesShowsFailureSnackbarWhenFlushThrowsOffMainThread() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val ranOnMainThread = AtomicBoolean(true)

        val vm = ExtractorViewModel(
            application = app,
            extractAction = { _, _ -> ExtractResult.Failure("unused") },
            observeDownloads = false,
            ioDispatcher = Dispatchers.IO,
            flushCookiesAction = {
                ranOnMainThread.set(Looper.myLooper() == Looper.getMainLooper())
                throw RuntimeException("simulated disk flush failure")
            },
            clearCookiesAction = { onComplete ->
                onComplete(true)
            },
        )

        vm.clearLocalCookies()
        awaitJobOnMainLooper(vm.clearCookiesFlushJob, "clearCookiesFlushJob")

        assertFalse("clearLocalCookies flush must not run on main thread", ranOnMainThread.get())
        assertEquals("清除 Cookie 失败", vm.state.value.snackbarMessage)
    }

    @Test
    fun closeInteractiveBrowserDoesNotCancelClearLocalCookiesAndSwallowsFlushFailure() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val callIndex = AtomicInteger(0)
        val clearFlushStarted = CountDownLatch(1)
        val releaseClearFlush = CountDownLatch(1)

        val vm = ExtractorViewModel(
            application = app,
            extractAction = { _, _ -> ExtractResult.Failure("unused") },
            observeDownloads = false,
            ioDispatcher = Dispatchers.IO,
            flushCookiesAction = {
                if (callIndex.getAndIncrement() == 0) {
                    clearFlushStarted.countDown()
                    assertTrue(
                        "Timed out waiting for test to release clearLocalCookies flush",
                        releaseClearFlush.await(5, TimeUnit.SECONDS),
                    )
                } else {
                    throw RuntimeException("ignored fire-and-forget flush failure")
                }
            },
            clearCookiesAction = { onComplete ->
                onComplete(true)
            },
        )

        try {
            vm.clearLocalCookies()
            assertTrue("clearLocalCookies flush should start", clearFlushStarted.await(5, TimeUnit.SECONDS))

            vm.closeInteractiveBrowser()
            val fireAndForgetJob = vm.cookieFlushJob
            assertNotNull(fireAndForgetJob)
            awaitJobOnMainLooper(fireAndForgetJob, "cookieFlushJob")
            assertFalse(
                "closeInteractiveBrowser must not cancel in-flight clearLocalCookies flush",
                vm.clearCookiesFlushJob?.isCancelled == true,
            )
        } finally {
            releaseClearFlush.countDown()
        }

        awaitJobOnMainLooper(vm.clearCookiesFlushJob, "clearCookiesFlushJob")
        assertEquals("已清除本地 WebView 登录 Cookie", vm.state.value.snackbarMessage)
    }
}
