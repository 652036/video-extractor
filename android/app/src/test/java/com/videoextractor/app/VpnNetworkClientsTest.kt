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
import org.junit.Assert.assertEquals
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [VpnNetworkClientsTest.FakeDnsNetwork::class])
class VpnNetworkClientsTest {
    @Test
    fun supportedPlatformSyntheticDnsUsesVpnSocketAndChecksTheCurrentRoute() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val shadow = Shadow.extract<ShadowConnectivityManager>(manager)
        val originalNetwork = manager.activeNetworkInfo
        val direct = HttpClients.default

        val info = ShadowNetworkInfo.newInstance(
            NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_VPN, 0, true, true,
        )
        shadow.setActiveNetworkInfo(info)
        val vpn = manager.activeNetwork!!
        val caps = ShadowNetworkCapabilities.newInstance()
        Shadow.extract<ShadowNetworkCapabilities>(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadow.setNetworkCapabilities(vpn, caps)

        val client = HttpClients.default
        assertNotSame(direct, client)
        assertSame(client, HttpClients.default)
        assertSame(vpn.socketFactory, client.socketFactory)
        assertSame(vpn.socketFactory, HttpClients.downloadH1.socketFactory)
        client.socketFactory.createSocket().use { socket ->
            assertTrue(Shadow.extract<ShadowNetwork>(vpn).isSocketBound(socket))
        }
        assertThrows(BlockedUrlException::class.java) { client.dns.lookup("v.douyin.com") }
        assertThrows(BlockedUrlException::class.java) { client.dns.lookup("video.twimg.com") }

        val prefix = IpPrefix(InetAddress.getByAddress(byteArrayOf(198.toByte(), 18, 0, 0)), 15)
        val route = ReflectionHelpers.callConstructor(
            RouteInfo::class.java,
            ClassParameter.from(IpPrefix::class.java, prefix),
            ClassParameter.from(InetAddress::class.java, null),
            ClassParameter.from(String::class.java, "tun0"),
        )
        shadow.setLinkProperties(vpn, LinkProperties().apply {
            interfaceName = "tun0"
            addRoute(route)
        })
        val douyinHosts = listOf(
            "v.douyin.com", "www.iesdouyin.com", "ttwid.bytedance.com",
            "aweme.snssdk.com", "v5-dy-ov-experiment.zjcdn.com",
        )
        val xHosts = listOf(
            "x.com", "mobile.twitter.com", "t.co", "cdn.syndication.twimg.com",
            "api.fxtwitter.com", "video.twimg.com", "pbs.twimg.com",
        )
        for (host in douyinHosts + xHosts) {
            assertEquals("198.18.0.34", client.dns.lookup(host).single().hostAddress)
        }
        val blockedHosts = listOf(
            "douyin.com.example.org", "x.com.example.org", "video.twimg.com.example.org",
            "fxtwitter.com", "private.x.com", "private.douyin.com", "198.18.0.34",
        )
        for (host in blockedHosts) {
            assertThrows(BlockedUrlException::class.java) { client.dns.lookup(host) }
        }

        shadow.setActiveNetworkInfo(originalNetwork)
        assertSame(direct, HttpClients.default)
        assertThrows(BlockedUrlException::class.java) { client.dns.lookup("v.douyin.com") }
        assertThrows(BlockedUrlException::class.java) { client.dns.lookup("video.twimg.com") }
    }

    @Implements(Network::class)
    class FakeDnsNetwork : ShadowNetwork() {
        @Implementation
        fun getAllByName(host: String): Array<InetAddress> =
            if (host == "private.douyin.com" || host == "private.x.com") {
                arrayOf(InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 0, 3)))
            } else {
                arrayOf(InetAddress.getByAddress(byteArrayOf(198.toByte(), 18, 0, 34)))
            }
    }
}
