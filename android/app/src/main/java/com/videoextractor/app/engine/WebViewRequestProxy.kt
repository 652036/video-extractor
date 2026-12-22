package com.videoextractor.app.engine

import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.videoextractor.app.core.BlockedUrlException
import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.core.MediaContent
import com.videoextractor.app.core.PublicOnlyDns
import com.videoextractor.app.core.RedirectSetCookieObserver
import com.videoextractor.app.core.UrlUtils
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.ProtocolException
import java.util.concurrent.atomic.AtomicBoolean

internal sealed class NonGetRequestPolicy {
    /** Fail closed for all non-GET and non-HEAD requests (default for headless sniffing). */
    data object BlockAll : NonGetRequestPolicy()

    /**
     * Permit native WebView handling for non-GET/HEAD requests only when the validated HTTPS
     * origin uses standard port 443, its host matches [allowedHostSuffixes], and it passes
     * `PublicOnlyDns`.
     */
    data class AllowNativeForHosts(
        val allowedHostSuffixes: Set<String>,
    ) : NonGetRequestPolicy() {
        fun isAllowedHost(host: String): Boolean {
            if (host.isBlank()) return false
            return allowedHostSuffixes.any { suffix -> UrlUtils.hostMatches(host, suffix) }
        }
    }
}

internal sealed class WebViewInterceptResult {
    /** Safe non-network scheme or policy-allowlisted, DNS-validated non-GET request handled natively by WebView. */
    data object AllowNative : WebViewInterceptResult()

    /** Request rejected by security policy (non-HTTPS scheme, blocked host, disallowed method, or non-public DNS). */
    data class Blocked(
        val reason: String,
        val stopNavigation: Boolean,
    ) : WebViewInterceptResult()

    /** Proxied HTTPS GET/HEAD response executed via PublicOnlyDns-backed OkHttp. */
    data class Proxied(
        val mimeType: String,
        val encoding: String?,
        val statusCode: Int,
        val reasonPhrase: String,
        val responseHeaders: Map<String, String>,
        val body: InputStream,
    ) : WebViewInterceptResult() {
        internal fun inspectHlsMediaPlaylist(
            requestUrl: String? = null,
            maxPeekBytes: Int = HLS_PEEK_BYTES,
        ): Pair<Proxied, Boolean> {
            if (maxPeekBytes <= 0 || statusCode !in 200..299 || statusCode == 204) {
                return this to false
            }
            val looksLikeHls = mimeType.contains("mpegurl", ignoreCase = true) ||
                requestUrl?.lowercase()?.contains(".m3u8") == true
            if (!looksLikeHls) {
                return this to false
            }

            val buffer = ByteArray(maxPeekBytes)
            var totalRead = 0
            try {
                while (totalRead < maxPeekBytes) {
                    val n = body.read(buffer, totalRead, maxPeekBytes - totalRead)
                    if (n == -1) break
                    totalRead += n
                }
            } catch (_: IOException) {
                val wrapped = if (totalRead == 0) {
                    this
                } else {
                    copy(body = PrependedInputStream(buffer.copyOf(totalRead), body))
                }
                return wrapped to false
            }

            if (totalRead == 0) {
                return this to false
            }
            val prefix = if (totalRead == buffer.size) buffer else buffer.copyOf(totalRead)
            val wrapped = copy(body = PrependedInputStream(prefix, body))
            return wrapped to MediaContent.isHlsMediaPlaylist(prefix)
        }

        companion object {
            internal const val HLS_PEEK_BYTES = 4096
        }
    }

    /** Non-security transport failure or oversized body; never falls back to WebView's unguarded stack. */
    data class NetworkError(
        val statusCode: Int,
        val reasonPhrase: String,
    ) : WebViewInterceptResult()

