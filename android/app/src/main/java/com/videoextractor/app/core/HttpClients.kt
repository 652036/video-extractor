package com.videoextractor.app.core

import android.webkit.CookieManager
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.ProtocolException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

object HttpClients {
    internal const val NO_POLICY_REDIRECT_HEADER = "X-VideoExtractor-No-Policy-Redirect"
    internal const val COOKIE_CACHE_TTL_MS = 30_000L
    private const val MAX_COOKIE_CACHE_ENTRIES = 128

    internal data class CookieCacheKey(
        val scheme: String,
        val host: String,
        val port: Int,
        val directoryPath: String,
    )

    private data class CachedCookieEntry(
        val cookie: String?,
        val expiresAtMs: Long,
    )

    private val cookieCache = ConcurrentHashMap<CookieCacheKey, CachedCookieEntry>()

    @Volatile
    internal var cookieProvider: (String) -> String? = ::readSystemWebViewCookies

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
            .addInterceptor(PolicyRedirectInterceptor())
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Shared preview playback client derived from [default] so it reuses the warm
     * ConnectionPool and Dispatcher from [com.videoextractor.app.engine.MediaVerifier].
     * Attaches WebView cookies in a single pass before [PolicyRedirectInterceptor] runs.
     */
    val playback: OkHttpClient by lazy {
        default.newBuilder().apply {
            interceptors().add(0, PlaybackCookieInterceptor())
        }
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    val download: OkHttpClient by lazy {
        val dispatcher = okhttp3.Dispatcher().apply {
            maxRequests = 32
            maxRequestsPerHost = 16
        }
        OkHttpClient.Builder()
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

    @Volatile
    internal var cookieProviderOverride: ((String) -> String?)? = null
        set(value) {
            field = value
            invalidateCookieCache()
        }

    /** Safely reads cookies stored in local Android WebView CookieManager for a URL with short-lived caching. */
    fun webViewCookiesFor(url: String): String? {
        if (!UrlUtils.isHttpsUrl(url) || UrlUtils.checkBlocked(url) != null) return null
        val key = cookieCacheKeyFor(url) ?: return readCookieValue(url)
        val now = clockMs()
        cookieCache[key]?.let { cached ->
            if (now < cached.expiresAtMs) return cached.cookie
        }
        val fresh = readCookieValue(url)
        if (cookieCache.size >= MAX_COOKIE_CACHE_ENTRIES) {
            cookieCache.entries.removeIf { it.value.expiresAtMs <= now }
            if (cookieCache.size >= MAX_COOKIE_CACHE_ENTRIES) {
                cookieCache.clear()
            }
        }
        cookieCache[key] = CachedCookieEntry(fresh, now + COOKIE_CACHE_TTL_MS)
        return fresh
    }

    /** Clears all cached WebView cookie lookups immediately. */
    fun invalidateCookieCache() {
        cookieCache.clear()
    }

    internal fun cookieCacheKeyFor(url: String): CookieCacheKey? {
        val parsed = url.toHttpUrlOrNull() ?: return null
        val path = parsed.encodedPath
        val lastSlash = path.lastIndexOf('/')
        val rawDir = if (lastSlash >= 0) path.substring(0, lastSlash + 1) else "/"
        val normalizedDir = rawDir.replace(Regex("/+"), "/")
        return CookieCacheKey(
            scheme = parsed.scheme,
            host = parsed.host,
            port = parsed.port,
            directoryPath = normalizedDir,
        )
    }

    internal fun resetCookieLookupForTest() {
        cookieProvider = ::readSystemWebViewCookies
        cookieProviderOverride = null
        clockMs = { System.nanoTime() / 1_000_000L }
        invalidateCookieCache()
    }

    private fun readCookieValue(url: String): String? {
        val provider = cookieProviderOverride ?: cookieProvider
        return try {
            provider(url)?.takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
    }

    private fun readSystemWebViewCookies(url: String): String? {
        return try {
            CookieManager.getInstance().getCookie(url)?.takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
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

internal class BlockedUrlException(message: String) : IOException(message)

/**
 * Attaches WebView cookies in a single pass before [PolicyRedirectInterceptor] runs.
 * Redirect hops are handled inside [PolicyRedirectInterceptor] without re-entering this interceptor.
 */
internal class PlaybackCookieInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val builder = original.newBuilder().removeHeader("Cookie")
        if (original.url.isHttps) {
            HttpClients.webViewCookiesFor(original.url.toString())?.let { builder.header("Cookie", it) }
        }
        return chain.proceed(builder.build())
    }
}

/** Follows redirects explicitly so every target is checked before OkHttp opens its connection. */
internal class PolicyRedirectInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        var request = chain.request()
        val followRedirects = request.header(HttpClients.NO_POLICY_REDIRECT_HEADER) != "1"
        request = request.newBuilder().removeHeader(HttpClients.NO_POLICY_REDIRECT_HEADER).build()

        repeat(MAX_REDIRECTS + 1) { hop ->
            if (!request.url.isHttps) throw ProtocolException("仅支持 HTTPS 请求")
            UrlUtils.checkBlocked(request.url.toString())?.let { throw BlockedUrlException(it) }
            val response = chain.proceed(request)
            if (!followRedirects) return response

            val next = try {
                redirectRequest(response)
            } catch (error: Throwable) {
                response.close()
                throw error
            } ?: return response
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
        if (!nextUrl.isHttps) throw ProtocolException("链接跳转到了不安全的 HTTP 地址")

        UrlUtils.checkBlocked(nextUrl.toString())?.let { throw BlockedUrlException(it) }

        val original = response.request
        val builder = original.newBuilder().url(nextUrl)
        if (response.code !in setOf(307, 308) && original.method != "GET" && original.method != "HEAD") {
            builder.method("GET", null)
            builder.removeHeader("Transfer-Encoding")
            builder.removeHeader("Content-Length")
            builder.removeHeader("Content-Type")
        }
        val sameOrigin = original.url.scheme == nextUrl.scheme &&
            original.url.host == nextUrl.host && original.url.port == nextUrl.port
        if (!sameOrigin) {
            builder.removeHeader("Authorization")
            builder.removeHeader("Proxy-Authorization")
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
