package com.videoextractor.app

import android.app.Application
import com.videoextractor.app.core.BlockedUrlException
import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.core.PolicyRedirectInterceptor
import com.videoextractor.app.core.PublicOnlyDns
import com.videoextractor.app.core.UrlUtils
import com.videoextractor.app.engine.ExtractionUrlPolicy
import com.videoextractor.app.engine.GenericHtmlExtractor
import com.videoextractor.app.engine.SniffHelper
import com.videoextractor.app.model.ExtractResult
import com.videoextractor.app.model.ExtractedVideo
import com.videoextractor.app.ui.ExtractorViewModel
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ProtocolException
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.atomic.AtomicInteger

class NetworkSecurityPolicyTest {

    private fun fakeDns(lookupBlock: (String) -> List<InetAddress>): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = lookupBlock(hostname)
    }

    @Test
    fun checkBlockedRejectsNonPublicHostsAndIpRanges() {
        val blockedUrls = listOf(
            "https://127.0.0.1:8443/canary-check",
            "https://127.255.255.254/canary-check",
            "https://[::1]/canary-check",
            "https://192.168.1.1/canary-check",
            "https://10.0.0.1/canary-check",
            "https://172.16.0.1/canary-check",
            "https://172.31.255.254/canary-check",
            "https://169.254.169.254/latest/meta-data/",
            "https://100.64.0.1/canary-check",
            "https://100.127.255.254/canary-check",
            "https://0.0.0.0/canary-check",
            "https://0.1.2.3/canary-check",
            "https://224.0.0.1/canary-check",
            "https://255.255.255.255/canary-check",
            "https://[fe80::1]/canary-check",
            "https://[fc00::1]/canary-check",
            "https://[fd12:3456:789a::1]/canary-check",
            "https://[ff02::1]/canary-check",
            "https://[::]/canary-check",
            "https://[::ffff:127.0.0.1]/canary-check",
            "https://[::ffff:10.0.0.1]/canary-check",
            "https://[::ffff:192.168.1.1]/canary-check",
            "https://[::ffff:169.254.169.254]/canary-check",
            "https://[::ffff:100.64.0.1]/canary-check",
            "https://localhost/canary-check",
            "https://LOCALHOST./canary-check",
            "https://api.localhost/canary-check",
            "https://printer.local/canary-check",
            "https://metadata.google.internal/canary-check",
        )
        for (url in blockedUrls) {
            assertNotNull("Expected non-public URL to be blocked: $url", UrlUtils.checkBlocked(url))
            assertTrue("Expected isNonPublicUrl to be true: $url", UrlUtils.isNonPublicUrl(url))
            assertNotNull("Expected WebView check to block: $url", SniffHelper.checkWebViewUrlBlocked(url))
        }
    }

    @Test
    fun checkBlockedAllowsPublicHostsAndPublicIps() {
        val allowedUrls = listOf(
            "https://www.bilibili.com/video/BV1xx411c7mD",
            "https://www.douyin.com/video/7321000000000000001",
            "https://93.184.216.34/video.mp4",
            "https://172.15.255.254/video.mp4",
            "https://172.32.0.1/video.mp4",
            "https://100.63.255.255/video.mp4",
            "https://100.128.0.1/video.mp4",
            "https://[2606:2800:220:1:248:1893:25c8:1946]/video.mp4",
            "https://[::ffff:93.184.216.34]/video.mp4",
        )
        for (url in allowedUrls) {
            assertNull("Expected public URL to be allowed: $url", UrlUtils.checkBlocked(url))
            assertFalse("Expected isNonPublicUrl to be false: $url", UrlUtils.isNonPublicUrl(url))
            assertNull("Expected WebView check to allow: $url", SniffHelper.checkWebViewUrlBlocked(url))
        }
    }

    @Test
    fun outboundClientsUseDirectRoutesAndRejectEmbeddedCredentials() {
        assertEquals(java.net.Proxy.NO_PROXY, HttpClients.default.proxy)
        assertEquals(java.net.Proxy.NO_PROXY, HttpClients.download.proxy)
        assertEquals(java.net.Proxy.NO_PROXY, HttpClients.downloadH1.proxy)
        assertFalse(UrlUtils.isHttpsUrl("https://account:password@public.example/media"))
        assertTrue(UrlUtils.isNonPublicUrl("https://192.0.2.1/video.mp4"))
        assertTrue(UrlUtils.isNonPublicUrl("https://[2001:db8::1]/video.mp4"))
    }

    @Test
    fun singleStreamDownloadClientKeepsLongTimeoutAndSecurityPolicies() {
        val downloadClient = HttpClients.download
        assertEquals(120_000, downloadClient.readTimeoutMillis)
        assertEquals(java.net.Proxy.NO_PROXY, downloadClient.proxy)
        assertTrue(downloadClient.dns is PublicOnlyDns)
        assertTrue(downloadClient.interceptors.any { it is PolicyRedirectInterceptor })
        assertFalse(downloadClient.followRedirects)
        assertFalse(downloadClient.followSslRedirects)
        assertTrue(downloadClient.protocols.contains(Protocol.HTTP_2))

        val parallelClient = HttpClients.downloadH1
        assertEquals(25_000, parallelClient.readTimeoutMillis)
        assertEquals(listOf(Protocol.HTTP_1_1), parallelClient.protocols)
        assertEquals(java.net.Proxy.NO_PROXY, parallelClient.proxy)
        assertTrue(parallelClient.dns is PublicOnlyDns)
        assertTrue(parallelClient.interceptors.any { it is PolicyRedirectInterceptor })
    }

    @Test
    fun publicOnlyDnsRejectsNonPublicAndMixedDualStackResponses() {
        val publicV4 = InetAddress.getByAddress("public.example", byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        val publicV6 = InetAddress.getByAddress(
            "public.example",
            byteArrayOf(0x26, 0x06, 0x28, 0x00, 0x02, 0x20, 0x00, 0x01, 0x02, 0x48, 0x18, 0x93.toByte(), 0x25, 0xC8.toByte(), 0x19, 0x46),
        )
        val nonPublicAddrs = listOf(
            InetAddress.getByAddress("rebind.example", byteArrayOf(127, 0, 0, 1)),
            InetAddress.getByAddress("rebind.example", byteArrayOf(10, 0, 0, 1)),
            InetAddress.getByAddress("rebind.example", byteArrayOf(172.toByte(), 16, 0, 1)),
            InetAddress.getByAddress("rebind.example", byteArrayOf(192.toByte(), 168.toByte(), 1, 1)),
            InetAddress.getByAddress("rebind.example", byteArrayOf(169.toByte(), 254.toByte(), 169.toByte(), 254.toByte())),
            InetAddress.getByAddress("rebind.example", byteArrayOf(100, 64, 0, 1)),
            InetAddress.getByAddress("rebind.example", byteArrayOf(0, 0, 0, 0)),
            InetAddress.getByAddress("rebind.example", byteArrayOf(224.toByte(), 0, 0, 1)),
            InetAddress.getByAddress("rebind.example", byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1)),
            InetAddress.getByAddress("rebind.example", byteArrayOf(0xFE.toByte(), 0x80.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1)),
            InetAddress.getByAddress("rebind.example", byteArrayOf(0xFD.toByte(), 0x12, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1)),
            InetAddress.getByAddress("rebind.example", byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 127, 0, 0, 1)),
        )

        for (badAddr in nonPublicAddrs) {
            val mixedDns = PublicOnlyDns(fakeDns { listOf(publicV4, badAddr) })
            assertThrows(BlockedUrlException::class.java) {
                mixedDns.lookup("dualstack.example")
            }
        }

        val allowDns = PublicOnlyDns(fakeDns { listOf(publicV4, publicV6) })
        assertEquals(listOf(publicV4, publicV6), allowDns.lookup("public.example"))

        var delegateInvoked = false
        val hostCheckDns = PublicOnlyDns(fakeDns {
            delegateInvoked = true
            listOf(publicV4)
        })
        assertThrows(BlockedUrlException::class.java) {
            hostCheckDns.lookup("localhost")
        }
        assertFalse("Delegate DNS should not be called for non-public hostnames", delegateInvoked)

        assertTrue(HttpClients.default.dns is PublicOnlyDns)
        assertTrue(HttpClients.download.dns is PublicOnlyDns)
        assertTrue(HttpClients.downloadH1.dns is PublicOnlyDns)
    }

    @Test
    fun fakeIpGetsAnActionableDnsErrorWithoutAllowingTheConnection() {
        val fakeIp = InetAddress.getByAddress(byteArrayOf(198.toByte(), 18, 0, 12))
        val privateIp = InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 1, 1))
        val fakeIpDns = PublicOnlyDns(fakeDns { listOf(fakeIp) })
        val mixedDns = PublicOnlyDns(fakeDns { listOf(fakeIp, privateIp) })
        val fakeIpError = assertThrows(BlockedUrlException::class.java) { fakeIpDns.lookup("v.douyin.com") }
        assertTrue(fakeIpError.message.orEmpty().contains("Redir-Host"))
        val mixedError = assertThrows(BlockedUrlException::class.java) { mixedDns.lookup("v.douyin.com") }
        assertEquals(UrlUtils.NON_PUBLIC_HOST_ERROR, mixedError.message)
        assertTrue(UrlUtils.isNonPublicUrl("https://198.18.0.12/"))
    }

    @Test
    fun localLoopbackListenerReceivesZeroConnectionsFromExtractorAndHttpClients() {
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
            val loopbackUrl = "https://127.0.0.1:$port/canary-check"
            assertNotNull(UrlUtils.checkBlocked(loopbackUrl))

            val extractResult = GenericHtmlExtractor.extract(loopbackUrl, HttpClients.default)
            assertTrue("Expected Blocked result from GenericHtmlExtractor", extractResult is ExtractResult.Blocked)

            assertThrows(BlockedUrlException::class.java) {
                HttpClients.default.newCall(Request.Builder().url(loopbackUrl).build()).execute().close()
            }

            // Simulate DNS rebinding where a public-looking hostname resolves to 127.0.0.1
            val rebindClient = HttpClients.default.newBuilder()
                .dns(PublicOnlyDns(fakeDns { listOf(InetAddress.getByAddress("rebind.example", byteArrayOf(127, 0, 0, 1))) }))
                .build()
            assertThrows(BlockedUrlException::class.java) {
                rebindClient.newCall(Request.Builder().url("https://rebind.example:$port/canary-check").build()).execute().close()
            }

            val rebindExtract = GenericHtmlExtractor.extract("https://rebind.example:$port/canary-check", rebindClient)
            assertTrue("Expected Blocked result on DNS rebinding", rebindExtract is ExtractResult.Blocked)

            assertEquals("Expected zero connections to local 127.0.0.1 listener", 0, loopbackConnections.get())
        } finally {
            server.close()
            acceptThread.join(1000)
        }
    }

    @Test
    fun policyRedirectInterceptorBlocksRedirectsToLoopbackAndPrivateIps() {
        val targets = listOf(
            "https://127.0.0.1:8443/canary-check",
            "https://[::1]/canary-check",
            "https://192.168.1.1/canary-check",
            "https://10.0.0.1/canary-check",
            "https://169.254.169.254/latest/meta-data/",
            "https://localhost/canary-check",
        )
        for (target in targets) {
            val requests = mutableListOf<String>()
            val client = OkHttpClient.Builder()
                .addInterceptor(PolicyRedirectInterceptor())
                .addInterceptor { chain ->
                    requests.add(chain.request().url.toString())
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(302)
                        .message("Found")
                        .header("Location", target)
                        .body("".toResponseBody())
                        .build()
                }
                .followRedirects(false)
                .followSslRedirects(false)
                .build()

            assertThrows("Expected BlockedUrlException on redirect to $target", BlockedUrlException::class.java) {
                client.newCall(Request.Builder().url("https://example.com/start").build()).execute().close()
            }
            assertEquals(listOf("https://example.com/start"), requests)
        }
    }

    @Test
    fun extractionUrlPolicyAndWebViewCookiesRejectNonPublicUrls() {
        val result = ExtractionUrlPolicy.enforce(
            ExtractResult.Success(
                ExtractedVideo(
                    title = "internal",
                    directUrl = "https://192.168.1.10/video.mp4",
                    pageUrl = "https://example.com/watch/1",
                    platform = "网页视频",
                    engine = "test",
                )
            )
        )
        assertTrue(result is ExtractResult.Blocked)
        assertNull(HttpClients.webViewCookiesFor("https://127.0.0.1/canary-check"))
        assertNull(HttpClients.webViewCookiesFor("https://192.168.1.1/admin"))
        assertNull(HttpClients.webViewCookiesFor("https://localhost/admin"))
    }

    @Test
    fun onSharedTextReceivedPrefillsInputWithoutAutoStartingExtraction() {
        var extractInvoked = false
        val vm = ExtractorViewModel(
            application = Application(),
            extractAction = { _, _ ->
                extractInvoked = true
                ExtractResult.Failure("should not run")
            },
            observeDownloads = false,
        )

        // Populate a stale Failure result via empty startExtract()
        vm.startExtract()
        assertTrue(vm.state.value.result is ExtractResult.Failure)

        vm.onSharedTextReceived("  https://www.bilibili.com/video/BV1xx411c7mD  ")

        val state = vm.state.value
        assertEquals("https://www.bilibili.com/video/BV1xx411c7mD", state.inputText)
        assertNull("Stale result should be cleared on new share intent", state.result)
        assertFalse("Share intent should not auto-start parsing", state.isParsing)
        assertFalse("engine.extract must not be invoked on ACTION_SEND", extractInvoked)
        assertEquals("已接收分享链接", state.snackbarMessage)

        // Blank shared text should be ignored without emitting a snackbar
        vm.clearSnackbar()
        vm.onSharedTextReceived("   ")
        assertEquals("https://www.bilibili.com/video/BV1xx411c7mD", vm.state.value.inputText)
        assertNull(vm.state.value.snackbarMessage)
        assertFalse(extractInvoked)
    }

    @Test
    fun playbackBlocksLoopbackFixturesWhenAllowLoopbackFixturesIsFalse() {
        assertFalse("Debug/release builds must keep ALLOW_LOOPBACK_FIXTURES disabled", BuildConfig.ALLOW_LOOPBACK_FIXTURES)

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
            val fixtureUrl = "http://127.0.0.1:$port${HttpClients.BENCHMARK_MP4_PATH}"
            assertFalse(HttpClients.isBenchmarkFixtureUrl(fixtureUrl))

            val playbackClient = HttpClients.playback(fixtureUrl)
            assertThrows(ProtocolException::class.java) {
                playbackClient.newCall(Request.Builder().url(fixtureUrl).build()).execute().close()
            }

            // Even with allowLoopbackFixture = true, PublicOnlyDns must still block 127.0.0.1
            // whenever BuildConfig.ALLOW_LOOPBACK_FIXTURES is false.
            assertThrows(BlockedUrlException::class.java) {
                PublicOnlyDns(allowLoopbackFixture = true).lookup("127.0.0.1")
            }

            assertEquals("Expected zero connections to local 127.0.0.1 fixture listener", 0, loopbackConnections.get())
        } finally {
            server.close()
            acceptThread.join(1000)
        }
    }
}
