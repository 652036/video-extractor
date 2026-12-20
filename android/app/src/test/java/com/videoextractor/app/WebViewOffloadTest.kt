package com.videoextractor.app

import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.engine.SniffHelper
import com.videoextractor.app.engine.WebViewSessionCoordinator
import com.videoextractor.app.engine.XWebCapture
import com.videoextractor.app.model.ExtractResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class WebViewOffloadTest {

    private val executors = mutableListOf<java.util.concurrent.ExecutorService>()

    private fun singleThreadDispatcher(name: String) =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, name).apply { isDaemon = true }
        }.also { executors.add(it) }.asCoroutineDispatcher()

    @After
    fun tearDown() {
        HttpClients.resetCookieLookupForTest()
        HttpClients.invalidateCookieCache()
        for (executor in executors) {
            executor.shutdownNow()
        }
        executors.clear()
    }

    private fun buildOneMbHtmlFixture(videoId: String, directUrl: String): String {
        val padding = "<!--" + "x".repeat(950_000) + "-->"
        return """<html><head><title>TikTok</title></head><body>$padding
            <script id="SIGI_STATE">{"ItemModule":{"$videoId":{"id":"$videoId","desc":"large-html","video":{"playAddr":"$directUrl"}}}}</script>
            </body></html>"""
    }

    private fun buildTwoMbDouyinRouterJson(awemeId: String, directUrl: String): String {
        val pad = "a".repeat(1_800_000)
        return """{"loaderData":{"pad":"$pad"},"items":[{"aweme_id":"$awemeId","desc":"large-router","video":{"play_addr":{"url_list":["$directUrl"]}}}]}"""
    }

    private fun buildXianyuMtopJson(itemId: String, videoUrl: String): String =
        """{"data":{"itemDO":{"itemId":"$itemId","title":"xianyu-item","itemVideos":[{"url":"$videoUrl"}]}}}"""

    private fun buildXGraphQlResponse(tweetId: String, videoUrl: String): String =
        """{"data":{"threaded_conversation_with_injections_v2":{"instructions":[{"entries":[{"content":{"itemContent":{"tweet_results":{"result":{
            "__typename":"Tweet","rest_id":"$tweetId","legacy":{"id_str":"$tweetId","full_text":"tweet $tweetId","extended_entities":{"media":[{
                "type":"video","video_info":{"variants":[{"content_type":"video/mp4","bitrate":800,"url":"$videoUrl"}]}
            }]}}
        }}}}}]}]}}}"""

    @Test
    fun benchmarkMainThreadDispatchStaysUnder2MsFor1MbHtmlAnd2MbJson() {
        val mainDispatcher = singleThreadDispatcher("test-main")
        val defaultDispatcher = singleThreadDispatcher("test-default")
        val ioDispatcher = singleThreadDispatcher("test-io")
        val coordinator = WebViewSessionCoordinator(defaultDispatcher, ioDispatcher, mainDispatcher)

        try {
            val videoId = "7321000000000000001"
            val pageUrl = "https://www.tiktok.com/@user/video/$videoId"
            val directUrl = "https://cdn.example.com/large-video.mp4"
            val html = buildOneMbHtmlFixture(videoId, directUrl)
            assertTrue("HTML fixture should be ~1 MB", html.length >= 950_000)
            val escapedHtml = JSONObject.quote(html)

            val douyinUrl = "https://www.douyin.com/video/$videoId"
            val douyinObserved = "https://m.douyin.com/share/video/$videoId"
            val routerJson = buildTwoMbDouyinRouterJson(videoId, directUrl)
            assertTrue("JSON fixture should be ~1.8-2 MB", routerJson.length >= 1_800_000)
            val escapedRouter = JSONObject.quote(routerJson)

            // Warm up JSONTokener / parser classes before timing.
            SniffHelper.parseStructuredHtml(
                """<script id="SIGI_STATE">{"ItemModule":{"$videoId":{"id":"$videoId","desc":"warmup","video":{"playAddr":"$directUrl"}}}}</script>""",
                pageUrl,
            )
            SniffHelper.parseDouyinRouter(
                """{"items":[{"aweme_id":"$videoId","desc":"warmup","video":{"play_addr":{"url_list":["$directUrl"]}}}]}""",
                douyinUrl,
                douyinObserved,
            )

            // Measure inline parsing time on 1 MB HTML and ~2 MB JSON.
            val inlineStartNs = System.nanoTime()
            val inlineHtml = JSONTokener(escapedHtml).nextValue() as String
            val inlineHtmlRes = SniffHelper.parseStructuredHtml(inlineHtml, pageUrl)
            val inlineRouter = JSONTokener(escapedRouter).nextValue() as String
            val inlineRouterRes = SniffHelper.parseDouyinRouter(inlineRouter, douyinUrl, douyinObserved)
            val inlineElapsedMs = (System.nanoTime() - inlineStartNs) / 1_000_000.0
            assertTrue(inlineHtmlRes is ExtractResult.Success)
            assertTrue(inlineRouterRes is ExtractResult.Success)

            // Measure main-thread dispatch overhead when offloaded via WebViewSessionCoordinator.
            val htmlDone = CountDownLatch(1)
            val routerDone = CountDownLatch(1)
            val htmlResult = AtomicReference<ExtractResult?>()
            val routerResult = AtomicReference<ExtractResult?>()
            val dispatchTimesMs = DoubleArray(2)

            runBlocking(mainDispatcher) {
                val gen = coordinator.currentGeneration()

                val t0 = System.nanoTime()
                coordinator.launchLatest(WebViewSessionCoordinator.LANE_STRUCTURED_HTML, expectedGeneration = gen) {
                    val unescaped = JSONTokener(escapedHtml).nextValue() as String
                    htmlResult.set(SniffHelper.parseStructuredHtml(unescaped, pageUrl))
                    htmlDone.countDown()
                }
                dispatchTimesMs[0] = (System.nanoTime() - t0) / 1_000_000.0

                val t1 = System.nanoTime()
                coordinator.launchLatest(WebViewSessionCoordinator.LANE_DOUYIN_ROUTER, expectedGeneration = gen) {
                    val unescaped = JSONTokener(escapedRouter).nextValue() as String
                    routerResult.set(SniffHelper.parseDouyinRouter(unescaped, douyinUrl, douyinObserved))
                    routerDone.countDown()
                }
                dispatchTimesMs[1] = (System.nanoTime() - t1) / 1_000_000.0
            }

            assertTrue("Timed out waiting for background HTML parse", htmlDone.await(15, TimeUnit.SECONDS))
            assertTrue("Timed out waiting for background JSON parse", routerDone.await(15, TimeUnit.SECONDS))
            assertEquals(directUrl, (htmlResult.get() as ExtractResult.Success).video.directUrl)
            assertEquals(directUrl, (routerResult.get() as ExtractResult.Success).video.directUrl)

            assertTrue(
                "Expected 1 MB HTML main-thread dispatch < 2.0 ms, was ${dispatchTimesMs[0]} ms (inline=${inlineElapsedMs} ms)",
                dispatchTimesMs[0] < 2.0,
            )
            assertTrue(
                "Expected 2 MB JSON main-thread dispatch < 2.0 ms, was ${dispatchTimesMs[1]} ms (inline=${inlineElapsedMs} ms)",
                dispatchTimesMs[1] < 2.0,
            )
        } finally {
            coordinator.cancel()
        }
    }

    @Test
    fun parsersAndCookieLookupRunOffMainDispatcherAndNeverBlockCaller() {
        val mainDispatcher = singleThreadDispatcher("test-main-thread")
        val defaultDispatcher = singleThreadDispatcher("test-default-worker")
        val ioDispatcher = singleThreadDispatcher("test-io-worker")
        val coordinator = WebViewSessionCoordinator(defaultDispatcher, ioDispatcher, mainDispatcher)

        try {
            val videoId = "7321000000000000001"
            val xUrl = "https://x.com/example/status/$videoId"
            val xVideo = "https://video.twimg.com/ext_tw_video/100/pu/vid/a.mp4"
            val douyinUrl = "https://www.douyin.com/video/$videoId"
            val douyinObserved = "https://m.douyin.com/share/video/$videoId"
            val directUrl = "https://cdn.example.com/requested.mp4"
            val xianyuUrl = "https://h5.m.goofish.com/item?id=987654321"

            val cookieGate = CountDownLatch(1)
            val cookieEntered = CountDownLatch(1)
            val cookieThread = AtomicReference<String>()
            HttpClients.invalidateCookieCache()
            HttpClients.cookieProviderOverride = {
                cookieThread.set(Thread.currentThread().name)
                cookieEntered.countDown()
                cookieGate.await(5, TimeUnit.SECONDS)
                "sid=test-cookie"
            }

            val threads = Collections.synchronizedMap(HashMap<String, String>())
            val allDone = CountDownLatch(5)
            val mainThreadName = AtomicReference<String>()
            val callerReturnedBeforeCookieFinished = AtomicBoolean(false)

            runBlocking(mainDispatcher) {
                mainThreadName.set(Thread.currentThread().name)
                val gen = coordinator.currentGeneration()

                coordinator.launchLatest(WebViewSessionCoordinator.LANE_STRUCTURED_HTML, expectedGeneration = gen) {
                    threads["parseStructuredHtml"] = Thread.currentThread().name
                    val res = SniffHelper.parseStructuredHtml(
                        """<script id="SIGI_STATE">{"ItemModule":{"$videoId":{"id":"$videoId","desc":"ok","video":{"playAddr":"$directUrl"}}}}</script>""",
                        "https://www.tiktok.com/@user/video/$videoId",
                    )
                    assertTrue(res is ExtractResult.Success)
                    allDone.countDown()
                }

                coordinator.launchLatest(WebViewSessionCoordinator.LANE_DOUYIN_ROUTER, expectedGeneration = gen) {
                    threads["parseDouyinRouter"] = Thread.currentThread().name
                    val res = SniffHelper.parseDouyinRouter(
                        """{"items":[{"aweme_id":"$videoId","desc":"ok","video":{"play_addr":{"url_list":["$directUrl"]}}}]}""",
                        douyinUrl,
                        douyinObserved,
                    )
                    assertTrue(res is ExtractResult.Success)
                    allDone.countDown()
                }

                coordinator.launchLatest(WebViewSessionCoordinator.LANE_BRIDGE_MTOP, expectedGeneration = gen) {
                    threads["parseXianyuDetailForTarget"] = Thread.currentThread().name
                    val res = SniffHelper.parseXianyuDetailForTarget(
                        JSONObject(buildXianyuMtopJson("987654321", directUrl)),
                        xianyuUrl,
                    )
                    assertTrue(res is ExtractResult.Success)
                    allDone.countDown()
                }

                coordinator.launchLatest(WebViewSessionCoordinator.LANE_X_POLL, expectedGeneration = gen) {
                    threads["XWebCapture.parseResponse"] = Thread.currentThread().name
                    val res = XWebCapture.parseResponse(buildXGraphQlResponse(videoId, xVideo), xUrl)
                    assertEquals(xVideo, res?.video?.directUrl)
                    allDone.countDown()
                }

                coordinator.launchIo(expectedGeneration = gen) {
                    threads["webViewCookiesFor"] = Thread.currentThread().name
                    val cookie = HttpClients.webViewCookiesFor(directUrl)
                    assertEquals("sid=test-cookie", cookie)
                    allDone.countDown()
                }

                // Caller on main thread must return immediately even while cookie IO is gated.
                callerReturnedBeforeCookieFinished.set(cookieGate.count == 1L)
            }

            assertTrue("Main caller must not block on cookie lookup", callerReturnedBeforeCookieFinished.get())
            assertTrue("Cookie lookup should start on IO thread", cookieEntered.await(5, TimeUnit.SECONDS))
            cookieGate.countDown()
            assertTrue("All background tasks should complete", allDone.await(10, TimeUnit.SECONDS))

            val mainPrefix = "test-main-thread"
            assertTrue("Expected main caller on main thread", mainThreadName.get().startsWith(mainPrefix))
            for (op in listOf("parseStructuredHtml", "parseDouyinRouter", "parseXianyuDetailForTarget", "XWebCapture.parseResponse")) {
                val worker = threads[op].orEmpty()
                assertTrue("Expected $op on default worker, got $worker", worker.startsWith("test-default-worker"))
                assertFalse("$op must never run on main thread, got $worker", worker.startsWith(mainPrefix))
            }
            val cookieWorker = threads["webViewCookiesFor"].orEmpty()
            val providerWorker = cookieThread.get().orEmpty()
            assertTrue("Expected webViewCookiesFor on IO worker, got $cookieWorker", cookieWorker.startsWith("test-io-worker"))
            assertTrue("Expected CookieManager read on IO worker, got $providerWorker", providerWorker.startsWith("test-io-worker"))
            assertFalse("Cookie lookup must never run on main thread, got $providerWorker", providerWorker.startsWith(mainPrefix))
        } finally {
            coordinator.cancel()
        }
    }

    @Test
    fun rapidBackToBackPayloadsOnSameLaneConflateStaleWorkWhileDistinctBridgeLanesCoexist() {
        val mainDispatcher = singleThreadDispatcher("test-main")
        val defaultDispatcher = singleThreadDispatcher("test-default")
        val ioDispatcher = singleThreadDispatcher("test-io")
        val coordinator = WebViewSessionCoordinator(defaultDispatcher, ioDispatcher, mainDispatcher)

        try {
            val firstStarted = CountDownLatch(1)
            val releaseFirst = CountDownLatch(1)
            val latestDelivered = CountDownLatch(1)
            val executedIds = Collections.synchronizedList(mutableListOf<Int>())
            val deliveredIds = Collections.synchronizedList(mutableListOf<Int>())

            val gen = coordinator.currentGeneration()
            coordinator.launchLatest(WebViewSessionCoordinator.LANE_STRUCTURED_HTML, expectedGeneration = gen) {
                executedIds.add(1)
                firstStarted.countDown()
                releaseFirst.await(5, TimeUnit.SECONDS)
                ensureActive()
                coordinator.runOnMainIfActive(gen) { deliveredIds.add(1) }
            }

            assertTrue(firstStarted.await(5, TimeUnit.SECONDS))

            // Queue rapid back-to-back payloads on the same lane while payload #1 holds the worker.
            for (id in 2..4) {
                coordinator.launchLatest(WebViewSessionCoordinator.LANE_STRUCTURED_HTML, expectedGeneration = gen) {
                    executedIds.add(id)
                    coordinator.runOnMainIfActive(gen) {
                        deliveredIds.add(id)
                        if (id == 4) latestDelivered.countDown()
                    }
                }
            }

            releaseFirst.countDown()
            assertTrue("Latest payload should be delivered on main", latestDelivered.await(5, TimeUnit.SECONDS))

            assertFalse("Stale queued payload 2 should be dropped", executedIds.contains(2))
            assertFalse("Stale queued payload 3 should be dropped", executedIds.contains(3))
            assertEquals("Only latest payload 4 should deliver its result", listOf(4), deliveredIds)

            // Verify bridge lane classification separates douyin_router, mtop, and video bursts.
            assertEquals(
                WebViewSessionCoordinator.LANE_BRIDGE_DOUYIN_ROUTER,
                WebViewSessionCoordinator.bridgeLaneForRawMessage("""{"type":"douyin_router","value":"{}"}"""),
            )
            assertEquals(
                WebViewSessionCoordinator.LANE_BRIDGE_MTOP,
                WebViewSessionCoordinator.bridgeLaneForRawMessage("""{"type":"mtop","value":"{}"}"""),
            )
            assertEquals(
                WebViewSessionCoordinator.LANE_BRIDGE_VIDEO,
                WebViewSessionCoordinator.bridgeLaneForRawMessage("""{"type":"video","value":"https://cdn.example.com/a.mp4"}"""),
            )
        } finally {
            coordinator.cancel()
        }
    }

    @Test
    fun cancellingSessionAndAdvancingGenerationPreventStaleCompletionsAndWebViewMutations() {
        val mainDispatcher = singleThreadDispatcher("test-main")
        val defaultDispatcher = singleThreadDispatcher("test-default")
        val ioDispatcher = singleThreadDispatcher("test-io")
        val coordinator = WebViewSessionCoordinator(defaultDispatcher, ioDispatcher, mainDispatcher)

        val navStarted = CountDownLatch(1)
        val navRelease = CountDownLatch(1)
        val navMutationAttempted = AtomicBoolean(false)
        val navFinished = CountDownLatch(1)

        val gen1 = coordinator.currentGeneration()
        val navJob = coordinator.launchLatest(WebViewSessionCoordinator.LANE_DOUYIN_ROUTER, expectedGeneration = gen1) {
            try {
                navStarted.countDown()
                navRelease.await(5, TimeUnit.SECONDS)
                coordinator.runOnMainIfActive(gen1) {
                    navMutationAttempted.set(true)
                }
            } finally {
                navFinished.countDown()
            }
        }
        assertTrue(navStarted.await(5, TimeUnit.SECONDS))

        // Navigation moves to a new page: generation advances and cancels old navigation-scoped job.
        val gen2 = coordinator.advanceGeneration()
        assertTrue(gen2 > gen1)
        assertFalse(coordinator.isGenerationActive(gen1))
        assertTrue(coordinator.isGenerationActive(gen2))
        navRelease.countDown()
        assertTrue(navFinished.await(5, TimeUnit.SECONDS))
        assertTrue(navJob!!.isCancelled)
        assertFalse("Stale generation must not mutate WebView", navMutationAttempted.get())

        // Now test full session cancellation (e.g. WebViewSniffer.sniff finally / Dialog onRelease).
        val deferred = CompletableDeferred<ExtractResult?>()
        val parseStarted = CountDownLatch(1)
        val parseRelease = CountDownLatch(1)
        val parseFinished = CountDownLatch(1)
        val releasedWebViewMutated = AtomicBoolean(false)

        coordinator.launchLatest(WebViewSessionCoordinator.LANE_STRUCTURED_HTML, expectedGeneration = gen2) {
            try {
                parseStarted.countDown()
                parseRelease.await(5, TimeUnit.SECONDS)
                if (coordinator.isGenerationActive(gen2) && !deferred.isCompleted) {
                    deferred.complete(null)
                }
                coordinator.runOnMainIfActive(gen2) {
                    releasedWebViewMutated.set(true)
                }
            } finally {
                parseFinished.countDown()
            }
        }

        assertTrue(parseStarted.await(5, TimeUnit.SECONDS))
        coordinator.cancel()
        deferred.cancel()
        parseRelease.countDown()

        assertTrue(parseFinished.await(5, TimeUnit.SECONDS))
        assertFalse("Coordinator must be inactive after cancel", coordinator.isActive)
        assertFalse("Zero parsing coroutines should remain active after cancel", coordinator.hasActiveJobs())
        assertTrue("Deferred remains cancelled, not completed with stale result", deferred.isCancelled)
        assertFalse("Released WebView must never be mutated after cancel", releasedWebViewMutated.get())
    }

    @Test
    fun pollChainingSchedulesNextPollOnlyAfterBackgroundParseCompletes() {
        val mainDispatcher = singleThreadDispatcher("test-main")
        val defaultDispatcher = singleThreadDispatcher("test-default")
        val ioDispatcher = singleThreadDispatcher("test-io")
        val coordinator = WebViewSessionCoordinator(defaultDispatcher, ioDispatcher, mainDispatcher)

        try {
            val parseEntered = CountDownLatch(1)
            val allowParseToFinish = CountDownLatch(1)
            val nextPollScheduled = CountDownLatch(1)
            val parseCompleted = AtomicBoolean(false)
            val nextPollObservedCompletedParse = AtomicBoolean(false)
            val nextPollCount = AtomicInteger(0)
            val gen = coordinator.currentGeneration()

            coordinator.launchLatest(WebViewSessionCoordinator.LANE_X_POLL, expectedGeneration = gen) {
                parseEntered.countDown()
                allowParseToFinish.await(5, TimeUnit.SECONDS)
                XWebCapture.parseResponse("""{"data":{}}""", "https://x.com/example/status/7321000000000000001")
                parseCompleted.set(true)
                coordinator.runOnMainIfActive(gen) {
                    nextPollObservedCompletedParse.set(parseCompleted.get())
                    nextPollCount.incrementAndGet()
                    nextPollScheduled.countDown()
                }
            }

            assertTrue(parseEntered.await(5, TimeUnit.SECONDS))
            assertEquals("Next poll must not be scheduled before parse finishes", 0, nextPollCount.get())

            allowParseToFinish.countDown()
            assertTrue(nextPollScheduled.await(5, TimeUnit.SECONDS))
            assertTrue("Next poll must run after parse completes", nextPollObservedCompletedParse.get())
            assertEquals(1, nextPollCount.get())
        } finally {
            coordinator.cancel()
        }
    }
}
