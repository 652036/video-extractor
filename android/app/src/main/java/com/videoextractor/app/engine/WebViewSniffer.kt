package com.videoextractor.app.engine

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.core.UrlUtils
import com.videoextractor.app.model.ExtractResult
import com.videoextractor.app.model.ExtractedVideo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayInputStream

object SniffHelper {
    private val REJECT_WORDS = listOf(
        "punish", "captcha", "passport.", "mini_login", "bixi.alicdn",
        "favicon", ".js", ".css", ".png", ".jpg", ".jpeg", ".webp", ".svg", ".woff",
        ".vtt", ".srt", ".mpd", ".json", ".xml", ".m4s", ".m4a", ".mp3", ".aac", ".ogg", ".opus",
        "mime=audio", "cmaf_audio", "dash_audio", "/audio/",
        "bytestart=", "byteend=", "range=", "init.mp4",
        "avatar", "logo", "splash", "/ad_", "_ad_", "/ads/", "doubleclick", "googlesyndication",
    )

    fun looksLikeMediaUrl(url: String?): Boolean {
        if (url == null || !UrlUtils.isHttpsUrl(url)) return false
        val low = url.lowercase()
        if (REJECT_WORDS.any { low.contains(it) }) return false
        return low.contains(".mp4") ||
            low.contains(".m3u8") ||
            low.contains("/aweme/v1/play") ||
            low.contains("video_mp4") ||
            low.contains("douyinvod.com/") ||
            (low.contains("zjcdn.com/") && low.contains("/video/")) ||
            low.contains("/video/tos/") ||
            (low.contains("kwaicdn.com") && low.contains("/upic/")) ||
            (low.contains("kwimgs.com") && low.contains("/upic/")) ||
            (low.contains("xhscdn.com") && (low.contains("stream") || low.contains("sns-video-"))) ||
            (low.contains("cloud.video.taobao.com") && (low.contains(".mp4") || low.contains(".m3u8") || low.contains("/play/"))) ||
            (low.contains("tbvideo") && (low.contains(".mp4") || low.contains(".m3u8"))) ||
            (low.contains("video.goofish") && (low.contains(".mp4") || low.contains(".m3u8"))) ||
            (low.contains("googlevideo.com/videoplayback") && (low.contains("itag=18") || low.contains("itag=22"))) ||
            low.contains("tiktokcdn.com/video/tos") ||
            low.contains("tiktokcdn-us.com/video/tos")
    }

