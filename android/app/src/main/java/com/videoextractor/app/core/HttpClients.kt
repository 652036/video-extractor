package com.videoextractor.app.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.webkit.CookieManager
import com.videoextractor.app.BuildConfig
import okhttp3.Call
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import java.io.IOException
import java.net.InetAddress
import java.net.ProtocolException
import java.net.Proxy
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

object HttpClients {
    internal const val NO_POLICY_REDIRECT_HEADER = "X-VideoExtractor-No-Policy-Redirect"
    internal const val COOKIE_CACHE_TTL_MS = 30_000L
    private const val MAX_COOKIE_CACHE_ENTRIES = 128
    internal const val BENCHMARK_MP4_PATH = "/fixtures/sample_720p.mp4"
    internal const val BENCHMARK_HLS_PATH = "/fixtures/hls/master.m3u8"
    private val benchmarkPaths = setOf(
        BENCHMARK_MP4_PATH, BENCHMARK_HLS_PATH,
        "/fixtures/hls/segment_000.ts", "/fixtures/hls/segment_001.ts",
    )

    internal fun isBenchmarkFixtureUrl(url: HttpUrl): Boolean =
        BuildConfig.ALLOW_LOOPBACK_FIXTURES &&
            url.scheme == "http" && url.host == "127.0.0.1" &&
            url.username.isEmpty() && url.password.isEmpty() && url.query == null &&
            url.fragment == null && url.encodedPath in benchmarkPaths

    internal fun isBenchmarkFixtureUrl(url: String): Boolean =
        BuildConfig.ALLOW_LOOPBACK_FIXTURES &&
            url.toHttpUrlOrNull()?.let(::isBenchmarkFixtureUrl) == true

    private data class CookieCacheKey(
        val scheme: String,
        val host: String,
        val port: Int,
        val encodedPath: String,
    )

    private data class CachedCookieEntry(
        val cookie: String?,
        val expiresAtMs: Long,
    )

    @Volatile
    private var cookieCache = ConcurrentHashMap<CookieCacheKey, CachedCookieEntry>()

    @Volatile
    internal var cookieProviderOverride: ((String) -> String?)? = null
        set(value) {
            field = value
            invalidateCookieCache()
        }

    @Volatile
    internal var cookieWriterOverride: ((String, String) -> Unit)? = null

    @Volatile
    internal var clockMs: () -> Long = { System.nanoTime() / 1_000_000L }

    const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    const val IPHONE_UA =
        "Mozilla/5.0 (iPhone; CPU iPhone OS 17_6 like Mac OS X) AppleWebKit/605.1.15 " +
            "(KHTML, like Gecko) Version/17.6 Mobile/15E148 Safari/604.1"

    private data class NetworkSnapshot(
        val network: Network? = null,
        val isVpn: Boolean = false,
        val routes: List<RouteInfo> = emptyList(),
    )

    private data class ActiveVpnState(
        val network: Network?,
        val isVpn: Boolean,
        val useSnapshot: Boolean,
    )

    private val systemClients = NetworkClients()
    @Volatile private var connectivity: ConnectivityManager? = null
    @Volatile private var networkSnapshot = NetworkSnapshot()
    @Volatile private var networkCallbackRegistered = false
    @Volatile private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var vpnClients: Pair<Network, NetworkClients>? = null

