@file:Suppress("DEPRECATION")

package com.videoextractor.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.net.RouteInfo
import androidx.test.core.app.ApplicationProvider
import com.videoextractor.app.core.BlockedUrlException
import com.videoextractor.app.core.HttpClients
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowConnectivityManager
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    shadows = [
        VpnNetworkClientsTest.FakeDnsNetwork::class,
        VpnNetworkClientsTest.CountingConnectivityManager::class,
    ],
)
class VpnNetworkClientsTest {

    private fun fakeIpLinkProperties(): LinkProperties {
        val prefix = IpPrefix(InetAddress.getByAddress(byteArrayOf(198.toByte(), 18, 0, 0)), 15)
        val route = ReflectionHelpers.callConstructor(
            RouteInfo::class.java,
            ClassParameter.from(IpPrefix::class.java, prefix),
            ClassParameter.from(InetAddress::class.java, null),
            ClassParameter.from(String::class.java, "tun0"),
        )
        return LinkProperties().apply {
            interfaceName = "tun0"
            addRoute(route)
        }
    }

    private fun vpnCapabilities(): NetworkCapabilities {
        val caps = ShadowNetworkCapabilities.newInstance()
        Shadow.extract<ShadowNetworkCapabilities>(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        return caps
    }

    private fun wifiCapabilities(): NetworkCapabilities {
        val caps = ShadowNetworkCapabilities.newInstance()
        Shadow.extract<ShadowNetworkCapabilities>(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        return caps
    }

    @Test
    fun syntheticDnsUsesTheCurrentVpnRegardlessOfThePublicHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val shadow = Shadow.extract<CountingConnectivityManager>(manager)
        shadow.failCallbackRegistration = false
        HttpClients.initializeNetworkSelection(context)

        val callbacks = shadow.networkCallbacks
        assertTrue("Expected default NetworkCallback to be registered", callbacks.isNotEmpty())

        val direct = HttpClients.default
        val vpn1 = ShadowNetwork.newInstance(101)

        // Fail-closed after onAvailable before TRANSPORT_VPN capability arrives
        callbacks.forEach { it.onAvailable(vpn1) }
        assertSame(direct, HttpClients.default)

        // VPN capability arrives without routes yet -> VPN client selected, Fake-IP still blocked
        callbacks.forEach { it.onCapabilitiesChanged(vpn1, vpnCapabilities()) }
        val client = HttpClients.default
        val downloadClient = HttpClients.download
        val downloadH1Client = HttpClients.downloadH1
        assertNotSame(direct, client)
        assertSame(client, HttpClients.default)
        assertSame(vpn1.socketFactory, client.socketFactory)
        assertSame(vpn1.socketFactory, downloadH1Client.socketFactory)
        client.socketFactory.createSocket().use { socket ->
            assertTrue(Shadow.extract<ShadowNetwork>(vpn1).isSocketBound(socket))
        }
        assertThrows(BlockedUrlException::class.java) { client.dns.lookup("v.douyin.com") }
        assertThrows(BlockedUrlException::class.java) { client.dns.lookup("video.twimg.com") }

        // Routes arrive -> Fake-IP allowed for public hosts, with zero ConnectivityManager IPC
        callbacks.forEach { it.onLinkPropertiesChanged(vpn1, fakeIpLinkProperties()) }
        shadow.resetCounts()

        val publicHosts = listOf(
            "v.douyin.com", "www.iesdouyin.com", "ttwid.bytedance.com",
            "aweme.snssdk.com", "v5-dy-ov-experiment.zjcdn.com",
            "x.com", "mobile.twitter.com", "t.co", "cdn.syndication.twimg.com",
            "api.fxtwitter.com", "video.twimg.com", "pbs.twimg.com",
            "v.kuaishou.com", "xhslink.com", "www.xiaohongshu.com", "www.bilibili.com",
            "b23.tv", "h5.m.goofish.com", "m.tb.cn", "www.youtube.com", "media.googlevideo.com",
            "vm.tiktok.com", "www.instagram.com", "www.facebook.com", "v.redd.it",
            "www.reddit.com", "vimeo.com", "media.example.org",
        )
        for (host in publicHosts) {
            assertEquals("198.18.0.34", client.dns.lookup(host).single().hostAddress)
        }
        val blockedHosts = listOf(
            "localhost", "device.local", "server.internal", "private.x.com",
            "private.example.org", "mixed.example.org", "198.18.0.34", "192.168.0.3",
        )
        for (host in blockedHosts) {
            assertThrows(BlockedUrlException::class.java) { client.dns.lookup(host) }
        }
        // Repeated client accesses also pay zero Binder IPC
        assertSame(client, HttpClients.default)
        assertSame(downloadClient, HttpClients.download)
        assertSame(downloadH1Client, HttpClients.downloadH1)
        assertEquals("Expected zero ConnectivityManager IPC lookups", 0, shadow.totalQueries())

        // VPN reconnect to a new Network retires previous VPN pools and executors
        val vpn2 = ShadowNetwork.newInstance(102)
        callbacks.forEach { it.onAvailable(vpn2) }
        assertTrue(client.dispatcher.executorService.isShutdown)
        assertEquals(0, client.connectionPool.connectionCount())
        assertTrue(downloadClient.dispatcher.executorService.isShutdown)
        assertEquals(0, downloadClient.connectionPool.connectionCount())
        assertTrue(downloadH1Client.dispatcher.executorService.isShutdown)
        assertEquals(0, downloadH1Client.connectionPool.connectionCount())
        assertFalse("systemClients must never be closed", direct.dispatcher.executorService.isShutdown)
        assertThrows(BlockedUrlException::class.java) { client.dns.lookup("v.douyin.com") }

        callbacks.forEach { it.onCapabilitiesChanged(vpn2, vpnCapabilities()) }
        callbacks.forEach { it.onLinkPropertiesChanged(vpn2, fakeIpLinkProperties()) }
        val client2 = HttpClients.default
        val downloadH1Client2 = HttpClients.downloadH1
        assertNotSame(client, client2)
        assertNotSame(direct, client2)
        assertFalse(client2.dispatcher.executorService.isShutdown)
        assertEquals("198.18.0.34", client2.dns.lookup("v.douyin.com").single().hostAddress)

        // VPN disconnect retires active VPN clients and falls back to systemClients
        callbacks.forEach { it.onLost(vpn2) }
        assertSame(direct, HttpClients.default)
        assertTrue(client2.dispatcher.executorService.isShutdown)
        assertEquals(0, client2.connectionPool.connectionCount())
        assertTrue(downloadH1Client2.dispatcher.executorService.isShutdown)
        assertEquals(0, downloadH1Client2.connectionPool.connectionCount())
        assertFalse("systemClients must never be closed", direct.dispatcher.executorService.isShutdown)
        assertThrows(BlockedUrlException::class.java) { client2.dns.lookup("v.douyin.com") }
        assertThrows(BlockedUrlException::class.java) { client2.dns.lookup("video.twimg.com") }
    }

    @Test
    fun previewFactoryRebindsAfterVpnChangesInsteadOfUsingRetiredDispatcher() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val shadow = Shadow.extract<CountingConnectivityManager>(manager)
        shadow.failCallbackRegistration = false
        HttpClients.initializeNetworkSelection(context)
        val callbacks = shadow.networkCallbacks
        val mediaUrl = "https://media.example.com/playlist.m3u8"
        val request = Request.Builder().url(mediaUrl).build()
        val clients = mutableListOf<OkHttpClient>()
        val factory = HttpClients.playbackCallFactory(mediaUrl) { url ->
            HttpClients.playback(url).also { clients.add(it) }
        }

        factory.newCall(request)
        val direct = HttpClients.default
        assertSame(direct.dispatcher, clients.single().dispatcher)
        val vpn = ShadowNetwork.newInstance(202)
        callbacks.forEach { it.onAvailable(vpn) }
        callbacks.forEach { it.onCapabilitiesChanged(vpn, vpnCapabilities()) }
        callbacks.forEach { it.onLinkPropertiesChanged(vpn, fakeIpLinkProperties()) }
        factory.newCall(request)
        factory.newCall(request)
        assertEquals(2, clients.size)
        assertSame(HttpClients.default.dispatcher, clients.last().dispatcher)

        callbacks.forEach { it.onLost(vpn) }
        assertTrue(clients.last().dispatcher.executorService.isShutdown)
        factory.newCall(request)
        assertEquals(3, clients.size)
        assertSame(direct.dispatcher, clients.last().dispatcher)
    }