    fun toWebResourceResponse(): WebResourceResponse? = when (this) {
        AllowNative -> null
        is Blocked -> SniffHelper.blockedWebResponse()
        is Proxied -> WebResourceResponse(
            mimeType,
            encoding,
            statusCode,
            reasonPhrase,
            responseHeaders,
            body,
        )
        is NetworkError -> WebResourceResponse(
            "text/plain",
            "utf-8",
            statusCode,
            reasonPhrase,
            emptyMap(),
            ByteArrayInputStream(ByteArray(0)),
        )
    }
}

/**
 * Shared security proxy for Android WebView `shouldInterceptRequest`:
 * - Permits only safe non-network schemes (`about`, `data`, `blob`) natively.
 * - Rejects all other non-`https` schemes.
 * - Routes HTTPS `GET` and `HEAD` requests through a `PublicOnlyDns`-backed OkHttp client
 *   preserving `Proxy.NO_PROXY`, `PolicyRedirectInterceptor`, bounded body size/timeouts,
 *   verified-origin `CookieManager` bridging, and a restrictive `Content-Security-Policy`
 *   on HTML, JavaScript/Web Worker, and SVG/XML responses blocking `ws:`/`wss:` connections.
 * - Fails closed on non-GET/HEAD requests by default, allowing native fallback only when an
 *   explicit [NonGetRequestPolicy.AllowNativeForHosts] allowlist permits the validated HTTPS
 *   platform origin and `PublicOnlyDns` succeeds.
 */
internal object WebViewRequestProxy {
    internal const val MAX_PROXIED_BODY_BYTES = 16L * 1024L * 1024L
    internal const val CSP_HEADER_NAME = "Content-Security-Policy"
    internal const val WEBVIEW_CONNECT_SRC_CSP = "connect-src https:"
    internal val SAFE_NON_NETWORK_SCHEMES = setOf("about", "data", "blob")
    internal val CSP_ENFORCED_MIME_TYPES = setOf(
        "text/html",
        "application/xhtml+xml",
        // Remote Web Workers do not inherit parent HTML CSP; enforce connect-src https: on script responses.
        "application/javascript",
        "text/javascript",
        "application/x-javascript",
        "text/x-javascript",
        "application/ecmascript",
        "text/ecmascript",
        "application/x-ecmascript",
        "text/x-ecmascript",
        // SVG and XML documents can execute embedded scripts in Chromium WebView.
        "image/svg+xml",
        "application/xml",
        "text/xml",
    )

    internal const val DISABLE_WEBSOCKET_JS = """
        (function() {
          try {
            var BlockedWebSocket = function() {
              var err;
              try {
                err = new DOMException('WebSocket blocked by security policy', 'SecurityError');
              } catch (_) {
                err = new Error('WebSocket blocked by security policy');
              }
              throw err;
            };
            BlockedWebSocket.CONNECTING = 0;
            BlockedWebSocket.OPEN = 1;
            BlockedWebSocket.CLOSING = 2;
            BlockedWebSocket.CLOSED = 3;
            Object.defineProperty(window, 'WebSocket', {
              value: BlockedWebSocket,
              writable: false,
              configurable: false
            });
            if ('MozWebSocket' in window) {
              Object.defineProperty(window, 'MozWebSocket', {
                value: BlockedWebSocket,
                writable: false,
                configurable: false
              });
            }
            if ('WebSocketStream' in window) {
              Object.defineProperty(window, 'WebSocketStream', {
                value: BlockedWebSocket,
                writable: false,
                configurable: false
              });
            }
          } catch (e) {}
        })();
    """

    private val STRIPPED_REQUEST_HEADERS = setOf(
        "host",
        "connection",
        "keep-alive",
        "proxy-connection",
        "transfer-encoding",
        "upgrade",
        "accept-encoding",
        // This bridge has no cached body to combine with a 304.
        "if-none-match",
        "if-modified-since",
        "cookie",
        "content-length",
    )

    private val STRIPPED_RESPONSE_HEADERS = setOf(
        "set-cookie",
        "transfer-encoding",
        "connection",
        "keep-alive",
        "proxy-connection",
        "upgrade",
    )

