package com.videoextractor.app

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.videoextractor.app.core.UrlUtils
import com.videoextractor.app.engine.WebViewInterceptResult
import com.videoextractor.app.engine.WebViewSniffer
import com.videoextractor.app.model.ExtractResult
import com.videoextractor.app.ui.ExtractorViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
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
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WebViewOpenBrowserSecurityTest {

    private fun fakeDns(lookupBlock: (String) -> List<InetAddress>): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = lookupBlock(hostname)
    }

    private fun awaitJobOnMainLooper(job: Job?, timeoutMs: Long = 5_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (job != null && !job.isCompleted && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Timed out waiting for openBrowserJob to complete", job == null || job.isCompleted)
    }

    @Test
    fun openInteractiveBrowserBlocksLoopbackAndRfc1918OffMainThreadWithoutConnecting() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val loopbackConnections = AtomicInteger(0)
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val acceptThread = Thread {
            while (!server.isClosed) {
                try {
                    server.accept().use { loopbackConnections.incrementAndGet() }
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
            val ranOnMainThread = AtomicBoolean(true)
            val fakeLoopbackDns = fakeDns { hostname ->
                ranOnMainThread.set(Looper.myLooper() == Looper.getMainLooper())
                listOf(InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1)))
            }
            val canaryUrl = "https://rebind.example:$port/canary"
            val vm = ExtractorViewModel(
                application = app,
                extractAction = { _, _ -> ExtractResult.Failure("unused") },
                observeDownloads = false,
                webViewDns = fakeLoopbackDns,
                ioDispatcher = Dispatchers.IO,
            )

            vm.openInteractiveBrowser(canaryUrl)
            awaitJobOnMainLooper(vm.openBrowserJob)

            assertFalse("DNS lookup must not execute on the Android main thread", ranOnMainThread.get())
            assertNull("Interactive browser must not open for loopback-resolving host", vm.state.value.interactiveBrowserUrl)
            assertEquals(
                ExtractResult.Blocked(UrlUtils.NON_PUBLIC_HOST_ERROR),
                vm.state.value.result,
            )

            // Also verify RFC1918 private IP resolution is blocked.
            val fakeRfc1918Dns = fakeDns { hostname ->
                listOf(InetAddress.getByAddress(hostname, byteArrayOf(10, 0, 0, 42)))
            }
            val vmPrivate = ExtractorViewModel(
                application = app,
                extractAction = { _, _ -> ExtractResult.Failure("unused") },
                observeDownloads = false,
                webViewDns = fakeRfc1918Dns,
                ioDispatcher = Dispatchers.IO,
            )
            vmPrivate.openInteractiveBrowser("https://private.example/watch/1")
            awaitJobOnMainLooper(vmPrivate.openBrowserJob)

            assertNull(vmPrivate.state.value.interactiveBrowserUrl)
            assertEquals(
                ExtractResult.Blocked(UrlUtils.NON_PUBLIC_HOST_ERROR),
                vmPrivate.state.value.result,
            )
            assertEquals("Expected zero sockets connecting to 127.0.0.1", 0, loopbackConnections.get())
        } finally {
            server.close()
            acceptThread.join(1000)
        }
    }

    @Test
    fun openInteractiveBrowserOpensForVerifiedPublicHostname() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val fakePublicDns = fakeDns { hostname ->
            listOf(InetAddress.getByAddress(hostname, byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
        }
        val vm = ExtractorViewModel(
            application = app,
            extractAction = { _, _ -> ExtractResult.Failure("unused") },
            observeDownloads = false,
            webViewDns = fakePublicDns,
            ioDispatcher = Dispatchers.IO,
        )

        val publicUrl = "https://public.example/watch/123"
        vm.openInteractiveBrowser(publicUrl)
        awaitJobOnMainLooper(vm.openBrowserJob)

        assertEquals(publicUrl, vm.state.value.interactiveBrowserUrl)
        assertNull(vm.state.value.result)
    }

    @Test
    fun webViewSnifferBlocksLoopbackResolvingHostBeforeLoadUrl() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val ranOnMainThread = AtomicBoolean(true)
        val fakeLoopbackDns = fakeDns { hostname ->
            ranOnMainThread.set(Looper.myLooper() == Looper.getMainLooper())
            listOf(InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1)))
        }
        val sniffer = WebViewSniffer(
            appContext = app,
            webViewDns = fakeLoopbackDns,
        )

        val result = sniffer.sniff("https://rebind.example/canary")
        assertFalse("WebViewSniffer DNS check must not run on the Android main thread", ranOnMainThread.get())
        assertEquals(ExtractResult.Blocked(UrlUtils.NON_PUBLIC_HOST_ERROR), result)
    }

    @Test
    fun interceptResultConvertsToAndroidWebResourceResponse() {
        val proxied = WebViewInterceptResult.Proxied(
            mimeType = "text/html",
            encoding = "UTF-8",
            statusCode = 200,
            reasonPhrase = "OK",
            responseHeaders = mapOf("Cache-Control" to "no-store"),
            body = ByteArrayInputStream("hello".toByteArray()),
        ).toWebResourceResponse()
        assertNotNull(proxied)
        assertEquals(200, proxied!!.statusCode)
        assertEquals("OK", proxied.reasonPhrase)
        assertEquals("text/html", proxied.mimeType)
        assertEquals("UTF-8", proxied.encoding)
        assertEquals("no-store", proxied.responseHeaders["Cache-Control"])
        assertEquals("hello", proxied.data.readBytes().decodeToString())

        val blocked = WebViewInterceptResult.Blocked(UrlUtils.NON_PUBLIC_HOST_ERROR, stopNavigation = true)
            .toWebResourceResponse()
        assertNotNull(blocked)
        assertEquals(0, blocked!!.data.readBytes().size)

        assertNull(WebViewInterceptResult.AllowNative.toWebResourceResponse())
    }
}