    @Test
    fun capabilitiesClearingVpnRetiresPoolsAndFallsBackToSystemClients() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val shadow = Shadow.extract<CountingConnectivityManager>(manager)
        shadow.failCallbackRegistration = false
        HttpClients.initializeNetworkSelection(context)

        val callbacks = shadow.networkCallbacks
        val direct = HttpClients.default
        val vpn = ShadowNetwork.newInstance(201)

        callbacks.forEach { it.onAvailable(vpn) }
        callbacks.forEach { it.onCapabilitiesChanged(vpn, vpnCapabilities()) }
        callbacks.forEach { it.onLinkPropertiesChanged(vpn, fakeIpLinkProperties()) }

        val vpnDefault = HttpClients.default
        val vpnDownloadH1 = HttpClients.downloadH1
        assertNotSame(direct, vpnDefault)
        assertEquals("198.18.0.34", vpnDefault.dns.lookup("v.douyin.com").single().hostAddress)

        callbacks.forEach { it.onCapabilitiesChanged(vpn, wifiCapabilities()) }

        assertSame(direct, HttpClients.default)
        assertTrue(vpnDefault.dispatcher.executorService.isShutdown)
        assertEquals(0, vpnDefault.connectionPool.connectionCount())
        assertTrue(vpnDownloadH1.dispatcher.executorService.isShutdown)
        assertEquals(0, vpnDownloadH1.connectionPool.connectionCount())
        assertFalse(direct.dispatcher.executorService.isShutdown)
        assertThrows(BlockedUrlException::class.java) { vpnDefault.dns.lookup("v.douyin.com") }
    }

    @Test
    fun fallsBackToDirectConnectivityManagerWhenCallbackRegistrationFails() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val shadow = Shadow.extract<CountingConnectivityManager>(manager)
        val originalNetwork = manager.activeNetworkInfo
        try {
            shadow.failCallbackRegistration = true
            HttpClients.initializeNetworkSelection(context)

            val direct = HttpClients.default
            val info = ShadowNetworkInfo.newInstance(
                NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_VPN, 0, true, true,
            )
            shadow.setActiveNetworkInfo(info)
            val vpn = manager.activeNetwork!!
            shadow.setNetworkCapabilities(vpn, vpnCapabilities())
            shadow.setLinkProperties(vpn, fakeIpLinkProperties())

            val vpnClient = HttpClients.default
            val vpnDownloadH1 = HttpClients.downloadH1
            assertNotSame(direct, vpnClient)
            assertEquals("198.18.0.34", vpnClient.dns.lookup("v.douyin.com").single().hostAddress)

            shadow.setActiveNetworkInfo(originalNetwork)
            assertSame(direct, HttpClients.default)
            assertTrue(vpnClient.dispatcher.executorService.isShutdown)
            assertEquals(0, vpnClient.connectionPool.connectionCount())
            assertTrue(vpnDownloadH1.dispatcher.executorService.isShutdown)
            assertEquals(0, vpnDownloadH1.connectionPool.connectionCount())
            assertFalse(direct.dispatcher.executorService.isShutdown)
        } finally {
            shadow.failCallbackRegistration = false
            shadow.setActiveNetworkInfo(originalNetwork)
            HttpClients.initializeNetworkSelection(context)
        }
    }

    @Test
    fun vpnDnsCacheReusesVerifiedLookupsAndInvalidatesOnRouteOrNetworkChanges() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val shadow = Shadow.extract<CountingConnectivityManager>(manager)
        shadow.failCallbackRegistration = false
        HttpClients.initializeNetworkSelection(context)

        val callbacks = shadow.networkCallbacks
        val vpn = ShadowNetwork.newInstance(301)

        callbacks.forEach { it.onAvailable(vpn) }
        callbacks.forEach { it.onCapabilitiesChanged(vpn, vpnCapabilities()) }
        callbacks.forEach { it.onLinkPropertiesChanged(vpn, fakeIpLinkProperties()) }

        val vpnClient = HttpClients.webViewProxy
        FakeDnsNetwork.resetLookupCount()

        // Repeated lookups within TTL reuse the verified synthetic DNS answer.
        assertEquals("198.18.0.34", vpnClient.dns.lookup("v.douyin.com").single().hostAddress)
        assertEquals("198.18.0.34", vpnClient.dns.lookup("v.douyin.com").single().hostAddress)
        assertEquals("Expected cached VPN DNS lookup to invoke network once", 1, FakeDnsNetwork.lookupCount())

        // Removing the Fake-IP route via onLinkPropertiesChanged invalidates the cached DNS answer immediately.
        callbacks.forEach {
            it.onLinkPropertiesChanged(vpn, LinkProperties().apply { interfaceName = "tun0" })
        }
        assertThrows(BlockedUrlException::class.java) { vpnClient.dns.lookup("v.douyin.com") }
        assertEquals(2, FakeDnsNetwork.lookupCount())

        // Restoring the Fake-IP route allows resolution and caches again.
        callbacks.forEach { it.onLinkPropertiesChanged(vpn, fakeIpLinkProperties()) }
        assertEquals("198.18.0.34", vpnClient.dns.lookup("v.douyin.com").single().hostAddress)
        assertEquals("198.18.0.34", vpnClient.dns.lookup("v.douyin.com").single().hostAddress)
        assertEquals(3, FakeDnsNetwork.lookupCount())

        // Network loss retires the VPN client and invalidates its DNS cache.
        callbacks.forEach { it.onLost(vpn) }
        assertThrows(BlockedUrlException::class.java) { vpnClient.dns.lookup("v.douyin.com") }
        assertEquals(4, FakeDnsNetwork.lookupCount())
    }

    @Implements(ConnectivityManager::class)
    class CountingConnectivityManager : ShadowConnectivityManager() {
        var failCallbackRegistration: Boolean = false
        private val activeNetworkQueries = AtomicInteger(0)
        private val capabilitiesQueries = AtomicInteger(0)
        private val linkPropertiesQueries = AtomicInteger(0)

        fun resetCounts() {
            activeNetworkQueries.set(0)
            capabilitiesQueries.set(0)
            linkPropertiesQueries.set(0)
        }

        fun totalQueries(): Int =
            activeNetworkQueries.get() + capabilitiesQueries.get() + linkPropertiesQueries.get()

        @Implementation
        override fun getActiveNetwork(): Network? {
            activeNetworkQueries.incrementAndGet()
            return super.getActiveNetwork()
        }

        @Implementation
        override fun getNetworkCapabilities(network: Network?): NetworkCapabilities? {
            capabilitiesQueries.incrementAndGet()
            return super.getNetworkCapabilities(network)
        }

        @Implementation
        override fun getLinkProperties(network: Network?): LinkProperties? {
            linkPropertiesQueries.incrementAndGet()
            return super.getLinkProperties(network)
        }

        @Implementation
        override fun registerDefaultNetworkCallback(networkCallback: ConnectivityManager.NetworkCallback) {
            if (failCallbackRegistration) {
                throw SecurityException("Simulated callback registration failure")
            }
            super.registerDefaultNetworkCallback(networkCallback)
        }
    }

    @Implements(Network::class)
    class FakeDnsNetwork : ShadowNetwork() {
        @Implementation
        fun getAllByName(host: String): Array<InetAddress> {
            lookups.incrementAndGet()
            val privateIp = InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 0, 3))
            val fakeIp = InetAddress.getByAddress(byteArrayOf(198.toByte(), 18, 0, 34))
            return when (host) {
                "private.example.org", "private.x.com" -> arrayOf(privateIp)
                "mixed.example.org" -> arrayOf(fakeIp, privateIp)
                else -> arrayOf(fakeIp)
            }
        }

        companion object {
            private val lookups = AtomicInteger(0)

            fun resetLookupCount() {
                lookups.set(0)
            }

            fun lookupCount(): Int = lookups.get()
        }
    }
}