    fun isAuthWallUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val low = url.lowercase()
        return low.contains("passport.goofish") ||
            low.contains("mini_login") ||
            low.contains("bixi.alicdn.com/punish") ||
            low.contains("login.taobao.com") ||
            low.contains("instagram.com/accounts/login") ||
            low.contains("xiaohongshu.com/login") ||
            low.contains("xiaohongshu.com/website-login") ||
            low.contains("passport.bilibili.com") ||
            low.contains("x.com/i/flow/login") ||
            low.contains("twitter.com/i/flow/login") ||
            low.contains("facebook.com/login") ||
            low.contains("tiktok.com/login")
    }

    fun defaultRefererFor(pageUrl: String): String {
        return when {
            UrlUtils.isDouyin(pageUrl) -> "https://www.iesdouyin.com/"
            UrlUtils.isXianyu(pageUrl) -> "https://www.goofish.com/"
            UrlUtils.isKuaishou(pageUrl) -> "https://www.kuaishou.com/"
            UrlUtils.isXiaohongshu(pageUrl) -> "https://www.xiaohongshu.com/"
            UrlUtils.isBilibili(pageUrl) -> "https://www.bilibili.com/"
            UrlUtils.isYouTube(pageUrl) -> "https://www.youtube.com/"
            UrlUtils.isTikTok(pageUrl) -> "https://www.tiktok.com/"
            UrlUtils.isXTwitter(pageUrl) -> "https://x.com/"
            UrlUtils.isInstagram(pageUrl) -> "https://www.instagram.com/"
            UrlUtils.isFacebook(pageUrl) -> "https://www.facebook.com/"
            UrlUtils.isReddit(pageUrl) -> "https://www.reddit.com/"
            UrlUtils.isVimeo(pageUrl) -> "https://vimeo.com/"
            else -> pageUrl
        }
    }

    fun buildSniffTargetUrl(canonicalUrl: String): String {
        UrlUtils.awemeIdOf(canonicalUrl)?.let {
            // Start at www.douyin.com/video/{id} with iPhone UA so Douyin passes JS WAF and
            // redirects to m.douyin.com/share/video/{id} with full play_addr in window._ROUTER_DATA.
            return "https://www.douyin.com/video/$it"
        }
        UrlUtils.xianyuItemIdOf(canonicalUrl)?.let {
            return "https://h5.m.goofish.com/item?id=$it"
        }
        return canonicalUrl
    }

    fun requiresStructuredTarget(url: String): Boolean =
        UrlUtils.isDouyin(url) || UrlUtils.isKuaishou(url) || UrlUtils.isTikTok(url) ||
            UrlUtils.isXiaohongshu(url) || UrlUtils.isInstagram(url) || UrlUtils.isFacebook(url) ||
            UrlUtils.isXTwitter(url) || UrlUtils.isXianyu(url) || UrlUtils.isShareLinkUrl(url)

    fun parseStructuredHtml(html: String, pageUrl: String): ExtractResult? = when {
        UrlUtils.isDouyin(pageUrl) -> DouyinExtractor.parseShareHtml(html, pageUrl)
        UrlUtils.isKuaishou(pageUrl) -> KuaishouExtractor.parseShareHtml(html, pageUrl)
        UrlUtils.isTikTok(pageUrl) -> TikTokExtractor.parseHtml(html, pageUrl)
        UrlUtils.isXiaohongshu(pageUrl) -> XiaohongshuExtractor.parseHtml(html, pageUrl)
        UrlUtils.isInstagram(pageUrl) -> InstagramExtractor.parseHtml(html, pageUrl)
        UrlUtils.isFacebook(pageUrl) -> FacebookExtractor.parseHtml(html, pageUrl)
        UrlUtils.isXTwitter(pageUrl) -> XWebCapture.parseHtml(html, pageUrl)
        else -> null
    }

    fun structuredPageUrl(requested: String, observed: String): String {
        val hasTarget = UrlUtils.awemeIdOf(requested) != null || UrlUtils.kuaishouIdOf(requested) != null ||
            UrlUtils.tiktokVideoIdOf(requested) != null || UrlUtils.xhsNoteIdOf(requested) != null ||
            UrlUtils.instagramShortcodeOf(requested) != null || UrlUtils.facebookVideoIdOf(requested) != null ||
            UrlUtils.tweetIdOf(requested) != null || UrlUtils.xianyuItemIdOf(requested) != null
        return if (hasTarget || UrlUtils.platformOf(requested) != UrlUtils.platformOf(observed)) requested else observed
    }

    fun parseXianyuDetailForTarget(payload: JSONObject, pageUrl: String): ExtractResult? {
        if (!UrlUtils.isXianyu(pageUrl)) return null
        val wanted = UrlUtils.xianyuItemIdOf(pageUrl) ?: return null
        val data = payload.optJSONObject("data") ?: return null
        val item = data.optJSONObject("itemDO") ?: data.optJSONObject("itemDo") ?: data.optJSONObject("item") ?: return null
        if (item.optString("itemId").ifBlank { item.optString("id") } != wanted) return null
        return XianyuExtractor.parseDetailPayload(payload, pageUrl).result
    }

    fun blockedWebResponse(): WebResourceResponse {
        return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
    }

    fun checkWebViewUrlBlocked(url: String?): String? {
        if (url.isNullOrBlank()) return null
        if (UrlUtils.isNonPublicUrl(url)) return UrlUtils.NON_PUBLIC_HOST_ERROR
        return UrlUtils.checkBlocked(url)
    }

    /**
     * Passive JS hook injected into WebView pages to report:
     * - Hydrated `window._ROUTER_DATA` (Douyin share page with watermark-free play_addr & title)
     * - `<video>` / `<source>` elements (with muted play nudge so lazy videos start loading)
     * - `performance.getEntriesByType('resource')` media URLs across all supported platforms
     * - Public MTOP JSON responses (Xianyu detail / video query)
     */
    const val HOOK_JS = """
        (function() {
          if (window.__veHooked) return;
          window.__veHooked = true;
          var sentRouter = false;
          function report(type, val) {
            try { if (window.VEBridge && val) window.VEBridge.onEvent(type, String(val)); } catch (e) {}
          }
          function scanPage() {
            try {
              if (!sentRouter && window._ROUTER_DATA) {
                var s = JSON.stringify(window._ROUTER_DATA);
                if (s && (s.indexOf('play_addr') !== -1 || s.indexOf('aweme_id') !== -1)) {
                  sentRouter = true;
                  report('douyin_router', s);
                }
              }
            } catch (e) {}
            try {
              var vids = document.querySelectorAll('video, source');
              for (var i = 0; i < vids.length; i++) {
                var v = vids[i];
                var src = v.currentSrc || v.src || v.getAttribute('src');
                if (src && src.indexOf('http') === 0) report('video', src);
                if (v.tagName === 'VIDEO') {
                  try {
                    v.muted = true;
                    v.defaultMuted = true;
                    v.volume = 0;
                    var p = v.play();
                    if (p && p.catch) p.catch(function(){});
                  } catch (e) {}
                }
              }
            } catch (e) {}
            try {
              if (window.performance && performance.getEntriesByType) {
                var entries = performance.getEntriesByType('resource') || [];
                for (var j = 0; j < entries.length; j++) {
                  var n = entries[j] && entries[j].name;
                  if (n && (
                    n.indexOf('.mp4') !== -1 ||
                    n.indexOf('.m3u8') !== -1 ||
                    n.indexOf('douyinvod.com') !== -1 ||
                    n.indexOf('zjcdn.com') !== -1 ||
                    n.indexOf('/video/tos/') !== -1 ||
                    n.indexOf('/aweme/v1/play') !== -1 ||
                    n.indexOf('xhscdn.com') !== -1 ||
                    n.indexOf('kwaicdn.com') !== -1
                  )) {
                    report('video', n);
                  }
                }
              }
            } catch (e) {}
          }
          var origFetch = window.fetch;
          if (origFetch) {
            window.fetch = function() {
              var reqUrl = (arguments[0] && arguments[0].url) ? arguments[0].url : String(arguments[0] || '');
              return origFetch.apply(this, arguments).then(function(resp) {
                try {
                  if (reqUrl.indexOf('mtop.taobao.idle') !== -1 || reqUrl.indexOf('mtop.idle.cloud.video') !== -1) {
                    resp.clone().text().then(function(txt) { report('mtop', txt); }).catch(function(){});
                  }
                } catch (e) {}
                return resp;
              });
            };
          }
          var origOpen = XMLHttpRequest.prototype.open;
          var origSend = XMLHttpRequest.prototype.send;
          XMLHttpRequest.prototype.open = function(m, u) {
            this.__veUrl = String(u || '');
            return origOpen.apply(this, arguments);
          };
          XMLHttpRequest.prototype.send = function() {
            this.addEventListener('load', function() {
              try {
                var u = this.__veUrl || '';
                if (u.indexOf('mtop.taobao.idle') !== -1 || u.indexOf('mtop.idle.cloud.video') !== -1) {
                  report('mtop', this.responseText || '');
                }
              } catch (e) {}
            });
            return origSend.apply(this, arguments);
          };
          setInterval(scanPage, 900);
          scanPage();
        })();
    """
}

