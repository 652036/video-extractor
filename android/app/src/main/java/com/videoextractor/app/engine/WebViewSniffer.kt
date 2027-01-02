package com.videoextractor.app.engine

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.CookieManager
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
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.videoextractor.app.core.BlockedUrlException
import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.core.PublicOnlyDns
import com.videoextractor.app.core.UrlUtils
import com.videoextractor.app.model.ExtractResult
import com.videoextractor.app.model.ExtractedVideo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dns
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

object SniffHelper {
    private val REJECT_WORDS = listOf(
        "punish", "captcha", "passport.", "mini_login", "bixi.alicdn",
        "favicon", ".js", ".css", ".png", ".jpg", ".jpeg", ".webp", ".svg", ".woff",
        ".vtt", ".srt", ".json", ".xml", ".m4s", ".m4a", ".mp3", ".aac", ".ogg", ".opus",
        "mime=audio", "cmaf_audio", "dash_audio", "/audio/",
        "bytestart=", "byteend=", "range=", "init.mp4",
        "avatar", "logo", "splash", "/ad_", "_ad_", "/ads/", "doubleclick", "googlesyndication",
    )

    private val REDDIT_SILENT_TRACK_MP4_RE = Regex("/(?:dash|cmaf)_[^/]*\\.mp4$")
    private val REDDIT_VARIANT_HLS_RE = Regex("/(?:hls|cmaf|dash)_[^/]*\\.m3u8$")

