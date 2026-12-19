package com.videoextractor.app

import android.app.Application
import com.videoextractor.app.core.IsoBmffValidator
import com.videoextractor.app.download.DownloadBus
import com.videoextractor.app.download.DownloadCoordinator
import com.videoextractor.app.download.DownloadService
import com.videoextractor.app.download.MediaDownloader
import com.videoextractor.app.model.DownloadState
import com.videoextractor.app.model.ExtractResult
import com.videoextractor.app.model.ExtractedVideo
import com.videoextractor.app.ui.ExtractorViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class DownloadCancellationRecoveryTest {
    private fun sampleVideo(title: String = "TestVideo") = ExtractedVideo(
        title = title,
        directUrl = "https://cdn.example.invalid/$title.mp4",
        pageUrl = "https://example.invalid/$title",
        platform = "Test",
        engine = "test",
        ext = "mp4",
    )

    private fun validMp4Bytes(): ByteArray = byteArrayOf(
        0, 0, 0, 24, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
        'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
        0, 0, 0, 0, 'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
        0, 0, 0, 0,
        0, 0, 0, 16, 'm'.code.toByte(), 'o'.code.toByte(), 'o'.code.toByte(), 'v'.code.toByte(),
        0, 0, 0, 8, 't'.code.toByte(), 'r'.code.toByte(), 'a'.code.toByte(), 'k'.code.toByte(),
        0, 0, 0, 9, 'm'.code.toByte(), 'd'.code.toByte(), 'a'.code.toByte(), 't'.code.toByte(),
        1,
    )

    @Before
    fun setUp() {
        DownloadService.pendingQueue.clear()
        DownloadBus.setActive(null, DownloadState.Idle)
    }

    @After
    fun tearDown() {
        DownloadService.pendingQueue.clear()
        DownloadBus.setActive(null, DownloadState.Idle)
    }

    @Test
    fun notificationCancelAdvancesGenClearsQueueResetsIdleAwaitsCleanupAndEmitsNoFailure() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pendingQueue = ConcurrentHashMap<Long, ExtractedVideo>()
            val downloadStarted = CompletableDeferred<Unit>()
            val allowCleanupFinish = CompletableDeferred<Unit>()
            val cleanupFinished = AtomicBoolean(false)
            val stoppedStartIds = CopyOnWriteArrayList<Int>()
            val failedAlerts = CopyOnWriteArrayList<String>()

            val coordinator = DownloadCoordinator(
                scope = scope,
                pendingQueue = pendingQueue,
                onEnsureForeground = { _, _ -> },
                onStartForeground = { _, _, _ -> },
                onProgressNotification = { _, _ -> },
                onStopForegroundAndSelf = { startId ->
                    assertTrue(
                        "Service must not stop before activeJob cleanup finishes",
                        cleanupFinished.get(),
                    )
                    stoppedStartIds.add(startId)
                },
                onPostDone = { _, _, _ -> },
                onPostFailed = { _, err -> failedAlerts.add(err) },
                downloader = { _, _ ->
                    try {
                        downloadStarted.complete(Unit)
                        CompletableDeferred<Unit>().await()
                        DownloadState.Failed("unreachable")
                    } finally {
                        withContext(NonCancellable + Dispatchers.IO) {
                            allowCleanupFinish.await()
                            cleanupFinished.set(true)
                        }
                    }
                },
            )

            val gen1 = DownloadBus.currentGen.incrementAndGet()
            val v1 = sampleVideo("first")
            pendingQueue[gen1] = v1
            // Also place a queued stale entry to verify ACTION_CANCEL clears pendingQueue.
            pendingQueue[gen1 + 100L] = sampleVideo("queued")
            DownloadBus.setActive(v1, DownloadState.Downloading(0.2f, 200L, 1000L, 100L, 1, "downloading"))

            coordinator.handleStart(startId = 1, gen = gen1)
            withTimeout(5_000L) { downloadStarted.await() }

            // Simulate notification ACTION_CANCEL (preAdvancedGen = -1L)
            val cancelJob = coordinator.handleCancel(startId = 2, preAdvancedGen = -1L)

            assertTrue("DownloadBus.currentGen must advance on notification ACTION_CANCEL", DownloadBus.currentGen.get() > gen1)
            assertTrue("pendingQueue must be cleared on ACTION_CANCEL", pendingQueue.isEmpty())
            assertEquals(DownloadState.Idle, DownloadBus.state.value)
            assertNull(DownloadBus.activeVideo.value)
            assertTrue("Service must not stop while activeJob cleanup is still running", stoppedStartIds.isEmpty())

            allowCleanupFinish.complete(Unit)
            withTimeout(5_000L) { cancelJob?.join() }

            assertTrue(cleanupFinished.get())
            assertEquals(listOf(2), stoppedStartIds)
            assertTrue("Notification cancel must emit no failure notifications", failedAlerts.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun rapidRestartWaitsForPriorCleanupAndSkipsStaleCancelStop() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pendingQueue = ConcurrentHashMap<Long, ExtractedVideo>()
            val firstStarted = CompletableDeferred<Unit>()
            val allowFirstCleanup = CompletableDeferred<Unit>()
            val events = CopyOnWriteArrayList<String>()
            val stoppedStartIds = CopyOnWriteArrayList<Int>()
            val doneNotifications = CopyOnWriteArrayList<String>()

            val coordinator = DownloadCoordinator(
                scope = scope,
                pendingQueue = pendingQueue,
                onEnsureForeground = { _, _ -> },
                onStartForeground = { _, _, _ -> },
                onProgressNotification = { _, _ -> },
                onStopForegroundAndSelf = { startId -> stoppedStartIds.add(startId) },
                onPostDone = { title, _, _ -> doneNotifications.add(title) },
                onPostFailed = { _, err -> fail("Unexpected failure notification: $err") },
                downloader = { video, onProgress ->
                    if (video.title == "first") {
                        try {
                            events.add("first:start")
                            firstStarted.complete(Unit)
                            CompletableDeferred<Unit>().await()
                            DownloadState.Saved("first.mp4", "content://test/1")
                        } finally {
                            withContext(NonCancellable + Dispatchers.IO) {
                                allowFirstCleanup.await()
                                events.add("first:cleanup_done")
                            }
                        }
                    } else {
                        events.add("second:start")
                        onProgress(DownloadState.Downloading(1f, 100L, 100L, 100L, 1, "done"))
                        DownloadState.Saved("second.mp4", "content://test/2")
                    }
                },
            )

            val gen1 = DownloadBus.currentGen.incrementAndGet()
            pendingQueue[gen1] = sampleVideo("first")
            coordinator.handleStart(startId = 10, gen = gen1)
            withTimeout(5_000L) { firstStarted.await() }

            // Cancel first download (starts waiting on first's cleanup)
            val cancelJob = coordinator.handleCancel(startId = 11, preAdvancedGen = -1L)

            // Immediately start second download before first's cleanup completes
            val gen2 = DownloadBus.currentGen.incrementAndGet()
            val v2 = sampleVideo("second")
            pendingQueue[gen2] = v2
            DownloadBus.setActive(v2, DownloadState.Downloading(-1f, 0L, -1L, 0L, 1, "starting"))
            val secondJob = coordinator.handleStart(startId = 12, gen = gen2)

            // Release first download's cleanup
            allowFirstCleanup.complete(Unit)
            withTimeout(5_000L) {
                cancelJob?.join()
                secondJob?.join()
            }

            assertEquals(listOf("first:start", "first:cleanup_done", "second:start"), events)
            assertEquals(listOf("second"), doneNotifications)
            // Cancel for startId=11 must NOT stop the service because gen2 took over; only gen2 stops with startId=12.
            assertEquals(listOf(12), stoppedStartIds)
            assertTrue(DownloadBus.state.value is DownloadState.Saved)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun delayedPreAdvancedCancelDoesNotWipeNewerQueuedStart() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pendingQueue = ConcurrentHashMap<Long, ExtractedVideo>()
            val stoppedStartIds = CopyOnWriteArrayList<Int>()
            val coordinator = DownloadCoordinator(
                scope = scope,
                pendingQueue = pendingQueue,
                onEnsureForeground = { _, _ -> },
                onStartForeground = { _, _, _ -> },
                onProgressNotification = { _, _ -> },
                onStopForegroundAndSelf = { startId -> stoppedStartIds.add(startId) },
                onPostDone = { _, _, _ -> },
                onPostFailed = { _, _ -> },
                downloader = { _, _ -> DownloadState.Saved("second.mp4", "content://test/2") },
            )

            // Simulate DownloadService.cancel(context) bumping gen to cancelGen,
            // immediately followed by DownloadService.start(context, v2) bumping gen to startGen
            // BEFORE onStartCommand(ACTION_CANCEL) runs.
            val cancelGen = DownloadBus.currentGen.incrementAndGet()
            val startGen = DownloadBus.currentGen.incrementAndGet()
            val v2 = sampleVideo("second")
            pendingQueue[startGen] = v2
            DownloadBus.setActive(v2, DownloadState.Downloading(-1f, 0L, -1L, 0L, 1, "starting"))

            val cancelJob = coordinator.handleCancel(startId = 20, preAdvancedGen = cancelGen)
            assertNull(cancelJob)
            assertTrue("Newer queued download must remain in pendingQueue", pendingQueue.containsKey(startGen))
            assertTrue("Stale pre-advanced cancel must not stop service", stoppedStartIds.isEmpty())

            val startJob = coordinator.handleStart(startId = 21, gen = startGen)
            withTimeout(5_000L) { startJob?.join() }
            assertEquals(listOf(21), stoppedStartIds)
            assertTrue(DownloadBus.state.value is DownloadState.Saved)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun onTimeoutSetsFailedAdvancesGenAndSchedulesRecovery() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pendingQueue = ConcurrentHashMap<Long, ExtractedVideo>()
            val downloadStarted = CompletableDeferred<Unit>()
            val stoppedStartIds = CopyOnWriteArrayList<Int>()
            val scheduledPriorJob = CompletableDeferred<Job?>()

            val coordinator = DownloadCoordinator(
                scope = scope,
                pendingQueue = pendingQueue,
                onEnsureForeground = { _, _ -> },
                onStartForeground = { _, _, _ -> },
                onProgressNotification = { _, _ -> },
                onStopForegroundAndSelf = { startId -> stoppedStartIds.add(startId) },
                onPostDone = { _, _, _ -> },
                onPostFailed = { _, _ -> },
                downloader = { _, _ ->
                    downloadStarted.complete(Unit)
                    CompletableDeferred<Unit>().await()
                    DownloadState.Saved("x.mp4", "content://test/x")
                },
            )

            val gen1 = DownloadBus.currentGen.incrementAndGet()
            val v1 = sampleVideo("timeout_video")
            pendingQueue[gen1] = v1
            DownloadBus.setActive(v1, DownloadState.Downloading(0.5f, 50L, 100L, 10L, 1, "downloading"))

            val job1 = coordinator.handleStart(startId = 30, gen = gen1)
            withTimeout(5_000L) { downloadStarted.await() }

            coordinator.handleTimeout(startId = 30) { priorJob ->
                scheduledPriorJob.complete(priorJob)
            }
            withTimeout(5_000L) { job1?.join() }

            assertTrue("onTimeout must advance generation", DownloadBus.currentGen.get() > gen1)
            assertTrue(
                "onTimeout Failed state must not be overwritten by CancellationException",
                DownloadBus.state.value is DownloadState.Failed,
            )
            assertEquals(listOf(30), stoppedStartIds)
            assertEquals(job1, scheduledPriorJob.await())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun executeCancellableRethrowsCancellationExceptionWhenOkHttpThrowsIOExceptionOnCancel() = runBlocking {
        var caught: Throwable? = null
        val workerJob = launch(Dispatchers.IO) {
            // Capture this coroutine's Job before the interceptor can run.
            val currentJob = coroutineContext.job
            val client = OkHttpClient.Builder()
                .addInterceptor {
                    currentJob.cancel()
                    throw IOException("Canceled")
                }
                .build()
            try {
                MediaDownloader.executeCancellable(
                    client = client,
                    req = Request.Builder().url("https://cdn.example.invalid/video.mp4").build(),
                ) { "ok" }
            } catch (t: Throwable) {
                caught = t
                throw t
            }
        }
        workerJob.join()
        assertTrue(
            "Expected CancellationException but got ${caught?.javaClass?.name}",
            caught is CancellationException,
        )
    }

    @Test
    fun downloadSingleStreamRethrowsCancellationAndRunsCleanupInNonCancellable() = runBlocking {
        val cleanupCount = AtomicInteger(0)
        val markCompleteCalled = AtomicBoolean(false)
        val parentScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val mp4 = validMp4Bytes()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "video/mp4")
                    .body(mp4.toResponseBody("video/mp4".toMediaType()))
                    .build()
            }
            .build()

        var caught: Throwable? = null
        var returnedState: DownloadState? = null
        val job = parentScope.launch {
            try {
                returnedState = MediaDownloader.downloadSingleStreamWithTarget(
                    client = client,
                    targetUrl = "https://cdn.example.invalid/video.mp4",
                    headers = emptyMap(),
                    cookieHeader = null,
                    displayName = "test.mp4",
                    expectedTotalBytes = mp4.size.toLong(),
                    onProgress = {},
                    validateIsoBmff = { _, _ -> error("Canceled writes must never reach validation") },
                    openOutput = {
                        val stream = object : FilterOutputStream(ByteArrayOutputStream()) {
                            override fun write(b: ByteArray, off: Int, len: Int) {
                                // Cancel the entire parent scope mid-stream and throw IOException like OkHttp does.
                                parentScope.cancel()
                                throw IOException("Socket closed")
                            }
                        }
                        MediaDownloader.OutputTarget(
                            stream = stream,
                            uri = null,
                            uriString = "content://media/external/video/media/99",
                            cleanup = { cleanupCount.incrementAndGet() },
                        )
                    },
                    markComplete = { markCompleteCalled.set(true) },
                )
            } catch (t: Throwable) {
                caught = t
                throw t
            }
        }
        withTimeout(5_000L) { job.join() }

        assertNull("Canceled single-stream download must never return DownloadState.Failed", returnedState)
        assertTrue("Expected CancellationException, got $caught", caught is CancellationException)
        assertFalse("markMediaStoreComplete must not be called on cancellation", markCompleteCalled.get())
        assertEquals("NonCancellable cleanup must run even after parentScope.cancel()", 1, cleanupCount.get())
    }

    @Test
    fun saveTempFileToGallerySkipsMarkCompleteOnFlushCancelAndRunsNonCancellableCleanup() = runBlocking {
        val tempDir = Files.createTempDirectory("ve_save_test_").toFile()
        val srcFile = File(tempDir, "ve_dl_test_src.mp4.tmp").apply { writeBytes(validMp4Bytes()) }
        val markCompleteCalled = AtomicBoolean(false)
        val cleanupCount = AtomicInteger(0)
        val cleanupThreadIsIo = AtomicBoolean(false)
        val parentScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        try {
            var caught: Throwable? = null
            var returnedState: DownloadState? = null
            val job = parentScope.launch {
                try {
                    returnedState = MediaDownloader.saveTempFileWithTarget(
                        srcFile = srcFile,
                        displayName = "saved.mp4",
                        expectedTotalBytes = srcFile.length(),
                        openOutput = {
                            val stream = object : FilterOutputStream(ByteArrayOutputStream()) {
                                override fun flush() {
                                    super.flush()
                                    // Simulate late cancellation during flush/close right before markMediaStoreComplete().
                                    parentScope.cancel()
                                }
                            }
                            MediaDownloader.OutputTarget(
                                stream = stream,
                                uri = null,
                                uriString = "content://media/external/video/media/100",
                                cleanup = {
                                    cleanupThreadIsIo.set(
                                        Thread.currentThread().name.contains("DefaultDispatcher-worker"),
                                    )
                                    cleanupCount.incrementAndGet()
                                },
                            )
                        },
                        markComplete = { markCompleteCalled.set(true) },
                    )
                } catch (t: Throwable) {
                    caught = t
                    throw t
                }
            }
            withTimeout(5_000L) { job.join() }

            assertNull("Late-canceled save must not return DownloadState.Saved or Failed", returnedState)
            assertTrue("Expected CancellationException, got $caught", caught is CancellationException)
            assertFalse("markMediaStoreComplete must be skipped when canceled during flush/close", markCompleteCalled.get())
            assertEquals("Cleanup must still run inside NonCancellable+IO", 1, cleanupCount.get())
            assertTrue("Cleanup must run on Dispatchers.IO worker thread", cleanupThreadIsIo.get())
        } finally {
            srcFile.delete()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun activeTempFileRegistryExcludesActiveFileFromStaleCleanup() {
        val tempDir = Files.createTempDirectory("ve_active_registry_").toFile()
        val activeFile = File(tempDir, "ve_dl_active_1.mp4.tmp").apply { writeText("active") }
        val orphanFile = File(tempDir, "ve_dl_orphan_2.mp4.tmp").apply { writeText("orphan") }
        val unrelatedFile = File(tempDir, "other_cache_file.tmp").apply { writeText("keep") }

        try {
            MediaDownloader.registerActiveTempFile(activeFile)
            assertTrue(MediaDownloader.isActiveTempFile(activeFile))

            val deletedCount = MediaDownloader.cleanupStaleTempFilesInDir(tempDir, minAgeMs = 0L)
            assertEquals(1, deletedCount)
            assertTrue("Active temp file must not be deleted", activeFile.exists())
            assertFalse("Orphaned ve_dl_*.tmp file must be deleted", orphanFile.exists())
            assertTrue("Non-ve_dl cache file must not be touched", unrelatedFile.exists())

            MediaDownloader.unregisterActiveTempFile(activeFile)
            assertFalse(MediaDownloader.isActiveTempFile(activeFile))

            val deletedAfterUnregister = MediaDownloader.cleanupStaleTempFilesInDir(tempDir, minAgeMs = 0L)
            assertEquals(1, deletedAfterUnregister)
            assertFalse("Unregistered temp file should now be cleaned up", activeFile.exists())
            assertTrue(unrelatedFile.exists())
        } finally {
            MediaDownloader.unregisterActiveTempFile(activeFile)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun activePendingUriRegistryExcludesActiveUriFromOrphanSweep() {
        val activeUri = "content://media/external/video/media/501"
        val orphanUri = "content://media/external/video/media/502"
        try {
            MediaDownloader.registerActivePendingUri(activeUri)
            assertEquals(
                listOf(orphanUri),
                MediaDownloader.filterOrphanedPendingUris(listOf(activeUri, orphanUri)),
            )

            MediaDownloader.unregisterActivePendingUri(activeUri)
            assertEquals(
                listOf(activeUri, orphanUri),
                MediaDownloader.filterOrphanedPendingUris(listOf(activeUri, orphanUri)),
            )
        } finally {
            MediaDownloader.unregisterActivePendingUri(activeUri)
        }
    }

    @Test
    fun synchronousCancelWithoutStartServiceCancelsActiveJobSkipsMarkCompleteAndCleansTarget() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val tempDir = Files.createTempDirectory("ve_sync_cancel_").toFile()
        val srcFile = File(tempDir, "ve_dl_sync_cancel.mp4.tmp").apply { writeBytes(validMp4Bytes()) }
        try {
            val enteredFlush = CompletableDeferred<Unit>()
            val allowFlushReturn = CompletableDeferred<Unit>()
            val markCompleteCalled = AtomicBoolean(false)
            val cleanupCount = AtomicInteger(0)

            val coordinator = DownloadCoordinator(
                scope = scope,
                pendingQueue = DownloadService.pendingQueue,
                onEnsureForeground = { _, _ -> },
                onStartForeground = { _, _, _ -> },
                onProgressNotification = { _, _ -> },
                onStopForegroundAndSelf = { _ -> },
                onPostDone = { _, _, _ -> fail("Cancelled download must never post done notification") },
                onPostFailed = { _, err -> fail("Cancelled download must never post failed notification: $err") },
                downloader = { _, _, publishIfAllowed ->
                    MediaDownloader.saveTempFileWithTarget(
                        srcFile = srcFile,
                        displayName = "sync_cancel.mp4",
                        expectedTotalBytes = srcFile.length(),
                        openOutput = {
                            val stream = object : FilterOutputStream(ByteArrayOutputStream()) {
                                override fun flush() {
                                    super.flush()
                                    enteredFlush.complete(Unit)
                                    runBlocking { allowFlushReturn.await() }
                                }
                            }
                            MediaDownloader.OutputTarget(
                                stream = stream,
                                uri = null,
                                uriString = "content://media/external/video/media/701",
                                cleanup = { cleanupCount.incrementAndGet() },
                            )
                        },
                        markComplete = { markCompleteCalled.set(true) },
                        publishIfAllowed = publishIfAllowed,
                    )
                },
            )

            val v1 = sampleVideo("sync_cancel")
            val gen1 = DownloadBus.startNewGeneration(v1, DownloadService.pendingQueue)
            val activeJob = coordinator.handleStart(startId = 1, gen = gen1)
            withTimeout(5_000L) { enteredFlush.await() }

            // Cancel synchronously WITHOUT delivering ACTION_CANCEL (simulates startService() failure or lag).
            val cancelResult = DownloadService.cancelSynchronously(emitCancelledState = true)
            assertEquals(v1.title, cancelResult.cancelledTitle)
            assertTrue(cancelResult.generation > gen1)
            assertTrue("Active job must be cancelled synchronously in-process", activeJob?.isCancelled == true)

            allowFlushReturn.complete(Unit)
            withTimeout(5_000L) { activeJob?.join() }

            assertFalse("markComplete must never be called after synchronous cancel", markCompleteCalled.get())
            assertEquals("Pending output target must be cleaned up", 1, cleanupCount.get())
            assertTrue(DownloadBus.state.value is DownloadState.Cancelled)
        } finally {
            scope.cancel()
            srcFile.delete()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun concurrentStartBetweenCancelSynchronouslyAndDelayedActionCancelIsNotCancelled() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val firstStarted = CompletableDeferred<Unit>()
            val stoppedStartIds = CopyOnWriteArrayList<Int>()
            val doneNotifications = CopyOnWriteArrayList<String>()
            val firstPublished = AtomicBoolean(false)
            val secondPublished = AtomicBoolean(false)

            val coordinator = DownloadCoordinator(
                scope = scope,
                pendingQueue = DownloadService.pendingQueue,
                onEnsureForeground = { _, _ -> },
                onStartForeground = { _, _, _ -> },
                onProgressNotification = { _, _ -> },
                onStopForegroundAndSelf = { startId -> stoppedStartIds.add(startId) },
                onPostDone = { title, _, _ -> doneNotifications.add(title) },
                onPostFailed = { _, err -> fail("Unexpected failure: $err") },
                downloader = { video, _, publishIfAllowed ->
                    if (video.title == "first") {
                        firstStarted.complete(Unit)
                        CompletableDeferred<Unit>().await()
                        publishIfAllowed { firstPublished.set(true) }
                        DownloadState.Saved("first.mp4", "content://test/first")
                    } else {
                        val published = publishIfAllowed { secondPublished.set(true) }
                        if (!published) throw CancellationException("Second download should not be fenced")
                        DownloadState.Saved("second.mp4", "content://test/second")
                    }
                },
            )

            val gen1 = DownloadBus.startNewGeneration(sampleVideo("first"), DownloadService.pendingQueue)
            val job1 = coordinator.handleStart(startId = 10, gen = gen1)
            withTimeout(5_000L) { firstStarted.await() }

            // User cancels first download; cancelSynchronously returns its exact generation token.
            val cancelResult = DownloadService.cancelSynchronously(emitCancelledState = true)
            assertTrue(cancelResult.generation > gen1)

            // Before ACTION_CANCEL is delivered, user starts a new download.
            val v2 = sampleVideo("second")
            val gen2 = DownloadBus.startNewGeneration(v2, DownloadService.pendingQueue)
            assertTrue(gen2 > cancelResult.generation)

            // Now delayed ACTION_CANCEL arrives carrying cancelResult.generation (NOT re-reading currentGen).
            val staleCancelJob = coordinator.handleCancel(startId = 11, preAdvancedGen = cancelResult.generation)
            assertNull("Delayed cancel for prior generation must be ignored", staleCancelJob)
            assertTrue("Newer download must remain queued", DownloadService.pendingQueue.containsKey(gen2))

            // Start the newer download and wait for completion.
            val job2 = coordinator.handleStart(startId = 12, gen = gen2)
            withTimeout(5_000L) {
                job1?.join()
                job2?.join()
            }

            assertFalse("First download must not publish", firstPublished.get())
            assertTrue("Second download must publish", secondPublished.get())
            assertEquals(listOf("second"), doneNotifications)
            assertEquals(listOf(12), stoppedStartIds)
            assertTrue(DownloadBus.state.value is DownloadState.Saved)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun downloadSingleStreamSupersedingGenBeforeMarkCompleteThrowsCancelSkipsPublishAndCleansUp() = runBlocking {
        val cleanupCount = AtomicInteger(0)
        val markCompleteCalled = AtomicBoolean(false)
        val mp4 = validMp4Bytes()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "video/mp4")
                    .body(mp4.toResponseBody("video/mp4".toMediaType()))
                    .build()
            }
            .build()

        val gen = DownloadBus.currentGen.incrementAndGet()
        var caught: Throwable? = null
        try {
            MediaDownloader.downloadSingleStreamWithTarget(
                client = client,
                targetUrl = "https://cdn.example.invalid/video.mp4",
                headers = emptyMap(),
                cookieHeader = null,
                displayName = "fenced_single.mp4",
                expectedTotalBytes = mp4.size.toLong(),
                onProgress = {},
                validateIsoBmff = { _, _ ->
                    // Supersede generation right before markComplete without cancelling coroutine directly.
                    DownloadBus.currentGen.incrementAndGet()
                    IsoBmffValidator.ValidationResult.Valid
                },
                openOutput = {
                    MediaDownloader.OutputTarget(
                        stream = ByteArrayOutputStream(),
                        uri = null,
                        uriString = "content://media/external/video/media/702",
                        cleanup = { cleanupCount.incrementAndGet() },
                    )
                },
                markComplete = { markCompleteCalled.set(true) },
                publishIfAllowed = { publish -> DownloadBus.publishIfGenActive(gen, publish) },
            )
            fail("Expected CancellationException when generation is superseded before markComplete")
        } catch (ce: CancellationException) {
            caught = ce
        }

        assertTrue("Expected CancellationException", caught is CancellationException)
        assertFalse("markComplete must not be called for superseded generation", markCompleteCalled.get())
        assertEquals("Pending MediaStore row must be cleaned up", 1, cleanupCount.get())
    }

    @Test
    fun saveTempFileSupersedingGenBeforeMarkCompleteThrowsCancelSkipsPublishAndCleansUp() = runBlocking {
        val tempDir = Files.createTempDirectory("ve_save_fence_").toFile()
        val srcFile = File(tempDir, "ve_dl_fence.mp4.tmp").apply { writeBytes(validMp4Bytes()) }
        val cleanupCount = AtomicInteger(0)
        val markCompleteCalled = AtomicBoolean(false)

        try {
            val gen = DownloadBus.currentGen.incrementAndGet()
            var caught: Throwable? = null
            try {
                MediaDownloader.saveTempFileWithTarget(
                    srcFile = srcFile,
                    displayName = "fenced_temp.mp4",
                    expectedTotalBytes = srcFile.length(),
                    openOutput = {
                        val stream = object : FilterOutputStream(ByteArrayOutputStream()) {
                            override fun flush() {
                                super.flush()
                                // Supersede generation right before markComplete without cancelling coroutine directly.
                                DownloadBus.currentGen.incrementAndGet()
                            }
                        }
                        MediaDownloader.OutputTarget(
                            stream = stream,
                            uri = null,
                            uriString = "content://media/external/video/media/703",
                            cleanup = { cleanupCount.incrementAndGet() },
                        )
                    },
                    markComplete = { markCompleteCalled.set(true) },
                    publishIfAllowed = { publish -> DownloadBus.publishIfGenActive(gen, publish) },
                )
                fail("Expected CancellationException when generation is superseded before markComplete")
            } catch (ce: CancellationException) {
                caught = ce
            }

            assertTrue("Expected CancellationException", caught is CancellationException)
            assertFalse("markComplete must not be called for superseded generation", markCompleteCalled.get())
            assertEquals("Pending MediaStore row must be cleaned up", 1, cleanupCount.get())
        } finally {
            srcFile.delete()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun cancelVsCompleteStressTestNeverPublishesAfterGenerationSuperseded() = runBlocking {
        val tempDir = Files.createTempDirectory("ve_stress_").toFile()
        val srcFile = File(tempDir, "ve_dl_stress.mp4.tmp").apply { writeBytes(validMp4Bytes()) }
        val leakedPublications = AtomicInteger(0)

        try {
            repeat(50) { iteration ->
                val gen = DownloadBus.startNewGeneration(sampleVideo("stress_$iteration"), DownloadService.pendingQueue)
                val readyToRace = CompletableDeferred<Unit>()
                val published = AtomicBoolean(false)
                val publishedWhileSuperseded = AtomicBoolean(false)
                val cleanedUp = AtomicBoolean(false)
                val returnedSaved = AtomicBoolean(false)

                val workerJob = launch(Dispatchers.IO) {
                    try {
                        val state = MediaDownloader.saveTempFileWithTarget(
                            srcFile = srcFile,
                            displayName = "stress_$iteration.mp4",
                            expectedTotalBytes = srcFile.length(),
                            openOutput = {
                                val stream = object : FilterOutputStream(ByteArrayOutputStream()) {
                                    override fun flush() {
                                        super.flush()
                                        readyToRace.complete(Unit)
                                    }
                                }
                                MediaDownloader.OutputTarget(
                                    stream = stream,
                                    uri = null,
                                    uriString = "content://media/external/video/media/800$iteration",
                                    cleanup = { cleanedUp.set(true) },
                                )
                            },
                            markComplete = {
                                if (DownloadBus.currentGen.get() != gen) {
                                    publishedWhileSuperseded.set(true)
                                }
                                published.set(true)
                            },
                            publishIfAllowed = { publish -> DownloadBus.publishIfGenActive(gen, publish) },
                        )
                        if (state is DownloadState.Saved) {
                            returnedSaved.set(true)
                        }
                    } catch (_: CancellationException) {
                        // Expected when cancel wins the race (before or during publish IPC).
                    }
                }
                DownloadBus.registerActiveJob(gen, workerJob)

                withTimeout(5_000L) { readyToRace.await() }
                DownloadService.cancelSynchronously(emitCancelledState = true)
                withTimeout(5_000L) { workerJob.join() }

                if (publishedWhileSuperseded.get() && !cleanedUp.get()) {
                    leakedPublications.incrementAndGet()
                }
                if (!returnedSaved.get()) {
                    assertTrue("Iteration $iteration: unpublished/rolled-back target must be cleaned up", cleanedUp.get())
                } else {
                    assertTrue("Iteration $iteration: Saved result must have published", published.get())
                    assertFalse("Iteration $iteration: Saved target must not be cleaned up", cleanedUp.get())
                }
            }

            assertEquals(
                "Zero IS_PENDING = 0 publications may remain uncleaned after generation is superseded",
                0,
                leakedPublications.get(),
            )
        } finally {
            srcFile.delete()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun mainThreadCancelStartAndResetDoNotBlockOnSlowPublishIpcAndRollbackOnRace() = runBlocking {
        val tempDir = Files.createTempDirectory("ve_ipc_nonblock_").toFile()
        val srcFile = File(tempDir, "ve_dl_ipc.mp4.tmp").apply { writeBytes(validMp4Bytes()) }
        val enteredPublishIpc = CountDownLatch(1)
        val allowPublishIpcReturn = CountDownLatch(1)
        val cleanedUp = AtomicBoolean(false)
        val caughtCancel = AtomicBoolean(false)

        try {
            val gen1 = DownloadBus.startNewGeneration(sampleVideo("slow_ipc"), DownloadService.pendingQueue)
            val workerJob = launch(Dispatchers.IO) {
                try {
                    MediaDownloader.saveTempFileWithTarget(
                        srcFile = srcFile,
                        displayName = "slow_ipc.mp4",
                        expectedTotalBytes = srcFile.length(),
                        openOutput = {
                            MediaDownloader.OutputTarget(
                                stream = ByteArrayOutputStream(),
                                uri = null,
                                uriString = "content://media/external/video/media/901",
                                cleanup = { cleanedUp.set(true) },
                            )
                        },
                        markComplete = {
                            enteredPublishIpc.countDown()
                            // Simulate slow MediaStore ContentResolver.update() binder IPC.
                            assertTrue(
                                "Timed out waiting for test to release simulated MediaStore IPC",
                                allowPublishIpcReturn.await(5, TimeUnit.SECONDS),
                            )
                        },
                        publishIfAllowed = { publish -> DownloadBus.publishIfGenActive(gen1, publish) },
                    )
                } catch (_: CancellationException) {
                    caughtCancel.set(true)
                }
            }
            DownloadBus.registerActiveJob(gen1, workerJob)

            assertTrue("Worker did not enter publish IPC", enteredPublishIpc.await(5, TimeUnit.SECONDS))

            // While publishIfGenActive holds publishLock across slow IPC, main-thread calls must NOT block.
            val mainThreadOpsDone = CompletableDeferred<Unit>()
            val probeThread = Thread {
                val cancelResult = DownloadService.cancelSynchronously(emitCancelledState = true)
                assertTrue(cancelResult.generation > gen1)
                DownloadBus.resetIfNotDownloading()
                assertEquals(DownloadState.Idle, DownloadBus.state.value)
                val gen2 = DownloadBus.startNewGeneration(sampleVideo("next_video"), DownloadService.pendingQueue)
                assertTrue(gen2 > cancelResult.generation)
                DownloadBus.cancelActiveDownload(emitCancelledState = false, pendingQueue = DownloadService.pendingQueue)
                mainThreadOpsDone.complete(Unit)
            }.apply { start() }

            withTimeout(2_000L) { mainThreadOpsDone.await() }
            probeThread.join(2_000L)
            assertFalse("Main-thread state operations must not block on publishLock", probeThread.isAlive)

            // Release the simulated slow IPC; publishIfGenActive must detect gen1 was superseded and trigger rollback cleanup.
            allowPublishIpcReturn.countDown()
            withTimeout(5_000L) { workerJob.join() }

            assertTrue("Worker must throw CancellationException when superseded mid-IPC", caughtCancel.get())
            assertTrue("Mid-IPC cancelled target must be cleaned up in finally", cleanedUp.get())
        } finally {
            allowPublishIpcReturn.countDown()
            srcFile.delete()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun handleStartPreservesExistingActiveJobWhenRegisterActiveJobFails() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pendingQueue = ConcurrentHashMap<Long, ExtractedVideo>()
            val firstStarted = CompletableDeferred<Unit>()
            val allowFirstCleanup = CompletableDeferred<Unit>()
            val supersedeOnSecondStart = AtomicBoolean(false)

            val coordinator = DownloadCoordinator(
                scope = scope,
                pendingQueue = pendingQueue,
                onEnsureForeground = { _, _ -> },
                onStartForeground = { title, _, _ ->
                    if (title == "second" && supersedeOnSecondStart.compareAndSet(true, false)) {
                        // Supersede gen2 right before handleStart registers newJob in DownloadBus.
                        DownloadBus.currentGen.incrementAndGet()
                    }
                },
                onProgressNotification = { _, _ -> },
                onStopForegroundAndSelf = { _ -> },
                onPostDone = { _, _, _ -> },
                onPostFailed = { _, _ -> },
                downloader = { _, _ ->
                    try {
                        firstStarted.complete(Unit)
                        CompletableDeferred<Unit>().await()
                        DownloadState.Saved("first.mp4", "content://test/1")
                    } finally {
                        withContext(NonCancellable + Dispatchers.IO) {
                            allowFirstCleanup.await()
                        }
                    }
                },
            )

            val gen1 = DownloadBus.startNewGeneration(sampleVideo("first"), pendingQueue)
            val job1 = coordinator.handleStart(startId = 1, gen = gen1)
            withTimeout(5_000L) { firstStarted.await() }

            val gen2 = DownloadBus.startNewGeneration(sampleVideo("second"), pendingQueue)
            supersedeOnSecondStart.set(true)
            val job2 = coordinator.handleStart(startId = 2, gen = gen2)

            assertNull("Superseded handleStart must return null when registerActiveJob fails", job2)
            assertEquals(
                "Still-finishing prevJob must remain tracked on coordinator.activeJob",
                job1,
                coordinator.activeJob,
            )

            allowFirstCleanup.complete(Unit)
            withTimeout(5_000L) { job1?.join() }
            assertNull("activeJob should clear once prevJob finishes", coordinator.activeJob)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun handleTimeoutDoesNotOverwriteIdleOrCancelledState() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pendingQueue = ConcurrentHashMap<Long, ExtractedVideo>()
            val stoppedStartIds = CopyOnWriteArrayList<Int>()
            val scheduledJobs = CopyOnWriteArrayList<List<Job>>()

            val coordinator = DownloadCoordinator(
                scope = scope,
                pendingQueue = pendingQueue,
                onEnsureForeground = { _, _ -> },
                onStartForeground = { _, _, _ -> },
                onProgressNotification = { _, _ -> },
                onStopForegroundAndSelf = { startId -> stoppedStartIds.add(startId) },
                onPostDone = { _, _, _ -> },
                onPostFailed = { _, _ -> },
                downloader = { _, _ -> DownloadState.Saved("x.mp4", "content://test/x") },
            )

            // Case 1: Idle state must not be overwritten with Failed.
            DownloadBus.setActive(null, DownloadState.Idle)
            val genIdle = DownloadBus.currentGen.get()
            coordinator.handleTimeoutJobs(startId = 41) { jobs -> scheduledJobs.add(jobs) }
            assertEquals(DownloadState.Idle, DownloadBus.state.value)
            assertEquals(genIdle, DownloadBus.currentGen.get())

            // Case 2: Cancelled state must not be overwritten with Failed.
            DownloadBus.setActive(sampleVideo("cancelled"), DownloadState.Cancelled())
            val genCancelled = DownloadBus.currentGen.get()
            coordinator.handleTimeoutJobs(startId = 42) { jobs -> scheduledJobs.add(jobs) }
            assertTrue("Cancelled state must be preserved on late timeout", DownloadBus.state.value is DownloadState.Cancelled)
            assertEquals(genCancelled, DownloadBus.currentGen.get())

            assertEquals(listOf(41, 42), stoppedStartIds)
            assertEquals(listOf(emptyList<Job>(), emptyList<Job>()), scheduledJobs)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun handleTimeoutJobsCancelsAndPassesBothPrevJobAndDistinctBusJob() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pendingQueue = ConcurrentHashMap<Long, ExtractedVideo>()
            val job1Started = CompletableDeferred<Unit>()
            val scheduledJobs = CompletableDeferred<List<Job>>()

            val coordinator = DownloadCoordinator(
                scope = scope,
                pendingQueue = pendingQueue,
                onEnsureForeground = { _, _ -> },
                onStartForeground = { _, _, _ -> },
                onProgressNotification = { _, _ -> },
                onStopForegroundAndSelf = { _ -> },
                onPostDone = { _, _, _ -> },
                onPostFailed = { _, _ -> },
                downloader = { _, _ ->
                    job1Started.complete(Unit)
                    CompletableDeferred<Unit>().await()
                    DownloadState.Saved("x.mp4", "content://test/x")
                },
            )

            val gen1 = DownloadBus.startNewGeneration(sampleVideo("job1"), pendingQueue)
            val prevJob = coordinator.handleStart(startId = 50, gen = gen1)!!
            withTimeout(5_000L) { job1Started.await() }

            // Register a distinct job in DownloadBus to simulate prevJob != busJob.
            val distinctBusJob = scope.launch { CompletableDeferred<Unit>().await() }
            assertTrue(DownloadBus.registerActiveJob(gen1, distinctBusJob))

            coordinator.handleTimeoutJobs(startId = 50) { jobs ->
                scheduledJobs.complete(jobs)
            }

            val received = withTimeout(5_000L) { scheduledJobs.await() }
            assertEquals(listOf(prevJob, distinctBusJob), received)
            assertTrue("prevJob must be cancelled", prevJob.isCancelled)
            assertTrue("distinct busJob must be cancelled", distinctBusJob.isCancelled)
            withTimeout(5_000L) {
                prevJob.join()
                distinctBusJob.join()
            }
            assertTrue(DownloadBus.state.value is DownloadState.Failed)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun clearInputCancelsActiveDownloadFromDownloadBusAndOffloadsIdleCleanupToIo() = runBlocking {
        val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val cancelCalls = CopyOnWriteArrayList<Boolean>()
            val cleanupCalled = CountDownLatch(1)
            val cleanupThread = AtomicReference<Thread?>(null)
            val cleanupCount = AtomicInteger(0)

            val vm = ExtractorViewModel(
                application = Application(),
                extractAction = { _, _ -> ExtractResult.Failure("unused") },
                observeDownloads = false,
                cancelDownloadAction = { emitCancelled -> cancelCalls.add(emitCancelled) },
                cleanupStaleTempFilesAction = {
                    cleanupThread.set(Thread.currentThread())
                    cleanupCount.incrementAndGet()
                    cleanupCalled.countDown()
                },
                ioDispatcher = Dispatchers.IO,
                cleanupScope = cleanupScope,
            )

            // Part 1: Local UI state is still Idle, but DownloadBus.state is Downloading.
            assertEquals(DownloadState.Idle, vm.state.value.downloadState)
            DownloadBus.setActive(
                sampleVideo("bus_active"),
                DownloadState.Downloading(0.25f, 250L, 1000L),
            )

            vm.clearInput()

            assertEquals("clearInput must cancel active download via DownloadBus.state", listOf(false), cancelCalls)
            assertEquals("Stale temp cleanup must not run while cancelling active download", 0, cleanupCount.get())
            assertEquals("已取消未完成的下载并清理临时文件", vm.state.value.snackbarMessage)

            // Part 2: Both local UI state and DownloadBus.state are Idle -> cleanup runs off caller/main thread on IO.
            DownloadBus.setActive(null, DownloadState.Idle)
            val callerThread = Thread.currentThread()

            vm.clearInput()

            assertTrue("Timed out waiting for IO stale temp-file cleanup", cleanupCalled.await(5, TimeUnit.SECONDS))
            assertEquals(1, cleanupCount.get())
            val ranOn = cleanupThread.get()
            assertTrue("Cleanup must not run on caller/main thread", ranOn != null && ranOn !== callerThread)
            assertTrue(
                "Cleanup must run on Dispatchers.IO worker thread, got ${ranOn?.name}",
                ranOn?.name?.contains("DefaultDispatcher-worker") == true,
            )
        } finally {
            cleanupScope.cancel()
        }
    }
}