/** Named public bridge class so R8 full mode keeps both the class and @JavascriptInterface method. */
class SnifferJsBridge(private val onEventCallback: (String, String) -> Unit) {
    @JavascriptInterface
    fun onEvent(type: String, value: String) {
        onEventCallback(type, value)
    }
}

class WebViewSniffer(private val appContext: Context) {

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun sniff(canonicalUrl: String, timeoutMs: Long = 18_000L): ExtractResult? {
        SniffHelper.checkWebViewUrlBlocked(canonicalUrl)?.let { return ExtractResult.Blocked(it) }
        val isX = UrlUtils.isXTwitter(canonicalUrl)
        val targetUrl = if (isX) {
            val id = UrlUtils.tweetIdOf(canonicalUrl) ?: return null
            val media = UrlUtils.tweetMediaIndexOf(canonicalUrl)?.let { "/video/$it" }.orEmpty()
            "https://x.com/i/status/$id$media"
        } else SniffHelper.buildSniffTargetUrl(canonicalUrl)
        if (!UrlUtils.isHttpsUrl(targetUrl)) return null
        SniffHelper.checkWebViewUrlBlocked(targetUrl)?.let { return ExtractResult.Blocked(it) }
        val platform = UrlUtils.platformOf(canonicalUrl)
        val deferred = CompletableDeferred<ExtractResult?>()
        var webView: WebView? = null
        val xHandler = if (isX) Handler(Looper.getMainLooper()) else null

        return try {
            withContext(Dispatchers.Main) {
                CookieManager.getInstance().setAcceptCookie(true)
                val uaString = if (UrlUtils.isDouyin(canonicalUrl)) {
                    HttpClients.IPHONE_UA
                } else {
                    HttpClients.MOBILE_UA
                }
                val density = appContext.resources.displayMetrics.density.coerceAtLeast(1f)
                val widthPx = (390 * density).toInt()
                val heightPx = (844 * density).toInt()

                val wv = WebView(appContext).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.useWideViewPort = true
                    settings.loadWithOverviewMode = true
                    settings.mediaPlaybackRequiresUserGesture = false
                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    settings.userAgentString = uaString
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                    measure(
                        View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY),
                    )
                    layout(0, 0, widthPx, heightPx)
                    onResume()
                }
                webView = wv

                var pageTitle: String? = null
                var douyinShareReloaded = false

                fun completeVideo(
                    rawUrl: String,
                    engineTag: String,
                    titleOverride: String? = null,
                    thumb: String? = null,
                    refererOverride: String? = null,
                ) {
                    if (deferred.isCompleted) return
                    // A network/DOM request alone does not identify the requested post:
                    // login pages, recommendations and ads can load valid MP4s too.
                    if (SniffHelper.requiresStructuredTarget(canonicalUrl) &&
                        engineTag in setOf("webview-dom", "webview-sniff")
                    ) return
                    val clean = if (UrlUtils.isDouyin(canonicalUrl)) DouyinExtractor.dewatermark(rawUrl) else rawUrl
                    if (!UrlUtils.isHttpsUrl(clean) || SniffHelper.checkWebViewUrlBlocked(clean) != null) return
                    val headers = linkedMapOf(
                        "User-Agent" to uaString,
                    )
                    // Omit Referer on Douyin CDN downloads (some ByteDance edges reject iesdouyin Referer on 206).
                    if (!UrlUtils.isDouyin(canonicalUrl)) {
                        headers["Referer"] = refererOverride?.takeIf { it.isNotBlank() }
                            ?: SniffHelper.defaultRefererFor(canonicalUrl)
                    }
                    val cookies = HttpClients.webViewCookiesFor(clean)
                    if (!cookies.isNullOrBlank()) {
                        headers["Cookie"] = cookies
                    }
                    deferred.complete(
                        ExtractionUrlPolicy.enforce(
                            ExtractResult.Success(
                                ExtractedVideo(
                                    title = (titleOverride ?: pageTitle)?.trim()?.ifBlank { null }?.take(120)
                                        ?: "${platform}视频",
                                    directUrl = clean,
                                    pageUrl = canonicalUrl,
                                    platform = platform,
                                    engine = engineTag,
                                    thumbnailUrl = thumb,
                                    headers = headers,
                                )
                            )
                        )
                    )
                }

                val bridge = SnifferJsBridge { type, value ->
                    if (deferred.isCompleted) return@SnifferJsBridge
                    when (type) {
                        "douyin_router" -> {
                            val parsed = DouyinExtractor.parseRouterDataJson(value, canonicalUrl)
                            if (parsed is ExtractResult.Success && UrlUtils.isHttpsUrl(parsed.video.directUrl)) {
                                deferred.complete(ExtractionUrlPolicy.enforce(
                                    ExtractResult.Success(parsed.video.copy(engine = "webview-router"))
                                ))
                            } else if (parsed is ExtractResult.NoVideo) {
                                deferred.complete(parsed)
                            }
                        }
                        "video" -> {
                            if (SniffHelper.looksLikeMediaUrl(value)) {
                                completeVideo(value, "webview-dom")
                            }
                        }
                        "mtop" -> {
                            if (!UrlUtils.isXianyu(canonicalUrl)) return@SnifferJsBridge
                            try {
                                val json = JSONObject(value)
                                // Unrelated video-query responses do not prove an item association.
                                when (val res = SniffHelper.parseXianyuDetailForTarget(json, canonicalUrl)) {
                                    is ExtractResult.Success -> if (UrlUtils.isHttpsUrl(res.video.directUrl)) {
                                        deferred.complete(ExtractionUrlPolicy.enforce(
                                            ExtractResult.Success(res.video.copy(engine = "webview-mtop"))
                                        ))
                                    }
                                    is ExtractResult.NoVideo -> deferred.complete(res)
                                    is ExtractResult.NeedsAuth -> deferred.complete(res)
                                    else -> Unit
                                }
                            } catch (_: Exception) {
                                // ignore non-JSON
                            }
                        }
                    }
                }
                // X capture is read back only from the trusted main frame, not the all-frame bridge.
                val xDocumentStart = isX && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
                if (xDocumentStart) {
                    WebViewCompat.addDocumentStartJavaScript(wv, XWebCapture.OBSERVE_JS, XWebCapture.origins)
                }
                if (!isX) wv.addJavascriptInterface(bridge, "VEBridge")

                var xPollStarted = false
                fun pollX() {
                    if (deferred.isCompleted || !XWebCapture.isTargetPage(canonicalUrl, wv.url)) {
                        xPollStarted = false
                        return
                    }
                    wv.evaluateJavascript("window.__veXDrain ? window.__veXDrain() : ''") { raw ->
                        if (deferred.isCompleted || !XWebCapture.isTargetPage(canonicalUrl, wv.url)) {
                            xPollStarted = false
                            return@evaluateJavascript
                        }
                        if (!raw.isNullOrBlank() && raw.length <= XWebCapture.MAX_RESPONSE * 6 + 2) {
                            val payload = runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull()
                            val result = payload?.takeIf { it.isNotEmpty() }?.let { XWebCapture.parseResponse(it, canonicalUrl) }
                            if (result != null) deferred.complete(ExtractionUrlPolicy.enforce(result))
                        }
                        if (!deferred.isCompleted) xHandler?.postDelayed({ pollX() }, 300)
                    }
                }

                wv.webChromeClient = object : WebChromeClient() {
                    override fun onReceivedTitle(view: WebView?, title: String?) {
                        if (!title.isNullOrBlank()) pageTitle = title
                    }

                    override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                        result?.cancel()
                        return true
                    }

                    override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                        result?.cancel()
                        return true
                    }