    /**
     * Installs a document-start script neutralizing `window.WebSocket` across all origins
     * as defense in depth alongside the HTML `Content-Security-Policy` header.
     */
    internal fun installWebSocketBlocker(webView: WebView): ScriptHandler? {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            return null
        }
        return runCatching {
            WebViewCompat.addDocumentStartJavaScript(webView, DISABLE_WEBSOCKET_JS, setOf("*"))
        }.getOrNull()
    }

    /**
     * Returns an explicit platform origin allowlist for non-GET/HEAD requests in interactive
     * login/captcha browsing, or [NonGetRequestPolicy.BlockAll] for arbitrary/untrusted URLs.
     */
    internal fun interactiveNonGetPolicyFor(initialUrl: String): NonGetRequestPolicy {
        if (!UrlUtils.isHttpsUrl(initialUrl) || SniffHelper.checkWebViewUrlBlocked(initialUrl) != null) {
            return NonGetRequestPolicy.BlockAll
        }
        val hosts = when {
            UrlUtils.isDouyin(initialUrl) -> setOf("douyin.com", "iesdouyin.com", "bytedance.com", "snssdk.com")
            UrlUtils.isXianyu(initialUrl) -> setOf("goofish.com", "idlefish.com", "taobao.com", "m.tb.cn", "alicdn.com", "alipay.com")
            UrlUtils.isKuaishou(initialUrl) -> setOf("kuaishou.com", "kuaishouapp.com", "chenzhongtech.com", "gifshow.com", "kwai.com")
            UrlUtils.isXiaohongshu(initialUrl) -> setOf("xiaohongshu.com", "xhslink.com")
            UrlUtils.isBilibili(initialUrl) -> setOf("bilibili.com", "b23.tv", "bili2233.cn", "acg.tv")
            UrlUtils.isYouTube(initialUrl) -> setOf("youtube.com", "youtube-nocookie.com", "youtu.be", "accounts.google.com")
            UrlUtils.isTikTok(initialUrl) -> setOf("tiktok.com", "tiktokv.com")
            UrlUtils.isXTwitter(initialUrl) -> setOf("x.com", "twitter.com")
            UrlUtils.isInstagram(initialUrl) -> setOf("instagram.com", "instagr.am")
            UrlUtils.isFacebook(initialUrl) -> setOf("facebook.com", "fb.com", "fb.watch")
            UrlUtils.isReddit(initialUrl) -> setOf("reddit.com", "redd.it")
            UrlUtils.isVimeo(initialUrl) -> setOf("vimeo.com")
            else -> return NonGetRequestPolicy.BlockAll
        }
        return NonGetRequestPolicy.AllowNativeForHosts(hosts)
    }

    fun interceptRequest(
        request: WebResourceRequest?,
        client: OkHttpClient = HttpClients.webViewProxy,
        dns: Dns = client.dns,
        maxBodyBytes: Long = MAX_PROXIED_BODY_BYTES,
        cookieReader: (String) -> String? = HttpClients::webViewCookiesFor,
        cookieWriter: (String, List<String>) -> Unit = HttpClients::writeWebViewSetCookies,
        nonGetPolicy: NonGetRequestPolicy = NonGetRequestPolicy.BlockAll,
    ): WebViewInterceptResult {
        val url = request?.url?.toString()
        val scheme = request?.url?.scheme?.lowercase()
        val method = request?.method
        val headers = request?.requestHeaders.orEmpty()
        val isForMainFrame = request?.isForMainFrame == true
        return intercept(
            url = url,
            schemeOverride = scheme,
            method = method,
            requestHeaders = headers,
            isForMainFrame = isForMainFrame,
            client = client,
            dns = dns,
            maxBodyBytes = maxBodyBytes,
            cookieReader = cookieReader,
            cookieWriter = cookieWriter,
            nonGetPolicy = nonGetPolicy,
        )
    }

    @JvmOverloads
    internal fun intercept(
        url: String?,
        schemeOverride: String? = null,
        method: String? = "GET",
        requestHeaders: Map<String, String> = emptyMap(),
        isForMainFrame: Boolean = false,
        client: OkHttpClient = HttpClients.webViewProxy,
        dns: Dns = client.dns,
        maxBodyBytes: Long = MAX_PROXIED_BODY_BYTES,
        cookieReader: (String) -> String? = HttpClients::webViewCookiesFor,
        cookieWriter: (String, List<String>) -> Unit = HttpClients::writeWebViewSetCookies,
        nonGetPolicy: NonGetRequestPolicy = NonGetRequestPolicy.BlockAll,
    ): WebViewInterceptResult {
        if (url.isNullOrBlank()) {
            return WebViewInterceptResult.Blocked("仅支持 HTTPS 请求", stopNavigation = isForMainFrame)
        }
        val scheme = (schemeOverride ?: extractScheme(url)).lowercase()
        if (scheme in SAFE_NON_NETWORK_SCHEMES) {
            return WebViewInterceptResult.AllowNative
        }
        if (scheme != "https") {
            return WebViewInterceptResult.Blocked("仅支持 HTTPS 请求", stopNavigation = isForMainFrame)
        }
        if (!UrlUtils.isHttpsUrl(url)) {
            return WebViewInterceptResult.Blocked("仅支持无用户凭据的 HTTPS 请求", stopNavigation = true)
        }
        SniffHelper.checkWebViewUrlBlocked(url)?.let { blocked ->
            return WebViewInterceptResult.Blocked(blocked, stopNavigation = true)
        }

        val host = UrlUtils.hostnameOf(url)
        if (host.isBlank()) {
            return WebViewInterceptResult.Blocked(UrlUtils.NON_PUBLIC_HOST_ERROR, stopNavigation = true)
        }

        val publicDns = if (dns is PublicOnlyDns) dns else PublicOnlyDns(dns)
        val normalizedMethod = method?.trim()?.uppercase()?.ifBlank { "GET" } ?: "GET"
        val isProxyableMethod = normalizedMethod == "GET" || normalizedMethod == "HEAD"

        try {
            publicDns.lookup(host)
        } catch (blocked: BlockedUrlException) {
            return WebViewInterceptResult.Blocked(
                blocked.message ?: UrlUtils.NON_PUBLIC_HOST_ERROR,
                stopNavigation = true,
            )
        } catch (_: Throwable) {
            // Non-GET/HEAD cannot be proxied through OkHttp, so fail closed on any DNS error.
            return if (isProxyableMethod) {
                WebViewInterceptResult.NetworkError(502, "Bad Gateway")
            } else {
                WebViewInterceptResult.Blocked(UrlUtils.NON_PUBLIC_HOST_ERROR, stopNavigation = true)
            }
        }

        if (!isProxyableMethod) {
            val port = url.toHttpUrlOrNull()?.port ?: -1
            val allowNative = nonGetPolicy is NonGetRequestPolicy.AllowNativeForHosts &&
                port == 443 &&
                nonGetPolicy.isAllowedHost(host)
            return if (allowNative) {
                HttpClients.invalidateCookieCache()
                WebViewInterceptResult.AllowNative
            } else {
                WebViewInterceptResult.Blocked("不支持非 GET/HEAD 请求", stopNavigation = isForMainFrame)
            }
        }
        if (isForMainFrame) {
            HttpClients.invalidateCookieCache()
        }

        val requestBuilder = try {
            Request.Builder()
                .url(url)
                .method(normalizedMethod, null)
        } catch (_: IllegalArgumentException) {
            return WebViewInterceptResult.Blocked("无效的 HTTPS 请求地址", stopNavigation = true)
        }

        for ((name, value) in requestHeaders) {
            val cleanName = name.trim()
            if (cleanName.isEmpty() || cleanName.lowercase() in STRIPPED_REQUEST_HEADERS) continue
            runCatching { requestBuilder.addHeader(cleanName, value) }
        }

        // Only read CookieManager after PublicOnlyDns has verified the target origin.
        cookieReader(url)?.takeIf { it.isNotBlank() }?.let { cookies ->
            runCatching { requestBuilder.header("Cookie", cookies) }
        }

        requestBuilder.tag(
            RedirectSetCookieObserver::class.java,
            RedirectSetCookieObserver { hopUrl, hopSetCookies ->
                persistSetCookiesIfPublic(hopUrl, hopSetCookies, cookieWriter)
            },
        )

        val response = try {
            client.newCall(requestBuilder.build()).execute()
        } catch (blocked: BlockedUrlException) {
            return WebViewInterceptResult.Blocked(
                blocked.message ?: UrlUtils.NON_PUBLIC_HOST_ERROR,
                stopNavigation = true,
            )
        } catch (proto: ProtocolException) {
            return WebViewInterceptResult.Blocked(
                proto.message ?: "请求被安全策略拦截",
                stopNavigation = true,
            )
        } catch (_: IOException) {
            return WebViewInterceptResult.NetworkError(502, "Bad Gateway")
        }

        val finalUrl = response.request.url.toString()
        val setCookies = response.headers("Set-Cookie")
        if (setCookies.isNotEmpty()) {
            persistSetCookiesIfPublic(finalUrl, setCookies, cookieWriter)
        }

        // WebResourceResponse rejects the entire 3xx range (including 304).
        // Redirects should already have been resolved by the policy client.
        val statusCode = response.code
        if (statusCode !in 100..299 && statusCode !in 400..599) {
            response.close()
            return WebViewInterceptResult.NetworkError(502, "Bad Gateway")
        }
        val contentLength = response.body?.contentLength() ?: -1L
        if (normalizedMethod != "HEAD" && contentLength > maxBodyBytes) {
            response.close()
            return WebViewInterceptResult.NetworkError(413, "Payload Too Large")
        }

        val reasonPhrase = response.message.trim()
            .takeIf { phrase -> phrase.isNotEmpty() && phrase.all { it.code in 32..126 } }
            ?: defaultReasonPhrase(statusCode)
        val (mimeType, encoding) = parseContentType(response.header("Content-Type"))
        val responseHeaders = linkedMapOf<String, String>()
        for (i in 0 until response.headers.size) {
            val headerName = response.headers.name(i)
            if (headerName.lowercase() in STRIPPED_RESPONSE_HEADERS) continue
            val headerValue = response.headers.value(i)
            val existing = responseHeaders[headerName]
            responseHeaders[headerName] = if (existing == null) headerValue else "$existing, $headerValue"
        }
        if (mimeType.lowercase() in CSP_ENFORCED_MIME_TYPES) {
            enforceConnectSrcCsp(responseHeaders)
        }

        val bodyStream: InputStream = if (
            normalizedMethod == "HEAD" ||
            statusCode == 204 ||
            response.body == null
        ) {
            response.close()
            ByteArrayInputStream(ByteArray(0))
        } else {
            BoundedCloseableInputStream(response.body!!.byteStream(), response, maxBodyBytes)
        }

        return WebViewInterceptResult.Proxied(
            mimeType = mimeType,
            encoding = encoding,
            statusCode = statusCode,
            reasonPhrase = reasonPhrase,
            responseHeaders = responseHeaders,
            body = bodyStream,
        )
    }

    private fun enforceConnectSrcCsp(responseHeaders: MutableMap<String, String>) {
        val existingCspKeys = responseHeaders.keys.filter {
            it.equals(CSP_HEADER_NAME, ignoreCase = true)
        }
        val existingValues = existingCspKeys.mapNotNull { key ->
            responseHeaders.remove(key)?.trim()?.takeIf { it.isNotEmpty() }
        }
        responseHeaders[CSP_HEADER_NAME] = if (existingValues.isEmpty()) {
            WEBVIEW_CONNECT_SRC_CSP
        } else {
            existingValues.joinToString(", ") + ", " + WEBVIEW_CONNECT_SRC_CSP
        }
    }

    private fun persistSetCookiesIfPublic(
        url: String,
        setCookies: List<String>,
        cookieWriter: (String, List<String>) -> Unit,
    ) {
        if (setCookies.isEmpty()) return
        if (!UrlUtils.isHttpsUrl(url) || SniffHelper.checkWebViewUrlBlocked(url) != null) return
        cookieWriter(url, setCookies)
    }

    private fun extractScheme(url: String): String {
        val colon = url.indexOf(':')
        if (colon <= 0) return ""
        return url.substring(0, colon)
    }

    private fun parseContentType(rawContentType: String?): Pair<String, String?> {
        if (rawContentType.isNullOrBlank()) return "application/octet-stream" to null
        val parsed = rawContentType.toMediaTypeOrNull()
        val mime = if (parsed != null) {
            "${parsed.type}/${parsed.subtype}"
        } else {
            rawContentType.substringBefore(';').trim().lowercase().ifEmpty { "application/octet-stream" }
        }
        val charset = parsed?.charset()?.name()
            ?: if (mime.startsWith("text/")) "utf-8" else null
        return mime to charset
    }

    private fun defaultReasonPhrase(code: Int): String = when (code) {
        200 -> "OK"
        204 -> "No Content"
        206 -> "Partial Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        413 -> "Payload Too Large"
        500 -> "Internal Server Error"
        502 -> "Bad Gateway"
        503 -> "Service Unavailable"
        504 -> "Gateway Timeout"
        else -> "HTTP $code"
    }
}

