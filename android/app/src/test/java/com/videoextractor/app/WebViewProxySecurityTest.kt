package com.videoextractor.app

import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.core.PolicyRedirectInterceptor
import com.videoextractor.app.core.PublicOnlyDns
import com.videoextractor.app.core.UrlUtils
import com.videoextractor.app.engine.NonGetRequestPolicy
import com.videoextractor.app.engine.SniffHelper
import com.videoextractor.app.engine.WebViewInterceptResult
import com.videoextractor.app.engine.WebViewRequestProxy
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.SocketException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class WebViewProxySecurityTest {

    private fun fakeDns(lookupBlock: (String) -> List<InetAddress>): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = lookupBlock(hostname)
    }

    private val publicV4: InetAddress =
        InetAddress.getByAddress("public.example", byteArrayOf(93, 184.toByte(), 216.toByte(), 34))

    private val loopbackV4: InetAddress =
        InetAddress.getByAddress("rebind.example", byteArrayOf(127, 0, 0, 1))

    private val rfc1918V4: InetAddress =
        InetAddress.getByAddress("lan.example", byteArrayOf(192.toByte(), 168.toByte(), 1, 10))

    @After
    fun tearDown() {
        HttpClients.resetCookieLookupForTest()
    }

    @Test
    fun proxyClientPreservesNoProxyPublicOnlyDnsPolicyRedirectAndCallTimeout() {
        val client = HttpClients.webViewProxy
        assertEquals(Proxy.NO_PROXY, client.proxy)
        assertTrue(client.dns is PublicOnlyDns)
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
        assertTrue(client.interceptors.any { it is PolicyRedirectInterceptor })
        assertTrue("Expected bounded call timeout on webViewProxy", client.callTimeoutMillis in 1..30_000)
    }

    @Test
    fun checkWebViewUrlBlockedWithDnsBlocksLoopbackPrivateAndMixedDualStackHosts() {
        val canaryUrl = "https://rebind.example/canary"
        // Syntactic check alone cannot detect DNS rebinding.
        assertNull(SniffHelper.checkWebViewUrlBlocked(canaryUrl))

        val badAddresses = listOf(
            loopbackV4,
            rfc1918V4,
            InetAddress.getByAddress("rebind.example", byteArrayOf(10, 0, 0, 1)),
            InetAddress.getByAddress("rebind.example", byteArrayOf(172.toByte(), 16, 0, 1)),
            InetAddress.getByAddress("rebind.example", byteArrayOf(169.toByte(), 254.toByte(), 169.toByte(), 254.toByte())),
            InetAddress.getByAddress("rebind.example", byteArrayOf(100, 64, 0, 1)),
            InetAddress.getByAddress("rebind.example", byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1)),
        )
        for (bad in badAddresses) {
            val dns = fakeDns { listOf(bad) }
            assertEquals(
                UrlUtils.NON_PUBLIC_HOST_ERROR,
                SniffHelper.checkWebViewUrlBlockedWithDns(canaryUrl, dns),
            )
            val mixedDns = fakeDns { listOf(publicV4, bad) }
            assertEquals(
                UrlUtils.NON_PUBLIC_HOST_ERROR,
                SniffHelper.checkWebViewUrlBlockedWithDns(canaryUrl, mixedDns),
            )
        }

        val allowDns = fakeDns { listOf(publicV4) }
        assertNull(SniffHelper.checkWebViewUrlBlockedWithDns("https://public.example/video", allowDns))
    }

    @Test
    fun httpsGetAndHeadToLoopbackResolvingHostnameAreBlockedWithZeroSocketConnections() {
        val loopbackConnections = AtomicInteger(0)
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val acceptThread = Thread {
            while (!server.isClosed) {
                try {
                    server.accept().use {
                        loopbackConnections.incrementAndGet()
                    }
                } catch (_: SocketException) {
                    break
                } catch (_: Exception) {
                    break
                }
            }
        }
        acceptThread.isDaemon = true
        acceptThread.start()

        try {
            val fakeLoopbackDns = fakeDns { listOf(loopbackV4) }
            val rebindClient = HttpClients.webViewProxy.newBuilder()
                .dns(PublicOnlyDns(fakeLoopbackDns))
                .build()
            var cookieReadAttempted = false
            val canaryUrl = "https://rebind.example:$port/canary"

            for (method in listOf("GET", "HEAD")) {
                val result = WebViewRequestProxy.intercept(
                    url = canaryUrl,
                    method = method,
                    client = rebindClient,
                    dns = fakeLoopbackDns,
                    cookieReader = {
                        cookieReadAttempted = true
                        "secret=should_not_leak"
                    },
                )
                assertTrue("Expected Blocked for $method to loopback-resolving host", result is WebViewInterceptResult.Blocked)
                val blocked = result as WebViewInterceptResult.Blocked
                assertEquals(UrlUtils.NON_PUBLIC_HOST_ERROR, blocked.reason)
                assertTrue(blocked.stopNavigation)
            }

            assertFalse("CookieManager must not be read for blocked hosts", cookieReadAttempted)
            assertEquals("Expected zero sockets connecting to 127.0.0.1", 0, loopbackConnections.get())
        } finally {
            server.close()
            acceptThread.join(1000)
        }
    }

    @Test
    fun nonHttpsNetworkSchemesAreBlockedWhileSafeNonNetworkSchemesAreAllowed() {
        val allowed = listOf(
            "about:blank",
            "data:text/html;charset=utf-8,<h1>hi</h1>",
            "blob:https://public.example/550e8400-e29b-41d4-a716-446655440000",
        )
        for (url in allowed) {
            assertEquals(
                "Expected safe non-network scheme to be allowed: $url",
                WebViewInterceptResult.AllowNative,
                WebViewRequestProxy.intercept(url = url, dns = fakeDns { listOf(publicV4) }),
            )
        }

        val blockedSchemes = listOf(
            "http://public.example/video.mp4",
            "ws://public.example/socket",
            "wss://public.example/socket",
            "ftp://public.example/file.bin",
            "file:///etc/hosts",
            "content://com.android.contacts/contacts",
            "intent://scan/#Intent;scheme=zxing;end",
            "javascript:alert(1)",
            "https://user:pass@public.example/secret",
        )
        for (url in blockedSchemes) {
            val result = WebViewRequestProxy.intercept(
                url = url,
                isForMainFrame = false,
                dns = fakeDns { listOf(publicV4) },
            )
            assertTrue("Expected non-https/credentialed URL to be blocked: $url", result is WebViewInterceptResult.Blocked)
        }
    }

    @Test
    fun nonGetRequestsFailClosedByDefaultEvenForPublicOrRebindingHosts() {
        val loopbackDns = fakeDns { listOf(loopbackV4) }
        val privateDns = fakeDns { listOf(rfc1918V4) }
        val failingDns = fakeDns { throw UnknownHostException("dns unavailable") }
        val publicDns = fakeDns { listOf(publicV4) }
        val rebindLookupCount = AtomicInteger(0)
        val rebindingDns = fakeDns {
            if (rebindLookupCount.incrementAndGet() == 1) listOf(publicV4) else listOf(loopbackV4)
        }

        for (method in listOf("POST", "PUT", "DELETE", "PATCH")) {
            val loopbackRes = WebViewRequestProxy.intercept(
                url = "https://rebind.example/api",
                method = method,
                dns = loopbackDns,
            )
            assertTrue("Expected $method to loopback to be blocked", loopbackRes is WebViewInterceptResult.Blocked)
            assertEquals(UrlUtils.NON_PUBLIC_HOST_ERROR, (loopbackRes as WebViewInterceptResult.Blocked).reason)
            assertTrue((loopbackRes).stopNavigation)

            val privateRes = WebViewRequestProxy.intercept(
                url = "https://lan.example/api",
                method = method,
                dns = privateDns,
            )
            assertTrue("Expected $method to RFC1918 to be blocked", privateRes is WebViewInterceptResult.Blocked)
            assertTrue((privateRes as WebViewInterceptResult.Blocked).stopNavigation)

            val errorRes = WebViewRequestProxy.intercept(
                url = "https://unreachable.example/api",
                method = method,
                dns = failingDns,
            )
            assertTrue("Expected $method to fail closed on DNS error", errorRes is WebViewInterceptResult.Blocked)
            assertTrue((errorRes as WebViewInterceptResult.Blocked).stopNavigation)

            val publicSubresourceRes = WebViewRequestProxy.intercept(
                url = "https://public.example/api",
                method = method,
                isForMainFrame = false,
                dns = publicDns,
            )
            assertTrue(
                "Expected default (sniffer) mode to block $method even for public host",
                publicSubresourceRes is WebViewInterceptResult.Blocked,
            )
            assertFalse(
                "Subresource non-GET block should not abort main-frame navigation",
                (publicSubresourceRes as WebViewInterceptResult.Blocked).stopNavigation,
            )

            val publicMainFrameRes = WebViewRequestProxy.intercept(
                url = "https://public.example/api",
                method = method,
                isForMainFrame = true,
                dns = publicDns,
            )
            assertTrue(publicMainFrameRes is WebViewInterceptResult.Blocked)
            assertTrue((publicMainFrameRes as WebViewInterceptResult.Blocked).stopNavigation)
        }

        // First lookup returns public IP, second would return 127.0.0.1: default mode must still block.
        val rebindPostRes = WebViewRequestProxy.intercept(
            url = "https://rebind-post.example/api",
            method = "POST",
            isForMainFrame = false,
            dns = rebindingDns,
        )
        assertTrue(
            "Expected rebinding POST to be blocked in default mode",
            rebindPostRes is WebViewInterceptResult.Blocked,
        )
    }

    @Test
    fun interactiveNonGetPolicyAllowsOnlyAllowlistedPlatformOriginsAndStillFailsClosedOnNonPublicDns() {
        val publicDns = fakeDns { listOf(publicV4) }
        val loopbackDns = fakeDns { listOf(loopbackV4) }
        val failingDns = fakeDns { throw UnknownHostException("dns unavailable") }

        val douyinPolicy = WebViewRequestProxy.interactiveNonGetPolicyFor("https://www.douyin.com/video/7123456789012345678")
        assertTrue(douyinPolicy is NonGetRequestPolicy.AllowNativeForHosts)
        assertEquals(
            WebViewInterceptResult.AllowNative,
            WebViewRequestProxy.intercept(
                url = "https://sso.douyin.com/login/submit",
                method = "POST",
                dns = publicDns,
                nonGetPolicy = douyinPolicy,
            ),
        )
        // Cross-origin or arbitrary third-party POST must be blocked even in interactive mode.
        assertTrue(
            WebViewRequestProxy.intercept(
                url = "https://evil.example/exfil",
                method = "POST",
                dns = publicDns,
                nonGetPolicy = douyinPolicy,
            ) is WebViewInterceptResult.Blocked,
        )
        // Non-standard HTTPS port on an allowlisted host must be blocked.
        assertTrue(
            WebViewRequestProxy.intercept(
                url = "https://www.douyin.com:8443/api",
                method = "POST",
                dns = publicDns,
                nonGetPolicy = douyinPolicy,
            ) is WebViewInterceptResult.Blocked,
        )
        // Allowlisted host resolving to loopback or failing DNS must still fail closed.
        assertTrue(
            WebViewRequestProxy.intercept(
                url = "https://www.douyin.com/api",
                method = "POST",
                dns = loopbackDns,
                nonGetPolicy = douyinPolicy,
            ) is WebViewInterceptResult.Blocked,
        )
        assertTrue(
            WebViewRequestProxy.intercept(
                url = "https://www.douyin.com/api",
                method = "POST",
                dns = failingDns,
                nonGetPolicy = douyinPolicy,
            ) is WebViewInterceptResult.Blocked,
        )

        // X and Xianyu interactive policies allow their own login/API hosts.
        val xPolicy = WebViewRequestProxy.interactiveNonGetPolicyFor("https://x.com/i/status/1234567890")
        assertEquals(
            WebViewInterceptResult.AllowNative,
            WebViewRequestProxy.intercept(
                url = "https://api.x.com/1.1/onboarding/task.json",
                method = "POST",
                dns = publicDns,
                nonGetPolicy = xPolicy,
            ),
        )
        val xianyuPolicy = WebViewRequestProxy.interactiveNonGetPolicyFor("https://h5.m.goofish.com/item?id=12345678")
        assertEquals(
            WebViewInterceptResult.AllowNative,
            WebViewRequestProxy.intercept(
                url = "https://login.taobao.com/newlogin/login.do",
                method = "POST",
                dns = publicDns,
                nonGetPolicy = xianyuPolicy,
            ),
        )

        // Arbitrary/untrusted initial URLs in interactive mode default to BlockAll.
        val untrustedPolicy = WebViewRequestProxy.interactiveNonGetPolicyFor("https://untrusted.example/page")
        assertEquals(NonGetRequestPolicy.BlockAll, untrustedPolicy)
        assertTrue(
            WebViewRequestProxy.intercept(
                url = "https://untrusted.example/api",
                method = "POST",
                dns = publicDns,
                nonGetPolicy = untrustedPolicy,
            ) is WebViewInterceptResult.Blocked,
        )
    }

    @Test
    fun proxiedHtmlResponsesEnforceConnectSrcCspWithoutWeakeningUpstreamPolicy() {
        val publicDns = fakeDns { listOf(publicV4) }

        fun stubClient(contentType: String?, extraHeaders: List<Pair<String, String>> = emptyList()): OkHttpClient {
            return OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .dns(PublicOnlyDns(publicDns))
                .followRedirects(false)
                .followSslRedirects(false)
                .addInterceptor(PolicyRedirectInterceptor())
                .addInterceptor { chain ->
                    val builder = Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                    if (contentType != null) {
                        builder.header("Content-Type", contentType)
                    }
                    for ((k, v) in extraHeaders) {
                        builder.addHeader(k, v)
                    }
                    builder.body("<html><body>ok</body></html>".toResponseBody(contentType?.toMediaTypeOrNull())).build()
                }
                .build()
        }

        // 1) text/html without upstream CSP gets connect-src https: injected.
        val htmlRes = WebViewRequestProxy.intercept(
            url = "https://public.example/page",
            method = "GET",
            isForMainFrame = true,
            client = stubClient("text/html; charset=utf-8"),
            dns = publicDns,
            cookieReader = { null },
        ) as WebViewInterceptResult.Proxied
        htmlRes.body.use {
            val csp = htmlRes.responseHeaders[WebViewRequestProxy.CSP_HEADER_NAME]
            assertEquals("connect-src https:", csp)
            assertFalse(csp!!.contains("ws:", ignoreCase = true))
            assertFalse(csp.contains("wss:", ignoreCase = true))
        }

        // 2) application/xhtml+xml also receives connect-src https:.
        val xhtmlRes = WebViewRequestProxy.intercept(
            url = "https://public.example/page.xhtml",
            method = "GET",
            isForMainFrame = true,
            client = stubClient("application/xhtml+xml; charset=utf-8"),
            dns = publicDns,
            cookieReader = { null },
        ) as WebViewInterceptResult.Proxied
        xhtmlRes.body.use {
            assertEquals("connect-src https:", xhtmlRes.responseHeaders[WebViewRequestProxy.CSP_HEADER_NAME])
        }

        // 3) Existing upstream CSP (including lowercase header name) is preserved and intersected.
        val mergedRes = WebViewRequestProxy.intercept(
            url = "https://public.example/strict",
            method = "GET",
            isForMainFrame = true,
            client = stubClient(
                "text/html; charset=utf-8",
                listOf("content-security-policy" to "default-src 'self'; script-src 'nonce-abc'"),
            ),
            dns = publicDns,
            cookieReader = { null },
        ) as WebViewInterceptResult.Proxied
        mergedRes.body.use {
            val csp = mergedRes.responseHeaders[WebViewRequestProxy.CSP_HEADER_NAME]
            assertEquals("default-src 'self'; script-src 'nonce-abc', connect-src https:", csp)
            assertNull(mergedRes.responseHeaders["content-security-policy"])
        }

        // 4) All 16 WHATWG JavaScript / Web Worker MIME types receive connect-src https: (workers do not inherit parent HTML CSP).
        val workerScriptMimeTypes = listOf(
            "application/ecmascript",
            "application/javascript",
            "application/x-ecmascript",
            "application/x-javascript",
            "text/ecmascript",
            "text/javascript",
            "text/javascript1.0",
            "text/javascript1.1",
            "text/javascript1.2",
            "text/javascript1.3",
            "text/javascript1.4",
            "text/javascript1.5",
            "text/jscript",
            "text/livescript",
            "text/x-ecmascript",
            "text/x-javascript",
        )
        for (jsMime in workerScriptMimeTypes) {
            val jsRes = WebViewRequestProxy.intercept(
                url = "https://public.example/worker.js",
                method = "GET",
                isForMainFrame = false,
                client = stubClient("$jsMime; charset=utf-8"),
                dns = publicDns,
                cookieReader = { null },
            ) as WebViewInterceptResult.Proxied
            jsRes.body.use {
                assertEquals(
                    "Expected connect-src https: CSP on $jsMime",
                    "connect-src https:",
                    jsRes.responseHeaders[WebViewRequestProxy.CSP_HEADER_NAME],
                )
            }
        }

        // Upstream CSP on JS worker responses is preserved and intersected.
        val mergedWorkerRes = WebViewRequestProxy.intercept(
            url = "https://public.example/strict-worker.js",
            method = "GET",
            isForMainFrame = false,
            client = stubClient(
                "application/javascript; charset=utf-8",
                listOf("Content-Security-Policy" to "default-src 'self'"),
            ),
            dns = publicDns,
            cookieReader = { null },
        ) as WebViewInterceptResult.Proxied
        mergedWorkerRes.body.use {
            assertEquals(
                "default-src 'self', connect-src https:",
                mergedWorkerRes.responseHeaders[WebViewRequestProxy.CSP_HEADER_NAME],
            )
        }

        // 5) Active SVG/XML document MIME types (including unlisted XML types) also receive connect-src https:.
        val xmlSvgMimeTypes = listOf(
            "image/svg+xml",
            "application/xml",
            "text/xml",
            "application/rss+xml",
            "application/atom+xml",
            "application/mathml+xml",
            "application/xslt+xml",
            "text/xsl",
        )
        for (xmlMime in xmlSvgMimeTypes) {
            val xmlRes = WebViewRequestProxy.intercept(
                url = "https://public.example/doc.svg",
                method = "GET",
                isForMainFrame = true,
                client = stubClient("$xmlMime; charset=utf-8"),
                dns = publicDns,
                cookieReader = { null },
            ) as WebViewInterceptResult.Proxied
            xmlRes.body.use {
                assertEquals(
                    "Expected connect-src https: CSP on $xmlMime",
                    "connect-src https:",
                    xmlRes.responseHeaders[WebViewRequestProxy.CSP_HEADER_NAME],
                )
            }
        }

        // 6) Non-active responses also carry connect-src https: and preserve any upstream CSP header.
        val jsonRes = WebViewRequestProxy.intercept(
            url = "https://public.example/data.json",
            method = "GET",
            isForMainFrame = false,
            client = stubClient("application/json"),
            dns = publicDns,
            cookieReader = { null },
        ) as WebViewInterceptResult.Proxied
        jsonRes.body.use {
            assertEquals("connect-src https:", jsonRes.responseHeaders[WebViewRequestProxy.CSP_HEADER_NAME])
        }

        val jsonWithUpstreamCspRes = WebViewRequestProxy.intercept(
            url = "https://public.example/strict-data.json",
            method = "GET",
            isForMainFrame = false,
            client = stubClient(
                "application/json",
                listOf("content-security-policy" to "default-src 'none'"),
            ),
            dns = publicDns,
            cookieReader = { null },
        ) as WebViewInterceptResult.Proxied
        jsonWithUpstreamCspRes.body.use {
            assertEquals(
                "default-src 'none', connect-src https:",
                jsonWithUpstreamCspRes.responseHeaders[WebViewRequestProxy.CSP_HEADER_NAME],
            )
            assertNull(jsonWithUpstreamCspRes.responseHeaders["content-security-policy"])
        }

        // 7) Responses with missing or malformed Content-Type headers still receive connect-src https:.
        val missingContentTypeRes = WebViewRequestProxy.intercept(
            url = "https://public.example/no-ct",
            method = "GET",
            isForMainFrame = false,
            client = stubClient(null),
            dns = publicDns,
            cookieReader = { null },
        ) as WebViewInterceptResult.Proxied
        missingContentTypeRes.body.use {
            assertEquals("connect-src https:", missingContentTypeRes.responseHeaders[WebViewRequestProxy.CSP_HEADER_NAME])
        }

        val malformedContentTypeRes = WebViewRequestProxy.intercept(
            url = "https://public.example/bad-ct",
            method = "GET",
            isForMainFrame = false,
            client = stubClient("not-a-valid-mime-type;;;"),
            dns = publicDns,
            cookieReader = { null },
        ) as WebViewInterceptResult.Proxied
        malformedContentTypeRes.body.use {
            assertEquals("connect-src https:", malformedContentTypeRes.responseHeaders[WebViewRequestProxy.CSP_HEADER_NAME])
        }
    }

    @Test
    fun disableWebSocketJsNeutralizesWebSocketMozWebSocketAndWebSocketStream() {
        val script = WebViewRequestProxy.DISABLE_WEBSOCKET_JS
        assertTrue("Expected DISABLE_WEBSOCKET_JS to block window.WebSocket", script.contains("'WebSocket'"))
        assertTrue("Expected DISABLE_WEBSOCKET_JS to block window.MozWebSocket", script.contains("'MozWebSocket'"))
        assertTrue("Expected DISABLE_WEBSOCKET_JS to block window.WebSocketStream", script.contains("'WebSocketStream'"))
        assertTrue("Expected DISABLE_WEBSOCKET_JS to freeze properties as non-writable", script.contains("writable: false"))
        assertTrue("Expected DISABLE_WEBSOCKET_JS to freeze properties as non-configurable", script.contains("configurable: false"))
        assertTrue("Expected DISABLE_WEBSOCKET_JS to throw SecurityError", script.contains("SecurityError"))
    }

    @Test
    fun proxiedHttpsGetForwardsSafeHeadersBridgesCookiesAndPersistsRedirectAndFinalSetCookies() {
        val publicDns = fakeDns { listOf(publicV4) }
        val capturedRequests = mutableListOf<Request>()
        val writtenCookies = mutableListOf<Pair<String, String>>()

        val client = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .dns(PublicOnlyDns(publicDns))
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(PolicyRedirectInterceptor())
            .addInterceptor { chain ->
                val req = chain.request()
                capturedRequests.add(req)
                if (req.url.encodedPath == "/start") {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(302)
                        .message("Found")
                        .header("Location", "https://public.example/final")
                        .addHeader("Set-Cookie", "hop_session=abc; Path=/; Secure")
                        .body("".toResponseBody("text/plain".toMediaType()))
                        .build()
                } else {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("Content-Type", "text/html; charset=utf-8")
                        .header("Cache-Control", "no-store")
                        .addHeader("Set-Cookie", "final_token=xyz; Path=/; Secure")
                        .body("<html>ok</html>".toResponseBody("text/html; charset=utf-8".toMediaType()))
                        .build()
                }
            }
            .build()

        val result = WebViewRequestProxy.intercept(
            url = "https://public.example/start",
            method = "GET",
            requestHeaders = mapOf(
                "User-Agent" to HttpClients.MOBILE_UA,
                "Referer" to "https://public.example/",
                "Accept-Encoding" to "gzip, deflate, br",
                "Host" to "spoofed.example",
                "Cookie" to "raw_webview_cookie=ignored",
            ),
            client = client,
            dns = publicDns,
            cookieReader = { "cm_session=verified" },
            cookieWriter = { url, cookies ->
                cookies.forEach { writtenCookies.add(url to it) }
            },
        )

        assertTrue("Expected Proxied response", result is WebViewInterceptResult.Proxied)
        val proxied = result as WebViewInterceptResult.Proxied
        assertEquals(200, proxied.statusCode)
        assertEquals("OK", proxied.reasonPhrase)
        assertEquals("text/html", proxied.mimeType)
        assertEquals("UTF-8", proxied.encoding?.uppercase())
        assertEquals("no-store", proxied.responseHeaders["Cache-Control"])
        assertNull("Set-Cookie should be bridged to CookieManager, not exposed in header map", proxied.responseHeaders["Set-Cookie"])
        assertEquals("<html>ok</html>", proxied.body.use { it.readBytes().decodeToString() })

        assertEquals(2, capturedRequests.size)
        val firstReq = capturedRequests[0]
        assertEquals(HttpClients.MOBILE_UA, firstReq.header("User-Agent"))
        assertEquals("https://public.example/", firstReq.header("Referer"))
        assertEquals("cm_session=verified", firstReq.header("Cookie"))
        assertNull("Accept-Encoding should be stripped so OkHttp manages gzip", firstReq.header("Accept-Encoding"))
        assertNull("Raw Host header should be stripped", firstReq.header("Host"))

        assertEquals(
            listOf(
                "https://public.example/start" to "hop_session=abc; Path=/; Secure",
                "https://public.example/final" to "final_token=xyz; Path=/; Secure",
            ),
            writtenCookies,
        )
    }

    @Test
    fun redirectFromPublicHostToLoopbackIsBlockedByPolicyRedirectInterceptor() {
        val publicDns = fakeDns { listOf(publicV4) }
        val client = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .dns(PublicOnlyDns(publicDns))
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(PolicyRedirectInterceptor())
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .header("Location", "https://127.0.0.1:8443/internal")
                    .body("".toResponseBody())
                    .build()
            }
            .build()

        val result = WebViewRequestProxy.intercept(
            url = "https://public.example/redirect",
            method = "GET",
            client = client,
            dns = publicDns,
        )
        assertTrue("Expected Blocked on redirect to loopback", result is WebViewInterceptResult.Blocked)
        val blocked = result as WebViewInterceptResult.Blocked
        assertEquals(UrlUtils.NON_PUBLIC_HOST_ERROR, blocked.reason)
        assertTrue(blocked.stopNavigation)
    }

    @Test
    fun webViewReceivesOnlySupportedHttpStatusesAndPrintableReasons() {
        val publicDns = fakeDns { listOf(publicV4) }
        fun intercept(code: Int, message: String): WebViewInterceptResult {
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                assertNull(chain.request().header("If-None-Match"))
                assertNull(chain.request().header("If-Modified-Since"))
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(message)
                    .body("".toResponseBody())
                    .build()
            }.build()
            return WebViewRequestProxy.intercept(
                url = "https://public.example/page",
                requestHeaders = mapOf("If-None-Match" to "v1", "If-Modified-Since" to "yesterday"),
                client = client,
                dns = publicDns,
                cookieReader = { null },
            )
        }

        for (code in listOf(302, 304)) {
            val result = intercept(code, "Unavailable") as WebViewInterceptResult.NetworkError
            assertEquals(502, result.statusCode)
        }
        val result = intercept(200, "成功") as WebViewInterceptResult.Proxied
        result.body.use { assertEquals("OK", result.reasonPhrase) }
    }

    @Test
    fun proxiedResponseEnforcesMaxBodySizeForContentLengthAndStreamingBodies() {
        val publicDns = fakeDns { listOf(publicV4) }

        // 1) Declared Content-Length exceeding cap returns 413 immediately.
        val oversizedKnownLengthClient = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .dns(PublicOnlyDns(publicDns))
            .addInterceptor { chain ->
                val payload = ByteArray(1024) { 'a'.code.toByte() }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(payload.toResponseBody("application/octet-stream".toMediaType()))
                    .build()
            }
            .build()

        val knownLengthRes = WebViewRequestProxy.intercept(
            url = "https://public.example/big.bin",
            method = "GET",
            client = oversizedKnownLengthClient,
            dns = publicDns,
            maxBodyBytes = 256L,
        )
        assertTrue(knownLengthRes is WebViewInterceptResult.NetworkError)
        assertEquals(413, (knownLengthRes as WebViewInterceptResult.NetworkError).statusCode)

        // 2) Unknown Content-Length streaming body exceeding cap throws IOException and closes underlying source.
        val sourceClosed = AtomicBoolean(false)
        val streamingClient = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .dns(PublicOnlyDns(publicDns))
            .addInterceptor { chain ->
                val endlessSource = object : Source {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        val chunk = ByteArray(minOf(byteCount, 128L).toInt()) { 'b'.code.toByte() }
                        sink.write(chunk)
                        return chunk.size.toLong()
                    }
                    override fun timeout(): Timeout = Timeout.NONE
                    override fun close() {
                        sourceClosed.set(true)
                    }
                }
                val streamingBody = object : okhttp3.ResponseBody() {
                    override fun contentType() = "application/octet-stream".toMediaType()
                    override fun contentLength(): Long = -1L
                    override fun source(): BufferedSource = endlessSource.buffer()
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(streamingBody)
                    .build()
            }
            .build()

        val streamRes = WebViewRequestProxy.intercept(
            url = "https://public.example/stream.bin",
            method = "GET",
            client = streamingClient,
            dns = publicDns,
            maxBodyBytes = 256L,
        )
        assertTrue(streamRes is WebViewInterceptResult.Proxied)
        val body = (streamRes as WebViewInterceptResult.Proxied).body
        assertThrows(IOException::class.java) {
            body.use { it.readBytes() }
        }
        assertTrue("Underlying response stream should be closed after hitting cap", sourceClosed.get())
    }

    @Test
    fun inspectHlsMediaPlaylistPeeksNonDestructivelyAndPropagatesClose() {
        val publicDns = fakeDns { listOf(publicV4) }
        val longMediaPlaylist = buildString {
            append("#EXTM3U\n")
            append("#EXT-X-VERSION:3\n")
            append("#EXT-X-TARGETDURATION:6\n")
            repeat(300) { idx ->
                append("#EXTINF:6.0,\n")
                append("segment_").append(idx.toString().padStart(4, '0')).append(".ts\n")
            }
            append("#EXT-X-ENDLIST\n")
        }
        assertTrue("Test playlist should exceed 4096-byte peek window", longMediaPlaylist.toByteArray().size > 4096)

        val masterPlaylist = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1280000,RESOLUTION=1280x720
            720p/video.m3u8
        """.trimIndent() + "\n"

        fun proxiedFromBytes(
            url: String,
            payload: ByteArray,
            contentType: String,
            statusCode: Int = 200,
            sourceClosed: AtomicBoolean = AtomicBoolean(false),
            bytesReadFromSource: AtomicInteger = AtomicInteger(0),
        ): WebViewInterceptResult.Proxied {
            val client = OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .dns(PublicOnlyDns(publicDns))
                .addInterceptor { chain ->
                    var offset = 0
                    val source = object : Source {
                        override fun read(sink: Buffer, byteCount: Long): Long {
                            if (offset >= payload.size) return -1L
                            val n = minOf(byteCount, 512L, (payload.size - offset).toLong()).toInt()
                            sink.write(payload, offset, n)
                            offset += n
                            bytesReadFromSource.addAndGet(n)
                            return n.toLong()
                        }
                        override fun timeout(): Timeout = Timeout.NONE
                        override fun close() {
                            sourceClosed.set(true)
                        }
                    }
                    val body = object : okhttp3.ResponseBody() {
                        override fun contentType() = contentType.toMediaType()
                        override fun contentLength(): Long = -1L
                        override fun source(): BufferedSource = source.buffer()
                    }
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(statusCode)
                        .message(if (statusCode == 200) "OK" else "Not Found")
                        .header("Content-Type", contentType)
                        .body(body)
                        .build()
                }
                .build()
            val result = WebViewRequestProxy.intercept(
                url = url,
                method = "GET",
                client = client,
                dns = publicDns,
                cookieReader = { null },
            )
            assertTrue(result is WebViewInterceptResult.Proxied)
            return result as WebViewInterceptResult.Proxied
        }

        // 1) Long HLS media sub-playlist: detects media playlist, preserves full bytes, closes source on EOF.
        val fullClosed = AtomicBoolean(false)
        val mediaProxied = proxiedFromBytes(
            url = "https://public.example/video/720p.m3u8",
            payload = longMediaPlaylist.toByteArray(),
            contentType = "application/vnd.apple.mpegurl",
            sourceClosed = fullClosed,
        )
        val (wrappedMedia, isMedia) = mediaProxied.inspectHlsMediaPlaylist("https://public.example/video/720p.m3u8")
        assertTrue(isMedia)
        assertFalse("Long playlist stream should remain open until WebView finishes or closes", fullClosed.get())
        val drained = wrappedMedia.body.use { it.readBytes().decodeToString() }
        assertEquals(longMediaPlaylist, drained)
        assertTrue("Draining wrapped stream must close underlying OkHttp source", fullClosed.get())

        // 2) Early close before draining remainder still propagates close() to BoundedCloseableInputStream / OkHttp.
        val earlyClosed = AtomicBoolean(false)
        val earlyProxied = proxiedFromBytes(
            url = "https://public.example/manifest?id=1",
            payload = longMediaPlaylist.toByteArray(),
            contentType = "application/x-mpegurl",
            sourceClosed = earlyClosed,
        )
        val (wrappedEarly, isEarlyMedia) = earlyProxied.inspectHlsMediaPlaylist("https://public.example/manifest?id=1")
        assertTrue("MPEGURL MIME type should trigger peek even without .m3u8 extension", isEarlyMedia)
        assertFalse(earlyClosed.get())
        val firstChunk = ByteArray(16)
        assertEquals(16, wrappedEarly.body.read(firstChunk))
        assertEquals("#EXTM3U\n#EXT-X-V", firstChunk.decodeToString())
        wrappedEarly.body.close()
        assertTrue("Closing wrapped stream early must release underlying OkHttp response", earlyClosed.get())

        // 3) HLS master playlist: returns false and preserves full body.
        val masterClosed = AtomicBoolean(false)
        val masterProxied = proxiedFromBytes(
            url = "https://public.example/video/master.m3u8",
            payload = masterPlaylist.toByteArray(),
            contentType = "text/plain",
            sourceClosed = masterClosed,
        )
        val (wrappedMaster, isMasterMedia) = masterProxied.inspectHlsMediaPlaylist("https://public.example/video/master.m3u8")
        assertFalse(isMasterMedia)
        assertEquals(masterPlaylist, wrappedMaster.body.use { it.readBytes().decodeToString() })
        assertTrue(masterClosed.get())

        // 4) Non-2xx and non-HLS responses skip peeking without reading from the underlying source.
        val non2xxRead = AtomicInteger(0)
        val non2xxProxied = proxiedFromBytes(
            url = "https://public.example/missing.m3u8",
            payload = longMediaPlaylist.toByteArray(),
            contentType = "application/vnd.apple.mpegurl",
            statusCode = 404,
            bytesReadFromSource = non2xxRead,
        )
        val (non2xxWrapped, non2xxIsMedia) = non2xxProxied.inspectHlsMediaPlaylist("https://public.example/missing.m3u8")
        assertFalse(non2xxIsMedia)
        assertEquals(0, non2xxRead.get())
        non2xxWrapped.body.close()

        val mp4Read = AtomicInteger(0)
        val mp4Proxied = proxiedFromBytes(
            url = "https://public.example/video.mp4",
            payload = ByteArray(64) { 1 },
            contentType = "video/mp4",
            bytesReadFromSource = mp4Read,
        )
        val (mp4Wrapped, mp4IsMedia) = mp4Proxied.inspectHlsMediaPlaylist("https://public.example/video.mp4")
        assertFalse(mp4IsMedia)
        assertEquals(0, mp4Read.get())
        mp4Wrapped.body.close()

        // 5) Read failure during peek returns false without throwing.
        val failingClosed = AtomicBoolean(false)
        val failingClient = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .dns(PublicOnlyDns(publicDns))
            .addInterceptor { chain ->
                val failingSource = object : Source {
                    override fun read(sink: Buffer, byteCount: Long): Long = throw IOException("boom")
                    override fun timeout(): Timeout = Timeout.NONE
                    override fun close() {
                        failingClosed.set(true)
                    }
                }
                val body = object : okhttp3.ResponseBody() {
                    override fun contentType() = "application/vnd.apple.mpegurl".toMediaType()
                    override fun contentLength(): Long = -1L
                    override fun source(): BufferedSource = failingSource.buffer()
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "application/vnd.apple.mpegurl")
                    .body(body)
                    .build()
            }
            .build()
        val failingRes = WebViewRequestProxy.intercept(
            url = "https://public.example/broken.m3u8",
            method = "GET",
            client = failingClient,
            dns = publicDns,
            cookieReader = { null },
        ) as WebViewInterceptResult.Proxied
        val (failingWrapped, failingIsMedia) = failingRes.inspectHlsMediaPlaylist("https://public.example/broken.m3u8")
        assertFalse(failingIsMedia)
        failingWrapped.body.close()
        assertTrue(failingClosed.get())
    }
}