    internal fun initializeNetworkSelection(context: Context) {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        var previousManager: ConnectivityManager? = null
        var previousCallback: ConnectivityManager.NetworkCallback? = null
        var retired: NetworkClients? = null
        synchronized(this) {
            previousManager = connectivity
            previousCallback = networkCallback
            retired = vpnClients?.second
            vpnClients = null
            connectivity = manager
            networkCallback = null
            networkCallbackRegistered = false
            networkSnapshot = NetworkSnapshot()
        }
        if (previousManager != null && previousCallback != null) {
            runCatching { previousManager!!.unregisterNetworkCallback(previousCallback!!) }
        }
        retired?.close()
        systemClients.invalidateDnsCache()
        if (manager == null) return

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                var staleClients: NetworkClients? = null
                var activeVpn: NetworkClients? = null
                var networkChanged = false
                synchronized(this@HttpClients) {
                    if (networkCallback !== this) return
                    if (networkSnapshot.network != network) {
                        networkChanged = true
                        networkSnapshot = NetworkSnapshot(network = network, isVpn = false, routes = emptyList())
                        if (vpnClients?.first != network) {
                            staleClients = vpnClients?.second
                            vpnClients = null
                        } else {
                            activeVpn = vpnClients?.second
                        }
                    }
                }
                staleClients?.close()
                if (networkChanged) {
                    activeVpn?.invalidateDnsCache()
                    systemClients.invalidateDnsCache()
                }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                val isVpn = networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                var staleClients: NetworkClients? = null
                var activeVpn: NetworkClients? = null
                synchronized(this@HttpClients) {
                    if (networkCallback !== this) return
                    val current = networkSnapshot
                    if (current.network != null && current.network != network) return
                    if (isVpn) {
                        networkSnapshot = NetworkSnapshot(
                            network = network,
                            isVpn = true,
                            routes = if (current.network == network) current.routes else emptyList(),
                        )
                        activeVpn = vpnClients?.second
                    } else {
                        networkSnapshot = NetworkSnapshot(network = network, isVpn = false, routes = emptyList())
                        if (vpnClients != null) {
                            staleClients = vpnClients?.second
                            vpnClients = null
                        }
                    }
                }
                staleClients?.close()
                activeVpn?.invalidateDnsCache()
                systemClients.invalidateDnsCache()
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                val routes = linkProperties.routes.toList()
                var activeVpn: NetworkClients? = null
                synchronized(this@HttpClients) {
                    if (networkCallback !== this) return
                    val current = networkSnapshot
                    if (current.network != null && current.network != network) return
                    networkSnapshot = NetworkSnapshot(
                        network = network,
                        isVpn = if (current.network == network) current.isVpn else false,
                        routes = routes,
                    )
                    activeVpn = vpnClients?.second
                }
                activeVpn?.invalidateDnsCache()
                systemClients.invalidateDnsCache()
            }