    fun isRedditVariantHlsUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        if (!UrlUtils.hostMatches(UrlUtils.hostnameOf(url), "v.redd.it")) return false
        val path = url.lowercase().substringBefore('?').substringBefore('#')
        return REDDIT_VARIANT_HLS_RE.containsMatchIn(path)
    }

    fun looksLikeMediaUrl(url: String?): Boolean {
        if (url == null || !UrlUtils.isHttpsUrl(url)) return false
        val low = url.lowercase()
        if (REJECT_WORDS.any { low.contains(it) }) return false
        val path = low.substringBefore('?').substringBefore('#')
        if (UrlUtils.hostMatches(UrlUtils.hostnameOf(url), "v.redd.it") &&
            (REDDIT_SILENT_TRACK_MP4_RE.containsMatchIn(path) || REDDIT_VARIANT_HLS_RE.containsMatchIn(path))
        ) return false
        return low.contains(".mp4") ||
            low.contains(".m3u8") ||
            low.contains(".mpd") ||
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

    private fun isStructuredCapture(video: ExtractedVideo): Boolean =
        video.engine.endsWith("router") || video.engine.endsWith("mtop")

    private fun isRedditCapture(video: ExtractedVideo): Boolean =
        UrlUtils.isReddit(video.pageUrl) ||
            UrlUtils.hostMatches(UrlUtils.hostnameOf(video.directUrl), "v.redd.it") ||
            video.platform.equals("Reddit", ignoreCase = true)

    fun shouldReplaceCapturedVideo(
        current: ExtractedVideo?,
        candidate: ExtractedVideo,
        candidateIsStructured: Boolean = isStructuredCapture(candidate),
        candidateIsHlsMediaPlaylist: Boolean = false,
    ): Boolean {
        if (current == null) return true
        val currentIsStructured = isStructuredCapture(current)
        if (currentIsStructured && !candidateIsStructured) return false
        if (candidateIsStructured) return true
        if (current.directUrl == candidate.directUrl && current.engine == candidate.engine) return false
        if (current.isHls && candidate.isHls && candidateIsHlsMediaPlaylist) return false
        val currentIsManifest = current.isHls || current.isDash
        val candidateIsManifest = candidate.isHls || candidate.isDash
        if (isRedditCapture(current) && currentIsManifest &&
            (!candidateIsManifest || isRedditVariantHlsUrl(candidate.directUrl))
        ) {
            return false
        }
        return true
    }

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

    fun parseDouyinRouter(json: String, requested: String, observed: String?): ExtractResult? {
        if (observed == null || !UrlUtils.isDouyin(requested) || !UrlUtils.isDouyin(observed) ||
            !isTrustedBridgeOrigin(requested, observed)
        ) return null
        if (UrlUtils.awemeIdOf(requested) == null && !UrlUtils.isShareLinkUrl(requested)) return null
        return DouyinExtractor.parseRouterDataJson(json, structuredPageUrl(requested, observed))
    }

    const val BRIDGE_CHANNEL_NAME = "__veChannel"
    const val MAX_BRIDGE_PAYLOAD = 2_000_000
    private val ALLOWED_BRIDGE_EVENTS = setOf("douyin_router", "video", "mtop")

    private fun originRulesForDomains(vararg domains: String): Set<String> = buildSet {
        for (domain in domains) {
            val clean = domain.lowercase().trimEnd('.')
            if (clean.isNotEmpty()) {
                add("https://$clean")
                add("https://*.$clean")
            }
        }
    }

    internal fun exactHttpsOrigin(url: String?): String? {
        if (url == null) return null
        if (!UrlUtils.isHttpsUrl(url) || UrlUtils.checkBlocked(url) != null) return null
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.userInfo != null) return null
        val host = uri.host?.lowercase()?.trimEnd('.')?.takeIf { it.isNotEmpty() } ?: return null
        val port = uri.port
        return if (port == -1 || port == 443) "https://$host" else "https://$host:$port"
    }

    fun allowedBridgeOrigins(url: String): Set<String> {
        val targetOrigin = exactHttpsOrigin(url) ?: return emptySet()
        return when {
            UrlUtils.isDouyin(url) -> originRulesForDomains("douyin.com", "iesdouyin.com")
            UrlUtils.isXianyu(url) -> originRulesForDomains("goofish.com", "idlefish.com") +
                setOf("https://2.taobao.com", "https://m.tb.cn")
            UrlUtils.isKuaishou(url) -> originRulesForDomains(
                "kuaishou.com", "kuaishouapp.com", "chenzhongtech.com", "gifshow.com", "kwai.com",
            )
            UrlUtils.isXiaohongshu(url) -> originRulesForDomains("xiaohongshu.com", "xhslink.com")
            UrlUtils.isBilibili(url) -> originRulesForDomains("bilibili.com") +
                setOf("https://b23.tv", "https://bili2233.cn", "https://acg.tv")
            UrlUtils.isYouTube(url) -> originRulesForDomains("youtube.com", "youtube-nocookie.com") +
                setOf("https://youtu.be")
            UrlUtils.isTikTok(url) -> originRulesForDomains("tiktok.com", "tiktokv.com")
            UrlUtils.isXTwitter(url) -> XWebCapture.origins
            UrlUtils.isInstagram(url) -> originRulesForDomains("instagram.com") + setOf("https://instagr.am")
            UrlUtils.isFacebook(url) -> originRulesForDomains("facebook.com", "fb.com") + setOf("https://fb.watch")
            UrlUtils.isReddit(url) -> originRulesForDomains("reddit.com") + setOf("https://redd.it")
            UrlUtils.isVimeo(url) -> originRulesForDomains("vimeo.com")
            else -> setOf(targetOrigin)
        }
    }

    fun isTrustedBridgeOrigin(expectedUrl: String, observedUrlOrOrigin: String?): Boolean {
        if (observedUrlOrOrigin.isNullOrBlank()) return false
        if (UrlUtils.checkBlocked(observedUrlOrOrigin) != null) return false
        if (isAuthWallUrl(observedUrlOrOrigin)) return false
        val uri = runCatching { URI(observedUrlOrOrigin) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.userInfo != null) return false
        val host = uri.host?.lowercase()?.trimEnd('.')?.takeIf { it.isNotEmpty() } ?: return false
        val port = if (uri.port == -1) 443 else uri.port
        val rules = allowedBridgeOrigins(expectedUrl)
        if (rules.isEmpty()) return false
        return rules.any { rule ->
            if (!rule.startsWith("https://")) return@any false
            val authority = rule.removePrefix("https://")
            val colonIdx = authority.lastIndexOf(':')
            val ruleHostPattern = if (colonIdx > 0) authority.substring(0, colonIdx) else authority
            val rulePort = if (colonIdx > 0) authority.substring(colonIdx + 1).toIntOrNull() ?: return@any false else 443
            if (port != rulePort) return@any false
            if (ruleHostPattern.startsWith("*.")) {
                val suffix = ruleHostPattern.removePrefix("*.")
                host.endsWith(".$suffix") && host.length > suffix.length + 1
            } else {
                host == ruleHostPattern
            }
        }
    }

    private fun parseBridgeMessageObject(obj: JSONObject?): Pair<String, String>? {
        if (obj == null) return null
        val type = (obj.opt("type") as? String)?.trim() ?: return null
        val value = obj.opt("value") as? String ?: return null
        if (type !in ALLOWED_BRIDGE_EVENTS || value.isEmpty() || value.length > MAX_BRIDGE_PAYLOAD) return null
        return type to value
    }

    fun parseBridgeMessage(raw: String?): Pair<String, String>? {
        if (raw.isNullOrBlank() || raw.length > MAX_BRIDGE_PAYLOAD) return null
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        return parseBridgeMessageObject(obj)
    }

    fun parseDrainedBridgeMessages(rawEvaluateResult: String?): List<Pair<String, String>> {
        if (rawEvaluateResult.isNullOrBlank() || rawEvaluateResult == "null" || rawEvaluateResult == "\"\"") {
            return emptyList()
        }
        if (rawEvaluateResult.length > MAX_BRIDGE_PAYLOAD * 2) return emptyList()
        val unescaped = runCatching { JSONTokener(rawEvaluateResult).nextValue() as? String }.getOrNull()
            ?: return emptyList()
        if (unescaped.isBlank()) return emptyList()
        val arr = runCatching { JSONArray(unescaped) }.getOrNull() ?: return emptyList()
        val out = ArrayList<Pair<String, String>>(minOf(arr.length(), 20))
        for (i in 0 until minOf(arr.length(), 20)) {
            parseBridgeMessageObject(arr.optJSONObject(i))?.let(out::add)
        }
        return out
    }

    fun parseXianyuDetailForTarget(payload: JSONObject, pageUrl: String): ExtractResult? {
        if (!UrlUtils.isXianyu(pageUrl)) return null
        val wanted = UrlUtils.xianyuItemIdOf(pageUrl) ?: return null
        val data = payload.optJSONObject("data") ?: return null
        val item = data.optJSONObject("itemDO") ?: data.optJSONObject("itemDo") ?: data.optJSONObject("item") ?: return null
        val actual = listOf("itemId", "id").firstNotNullOfOrNull { key ->
            if (item.isNull(key)) null else item.optString(key).trim().ifBlank { null }
        }
        if (actual != wanted) return null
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
     * Runs syntactic blocklist checks followed by [PublicOnlyDns] resolution.
     * Must only be called off the Android main thread (e.g. `Dispatchers.IO`).
     */
    internal fun checkWebViewUrlBlockedWithDns(
        url: String?,
        dns: Dns = PublicOnlyDns(),
    ): String? {
        if (url.isNullOrBlank()) return null
        checkWebViewUrlBlocked(url)?.let { return it }
        if (!UrlUtils.isHttpsUrl(url)) return null
        val host = UrlUtils.hostnameOf(url)
        if (host.isBlank()) return UrlUtils.NON_PUBLIC_HOST_ERROR
        val publicDns = if (dns is PublicOnlyDns) dns else PublicOnlyDns(dns)
        return try {
            publicDns.lookup(host)
            null
        } catch (blocked: BlockedUrlException) {
            blocked.message ?: UrlUtils.NON_PUBLIC_HOST_ERROR
        } catch (_: Throwable) {
            null
        }
    }

    const val MAX_REPORTED_VIDEO_URLS = 512

    /**
     * Builds the passive main-frame-only JS hook script for [targetUrl]:
     * - Enables DOM `<video>`/`<source>` and `performance` resource scanning only when
     *   [requiresStructuredTarget] is `false`.
     * - Polls hydrated `window._ROUTER_DATA` only on Douyin URLs and stops once delivered.
     * - Keeps public MTOP JSON response hooks (`fetch`/`XMLHttpRequest`) active for Xianyu.
     */
    fun buildHookJs(targetUrl: String): String = buildHookJs(
        scanDomMedia = !requiresStructuredTarget(targetUrl),
        pollRouterData = UrlUtils.isDouyin(targetUrl),
    )

    fun buildHookJs(
        scanDomMedia: Boolean = true,
        pollRouterData: Boolean = true,
    ): String = """
        (function() {
          if (window !== window.top) return;
          if (window.__veHooked) return;
          window.__veHooked = true;
          var scanDomMedia = $scanDomMedia;
          var pollRouterData = $pollRouterData;
          var sentRouter = false;
          var timerId = null;
          var lastResourceIndex = 0;
          var maxReportedUrls = $MAX_REPORTED_VIDEO_URLS;
          var reportedUrls = typeof Set === 'function' ? new Set() : null;
          var reportedUrlList = reportedUrls ? null : [];
          var reportedUrlMap = reportedUrls ? null : Object.create(null);
          var nudgedVideos = typeof WeakSet === 'function' ? new WeakSet() : null;
          var queue = [];
          function clearTimer() {
            if (timerId !== null) {
              clearInterval(timerId);
              timerId = null;
            }
          }
          function hasNudged(v) {
            return nudgedVideos ? nudgedVideos.has(v) : !!v.__veNudged;
          }
          function markNudged(v) {
            if (nudgedVideos) nudgedVideos.add(v);
            else v.__veNudged = true;
          }
          function rememberVideoUrl(url) {
            if (reportedUrls) {
              if (reportedUrls.has(url)) return false;
              if (reportedUrls.size >= maxReportedUrls) {
                var oldest = reportedUrls.values().next().value;
                if (oldest !== undefined) reportedUrls.delete(oldest);
              }
              reportedUrls.add(url);
              return true;
            }
            if (reportedUrlMap[url]) return false;
            if (reportedUrlList.length >= maxReportedUrls) {
              var oldestKey = reportedUrlList.shift();
              if (oldestKey !== undefined) delete reportedUrlMap[oldestKey];
            }
            reportedUrlMap[url] = true;
            reportedUrlList.push(url);
            return true;
          }
          window.__veDrainEvents = function() {
            if (!queue.length) return '';
            var batch = queue.splice(0, 20);
            return JSON.stringify(batch);
          };
          function report(type, val) {
            try {
              if (!val) return;
              var t = String(type);
              var v = String(val);
              if (t === 'video' && !rememberVideoUrl(v)) return;
              var msg = { type: t, value: v };
              if (window.__veChannel && typeof window.__veChannel.postMessage === 'function') {
                window.__veChannel.postMessage(JSON.stringify(msg));
              } else if (queue.length < 32) {
                queue.push(msg);
              }
            } catch (e) {}
          }
          function scanPage() {
            if (pollRouterData && !sentRouter) {
              try {
                if (window._ROUTER_DATA) {
                  var s = JSON.stringify(window._ROUTER_DATA);
                  if (s && (s.indexOf('play_addr') !== -1 || s.indexOf('aweme_id') !== -1)) {
                    sentRouter = true;
                    report('douyin_router', s);
                    if (!scanDomMedia) clearTimer();
                  }
                }
              } catch (e) {}
            }
            if (!scanDomMedia) return;
            try {
              var vids = document.querySelectorAll('video, source');
              for (var i = 0; i < vids.length; i++) {
                var v = vids[i];
                var src = v.currentSrc || v.src || v.getAttribute('src');
                if (src && src.indexOf('http') === 0) report('video', src);
                if (v.tagName === 'VIDEO' && !hasNudged(v)) {
                  markNudged(v);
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
                if (entries.length < lastResourceIndex) lastResourceIndex = 0;
                for (var j = lastResourceIndex; j < entries.length; j++) {
                  var entry = entries[j];
                  var n = entry && entry.name;
                  if (n && (
                    n.indexOf('.mp4') !== -1 ||
                    n.indexOf('.m3u8') !== -1 ||
                    n.indexOf('.mpd') !== -1 ||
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
                lastResourceIndex = entries.length;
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
          if (scanDomMedia || pollRouterData) {
            scanPage();
            if (scanDomMedia || (pollRouterData && !sentRouter)) {
              timerId = setInterval(scanPage, 900);
            }
          }
        })();
    """

    /**
     * Default passive main-frame-only JS hook with both DOM media scanning and router polling enabled.
     */
    val HOOK_JS: String = buildHookJs(scanDomMedia = true, pollRouterData = true)
}