private class BoundedCloseableInputStream(
    private val delegate: InputStream,
    private val response: Response,
    private val maxBytes: Long,
) : InputStream() {
    private val closed = AtomicBoolean(false)
    private var bytesRead: Long = 0L

    override fun read(): Int {
        if (closed.get()) return -1
        val b = delegate.read()
        if (b == -1) {
            close()
            return -1
        }
        bytesRead++
        if (bytesRead > maxBytes) {
            close()
            throw IOException("Proxied WebView response exceeded $maxBytes bytes")
        }
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (closed.get()) return -1
        if (len == 0) return 0
        val remaining = maxBytes - bytesRead
        val toRead = if (remaining >= Int.MAX_VALUE - 1) {
            len
        } else {
            minOf(len.toLong(), remaining + 1L).toInt()
        }
        val n = delegate.read(b, off, toRead)
        if (n == -1) {
            close()
            return -1
        }
        bytesRead += n
        if (bytesRead > maxBytes) {
            close()
            throw IOException("Proxied WebView response exceeded $maxBytes bytes")
        }
        return n
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { delegate.close() }
            runCatching { response.close() }
        }
    }
}

private class PrependedInputStream(
    private val prefix: ByteArray,
    private val delegate: InputStream,
) : InputStream() {
    private val closed = AtomicBoolean(false)
    private var position = 0

    override fun read(): Int {
        if (closed.get()) return -1
        if (position < prefix.size) {
            return prefix[position++].toInt() and 0xFF
        }
        return delegate.read()
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (off < 0 || len < 0 || len > b.size - off) {
            throw IndexOutOfBoundsException()
        }
        if (len == 0) return 0
        if (closed.get()) return -1
        val remainingPrefix = prefix.size - position
        if (remainingPrefix > 0) {
            val count = minOf(len, remainingPrefix)
            System.arraycopy(prefix, position, b, off, count)
            position += count
            return count
        }
        return delegate.read(b, off, len)
    }

    override fun available(): Int {
        if (closed.get()) return 0
        val remainingPrefix = prefix.size - position
        return if (remainingPrefix > 0) remainingPrefix else delegate.available()
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            delegate.close()
        }
    }
}
