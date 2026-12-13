package com.videoextractor.app.core

import android.webkit.CookieManager
import com.videoextractor.app.BuildConfig
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.ProtocolException
import java.net.Proxy
import java.util.concurrent.ConcurrentHashMap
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

    internal val benchmarkPlayback: OkHttpClient by lazy {
        check(BuildConfig.ALLOW_LOOPBACK_FIXTURES)
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .proxy(Proxy.NO_PROXY)
            .addInterceptor { chain ->
                val request = chain.request()
                if (!isBenchmarkFixtureUrl(request.url)) {
                    throw ProtocolException("Unsupported benchmark fixture")
                }
                chain.proceed(request)
            }
            .build()
    }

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

    val default: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .dns(PublicOnlyDns())
            .addInterceptor(PolicyRedirectInterceptor())
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Shared WebView HTTPS proxy client derived from [default] so it preserves
     * [Proxy.NO_PROXY], [PublicOnlyDns], [PolicyRedirectInterceptor], and connection pooling
     * while bounding per-request timeouts for WebView subresources.
     */
    internal val webViewProxy: OkHttpClient by lazy {
        default.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Shared preview playback client derived from [default] so it reuses the warm
     * ConnectionPool and Dispatcher from [com.videoextractor.app.engine.MediaVerifier].
     * Attaches WebView cookies in a single pass before [PolicyRedirectInterceptor] runs.
     */
    internal fun playback(mediaUrl: String): OkHttpClient = default.newBuilder().apply {
        interceptors().add(0, PlaybackCookieInterceptor(mediaUrl))
    }
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    val download: OkHttpClient by lazy {
        val dispatcher = okhttp3.Dispatcher().apply {
            maxRequests = 32
            maxRequestsPerHost = 16
        }
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .dns(PublicOnlyDns())
            .dispatcher(dispatcher)
            .connectionPool(okhttp3.ConnectionPool(16, 5, TimeUnit.MINUTES))
            .addInterceptor(PolicyRedirectInterceptor())
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Dedicated HTTP/1.1 client for parallel Range chunk downloads.
     * Forcing HTTP/1.1 ensures each worker opens an independent TCP socket instead of
     * multiplexing all chunks onto a single HTTP/2 connection (which CDNs like Douyin/Bilibili
     * throttle per TCP connection).
     */
    val downloadH1: OkHttpClient by lazy {
        val dispatcher = okhttp3.Dispatcher().apply {
            maxRequests = 32
            maxRequestsPerHost = 16
        }
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .dns(PublicOnlyDns())
            .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
            .dispatcher(dispatcher)
            .connectionPool(okhttp3.ConnectionPool(16, 5, TimeUnit.MINUTES))
            .addInterceptor(PolicyRedirectInterceptor())
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .build()
    }

    /** Safely reads cookies stored in local Android WebView CookieManager for a URL with short-lived caching. */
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
}

private fun HttpUrl.hasSameOrigin(other: HttpUrl): Boolean =
    scheme == other.scheme && host == other.host && port == other.port

internal class BlockedUrlException(message: String) : IOException(message)

/** Rejects hostnames and DNS responses that resolve to any non-public IP address. */
internal class PublicOnlyDns(private val delegate: Dns = Dns.SYSTEM) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        if (hostname.isBlank() || UrlUtils.isNonPublicHost(hostname)) {
            throw BlockedUrlException(UrlUtils.NON_PUBLIC_HOST_ERROR)
        }
        val addresses = delegate.lookup(hostname)
        if (addresses.any { UrlUtils.isNonPublicAddress(it) }) {
            throw BlockedUrlException(UrlUtils.NON_PUBLIC_HOST_ERROR)
        }
        return addresses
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
            if (!UrlUtils.isHttpsUrl(request.url.toString())) throw ProtocolException("仅支持无用户凭据的 HTTPS 请求")
            if (UrlUtils.isNonPublicHost(request.url.host)) throw BlockedUrlException(UrlUtils.NON_PUBLIC_HOST_ERROR)
            UrlUtils.checkBlocked(request.url.toString())?.let { throw BlockedUrlException(it) }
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
        if (!UrlUtils.isHttpsUrl(nextUrl.toString())) throw ProtocolException("链接跳转到了不安全的地址")
        if (UrlUtils.isNonPublicHost(nextUrl.host)) throw BlockedUrlException(UrlUtils.NON_PUBLIC_HOST_ERROR)

        UrlUtils.checkBlocked(nextUrl.toString())?.let { throw BlockedUrlException(it) }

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