/**
 * Origin-scoped, main-frame-only bridge for WebView-to-native capture events.
 * Uses WebViewCompat.addWebMessageListener when supported, and falls back to
 * main-frame origin-checked evaluateJavascript polling otherwise.
 */
internal class ScopedWebViewBridge(
    private val targetUrl: String,
    private val coordinator: WebViewSessionCoordinator,
    private val onEvent: suspend (type: String, value: String, observedUrl: String, generation: Long) -> Unit,
) {
    private val allowedOrigins = SniffHelper.allowedBridgeOrigins(targetUrl)
    internal val hookJs: String = SniffHelper.buildHookJs(targetUrl)
    @Volatile
    private var active = true
    private var messageListenerAttached = false
    private var documentStartScript: ScriptHandler? = null
    private var pollHandler: Handler? = null
    private var polling = false

    fun attach(webView: WebView) {
        if (allowedOrigins.isEmpty()) return
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            runCatching {
                documentStartScript = WebViewCompat.addDocumentStartJavaScript(webView, hookJs, allowedOrigins)
            }
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            runCatching {
                WebViewCompat.addWebMessageListener(
                    webView,
                    SniffHelper.BRIDGE_CHANNEL_NAME,
                    allowedOrigins,
                ) { view, message, sourceOrigin, isMainFrame, _ ->
                    if (!active || !isMainFrame) return@addWebMessageListener
                    val observedUrl = view.url ?: return@addWebMessageListener
                    if (!SniffHelper.isTrustedBridgeOrigin(targetUrl, observedUrl) ||
                        SniffHelper.exactHttpsOrigin(observedUrl) != SniffHelper.exactHttpsOrigin(sourceOrigin.toString())
                    ) {
                        return@addWebMessageListener
                    }
                    val rawData = message.data ?: return@addWebMessageListener
                    val generation = coordinator.currentGeneration()
                    coordinator.launchLatest(
                        lane = WebViewSessionCoordinator.bridgeLaneForRawMessage(rawData),
                        expectedGeneration = generation,
                    ) {
                        val parsed = SniffHelper.parseBridgeMessage(rawData) ?: return@launchLatest
                        if (!active || !coordinator.isGenerationActive(generation)) return@launchLatest
                        onEvent(parsed.first, parsed.second, observedUrl, generation)
                    }
                }
                messageListenerAttached = true
            }
        }
        if (!messageListenerAttached) {
            pollHandler = Handler(Looper.getMainLooper())
        }
    }

    fun onNavigationStarted() {
        polling = false
        pollHandler?.removeCallbacksAndMessages(null)
    }

    fun injectIfTrusted(view: WebView?, url: String?) {
        if (!active || view == null || !SniffHelper.isTrustedBridgeOrigin(targetUrl, url)) return
        val origin = SniffHelper.exactHttpsOrigin(url) ?: return
        if (documentStartScript == null) {
            val originLiteral = JSONObject.quote(origin)
            view.evaluateJavascript(
                "if (window.location.origin === $originLiteral) { $hookJs }",
                null,
            )
        }
        if (!messageListenerAttached && !polling) {
            polling = true
            poll(view, coordinator.currentGeneration())
        }
    }

    private fun poll(view: WebView, generation: Long) {
        if (!active || !coordinator.isGenerationActive(generation)) {
            polling = false
            return
        }
        val url = view.url
        val origin = SniffHelper.exactHttpsOrigin(url)
        if (url == null || origin == null || !SniffHelper.isTrustedBridgeOrigin(targetUrl, url)) {
            polling = false
            return
        }
        val originLiteral = JSONObject.quote(origin)
        view.evaluateJavascript(
            "window.location.origin === $originLiteral && window.__veDrainEvents ? window.__veDrainEvents() : ''",
        ) { raw ->
            if (!active || !coordinator.isGenerationActive(generation) || view.url != url) {
                polling = false
                return@evaluateJavascript
            }
            if (raw.isNullOrBlank() || raw == "null" || raw == "\"\"") {
                if (active && coordinator.isGenerationActive(generation)) {
                    pollHandler?.postDelayed({ poll(view, generation) }, 300)
                }
                return@evaluateJavascript
            }
            coordinator.launchLatest(
                lane = WebViewSessionCoordinator.LANE_BRIDGE_DRAIN,
                expectedGeneration = generation,
            ) {
                for ((type, value) in SniffHelper.parseDrainedBridgeMessages(raw)) {
                    ensureActive()
                    if (!active || !coordinator.isGenerationActive(generation)) break
                    onEvent(type, value, url, generation)
                }
                coordinator.runOnMainIfActive(generation) {
                    if (active) {
                        pollHandler?.postDelayed({ poll(view, generation) }, 300)
                    }
                }
            }
        }
    }

    fun detach(webView: WebView?) {
        active = false
        runCatching { documentStartScript?.remove() }
        documentStartScript = null
        polling = false
        pollHandler?.removeCallbacksAndMessages(null)
        pollHandler = null
        if (messageListenerAttached && webView != null) {
            runCatching {
                WebViewCompat.removeWebMessageListener(webView, SniffHelper.BRIDGE_CHANNEL_NAME)
            }
            messageListenerAttached = false
        }
    }
}

