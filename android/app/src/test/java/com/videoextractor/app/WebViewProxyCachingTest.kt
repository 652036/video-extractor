package com.videoextractor.app

import com.videoextractor.app.core.BlockedUrlException
import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.core.PolicyRedirectInterceptor
import com.videoextractor.app.core.PublicOnlyDns
import com.videoextractor.app.engine.NonGetRequestPolicy
import com.videoextractor.app.engine.WebViewInterceptResult
import com.videoextractor.app.engine.WebViewRequestProxy
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class WebViewProxyCachingTest {

    private val publicV4: InetAddress =
        InetAddress.getByAddress("public.example", byteArrayOf(93, 184.toByte(), 216.toByte(), 34))

    private val publicV4Alt: InetAddress =
        InetAddress.getByAddress("public.example", byteArrayOf(93, 184.toByte(), 216.toByte(), 35))

    private val loopbackV4: InetAddress =
        InetAddress.getByAddress("rebind.example", byteArrayOf(127, 0, 0, 1))

    private val rfc1918V4: InetAddress =
        InetAddress.getByAddress("lan.example", byteArrayOf(192.toByte(), 168.toByte(), 1, 10))

    private val fakeIpV4: InetAddress =
        InetAddress.getByAddress("synthetic.example", byteArrayOf(198.toByte(), 18, 0, 12))

    @Before
    fun setUp() {
        HttpClients.resetCookieLookupForTest()
        HttpClients.invalidateDnsCaches()
    }

    @After
    fun tearDown() {
        HttpClients.resetCookieLookupForTest()
        HttpClients.invalidateDnsCaches()
    }

    private fun fakeDns(lookupBlock: (String) -> List<InetAddress>): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = lookupBlock(hostname)
    }

    private fun mockProxyClient(
        dns: PublicOnlyDns,
        responder: (okhttp3.Request) -> Response = { req ->
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Type", "text/plain; charset=utf-8")
                .body("ok".toResponseBody("text/plain; charset=utf-8".toMediaType()))
                .build()
        },
    ): OkHttpClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .dns(dns)
        .followRedirects(false)
        .followSslRedirects(false)
        .addInterceptor(PolicyRedirectInterceptor())
        .addInterceptor { chain ->
            // Simulate OkHttp's ConnectInterceptor calling client.dns.lookup(host)
            dns.lookup(chain.request().url.host)
            responder(chain.request())
        }
        .build()

    @Test
    fun coldProxiedGetPlus20ConcurrentSubresourcesInvokeUnderlyingDnsOnceWithinTtlWindow() {
        var nowMs = 10_000L
        val delegateCalls = AtomicInteger(0)
        val dns = PublicOnlyDns(
            delegate = fakeDns {
                delegateCalls.incrementAndGet()
                Thread.sleep(10L)
                listOf(publicV4)
            },
            clockMs = { nowMs },
        )
        val client = mockProxyClient(dns)

        // 1) Cold proxied GET resolves once across pre-flight validation + OkHttp execution.
        val cold = WebViewRequestProxy.intercept(
            url = "https://cdn.example.com/app.js",
            method = "GET",
            client = client,
            cookieReader = { null },
        )
        assertTrue(cold is WebViewInterceptResult.Proxied)
        (cold as WebViewInterceptResult.Proxied).body.close()
        assertEquals("Cold host should resolve once instead of twice", 1, delegateCalls.get())

        // 2) 20 concurrent subresource requests to the same host reuse the cached DNS entry.
        val pool = Executors.newFixedThreadPool(20)
        try {
            val startGate = CountDownLatch(1)
            val tasks = (1..20).map { idx ->
                Callable {
                    startGate.await(5, TimeUnit.SECONDS)
                    WebViewRequestProxy.intercept(
                        url = "https://cdn.example.com/chunk-$idx.js",
                        method = "GET",
                        client = client,
                        cookieReader = { null },
                    )
                }
            }
            val futures = tasks.map { pool.submit(it) }
            startGate.countDown()
            for (future in futures) {
                val res = future.get(10, TimeUnit.SECONDS)
                assertTrue(res is WebViewInterceptResult.Proxied)
                (res as WebViewInterceptResult.Proxied).body.close()
            }
            assertEquals("Cached host should still have 1 DNS lookup after 20 concurrent requests", 1, delegateCalls.get())

            // 3) 20 concurrent requests to a brand-new cold host coalesce via singleflight into 1 lookup.
            val coldBurstCalls = AtomicInteger(0)
            val lookupStarted = CountDownLatch(1)
            val releaseLookup = CountDownLatch(1)
            val burstDns = PublicOnlyDns(
                delegate = fakeDns {
                    coldBurstCalls.incrementAndGet()
                    lookupStarted.countDown()
                    releaseLookup.await(5, TimeUnit.SECONDS)
                    listOf(publicV4)
                },
                clockMs = { nowMs },
            )
            val burstClient = mockProxyClient(burstDns)
            val burstGate = CountDownLatch(1)
            val burstFutures = (1..20).map { idx ->
                pool.submit(
                    Callable {
                        burstGate.await(5, TimeUnit.SECONDS)
                        WebViewRequestProxy.intercept(
                            url = "https://burst.example.com/img-$idx.webp",
                            method = "GET",
                            client = burstClient,
                            cookieReader = { null },
                        )
                    }
                )
            }
            burstGate.countDown()
            assertTrue("Expected leader DNS lookup to start", lookupStarted.await(5, TimeUnit.SECONDS))
            // Give follower threads time to enter singleflight wait before releasing leader.
            Thread.sleep(25L)
            releaseLookup.countDown()

            for (future in burstFutures) {
                val res = future.get(10, TimeUnit.SECONDS)
                assertTrue(res is WebViewInterceptResult.Proxied)
                (res as WebViewInterceptResult.Proxied).body.close()
            }
            assertEquals("20 concurrent cold requests must coalesce into 1 DNS lookup", 1, coldBurstCalls.get())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun publicOnlyDnsNeverCachesBlockedOrFailedLookupsAndReResolvesAfterTtlOrInvalidation() {
        var nowMs = 5_000L
        val delegateCalls = AtomicInteger(0)
        val behavior = AtomicReference<(String) -> List<InetAddress>>()

        val dns = PublicOnlyDns(
            delegate = fakeDns { host ->
                delegateCalls.incrementAndGet()
                behavior.get().invoke(host)
            },
            ttlMs = PublicOnlyDns.DEFAULT_CACHE_TTL_MS,
            maxEntries = 3,
            clockMs = { nowMs },
        )

        // 1) UnknownHostException is never cached.
        behavior.set { throw UnknownHostException("temporary dns error") }
        assertThrows(UnknownHostException::class.java) { dns.lookup("flaky.example.com") }
        assertThrows(UnknownHostException::class.java) { dns.lookup("flaky.example.com") }
        assertEquals(2, delegateCalls.get())

        // 2) BlockedUrlException (loopback, mixed dual-stack, fake-IP) is never cached.
        behavior.set { listOf(loopbackV4) }
        assertThrows(BlockedUrlException::class.java) { dns.lookup("rebind.example.com") }
        behavior.set { listOf(publicV4, rfc1918V4) }
        assertThrows(BlockedUrlException::class.java) { dns.lookup("rebind.example.com") }
        behavior.set { listOf(fakeIpV4) }
        assertThrows(BlockedUrlException::class.java) { dns.lookup("rebind.example.com") }
        assertEquals(5, delegateCalls.get())

        // Once the host resolves to a valid public address, it succeeds and caches.
        behavior.set { listOf(publicV4) }
        assertEquals(listOf(publicV4), dns.lookup("rebind.example.com"))
        assertEquals(6, delegateCalls.get())
        // Case-insensitive cache hit within TTL.
        assertEquals(listOf(publicV4), dns.lookup("REBIND.EXAMPLE.COM"))
        assertEquals(6, delegateCalls.get())

        // 3) Still cached 1ms before TTL expiry, re-resolves at TTL expiry.
        nowMs += PublicOnlyDns.DEFAULT_CACHE_TTL_MS - 1L
        assertEquals(listOf(publicV4), dns.lookup("rebind.example.com"))
        assertEquals(6, delegateCalls.get())

        nowMs += 1L
        behavior.set { listOf(publicV4Alt) }
        assertEquals(listOf(publicV4Alt), dns.lookup("rebind.example.com"))
        assertEquals(7, delegateCalls.get())

        // 4) Explicit cache invalidation (network epoch change) forces fresh resolution.
        dns.invalidateCache()
        behavior.set { listOf(publicV4) }
        assertEquals(listOf(publicV4), dns.lookup("rebind.example.com"))
        assertEquals(8, delegateCalls.get())

        // 5) Bounded eviction at maxEntries = 3 prevents unbounded growth.
        dns.lookup("host2.example.com")
        dns.lookup("host3.example.com")
        assertEquals(10, delegateCalls.get())
        // Adding a 4th distinct host when at capacity evicts the table.
        dns.lookup("host4.example.com")
        assertEquals(11, delegateCalls.get())
        // Earlier host must re-resolve after eviction.
        dns.lookup("rebind.example.com")
        assertEquals(12, delegateCalls.get())
    }

    @Test
    fun repeatedProxiedGetsHitCookieCacheAndInvalidateOnSetCookieMainFrameAndAllowNativePost() {
        var nowMs = 20_000L
        HttpClients.clockMs = { nowMs }

        val cookieReads = AtomicInteger(0)
        val currentCookie = AtomicReference("sid=v1")
        val writtenSetCookies = mutableListOf<Pair<String, String>>()

        HttpClients.cookieProviderOverride = {
            cookieReads.incrementAndGet()
            currentCookie.get()
        }
        HttpClients.cookieWriterOverride = { url, header ->
            writtenSetCookies.add(url to header)
            val pair = header.substringBefore(';').trim()
            currentCookie.set(pair)
        }

        val dns = PublicOnlyDns(
            delegate = fakeDns { listOf(publicV4) },
            clockMs = { nowMs },
        )
        val observedCookies = mutableListOf<String?>()
        val client = mockProxyClient(dns) { req ->
            observedCookies.add(req.header("Cookie"))
            when (req.url.encodedPath) {
                "/api/set-cookie" -> Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .addHeader("Set-Cookie", "sid=v2; Path=/; Secure")
                    .body("ok".toResponseBody("text/plain".toMediaType()))
                    .build()

                "/api/redirect-cookie" -> Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .header("Location", "https://public.example/assets/app.js")
                    .addHeader("Set-Cookie", "sid=v3; Path=/; Secure")
                    .body("".toResponseBody("text/plain".toMediaType()))
                    .build()

                else -> Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("ok".toResponseBody("application/javascript".toMediaType()))
                    .build()
            }
        }

        // 1) Repeated subresource GETs to the same path hit HttpClients.cookieCache.
        for (q in 1..3) {
            val res = WebViewRequestProxy.intercept(
                url = "https://public.example/assets/app.js?v=$q",
                method = "GET",
                isForMainFrame = false,
                client = client,
            )
            assertTrue(res is WebViewInterceptResult.Proxied)
            (res as WebViewInterceptResult.Proxied).body.close()
        }
        assertEquals("Repeated subresources on same path should read CookieManager once", 1, cookieReads.get())
        assertEquals(listOf("sid=v1", "sid=v1", "sid=v1"), observedCookies.takeLast(3))

        // 2) Set-Cookie on final response invalidates cookieCache.
        val setCookieRes = WebViewRequestProxy.intercept(
            url = "https://public.example/api/set-cookie",
            method = "GET",
            isForMainFrame = false,
            client = client,
        )
        assertTrue(setCookieRes is WebViewInterceptResult.Proxied)
        (setCookieRes as WebViewInterceptResult.Proxied).body.close()

        val afterSetCookie = WebViewRequestProxy.intercept(
            url = "https://public.example/assets/app.js",
            method = "GET",
            isForMainFrame = false,
            client = client,
        )
        assertTrue(afterSetCookie is WebViewInterceptResult.Proxied)
        (afterSetCookie as WebViewInterceptResult.Proxied).body.close()
        assertEquals("sid=v2", observedCookies.last())
        val readsAfterSetCookie = cookieReads.get()

        // 3) Set-Cookie on redirect hop invalidates cookieCache.
        val redirectRes = WebViewRequestProxy.intercept(
            url = "https://public.example/api/redirect-cookie",
            method = "GET",
            isForMainFrame = false,
            client = client,
        )
        assertTrue(redirectRes is WebViewInterceptResult.Proxied)
        (redirectRes as WebViewInterceptResult.Proxied).body.close()

        val afterRedirectCookie = WebViewRequestProxy.intercept(
            url = "https://public.example/assets/app.js",
            method = "GET",
            isForMainFrame = false,
            client = client,
        )
        assertTrue(afterRedirectCookie is WebViewInterceptResult.Proxied)
        (afterRedirectCookie as WebViewInterceptResult.Proxied).body.close()
        assertEquals("sid=v3", observedCookies.last())
        assertTrue(cookieReads.get() > readsAfterSetCookie)

        // 4) Main-frame navigation invalidates cookieCache before reading cookies.
        currentCookie.set("sid=v4")
        val readsBeforeMainFrame = cookieReads.get()
        val mainFrameRes = WebViewRequestProxy.intercept(
            url = "https://public.example/assets/app.js",
            method = "GET",
            isForMainFrame = true,
            client = client,
        )
        assertTrue(mainFrameRes is WebViewInterceptResult.Proxied)
        (mainFrameRes as WebViewInterceptResult.Proxied).body.close()
        assertEquals(readsBeforeMainFrame + 1, cookieReads.get())
        assertEquals("sid=v4", observedCookies.last())

        // 5) AllowNative POST request invalidates cookieCache so subsequent GET sees fresh cookies.
        currentCookie.set("sid=v5")
        val readsBeforePost = cookieReads.get()
        val postRes = WebViewRequestProxy.intercept(
            url = "https://public.example/api/login",
            method = "POST",
            isForMainFrame = false,
            client = client,
            nonGetPolicy = NonGetRequestPolicy.AllowNativeForHosts(setOf("public.example")),
        )
        assertEquals(WebViewInterceptResult.AllowNative, postRes)

        val afterPostRes = WebViewRequestProxy.intercept(
            url = "https://public.example/assets/app.js",
            method = "GET",
            isForMainFrame = false,
            client = client,
        )
        assertTrue(afterPostRes is WebViewInterceptResult.Proxied)
        (afterPostRes as WebViewInterceptResult.Proxied).body.close()
        assertEquals(readsBeforePost + 1, cookieReads.get())
        assertEquals("sid=v5", observedCookies.last())
    }

    @Test
    fun benchmarkSimulated30SubresourcePageLoadShowsLowerDnsCookieReadsAndLatency() {
        val hosts = listOf("page.example.com", "cdn.example.com", "api.example.com")
        val paths = listOf("/static/bundle.js", "/static/styles.css", "/api/feed")
        val subresourceUrls = (0 until 30).map { i ->
            val host = hosts[i % hosts.size]
            val path = paths[(i / hosts.size) % paths.size]
            "https://$host$path?req=$i"
        }

        fun runBurst(cached: Boolean): BenchmarkResult {
            HttpClients.invalidateCookieCache()
            val dnsCount = AtomicInteger(0)
            val cookieCount = AtomicInteger(0)
            val delayedDns = fakeDns {
                dnsCount.incrementAndGet()
                Thread.sleep(6L)
                listOf(publicV4)
            }
            HttpClients.cookieProviderOverride = {
                cookieCount.incrementAndGet()
                Thread.sleep(3L)
                "session=bench-token"
            }

            val publicDns = if (cached) {
                PublicOnlyDns(delegate = delayedDns)
            } else {
                PublicOnlyDns(delegate = delayedDns, ttlMs = 0L)
            }
            val client = mockProxyClient(publicDns)
            val cookieReader: (String) -> String? = if (cached) {
                HttpClients::webViewCookiesFor
            } else {
                HttpClients::readWebViewCookiesFreshFor
            }

            val pool = Executors.newFixedThreadPool(6)
            try {
                val startNs = System.nanoTime()
                val futures = subresourceUrls.map { url ->
                    pool.submit(
                        Callable {
                            val res = WebViewRequestProxy.intercept(
                                url = url,
                                method = "GET",
                                isForMainFrame = false,
                                client = client,
                                cookieReader = cookieReader,
                            )
                            assertTrue(res is WebViewInterceptResult.Proxied)
                            (res as WebViewInterceptResult.Proxied).body.close()
                        }
                    )
                }
                futures.forEach { it.get(15, TimeUnit.SECONDS) }
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                return BenchmarkResult(
                    dnsLookups = dnsCount.get(),
                    cookieReads = cookieCount.get(),
                    elapsedMs = elapsedMs,
                )
            } finally {
                pool.shutdownNow()
            }
        }

        val before = runBurst(cached = false)
        val after = runBurst(cached = true)

        println(
            "WebViewProxy 30-subresource benchmark | " +
                "BEFORE: dns=${before.dnsLookups}, cookies=${before.cookieReads}, elapsed=${before.elapsedMs}ms | " +
                "AFTER: dns=${after.dnsLookups}, cookies=${after.cookieReads}, elapsed=${after.elapsedMs}ms"
        )

        assertEquals("Uncached baseline runs 2 DNS lookups per subresource", 60, before.dnsLookups)
        assertEquals("Cached singleflight resolves each unique host once", hosts.size, after.dnsLookups)
        assertEquals("Uncached baseline reads CookieManager on every subresource", 30, before.cookieReads)
        assertTrue(
            "Expected cached cookie reads (${after.cookieReads}) < uncached (${before.cookieReads})",
            after.cookieReads < before.cookieReads,
        )
        assertTrue(
            "Expected cached elapsed time (${after.elapsedMs}ms) < uncached (${before.elapsedMs}ms)",
            after.elapsedMs < before.elapsedMs,
        )
    }

    private data class BenchmarkResult(
        val dnsLookups: Int,
        val cookieReads: Int,
        val elapsedMs: Long,
    )
}