            override fun onLost(network: Network) {
                var staleClients: NetworkClients? = null
                var shouldInvalidateSystem = false
                synchronized(this@HttpClients) {
                    if (networkCallback !== this) return
                    if (networkSnapshot.network == network) {
                        networkSnapshot = NetworkSnapshot()
                        shouldInvalidateSystem = true
                    }
                    if (vpnClients?.first == network) {
                        staleClients = vpnClients?.second
                        vpnClients = null
                        shouldInvalidateSystem = true
                    }
                }
                staleClients?.close()
                if (shouldInvalidateSystem) {
                    systemClients.invalidateDnsCache()
                }
            }
        }

        synchronized(this) {
            networkCallback = callback
        }
        val registered = try {
            manager.registerDefaultNetworkCallback(callback)
            true
        } catch (_: Throwable) {
            false
        }
        synchronized(this) {
            if (networkCallback === callback) {
                if (registered) {
                    networkCallbackRegistered = true
                } else {
                    networkCallback = null
                    networkCallbackRegistered = false
                    networkSnapshot = NetworkSnapshot()
                }
            }
        }
    }

    private fun currentVpnState(): ActiveVpnState {
        if (networkCallbackRegistered) {
            val snapshot = networkSnapshot
            return ActiveVpnState(snapshot.network, snapshot.isVpn, useSnapshot = true)
        }
        val manager = connectivity ?: return ActiveVpnState(null, isVpn = false, useSnapshot = false)
        val network = manager.activeNetwork
        return ActiveVpnState(network, network != null && manager.isVpn(network), useSnapshot = false)
    }

    private fun selectClients(): NetworkClients {
        val state = currentVpnState()
        if (state.network == null || !state.isVpn) {
            val retired = if (vpnClients != null) {
                synchronized(this) {
                    val latest = currentVpnState()
                    if (latest.network == null || !latest.isVpn) {
                        vpnClients?.second.also { vpnClients = null }
                    } else {
                        null
                    }
                }
            } else {
                null
            }
            if (retired != null) {
                retired.close()
                systemClients.invalidateDnsCache()
            }
            return systemClients
        }
        vpnClients?.let { (bound, clients) -> if (bound == state.network) return clients }
        var retired: NetworkClients? = null
        val selected = synchronized(this) {
            val latest = currentVpnState()
            if (latest.network == null || !latest.isVpn) {
                retired = vpnClients?.second
                vpnClients = null
                systemClients
            } else {
                val target = latest.network
                vpnClients?.takeIf { it.first == target }?.second ?: run {
                    retired = vpnClients?.second
                    val clients = if (latest.useSnapshot) {
                        NetworkClients(network = target, snapshotProvider = { networkSnapshot })
                    } else {
                        NetworkClients(network = target, manager = connectivity)
                    }
                    vpnClients = target to clients
                    clients
                }
            }
        }
        if (retired != null) {
            retired.close()
            if (selected === systemClients) {
                systemClients.invalidateDnsCache()
            }
        }
        return selected
    }

    val default: OkHttpClient get() = selectClients().default
    val download: OkHttpClient get() = selectClients().download
    val downloadH1: OkHttpClient get() = selectClients().downloadH1

    /**
     * Shared WebView HTTPS proxy client derived from [default] so it preserves
     * [Proxy.NO_PROXY], [PublicOnlyDns], [PolicyRedirectInterceptor], and connection pooling
     * while bounding per-request timeouts for WebView subresources.
     */
    internal val webViewProxy: OkHttpClient get() = selectClients().webViewProxy

    /**
     * Shared preview playback client derived from [default] so it reuses the warm
     * ConnectionPool and Dispatcher from [com.videoextractor.app.engine.MediaVerifier].
     * Attaches WebView cookies in a single pass before [PolicyRedirectInterceptor] runs.
     */
    internal fun playback(mediaUrl: String): OkHttpClient = default.newBuilder().apply {
        interceptors().add(0, PlaybackCookieInterceptor(mediaUrl))
        if (BuildConfig.ALLOW_LOOPBACK_FIXTURES && isBenchmarkFixtureUrl(mediaUrl)) {
            proxy(Proxy.NO_PROXY)
            dns(PublicOnlyDns(allowLoopbackFixture = true))
        }
    }
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    internal fun playbackCallFactory(mediaUrl: String): Call.Factory =
        playbackCallFactory(mediaUrl, ::playback)

    internal fun playbackCallFactory(
        mediaUrl: String,
        clientFactory: (String) -> OkHttpClient,
    ): Call.Factory = object : Call.Factory {
        private var client: OkHttpClient? = null

        @Synchronized
        override fun newCall(request: Request): Call {
            // A player can outlive the VPN that supplied its first segment. Reuse a
            // derived client only while its dispatcher belongs to the active network.
            val active = default
            val selected = client?.takeIf { it.dispatcher === active.dispatcher }
                ?: clientFactory(mediaUrl).also { client = it }
            return selected.newCall(request)
        }
    }

    private class NetworkClients(
        network: Network? = null,
        manager: ConnectivityManager? = null,
        snapshotProvider: (() -> NetworkSnapshot)? = null,
    ) {
        private val dns = if (network != null && (snapshotProvider != null || manager != null)) {
            val networkDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    network.getAllByName(hostname).toList()
            }
            PublicOnlyDns(networkDns) { address ->
                if (snapshotProvider != null) {
                    val snapshot = snapshotProvider()
                    snapshot.network == network && snapshot.isVpn &&
                        snapshot.routes.any { it.matches(address) }
                } else {
                    manager != null &&
                        manager.activeNetwork == network && manager.isVpn(network) &&
                        manager.getLinkProperties(network)?.routes?.any { it.matches(address) } == true
                }
            }
        } else {
            PublicOnlyDns()
        }
        // Use the same network for DNS and sockets. Android rejects a socket bound to a VPN
        // that has disconnected instead of routing synthetic addresses over Wi-Fi or mobile data.
        private val vpnSocketFactory = network?.socketFactory

        private fun builder(): OkHttpClient.Builder = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .dns(dns)
            .apply { vpnSocketFactory?.let { socketFactory(it) } }
            .addInterceptor(PolicyRedirectInterceptor())
            .followRedirects(false)
            .followSslRedirects(false)

        private val defaultLazy: Lazy<OkHttpClient> = lazy {
            builder().connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .build()
        }
        val default: OkHttpClient get() = defaultLazy.value

        val webViewProxy: OkHttpClient by lazy {
            default.newBuilder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .callTimeout(25, TimeUnit.SECONDS)
                .build()
        }

        private fun downloadBuilder() = builder()
            .dispatcher(okhttp3.Dispatcher().apply {
                maxRequests = 32
                maxRequestsPerHost = 16
            })
            .connectionPool(okhttp3.ConnectionPool(16, 5, TimeUnit.MINUTES))
            .connectTimeout(15, TimeUnit.SECONDS)

        private val downloadLazy: Lazy<OkHttpClient> = lazy {
            downloadBuilder().readTimeout(120, TimeUnit.SECONDS).build()
        }
        val download: OkHttpClient get() = downloadLazy.value

        // Keep parallel range workers on separate connections for CDNs that throttle per TCP socket.
        private val downloadH1Lazy: Lazy<OkHttpClient> = lazy {
            downloadBuilder().protocols(listOf(okhttp3.Protocol.HTTP_1_1))
                .readTimeout(25, TimeUnit.SECONDS).build()
        }
        val downloadH1: OkHttpClient get() = downloadH1Lazy.value

        fun invalidateDnsCache() {
            dns.invalidateCache()
        }

        fun close() {
            dns.invalidateCache()
            for (clientLazy in arrayOf(defaultLazy, downloadLazy, downloadH1Lazy)) {
                if (clientLazy.isInitialized()) {
                    val client = clientLazy.value
                    client.connectionPool.evictAll()
                    client.dispatcher.executorService.shutdown()
                }
            }
        }
    }

    /** Pre-warms Android WebView CookieManager off the critical playback path. */
    fun warmUpCookieManager() {
        runCatching { CookieManager.getInstance() }
    }

    /** Reads WebView cookies with a short cache lifetime for each exact URL path. */
    fun webViewCookiesFor(url: String): String? {
        val parsed = url.toHttpUrlOrNull() ?: return null
        if (!UrlUtils.isHttpsUrl(url) || UrlUtils.isNonPublicHost(parsed.host) ||
            UrlUtils.checkBlocked(url) != null
        ) return null
        val key = CookieCacheKey(parsed.scheme, parsed.host, parsed.port, parsed.encodedPath)
        val cache = cookieCache
        val now = clockMs()
        cache[key]?.let { cached ->
            if (now < cached.expiresAtMs) return cached.cookie
        }
        val fresh = readCookieValue(url)
        if (cache.size >= MAX_COOKIE_CACHE_ENTRIES) {
            cache.entries.removeIf { it.value.expiresAtMs <= now }
            if (cache.size >= MAX_COOKIE_CACHE_ENTRIES) {
                cache.clear()
            }
        }
        cache[key] = CachedCookieEntry(fresh, now + COOKIE_CACHE_TTL_MS)
        return fresh
    }

    /** Safely reads fresh cookies from WebView CookieManager for a verified public HTTPS URL. */
    internal fun readWebViewCookiesFreshFor(url: String): String? {
        val parsed = url.toHttpUrlOrNull() ?: return null
        if (!UrlUtils.isHttpsUrl(url) || UrlUtils.isNonPublicHost(parsed.host) ||
            UrlUtils.checkBlocked(url) != null
        ) return null
        return readCookieValue(url)
    }

    /** Safely writes Set-Cookie response headers to WebView CookieManager for a verified public HTTPS URL. */
    internal fun writeWebViewSetCookies(url: String, setCookieHeaders: List<String>) {
        if (setCookieHeaders.isEmpty()) return
        val parsed = url.toHttpUrlOrNull() ?: return
        if (!UrlUtils.isHttpsUrl(url) || UrlUtils.isNonPublicHost(parsed.host) ||
            UrlUtils.checkBlocked(url) != null
        ) return
        val writer = cookieWriterOverride
        var wroteAny = false
        for (header in setCookieHeaders) {
            if (header.isBlank()) continue
            runCatching {
                if (writer != null) {
                    writer(url, header)
                } else {
                    CookieManager.getInstance().setCookie(url, header)
                }
                wroteAny = true
            }
        }
        if (wroteAny) {
            invalidateCookieCache()
        }
    }

    /** Clears all cached DNS lookups on active system and VPN clients. */
    internal fun invalidateDnsCaches() {
        systemClients.invalidateDnsCache()
        vpnClients?.second?.invalidateDnsCache()
    }

    /** Clears all cached WebView cookie lookups immediately. */
    fun invalidateCookieCache() {
        // An in-flight lookup may finish after invalidation. It only updates the retired cache.
        cookieCache = ConcurrentHashMap()
    }

    internal fun resetCookieLookupForTest() {
        cookieProviderOverride = null
        cookieWriterOverride = null
        clockMs = { System.nanoTime() / 1_000_000L }
    }

    private fun readCookieValue(url: String): String? = try {
        val provider = cookieProviderOverride
        val value = if (provider != null) provider(url) else CookieManager.getInstance().getCookie(url)
        value?.takeIf { it.isNotBlank() }
    } catch (_: Exception) {
        null
    }

    /** Gives manifests and their resources credentials only on the initial media origin. */
    internal fun scopedPlaybackRequest(request: Request, mediaUrl: String): Request {
        val builder = request.newBuilder()
            .tag(PlaybackOrigin::class.java, PlaybackOrigin(mediaUrl))
            .removeHeader("Cookie")
        val origin = mediaUrl.toHttpUrlOrNull()
        if (origin != null && origin.hasSameOrigin(request.url)) {
            webViewCookiesFor(request.url.toString())?.let { builder.header("Cookie", it) }
        } else {
            builder.removeHeader("Authorization")
                .removeHeader("Proxy-Authorization")
                .removeHeader("Referer")
        }
        return builder.build()
    }

    /** Parses a Cookie header string (`a=1; b=2`) into a mutable key-value map. */
    fun parseCookieHeader(cookieHeader: String?): MutableMap<String, String> {
        val out = linkedMapOf<String, String>()
        if (cookieHeader.isNullOrBlank()) return out
        for (part in cookieHeader.split(';')) {
            val idx = part.indexOf('=')
            if (idx <= 0) continue
            val k = part.substring(0, idx).trim()
            val v = part.substring(idx + 1).trim()
            if (k.isNotEmpty()) out[k] = v
        }
        return out
    }

    /**
     * Cap the decompressed bytes before decoding. OkHttp still resolves the BOM,
     * Content-Type charset, and UTF-8 fallback exactly as ResponseBody.string() does.
     */
    fun readBoundedString(resp: Response, maxBytes: Long): String {
        if (maxBytes <= 0L) return ""
        val body = resp.body ?: return ""
        val source = body.source()
        val buffer = Buffer()
        var remaining = maxBytes
        while (remaining > 0L) {
            val read = source.read(buffer, remaining)
            if (read == -1L) break
            remaining -= read
        }
        return buffer.asResponseBody(body.contentType(), buffer.size).string()
    }
}