class WebViewSniffer internal constructor(
    private val appContext: Context,
    private val webViewDns: Dns? = null,
    private val proxyClient: OkHttpClient? = null,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) {
    constructor(appContext: Context) : this(
        appContext = appContext,
        webViewDns = null,
        proxyClient = null,
    )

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
        val dnsBlocked = withContext(Dispatchers.IO) {
            val activeDns = webViewDns ?: (proxyClient ?: HttpClients.webViewProxy).dns
            SniffHelper.checkWebViewUrlBlockedWithDns(canonicalUrl, activeDns)
                ?: if (UrlUtils.hostnameOf(targetUrl) != UrlUtils.hostnameOf(canonicalUrl)) {
                    SniffHelper.checkWebViewUrlBlockedWithDns(targetUrl, activeDns)
                } else {
                    null
                }
        }
        if (dnsBlocked != null) return ExtractResult.Blocked(dnsBlocked)
        val platform = UrlUtils.platformOf(canonicalUrl)
        val deferred = CompletableDeferred<ExtractResult?>()
        val coordinator = WebViewSessionCoordinator(
            defaultDispatcher = defaultDispatcher,
            ioDispatcher = ioDispatcher,
            mainDispatcher = mainDispatcher,
        )
        var webView: WebView? = null
        var scopedBridge: ScopedWebViewBridge? = null
        var wsBlockScript: ScriptHandler? = null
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
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.javaScriptCanOpenWindowsAutomatically = false
                    settings.setGeolocationEnabled(false)
                    settings.domStorageEnabled = true
                    settings.useWideViewPort = true
                    settings.loadWithOverviewMode = true
                    settings.mediaPlaybackRequiresUserGesture = false
                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    settings.userAgentString = uaString
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
                    measure(
                        View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY),
                    )
                    layout(0, 0, widthPx, heightPx)
                    onResume()
                }
                webView = wv
                wsBlockScript = WebViewRequestProxy.installWebSocketBlocker(wv)

                val pageTitle = AtomicReference<String?>(null)
                val douyinShareReloaded = AtomicBoolean(false)

                fun completeVideo(
                    rawUrl: String,
                    engineTag: String,
                    titleOverride: String? = null,
                    thumb: String? = null,
                    refererOverride: String? = null,
                ) {
                    if (deferred.isCompleted || !coordinator.isActive) return
                    // A network/DOM request alone does not identify the requested post:
                    // login pages, recommendations and ads can load valid MP4s too.
                    if (SniffHelper.requiresStructuredTarget(canonicalUrl) &&
                        engineTag in setOf("webview-dom", "webview-sniff")
                    ) return
                    val clean = if (UrlUtils.isDouyin(canonicalUrl)) DouyinExtractor.dewatermark(rawUrl) else rawUrl
                    if (!UrlUtils.isHttpsUrl(clean) || SniffHelper.checkWebViewUrlBlocked(clean) != null) return
                    val resolvedTitle = (titleOverride ?: pageTitle.get())?.trim()?.ifBlank { null }?.take(120)
                        ?: "${platform}视频"
                    coordinator.launchIo {
                        if (deferred.isCompleted || !coordinator.isActive) return@launchIo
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
                        if (deferred.isCompleted || !coordinator.isActive) return@launchIo
                        deferred.complete(
                            ExtractionUrlPolicy.enforce(
                                ExtractResult.Success(
                                    ExtractedVideo(
                                        title = resolvedTitle,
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
                }

                // X capture is read back only from the trusted main frame, not the generic bridge.
                val xDocumentStart = isX && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
                if (xDocumentStart) {
                    WebViewCompat.addDocumentStartJavaScript(wv, XWebCapture.OBSERVE_JS, XWebCapture.origins)
                }
                if (!isX) {
                    val bridge = ScopedWebViewBridge(targetUrl, coordinator) { type, value, observedUrl, generation ->
                        if (deferred.isCompleted || !coordinator.isGenerationActive(generation)) return@ScopedWebViewBridge
                        when (type) {
                            "douyin_router" -> {
                                val parsed = SniffHelper.parseDouyinRouter(value, canonicalUrl, observedUrl)
                                if (!coordinator.isGenerationActive(generation) || deferred.isCompleted) {
                                    return@ScopedWebViewBridge
                                }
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
                                if (!UrlUtils.isXianyu(canonicalUrl)) return@ScopedWebViewBridge
                                try {
                                    val json = JSONObject(value)
                                    // Unrelated video-query responses do not prove an item association.
                                    val res = SniffHelper.parseXianyuDetailForTarget(json, canonicalUrl)
                                    if (!coordinator.isGenerationActive(generation) || deferred.isCompleted) {
                                        return@ScopedWebViewBridge
                                    }
                                    when (res) {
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
                    bridge.attach(wv)
                    scopedBridge = bridge
                }

                var xPollStarted = false
                fun pollX() {
                    val generation = coordinator.currentGeneration()
                    if (deferred.isCompleted || !coordinator.isActive || !XWebCapture.isTargetPage(canonicalUrl, wv.url)) {
                        xPollStarted = false
                        return
                    }
                    wv.evaluateJavascript("window.__veXDrain ? window.__veXDrain() : ''") { raw ->
                        val callbackUrl = wv.url
                        if (deferred.isCompleted || !coordinator.isGenerationActive(generation) ||
                            !XWebCapture.isTargetPage(canonicalUrl, callbackUrl)
                        ) {
                            xPollStarted = false
                            return@evaluateJavascript
                        }
                        if (!raw.isNullOrBlank() && raw.length <= XWebCapture.MAX_RESPONSE * 6 + 2) {
                            coordinator.launchLatest(
                                lane = WebViewSessionCoordinator.LANE_X_POLL,
                                expectedGeneration = generation,
                            ) {
                                val payload = runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull()
                                val result = payload?.takeIf { it.isNotEmpty() }?.let {
                                    XWebCapture.parseResponse(it, canonicalUrl)
                                }
                                if (result != null && coordinator.isGenerationActive(generation) && !deferred.isCompleted) {
                                    deferred.complete(ExtractionUrlPolicy.enforce(result))
                                }
                                if (!deferred.isCompleted) {
                                    coordinator.runOnMainIfActive(generation) {
                                        if (!deferred.isCompleted) {
                                            xHandler?.postDelayed({ pollX() }, 300)
                                        }
                                    }
                                }
                            }
                        } else if (!deferred.isCompleted) {
                            xHandler?.postDelayed({ pollX() }, 300)
                        }
                    }
                }

                wv.webChromeClient = object : WebChromeClient() {
                    override fun onReceivedTitle(view: WebView?, title: String?) {
                        if (!title.isNullOrBlank()) pageTitle.set(title)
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
                        coordinator.advanceGeneration()
                        scopedBridge?.onNavigationStarted()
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
                        if (!isX) scopedBridge?.injectIfTrusted(view, url)
                        else if (!xDocumentStart && XWebCapture.isTargetPage(canonicalUrl, url)) {
                            view?.evaluateJavascript(XWebCapture.OBSERVE_JS, null)
                        }
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        if (!UrlUtils.isHttpsUrl(url) || SniffHelper.checkWebViewUrlBlocked(url) != null) return
                        coordinator.launchLatestIo(WebViewSessionCoordinator.LANE_COOKIE_FLUSH) {
                            runCatching { CookieManager.getInstance().flush() }
                        }
                        val generation = coordinator.currentGeneration()
                        if (isX) {
                            if (!XWebCapture.isTargetPage(canonicalUrl, url)) return
                            if (!xDocumentStart) view?.evaluateJavascript(XWebCapture.OBSERVE_JS, null)
                            if (!xPollStarted) {
                                xPollStarted = true
                                pollX()
                            }
                        } else scopedBridge?.injectIfTrusted(view, url)
                        if (SniffHelper.requiresStructuredTarget(canonicalUrl) && !deferred.isCompleted) {
                            val parseUrl = SniffHelper.structuredPageUrl(canonicalUrl, url.orEmpty())
                            view?.evaluateJavascript(
                                "(function(){return document.documentElement ? document.documentElement.outerHTML.slice(0,1000000) : '';})()",
                            ) { raw ->
                                val currentViewUrl = view.url
                                if (deferred.isCompleted || !coordinator.isGenerationActive(generation) ||
                                    raw.isNullOrBlank() || raw == "null"
                                ) return@evaluateJavascript
                                if (isX && !XWebCapture.isTargetPage(canonicalUrl, currentViewUrl)) return@evaluateJavascript
                                coordinator.launchLatest(
                                    lane = WebViewSessionCoordinator.LANE_STRUCTURED_HTML,
                                    expectedGeneration = generation,
                                ) {
                                    val html = runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull()
                                        ?: return@launchLatest
                                    val parsed = runCatching { SniffHelper.parseStructuredHtml(html, parseUrl) }.getOrNull()
                                    if ((parsed is ExtractResult.Success || parsed is ExtractResult.NoVideo) &&
                                        coordinator.isGenerationActive(generation) && !deferred.isCompleted
                                    ) {
                                        deferred.complete(ExtractionUrlPolicy.enforce(parsed))
                                    }
                                }
                            }
                        }
                        if (UrlUtils.isDouyin(canonicalUrl) && !deferred.isCompleted &&
                            SniffHelper.isTrustedBridgeOrigin(canonicalUrl, url)
                        ) {
                            val currentUrl = url.orEmpty()
                            view?.evaluateJavascript(
                                "(function(){try{return window._ROUTER_DATA?JSON.stringify(window._ROUTER_DATA):'';}catch(e){return '';}})()",
                            ) { raw ->
                                if (deferred.isCompleted || !coordinator.isGenerationActive(generation) ||
                                    view.url != currentUrl || raw.isNullOrBlank() || raw == "null" || raw == "\"\""
                                ) return@evaluateJavascript
                                coordinator.launchLatest(
                                    lane = WebViewSessionCoordinator.LANE_DOUYIN_ROUTER,
                                    expectedGeneration = generation,
                                ) {
                                    try {
                                        val unescaped = JSONTokener(raw).nextValue() as? String ?: return@launchLatest
                                        val parsed = SniffHelper.parseDouyinRouter(unescaped, canonicalUrl, currentUrl)
                                        if (!coordinator.isGenerationActive(generation) || deferred.isCompleted) {
                                            return@launchLatest
                                        }
                                        if (parsed is ExtractResult.Success &&
                                            UrlUtils.isHttpsUrl(parsed.video.directUrl)
                                        ) {
                                            deferred.complete(ExtractionUrlPolicy.enforce(
                                                ExtractResult.Success(parsed.video.copy(engine = "webview-router"))
                                            ))
                                        } else if (parsed is ExtractResult.NoVideo) {
                                            deferred.complete(parsed)
                                        } else if (
                                            !douyinShareReloaded.get() &&
                                            currentUrl.contains("/share/") &&
                                            !unescaped.contains("videoInfoRes")
                                        ) {
                                            // First visit to m.douyin.com / iesdouyin.com sets ttwid without videoInfoRes.
                                            withContext(coordinator.ioDispatcher) {
                                                runCatching { CookieManager.getInstance().flush() }
                                            }
                                            coordinator.runOnMainIfActive(generation) {
                                                if (!deferred.isCompleted && view.url == currentUrl &&
                                                    douyinShareReloaded.compareAndSet(false, true)
                                                ) {
                                                    view.reload()
                                                }
                                            }
                                        }
                                    } catch (_: Exception) {
                                        // ignore
                                    }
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
                        val activeClient = proxyClient ?: HttpClients.webViewProxy
                        val result = WebViewRequestProxy.interceptRequest(
                            request = request,
                            client = activeClient,
                            dns = webViewDns ?: activeClient.dns,
                            nonGetPolicy = NonGetRequestPolicy.BlockAll,
                        )
                        return when (result) {
                            is WebViewInterceptResult.Blocked -> {
                                if (result.stopNavigation) {
                                    if (!deferred.isCompleted) deferred.complete(ExtractResult.Blocked(result.reason))
                                    view?.let { blockedView -> blockedView.post { blockedView.stopLoading() } }
                                }
                                result.toWebResourceResponse()
                            }
                            is WebViewInterceptResult.Proxied -> {
                                if (!reqUrl.isNullOrBlank() && !deferred.isCompleted && SniffHelper.looksLikeMediaUrl(reqUrl)) {
                                    val ref = request.requestHeaders?.get("Referer")
                                    completeVideo(reqUrl, "webview-sniff", refererOverride = ref)
                                }
                                result.toWebResourceResponse()
                            }
                            is WebViewInterceptResult.NetworkError -> result.toWebResourceResponse()
                            WebViewInterceptResult.AllowNative -> null
                        }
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
                    coordinator.cancel()
                    xHandler?.removeCallbacksAndMessages(null)
                    deferred.cancel()
                    runCatching { wsBlockScript?.remove() }
                    wsBlockScript = null
                    scopedBridge?.detach(webView)
                    webView?.apply {
                        stopLoading()
                        loadUrl("about:blank")
                        destroy()
                    }
                }
            }
        }
    }
}
