package com.videoextractor.app

import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.engine.ScopedWebViewBridge
import com.videoextractor.app.engine.SniffHelper
import com.videoextractor.app.engine.WebViewSessionCoordinator
import com.videoextractor.app.engine.XWebCapture
import com.videoextractor.app.model.ExtractResult
import com.videoextractor.app.model.ExtractedVideo
import com.videoextractor.app.ui.GenerationVideoDeduplicator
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

    @Test
    fun shouldReplaceCapturedVideoRejectsRepeatedIdenticalNonStructuredCandidate() {
        val pageUrl = "https://vimeo.com/123456789"
        val first = ExtractedVideo(
            title = "demo",
            directUrl = "https://cdn.example.com/video.mp4",
            pageUrl = pageUrl,
            platform = "Vimeo",
            engine = "browser-dom",
        )
        val identicalRepeat = first.copy(title = "demo updated title")
        val distinctEngine = first.copy(engine = "browser-sniff")
        val distinctUrl = first.copy(directUrl = "https://cdn.example.com/video_hd.mp4")
        val structuredUpgrade = first.copy(engine = "browser-router")

        assertTrue(SniffHelper.shouldReplaceCapturedVideo(null, first))
        assertFalse(SniffHelper.shouldReplaceCapturedVideo(first, identicalRepeat))
        assertTrue(SniffHelper.shouldReplaceCapturedVideo(first, distinctEngine))
        assertTrue(SniffHelper.shouldReplaceCapturedVideo(first, distinctUrl))
        assertTrue(SniffHelper.shouldReplaceCapturedVideo(first, structuredUpgrade))
        // Repeated structured payload is still allowed to update.
        assertTrue(SniffHelper.shouldReplaceCapturedVideo(structuredUpgrade, structuredUpgrade))
    }

    @Test
    fun buildHookJsParameterizesDomScanningAndRouterPollingByTargetUrl() {
        val nonStructuredScript = SniffHelper.buildHookJs("https://vimeo.com/123456789")
        assertTrue(nonStructuredScript.contains("var scanDomMedia = true;"))
        assertTrue(nonStructuredScript.contains("var pollRouterData = false;"))

        val douyinScript = SniffHelper.buildHookJs("https://www.douyin.com/video/7321000000000000001")
        assertTrue(douyinScript.contains("var scanDomMedia = false;"))
        assertTrue(douyinScript.contains("var pollRouterData = true;"))

        val xianyuScript = SniffHelper.buildHookJs("https://h5.m.goofish.com/item?id=987654321")
        assertTrue(xianyuScript.contains("var scanDomMedia = false;"))
        assertTrue(xianyuScript.contains("var pollRouterData = false;"))

        val tiktokScript = SniffHelper.buildHookJs("https://www.tiktok.com/@user/video/7321000000000000001")
        assertTrue(tiktokScript.contains("var scanDomMedia = false;"))
        assertTrue(tiktokScript.contains("var pollRouterData = false;"))

        // ScopedWebViewBridge wires target-specific hook scripts.
        val coordinator = WebViewSessionCoordinator()
        try {
            val nonStructuredBridge = ScopedWebViewBridge("https://vimeo.com/123456789", coordinator) { _, _, _, _ -> }
            val structuredBridge = ScopedWebViewBridge("https://www.tiktok.com/@user/video/7321000000000000001", coordinator) { _, _, _, _ -> }
            assertEquals(nonStructuredScript, nonStructuredBridge.hookJs)
            assertEquals(tiktokScript, structuredBridge.hookJs)
        } finally {
            coordinator.cancel()
        }
    }

    @Test
    fun hookJsDeduplicatesBridgeEventsWatermarksResourcesGuardsPlayAndSilencesStructuredTargets() {
        val nonStructuredScript = SniffHelper.buildHookJs("https://vimeo.com/123456789")
        val douyinScript = SniffHelper.buildHookJs("https://www.douyin.com/video/7321000000000000001")
        val xianyuScript = SniffHelper.buildHookJs("https://h5.m.goofish.com/item?id=987654321")

        val harness = """
            const vm = require('vm');
            const input = JSON.parse(require('fs').readFileSync(0, 'utf8'));

            function runSimulation(scriptSource, opts) {
              const messages = [];
              let playCalls = 0;
              let resourceScans = 0;
              let intervalFn = null;
              let intervalScheduled = 0;
              let intervalCleared = 0;
              let nextTimerId = 1;
              let activeTimerId = null;

              const videoEl = {
                tagName: 'VIDEO',
                currentSrc: opts.videoSrc || '',
                src: opts.videoSrc || '',
                muted: false,
                defaultMuted: false,
                volume: 1,
                getAttribute: function() { return this.src; },
                play: function() { playCalls++; return Promise.resolve(); },
              };

              let rawEntries = (opts.initialEntries || []).slice();
              const trackedEntries = () => new Proxy(rawEntries, {
                get(target, prop, receiver) {
                  if (typeof prop === 'string' && /^\d+$/.test(prop)) {
                    resourceScans++;
                  }
                  return Reflect.get(target, prop, receiver);
                },
              });

              function FakeXHR() {
                this._listeners = {};
                this.responseText = '';
              }
              FakeXHR.prototype.open = function() {};
              FakeXHR.prototype.send = function() {};
              FakeXHR.prototype.addEventListener = function(ev, cb) {
                (this._listeners[ev] = this._listeners[ev] || []).push(cb);
              };

              const sandbox = {
                console,
                Promise,
                Set: opts.disableSet ? undefined : Set,
                WeakSet: opts.disableWeakSet ? undefined : WeakSet,
                XMLHttpRequest: FakeXHR,
                document: {
                  querySelectorAll: () => (opts.includeVideo === false ? [] : [videoEl]),
                },
                performance: {
                  getEntriesByType: (type) => (type === 'resource' ? trackedEntries() : []),
                },
                setInterval: (fn, ms) => {
                  intervalScheduled++;
                  intervalFn = fn;
                  activeTimerId = nextTimerId++;
                  return activeTimerId;
                },
                clearInterval: (id) => {
                  if (id === activeTimerId) {
                    intervalCleared++;
                    intervalFn = null;
                    activeTimerId = null;
                  }
                },
              };
              sandbox.window = sandbox;
              sandbox.top = sandbox;
              if (opts.useChannel !== false) {
                sandbox.__veChannel = {
                  postMessage: (raw) => messages.push(JSON.parse(raw)),
                };
              }
              sandbox.fetch = () => Promise.resolve({
                clone: () => ({ text: () => Promise.resolve('{"data":{"itemDO":{"itemId":"987654321"}}}') }),
              });

              vm.runInNewContext(scriptSource, sandbox);

              return {
                sandbox,
                messages,
                get playCalls() { return playCalls; },
                get resourceScans() { return resourceScans; },
                get intervalScheduled() { return intervalScheduled; },
                get intervalCleared() { return intervalCleared; },
                get hasActiveTimer() { return intervalFn !== null; },
                pushEntry(name) { rawEntries.push({ name }); },
                replaceEntries(names) { rawEntries = names.map((name) => ({ name })); },
                tick() { if (intervalFn) intervalFn(); },
              };
            }

            // 1. Non-structured page: 12 scans (initial + 11 ticks at 900 ms) with 1 <video> element and 15 cumulative media entries.
            const nonStruct = runSimulation(input.nonStructuredScript, {
              videoSrc: 'https://cdn.example.com/media_0.mp4',
              initialEntries: [
                { name: 'https://cdn.example.com/media_0.mp4' },
                { name: 'https://cdn.example.com/media_1.mp4' },
                { name: 'https://cdn.example.com/media_2.mp4' },
                { name: 'https://cdn.example.com/media_3.mp4' },
              ],
            });
            for (let t = 1; t < 12; t++) {
              nonStruct.pushEntry('https://cdn.example.com/media_' + (t + 3) + '.mp4');
              nonStruct.tick();
            }
            const nonStructStats = {
              postMessages: nonStruct.messages.length,
              playCalls: nonStruct.playCalls,
              resourceScans: nonStruct.resourceScans,
              intervalScheduled: nonStruct.intervalScheduled,
            };

            // Verify watermark resets to 0 when performance resource buffer shrinks.
            nonStruct.replaceEntries(['https://cdn.example.com/after_clear.mp4']);
            nonStruct.tick();
            const afterClearMessages = nonStruct.messages.length;

            // 2. WeakSet fallback still guards v.play() to 1 call.
            const weakFallback = runSimulation(input.nonStructuredScript, {
              videoSrc: 'https://cdn.example.com/fallback.mp4',
              disableWeakSet: true,
            });
            for (let t = 0; t < 5; t++) weakFallback.tick();

            // 3. Fallback __veDrainEvents when __veChannel is absent deduplicates queued video URLs.
            const drainFallback = runSimulation(input.nonStructuredScript, {
              videoSrc: 'https://cdn.example.com/drain.mp4',
              useChannel: false,
            });
            for (let t = 0; t < 5; t++) drainFallback.tick();
            const drained = JSON.parse(drainFallback.sandbox.__veDrainEvents());

            // 4. Structured-target Douyin page: 0 video messages, router emitted once, timer cleared.
            const douyin = runSimulation(input.douyinScript, {
              videoSrc: 'https://cdn.example.com/ignored.mp4',
              initialEntries: [{ name: 'https://cdn.example.com/ignored_res.mp4' }],
            });
            douyin.tick();
            douyin.sandbox._ROUTER_DATA = { items: [{ aweme_id: '7321000000000000001', video: { play_addr: { url_list: ['https://cdn.example.com/dy.mp4'] } } }] };
            douyin.tick();
            douyin.tick();

            // 5. Structured-target Xianyu page: 0 video messages, 0 timers scheduled, MTOP fetch still captured.
            const xianyu = runSimulation(input.xianyuScript, {
              videoSrc: 'https://cdn.example.com/ignored.mp4',
              initialEntries: [{ name: 'https://cdn.example.com/ignored_res.mp4' }],
            });
            Promise.resolve(xianyu.sandbox.fetch('https://h5api.m.goofish.com/h5/mtop.taobao.idle.pc.detail/1.0/'))
              .then(() => new Promise((r) => setImmediate(r)))
              .then(() => {
                process.stdout.write(JSON.stringify({
                  nonStructStats,
                  afterClearMessages,
                  weakFallbackPlayCalls: weakFallback.playCalls,
                  drainedCount: drained.length,
                  drainedType: drained[0] && drained[0].type,
                  douyinMessages: douyin.messages.map((m) => m.type),
                  douyinPlayCalls: douyin.playCalls,
                  douyinResourceScans: douyin.resourceScans,
                  douyinTimerCleared: douyin.intervalCleared,
                  douyinHasActiveTimer: douyin.hasActiveTimer,
                  xianyuMessages: xianyu.messages.map((m) => m.type),
                  xianyuPlayCalls: xianyu.playCalls,
                  xianyuResourceScans: xianyu.resourceScans,
                  xianyuIntervalScheduled: xianyu.intervalScheduled,
                }));
              });
        """.trimIndent()

        val payload = JSONObject()
            .put("nonStructuredScript", nonStructuredScript)
            .put("douyinScript", douyinScript)
            .put("xianyuScript", xianyuScript)
            .toString()

        val process = ProcessBuilder("node", "-e", harness)
            .redirectErrorStream(false)
            .start()
        process.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
        val stdout = process.inputStream.bufferedReader(Charsets.UTF_8).readText()
        val stderr = process.errorStream.bufferedReader(Charsets.UTF_8).readText()
        assertTrue("Node simulation timed out", process.waitFor(15, TimeUnit.SECONDS))
        assertEquals("Node simulation failed: $stderr", 0, process.exitValue())

        val result = JSONObject(stdout)
        val nonStruct = result.getJSONObject("nonStructStats")
        assertEquals(15, nonStruct.getInt("postMessages"))
        assertEquals(1, nonStruct.getInt("playCalls"))
        assertEquals(15, nonStruct.getInt("resourceScans"))
        assertEquals(1, nonStruct.getInt("intervalScheduled"))
        assertEquals(16, result.getInt("afterClearMessages"))

        assertEquals(1, result.getInt("weakFallbackPlayCalls"))
        assertEquals(1, result.getInt("drainedCount"))
        assertEquals("video", result.getString("drainedType"))

        val douyinMsgs = result.getJSONArray("douyinMessages")
        assertEquals(1, douyinMsgs.length())
        assertEquals("douyin_router", douyinMsgs.getString(0))
        assertEquals(0, result.getInt("douyinPlayCalls"))
        assertEquals(0, result.getInt("douyinResourceScans"))
        assertEquals(1, result.getInt("douyinTimerCleared"))
        assertFalse(result.getBoolean("douyinHasActiveTimer"))

        val xianyuMsgs = result.getJSONArray("xianyuMessages")
        assertEquals(1, xianyuMsgs.length())
        assertEquals("mtop", xianyuMsgs.getString(0))
        assertEquals(0, result.getInt("xianyuPlayCalls"))
        assertEquals(0, result.getInt("xianyuResourceScans"))
        assertEquals(0, result.getInt("xianyuIntervalScheduled"))
    }

    @Test
    fun generationVideoDeduplicatorPreventsDuplicateLaunchIoWithinSameGenerationAndResetsOnNavigation() {
        val mainDispatcher = singleThreadDispatcher("test-main")
        val defaultDispatcher = singleThreadDispatcher("test-default")
        val ioDispatcher = singleThreadDispatcher("test-io")
        val coordinator = WebViewSessionCoordinator(defaultDispatcher, ioDispatcher, mainDispatcher)
        val deduplicator = GenerationVideoDeduplicator()

        try {
            val ioLaunches = AtomicInteger(0)
            val firstBatchDone = CountDownLatch(2)
            val secondGenDone = CountDownLatch(1)

            fun simulateRecordVideo(
                url: String,
                engineTag: String,
                expectedGeneration: Long,
                latch: CountDownLatch,
            ) {
                if (!coordinator.isGenerationActive(expectedGeneration)) return
                if (!deduplicator.markIfNew(expectedGeneration, engineTag, url)) return
                coordinator.launchIo(expectedGeneration = expectedGeneration) {
                    ioLaunches.incrementAndGet()
                    latch.countDown()
                }
            }

            val gen1 = coordinator.currentGeneration()
            val videoUrl = "https://cdn.example.com/stream.mp4"

            // Repeated identical ("browser-dom", videoUrl) events in the same generation launch IO only once.
            repeat(5) {
                simulateRecordVideo(videoUrl, "browser-dom", gen1, firstBatchDone)
            }
            // A distinct engineTag for the same URL still launches once.
            simulateRecordVideo(videoUrl, "browser-sniff", gen1, firstBatchDone)
            simulateRecordVideo(videoUrl, "browser-sniff", gen1, firstBatchDone)

            assertTrue("Expected 2 distinct IO launches in gen1", firstBatchDone.await(5, TimeUnit.SECONDS))
            assertEquals(2, ioLaunches.get())

            // Advancing navigation generation resets the deduplication set.
            val gen2 = coordinator.advanceGeneration()
            deduplicator.reset(gen2)

            // Stale gen1 events are rejected and never rewind gen2.
            assertFalse(deduplicator.markIfNew(gen1, "browser-dom", "https://cdn.example.com/stale.mp4"))

            // Same (engineTag, cleanUrl) is accepted again in gen2 and deduplicated thereafter.
            simulateRecordVideo(videoUrl, "browser-dom", gen2, secondGenDone)
            simulateRecordVideo(videoUrl, "browser-dom", gen2, secondGenDone)

            assertTrue("Expected 1 IO launch in gen2", secondGenDone.await(5, TimeUnit.SECONDS))
            assertEquals(3, ioLaunches.get())
        } finally {
            coordinator.cancel()
        }
    }
}