private fun HttpUrl.hasSameOrigin(other: HttpUrl): Boolean =
    scheme == other.scheme && host == other.host && port == other.port

internal class BlockedUrlException(message: String) : IOException(message)

private fun ConnectivityManager.isVpn(network: Network): Boolean =
    getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true

/** Defaults to public addresses. A VPN-bound client may accept its synthetic DNS answers. */
internal class PublicOnlyDns(
    private val delegate: Dns = Dns.SYSTEM,
    private val allowLoopbackFixture: Boolean = false,
    private val ttlMs: Long = DEFAULT_CACHE_TTL_MS,
    private val maxEntries: Int = DEFAULT_MAX_CACHE_ENTRIES,
    private val clockMs: () -> Long = { HttpClients.clockMs() },
    private val canUseSyntheticAddress: (InetAddress) -> Boolean = { false },
) : Dns {
    private data class CacheEntry(
        val addresses: List<InetAddress>,
        val expiresAtMs: Long,
    )

    private class CacheBucket {
        val entries = ConcurrentHashMap<String, CacheEntry>()
        val inFlight = ConcurrentHashMap<String, CompletableFuture<List<InetAddress>>>()
    }

    @Volatile
    private var bucket = CacheBucket()

    internal fun invalidateCache() {
        // Retire the current bucket so pre-invalidation in-flight lookups cannot populate the new cache.
        bucket = CacheBucket()
    }

    override fun lookup(hostname: String): List<InetAddress> {
        if (BuildConfig.ALLOW_LOOPBACK_FIXTURES && allowLoopbackFixture && hostname == "127.0.0.1") {
            return listOf(InetAddress.getByAddress("127.0.0.1", byteArrayOf(127, 0, 0, 1)))
        }
        if (hostname.isBlank() || UrlUtils.isNonPublicHost(hostname)) {
            throw BlockedUrlException(UrlUtils.NON_PUBLIC_HOST_ERROR)
        }
        if (ttlMs <= 0L || maxEntries <= 0) {
            return resolveAndValidate(hostname)
        }

        val cacheKey = hostname.trim().lowercase(Locale.ROOT)
        val currentBucket = bucket
        val now = clockMs()
        currentBucket.entries[cacheKey]?.let { cached ->
            if (now < cached.expiresAtMs) {
                return cached.addresses
            }
            currentBucket.entries.remove(cacheKey, cached)
        }

        var isLeader = false
        val future = currentBucket.inFlight.computeIfAbsent(cacheKey) {
            isLeader = true
            CompletableFuture()
        }
        if (!isLeader) {
            return awaitInFlight(future)
        }

        try {
            val validated = resolveAndValidate(hostname)
            if (validated.isNotEmpty()) {
                val storeNow = clockMs()
                if (currentBucket.entries.size >= maxEntries) {
                    currentBucket.entries.entries.removeIf { it.value.expiresAtMs <= storeNow }
                    if (currentBucket.entries.size >= maxEntries) {
                        currentBucket.entries.clear()
                    }
                }
                currentBucket.entries[cacheKey] = CacheEntry(validated, storeNow + ttlMs)
            }
            currentBucket.inFlight.remove(cacheKey, future)
            future.complete(validated)
            return validated
        } catch (error: Throwable) {
            currentBucket.inFlight.remove(cacheKey, future)
            future.completeExceptionally(error)
            throw error
        }
    }

    private fun resolveAndValidate(hostname: String): List<InetAddress> {
        val addresses = delegate.lookup(hostname)
        val blockedAddresses = addresses.filter { address ->
            UrlUtils.isNonPublicAddress(address) &&
                !(isBenchmarkAddress(address) && canUseSyntheticAddress(address))
        }
        if (blockedAddresses.isNotEmpty()) {
            val message = if (blockedAddresses.all(::isBenchmarkAddress)) {
                "DNS 返回了保留地址（198.18.0.0/15）。如果你在用 Clash 等代理，请试着将 DNS 增强模式改为 Redir-Host，再重新解析。"
            } else {
                UrlUtils.NON_PUBLIC_HOST_ERROR
            }
            throw BlockedUrlException(message)
        }
        return addresses.toList()
    }

    private fun awaitInFlight(future: CompletableFuture<List<InetAddress>>): List<InetAddress> {
        return try {
            future.get()
        } catch (e: ExecutionException) {
            throw (e.cause ?: e)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw UnknownHostException("DNS lookup interrupted").apply { initCause(e) }
        }
    }

    private fun isBenchmarkAddress(address: InetAddress): Boolean {
        val bytes = address.address
        return bytes.size == 4 && (bytes[0].toInt() and 0xff) == 198 && bytes[1].toInt() in 18..19
    }

    internal companion object {
        internal const val DEFAULT_CACHE_TTL_MS = 15_000L
        internal const val DEFAULT_MAX_CACHE_ENTRIES = 128
    }
}