                    override fun onJsPrompt(
                        view: WebView?,
                        url: String?,
                        message: String?,
                        defaultValue: String?,
                        result: JsPromptResult?,
                    ): Boolean {
                        result?.cancel()
                        return true
                    }

                    override fun onJsBeforeUnload(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                        result?.cancel()
                        return true
                    }
                }

                wv.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?,
                    ): Boolean {
                        val scheme = request?.url?.scheme?.lowercase().orEmpty()
                        val nextUrl = request?.url?.toString().orEmpty()
                        SniffHelper.checkWebViewUrlBlocked(nextUrl)?.let {
                            if (!deferred.isCompleted) deferred.complete(ExtractResult.Blocked(it))
                            view?.stopLoading()
                            return true
                        }
                        return scheme != "https"
                    }

                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        super.onPageStarted(view, url, favicon)
                        if (!UrlUtils.isHttpsUrl(url)) {
                            view?.stopLoading()
                            if (!deferred.isCompleted) deferred.complete(null)
                            return
                        }
                        SniffHelper.checkWebViewUrlBlocked(url)?.let {
                            if (!deferred.isCompleted) deferred.complete(ExtractResult.Blocked(it))
                            view?.stopLoading()
                            return
                        }
                        if (SniffHelper.isAuthWallUrl(url) && !deferred.isCompleted) {
                            deferred.complete(
                                ExtractResult.NeedsAuth(
                                    platform = platform,
                                    pageUrl = targetUrl,
                                    message = "$platform 需要登录或安全验证，请点击「内置浏览器打开」在手机本地完成后再提取",
                                )
                            )
                            return
                        }
                        if (!isX) view?.evaluateJavascript(SniffHelper.HOOK_JS, null)
                        else if (!xDocumentStart && XWebCapture.isTargetPage(canonicalUrl, url)) {
                            view?.evaluateJavascript(XWebCapture.OBSERVE_JS, null)
                        }
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        if (!UrlUtils.isHttpsUrl(url) || SniffHelper.checkWebViewUrlBlocked(url) != null) return
                        try {
                            CookieManager.getInstance().flush()
                        } catch (_: Throwable) {
                            // ignore
                        }
                        if (isX) {
                            if (!XWebCapture.isTargetPage(canonicalUrl, url)) return
                            if (!xDocumentStart) view?.evaluateJavascript(XWebCapture.OBSERVE_JS, null)
                            if (!xPollStarted) {
                                xPollStarted = true
                                pollX()
                            }
                        } else view?.evaluateJavascript(SniffHelper.HOOK_JS, null)
                        if (SniffHelper.requiresStructuredTarget(canonicalUrl) && !deferred.isCompleted) {
                            val parseUrl = SniffHelper.structuredPageUrl(canonicalUrl, url.orEmpty())
                            view?.evaluateJavascript(
                                "(function(){return document.documentElement ? document.documentElement.outerHTML.slice(0,1000000) : '';})()",
                            ) { raw ->
                                if (deferred.isCompleted || raw.isNullOrBlank() || raw == "null") return@evaluateJavascript
                                if (isX && !XWebCapture.isTargetPage(canonicalUrl, view?.url)) return@evaluateJavascript
                                val html = runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull()
                                    ?: return@evaluateJavascript
                                val parsed = runCatching { SniffHelper.parseStructuredHtml(html, parseUrl) }.getOrNull()
                                if ((parsed is ExtractResult.Success || parsed is ExtractResult.NoVideo) && !deferred.isCompleted) {
                                    deferred.complete(ExtractionUrlPolicy.enforce(parsed))
                                }
                            }
                        }
                        if (UrlUtils.isDouyin(canonicalUrl) && !deferred.isCompleted) {
                            val currentUrl = url.orEmpty()
                            view?.evaluateJavascript(
                                "(function(){try{return window._ROUTER_DATA?JSON.stringify(window._ROUTER_DATA):'';}catch(e){return '';}})()",
                            ) { raw ->
                                if (deferred.isCompleted || raw.isNullOrBlank() || raw == "null" || raw == "\"\"") return@evaluateJavascript
                                try {
                                    val unescaped = JSONTokener(raw).nextValue() as? String ?: return@evaluateJavascript
                                    val parsed = DouyinExtractor.parseRouterDataJson(unescaped, canonicalUrl)
                                    if (parsed is ExtractResult.Success &&
                                        UrlUtils.isHttpsUrl(parsed.video.directUrl) &&
                                        !deferred.isCompleted
                                    ) {
                                        deferred.complete(ExtractionUrlPolicy.enforce(
                                            ExtractResult.Success(parsed.video.copy(engine = "webview-router"))
                                        ))
                                    } else if (parsed is ExtractResult.NoVideo && !deferred.isCompleted) {
                                        deferred.complete(parsed)
                                    } else if (
                                        !douyinShareReloaded &&
                                        currentUrl.contains("/share/") &&
                                        !unescaped.contains("videoInfoRes")
                                    ) {
                                        // First visit to m.douyin.com / iesdouyin.com sets ttwid without videoInfoRes.
                                        douyinShareReloaded = true
                                        runCatching { CookieManager.getInstance().flush() }
                                        view?.reload()
                                    }
                                } catch (_: Exception) {
                                    // ignore
                                }
                            }
                        }
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?,
                    ) {
                        super.onReceivedError(view, request, error)
                        if (request?.isForMainFrame == true && !deferred.isCompleted) {
                            deferred.complete(null)
                        }
                    }

                    override fun onRenderProcessGone(
                        view: WebView?,
                        detail: RenderProcessGoneDetail?,
                    ): Boolean {
                        if (!deferred.isCompleted) deferred.complete(null)
                        return true
                    }

                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?,
                    ): WebResourceResponse? {
                        val reqUrl = request?.url?.toString()
                        val scheme = request?.url?.scheme?.lowercase().orEmpty()
                        if (!reqUrl.isNullOrBlank()) {
                            SniffHelper.checkWebViewUrlBlocked(reqUrl)?.let {
                                if (!deferred.isCompleted) deferred.complete(ExtractResult.Blocked(it))
                                view?.let { blockedView -> blockedView.post { blockedView.stopLoading() } }
                                return SniffHelper.blockedWebResponse()
                            }
                            if (scheme == "http") {
                                return SniffHelper.blockedWebResponse()
                            }
                            if (!deferred.isCompleted && SniffHelper.looksLikeMediaUrl(reqUrl)) {
                                val ref = request.requestHeaders?.get("Referer")
                                completeVideo(reqUrl, "webview-sniff", refererOverride = ref)
                            }
                        }
                        return super.shouldInterceptRequest(view, request)
                    }
                }

                wv.loadUrl(targetUrl)
            }

            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        } finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                runCatching {
                    xHandler?.removeCallbacksAndMessages(null)
                    deferred.cancel()
                    webView?.apply {
                        stopLoading()
                        if (!isX) removeJavascriptInterface("VEBridge")
                        loadUrl("about:blank")
                        destroy()
                    }
                }
            }
        }
    }
}
