package com.videoextractor.app.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/**
 * Session-scoped coroutine coordinator shared by [WebViewSniffer] and InteractiveWebViewDialog.
 *
 * - Runs CPU-bound HTML/JSON unescaping and parsing on [defaultDispatcher] (`Dispatchers.Default`).
 * - Runs `CookieManager` reads and flushes on [ioDispatcher] (`Dispatchers.IO`).
 * - Bounces `WebView` mutations and Compose state updates back to [mainDispatcher] after verifying
 *   the session and navigation generation are still active.
 * - Applies per-lane latest-only conflation so repeated callbacks on the same lane cancel stale work.
 */
internal class WebViewSessionCoordinator(
    internal val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
    internal val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    internal val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) {
    private val supervisorJob = SupervisorJob()
    private val exceptionHandler = CoroutineExceptionHandler { _, _ -> }
    private val scope = CoroutineScope(supervisorJob + defaultDispatcher + exceptionHandler)

    private val lock = Any()
    private val generation = AtomicLong(0L)
    private var active = true
    private val laneJobs = HashMap<String, Job>()
    private val navigationLanes = HashSet<String>()

    val isActive: Boolean
        get() = synchronized(lock) { active } && scope.isActive

    fun currentGeneration(): Long = generation.get()

    fun isGenerationActive(expectedGeneration: Long? = null): Boolean {
        if (!isActive) return false
        return expectedGeneration == null || generation.get() == expectedGeneration
    }

    /**
     * Advances the navigation generation and cancels all in-flight navigation-scoped lane jobs
     * while keeping session-level work (such as cookie flushes) alive.
     */
    fun advanceGeneration(): Long {
        val next = generation.incrementAndGet()
        val toCancel = ArrayList<Job>()
        synchronized(lock) {
            for (lane in navigationLanes) {
                laneJobs.remove(lane)?.let(toCancel::add)
            }
            navigationLanes.clear()
        }
        toCancel.forEach { it.cancel() }
        return next
    }

    /**
     * Launches work on [lane] with latest-only conflation: any previous queued or running job
     * on the same [lane] is cancelled before starting the new job.
     */
    fun launchLatest(
        lane: String,
        expectedGeneration: Long? = null,
        dispatcher: CoroutineDispatcher = defaultDispatcher,
        block: suspend CoroutineScope.() -> Unit,
    ): Job? {
        var previous: Job? = null
        val job: Job
        synchronized(lock) {
            if (!active || !scope.isActive) return null
            if (expectedGeneration != null && generation.get() != expectedGeneration) return null
            previous = laneJobs[lane]
            job = scope.launch(dispatcher, start = CoroutineStart.LAZY) {
                if (!isGenerationActive(expectedGeneration)) return@launch
                try {
                    block()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    // Isolated per-lane failure; never crash the session or host thread.
                }
            }
            laneJobs[lane] = job
            if (expectedGeneration != null) {
                navigationLanes.add(lane)
            }
        }
        previous?.cancel()
        job.invokeOnCompletion {
            synchronized(lock) {
                if (laneJobs[lane] === job) {
                    laneJobs.remove(lane)
                }
            }
        }
        job.start()
        return job
    }

    /** Launches latest-only conflated IO work (e.g. `CookieManager.flush()`). */
    fun launchLatestIo(
        lane: String,
        expectedGeneration: Long? = null,
        block: suspend CoroutineScope.() -> Unit,
    ): Job? = launchLatest(
        lane = lane,
        expectedGeneration = expectedGeneration,
        dispatcher = ioDispatcher,
        block = block,
    )

    /** Launches non-conflated IO work scoped to this session (e.g. cookie lookup for a media candidate). */
    fun launchIo(
        expectedGeneration: Long? = null,
        block: suspend CoroutineScope.() -> Unit,
    ): Job? {
        synchronized(lock) {
            if (!active || !scope.isActive) return null
            if (expectedGeneration != null && generation.get() != expectedGeneration) return null
        }
        return scope.launch(ioDispatcher) {
            if (!isGenerationActive(expectedGeneration)) return@launch
            try {
                block()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Isolated IO failure.
            }
        }
    }

    /**
     * Switches to [mainDispatcher] and runs [block] only if the session and [expectedGeneration]
     * remain active both before and after the thread switch.
     */
    suspend fun runOnMainIfActive(
        expectedGeneration: Long? = null,
        block: () -> Unit,
    ) {
        if (!isGenerationActive(expectedGeneration)) return
        withContext(mainDispatcher) {
            if (!isGenerationActive(expectedGeneration)) return@withContext
            block()
        }
    }

    /** Cancels the entire session scope and all in-flight lane jobs. */
    fun cancel() {
        val toCancel = ArrayList<Job>()
        synchronized(lock) {
            if (!active && laneJobs.isEmpty()) {
                scope.cancel()
                return
            }
            active = false
            toCancel.addAll(laneJobs.values)
            laneJobs.clear()
            navigationLanes.clear()
        }
        toCancel.forEach { it.cancel() }
        scope.cancel()
    }

    internal fun hasActiveJobs(): Boolean =
        supervisorJob.children.any { it.isActive }

    companion object {
        const val LANE_STRUCTURED_HTML = "structured_html"
        const val LANE_DOUYIN_ROUTER = "douyin_router"
        const val LANE_X_POLL = "x_poll"
        const val LANE_BRIDGE_DRAIN = "bridge_drain"
        const val LANE_BRIDGE_DOUYIN_ROUTER = "bridge_douyin_router"
        const val LANE_BRIDGE_MTOP = "bridge_mtop"
        const val LANE_BRIDGE_VIDEO = "bridge_video"
        const val LANE_BRIDGE_OTHER = "bridge_other"
        const val LANE_COOKIE_FLUSH = "cookie_flush"

        /**
         * O(1) prefix classification of raw bridge messages so bursts of `video` events
         * do not cancel in-flight `douyin_router` or `mtop` payloads on the same bridge.
         */
        fun bridgeLaneForRawMessage(raw: String): String {
            val head = raw.take(64)
            return when {
                head.contains("\"douyin_router\"") -> LANE_BRIDGE_DOUYIN_ROUTER
                head.contains("\"mtop\"") -> LANE_BRIDGE_MTOP
                head.contains("\"video\"") -> LANE_BRIDGE_VIDEO
                else -> LANE_BRIDGE_OTHER
            }
        }
    }
}