private data class PlaybackOrigin(val url: String)

internal fun interface RedirectSetCookieObserver {
    fun onRedirectSetCookies(url: String, setCookieHeaders: List<String>)
}

internal class PlaybackCookieInterceptor(private val mediaUrl: String) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response =
        chain.proceed(HttpClients.scopedPlaybackRequest(chain.request(), mediaUrl))
}

/** Follows redirects explicitly so every target is checked before OkHttp opens its connection. */
internal class PolicyRedirectInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        var request = chain.request()
        val followRedirects = request.header(HttpClients.NO_POLICY_REDIRECT_HEADER) != "1"
        request = request.newBuilder().removeHeader(HttpClients.NO_POLICY_REDIRECT_HEADER).build()

        repeat(MAX_REDIRECTS + 1) { hop ->
            if (!HttpClients.isBenchmarkFixtureUrl(request.url)) {
                if (!UrlUtils.isHttpsUrl(request.url.toString())) throw ProtocolException("仅支持无用户凭据的 HTTPS 请求")
                if (UrlUtils.isNonPublicHost(request.url.host)) throw BlockedUrlException(UrlUtils.NON_PUBLIC_HOST_ERROR)
                UrlUtils.checkBlocked(request.url.toString())?.let { throw BlockedUrlException(it) }
            }
            val response = chain.proceed(request)
            if (!followRedirects) return response

            val next = try {
                redirectRequest(response)
            } catch (error: Throwable) {
                response.close()
                throw error
            } ?: return response
            val redirectCookies = response.headers("Set-Cookie")
            if (redirectCookies.isNotEmpty()) {
                request.tag(RedirectSetCookieObserver::class.java)
                    ?.onRedirectSetCookies(response.request.url.toString(), redirectCookies)
            }
            response.close()
            if (hop == MAX_REDIRECTS) throw ProtocolException("Too many redirects")
            request = next
        }
        throw ProtocolException("Too many redirects")
    }

    internal fun redirectRequest(response: Response): Request? {
        if (response.code !in REDIRECT_CODES) return null
        val location = response.header("Location") ?: return null
        val nextUrl = response.request.url.resolve(location) ?: return null
        val isAllowedFixtureRedirect =
            HttpClients.isBenchmarkFixtureUrl(response.request.url) && HttpClients.isBenchmarkFixtureUrl(nextUrl)
        if (!isAllowedFixtureRedirect) {
            if (!UrlUtils.isHttpsUrl(nextUrl.toString())) throw ProtocolException("链接跳转到了不安全的地址")
            if (UrlUtils.isNonPublicHost(nextUrl.host)) throw BlockedUrlException(UrlUtils.NON_PUBLIC_HOST_ERROR)

            UrlUtils.checkBlocked(nextUrl.toString())?.let { throw BlockedUrlException(it) }
        }

        val original = response.request
        val builder = original.newBuilder().url(nextUrl)
        if (response.code !in setOf(307, 308) && original.method != "GET" && original.method != "HEAD") {
            builder.method("GET", null)
            builder.removeHeader("Transfer-Encoding")
            builder.removeHeader("Content-Length")
            builder.removeHeader("Content-Type")
        }
        val sameOrigin = original.url.hasSameOrigin(nextUrl)
        if (!sameOrigin) {
            builder.removeHeader("Authorization")
            builder.removeHeader("Proxy-Authorization")
        }
        original.tag(PlaybackOrigin::class.java)?.let { origin ->
            return HttpClients.scopedPlaybackRequest(builder.build(), origin.url)
        }
        // Cookie path and Secure scope can change even on the same host. Ask CookieManager
        // for this exact target, never forward a flattened Cookie header to a new URL.
        builder.removeHeader("Cookie")
        if (sameOrigin && original.header("Cookie") != null) {
            HttpClients.webViewCookiesFor(nextUrl.toString())?.let { builder.header("Cookie", it) }
        }
        return builder.build()
    }

    private companion object {
        const val MAX_REDIRECTS = 10
        val REDIRECT_CODES = setOf(300, 301, 302, 303, 307, 308)
    }
}
