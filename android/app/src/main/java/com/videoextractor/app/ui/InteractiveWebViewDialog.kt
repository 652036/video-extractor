package com.videoextractor.app.ui

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.core.UrlUtils
import com.videoextractor.app.engine.DouyinExtractor
import com.videoextractor.app.engine.ExtractionUrlPolicy
import com.videoextractor.app.engine.ScopedWebViewBridge
import com.videoextractor.app.engine.SniffHelper
import com.videoextractor.app.engine.WebViewInterceptResult
import com.videoextractor.app.engine.WebViewRequestProxy
import com.videoextractor.app.model.ExtractResult
import com.videoextractor.app.model.ExtractedVideo
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Interactive local WebView modal:
 * - Lets users sign in or pass verification on their own device (cookies stay local in CookieManager).
 * - Simultaneously sniffs any loaded video stream or MTOP/_ROUTER_DATA JSON and surfaces a one-tap extract banner.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun InteractiveWebViewDialog(
    initialUrl: String,
    onCaptured: (ExtractedVideo) -> Unit,
    onDismiss: (reExtract: Boolean) -> Unit,
) {
    var loadProgress by remember { mutableIntStateOf(0) }
    var currentTitle by remember { mutableStateOf("内置浏览器嗅探") }
    var capturedVideo by remember { mutableStateOf<ExtractedVideo?>(null) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var scopedBridgeRef by remember { mutableStateOf<ScopedWebViewBridge?>(null) }

    Dialog(
        onDismissRequest = { onDismiss(false) },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = BgDark,
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(SurfaceDark)
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    IconButton(onClick = { onDismiss(false) }) {
                        Icon(Icons.Default.Close, contentDescription = "关闭", tint = TextPrimary)
                    }
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 6.dp),
                    ) {
                        Text(
                            text = currentTitle,
                            color = TextPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "本地登录 Cookie 仅存于本机；播放视频即可自动嗅探",
                            color = TextMuted,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(onClick = {
                        capturedVideo = null
                        webViewRef?.reload()
                    }) {
                        Icon(Icons.Default.Refresh, contentDescription = "刷新", tint = TextPrimary)
                    }
                    TextButton(onClick = { onDismiss(true) }) {
                        Text("重试解析", color = AccentSky, fontWeight = FontWeight.SemiBold)
                    }
                }

                if (loadProgress in 1..99) {
                    LinearProgressIndicator(
                        progress = { loadProgress / 100f },
                        modifier = Modifier.fillMaxWidth(),
                        color = AccentSky,
                        trackColor = SurfaceVariantDark,
                    )
                }

                capturedVideo?.let { video ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(ColorBannerBg)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(
                                text = "已捕获 ${video.platform} 视频候选，请预览确认",
                                color = SuccessGreen,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = video.title,
                                color = TextPrimary,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Button(
                            onClick = { onCaptured(video) },
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = SuccessGreen),
                        ) {
                            Text("立即提取", color = BgDark, fontWeight = FontWeight.Bold)
                        }
                    }
                }

                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            CookieManager.getInstance().setAcceptCookie(true)
                            val uaString = if (UrlUtils.isDouyin(initialUrl)) {
                                HttpClients.IPHONE_UA
                            } else {
                                HttpClients.MOBILE_UA
                            }
                            WebView(ctx).apply {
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

                                val platform = UrlUtils.platformOf(initialUrl)

                                fun updateCaptured(video: ExtractedVideo, isStructured: Boolean) {
                                    if (!UrlUtils.isHttpsUrl(video.directUrl)) return
                                    val checked = ExtractionUrlPolicy.enforce(ExtractResult.Success(video))
                                    if (checked !is ExtractResult.Success) return
                                    val safeVideo = checked.video
                                    post {
                                        val prev = capturedVideo
                                        val prevIsStructured = prev != null &&
                                            (prev.engine.endsWith("router") || prev.engine.endsWith("mtop"))
                                        if (isStructured || !prevIsStructured) {
                                            capturedVideo = safeVideo
                                        }
                                    }
                                }

                                fun recordVideo(
                                    rawUrl: String,
                                    engineTag: String,
                                    titleOverride: String? = null,
                                    thumb: String? = null,
                                    refererOverride: String? = null,
                                ) {
                                    if (SniffHelper.requiresStructuredTarget(initialUrl) &&
                                        engineTag in setOf("browser-dom", "browser-sniff")
                                    ) return
                                    val clean = if (UrlUtils.isDouyin(initialUrl)) DouyinExtractor.dewatermark(rawUrl) else rawUrl
                                    if (!UrlUtils.isHttpsUrl(clean) || SniffHelper.checkWebViewUrlBlocked(clean) != null) return
                                    val headers = linkedMapOf("User-Agent" to uaString)
                                    if (!UrlUtils.isDouyin(initialUrl)) {
                                        headers["Referer"] = refererOverride?.takeIf { it.isNotBlank() }
                                            ?: SniffHelper.defaultRefererFor(initialUrl)
                                    }
                                    val cookies = HttpClients.webViewCookiesFor(clean)
                                    if (!cookies.isNullOrBlank()) {
                                        headers["Cookie"] = cookies
                                    }
                                    val vid = ExtractedVideo(
                                        title = (titleOverride ?: currentTitle).trim().ifBlank { "${platform}视频" }.take(120),
                                        directUrl = clean,
                                        pageUrl = initialUrl,
                                        platform = platform,
                                        engine = engineTag,
                                        thumbnailUrl = thumb,
                                        headers = headers,
                                    )
                                    updateCaptured(vid, isStructured = engineTag.endsWith("mtop") || engineTag.endsWith("router"))
                                }

                                val scopedBridge = ScopedWebViewBridge(initialUrl) { type, value ->
                                    when (type) {
                                        "douyin_router" -> {
                                            if (!UrlUtils.isDouyin(initialUrl)) return@ScopedWebViewBridge
                                            val parsed = DouyinExtractor.parseRouterDataJson(value, initialUrl)
                                            if (parsed is ExtractResult.Success) {
                                                updateCaptured(parsed.video.copy(engine = "browser-router"), isStructured = true)
                                            }
                                        }
                                        "video" -> {
                                            if (!SniffHelper.requiresStructuredTarget(initialUrl) &&
                                                SniffHelper.looksLikeMediaUrl(value)
                                            ) {
                                                recordVideo(value, "browser-dom")
                                            }
                                        }
                                        "mtop" -> {
                                            if (!UrlUtils.isXianyu(initialUrl)) return@ScopedWebViewBridge
                                            try {
                                                val json = JSONObject(value)
                                                val res = SniffHelper.parseXianyuDetailForTarget(json, initialUrl)
                                                if (res is ExtractResult.Success && UrlUtils.isHttpsUrl(res.video.directUrl)) {
                                                    updateCaptured(res.video.copy(engine = "browser-mtop"), isStructured = true)
                                                }
                                            } catch (_: Exception) {
                                                // ignore
                                            }
                                        }
                                    }
                                }
                                scopedBridge.attach(this)
                                scopedBridgeRef = scopedBridge

                                webChromeClient = object : WebChromeClient() {
                                    override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                        loadProgress = newProgress
                                    }

                                    override fun onReceivedTitle(view: WebView?, title: String?) {
                                        if (!title.isNullOrBlank()) currentTitle = title
                                    }
                                }

                                webViewClient = object : WebViewClient() {
                                    override fun shouldOverrideUrlLoading(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                    ): Boolean {
                                        val scheme = request?.url?.scheme?.lowercase().orEmpty()
                                        val nextUrl = request?.url?.toString().orEmpty()
                                        if (SniffHelper.checkWebViewUrlBlocked(nextUrl) != null) {
                                            view?.stopLoading()
                                            return true
                                        }
                                        return scheme != "https"
                                    }

                                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                        super.onPageStarted(view, url, favicon)
                                        scopedBridge.onNavigationStarted()
                                        if (!UrlUtils.isHttpsUrl(url) || SniffHelper.checkWebViewUrlBlocked(url) != null) {
                                            view?.stopLoading()
                                            return
                                        }
                                        scopedBridge.injectIfTrusted(view, url)
                                    }

                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        super.onPageFinished(view, url)
                                        if (!UrlUtils.isHttpsUrl(url) || SniffHelper.checkWebViewUrlBlocked(url) != null) return
                                        runCatching { CookieManager.getInstance().flush() }
                                        scopedBridge.injectIfTrusted(view, url)
                                        if (UrlUtils.isDouyin(initialUrl) &&
                                            SniffHelper.isTrustedBridgeOrigin(initialUrl, url)
                                        ) {
                                            view?.evaluateJavascript(
                                                "(function(){try{return window._ROUTER_DATA?JSON.stringify(window._ROUTER_DATA):'';}catch(e){return '';}})()",
                                            ) { raw ->
                                                if (raw.isNullOrBlank() || raw == "null" || raw == "\"\"") return@evaluateJavascript
                                                try {
                                                    val unescaped = JSONTokener(raw).nextValue() as? String ?: return@evaluateJavascript
                                                    val parsed = DouyinExtractor.parseRouterDataJson(unescaped, initialUrl)
                                                    if (parsed is ExtractResult.Success) {
                                                        updateCaptured(parsed.video.copy(engine = "browser-router"), isStructured = true)
                                                    }
                                                } catch (_: Exception) {
                                                    // ignore
                                                }
                                            }
                                        }
                                    }

                                    override fun onRenderProcessGone(
                                        view: WebView?,
                                        detail: RenderProcessGoneDetail?,
                                    ): Boolean {
                                        return true
                                    }

                                    override fun shouldInterceptRequest(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                    ): WebResourceResponse? {
                                        val reqUrl = request?.url?.toString()
                                        val result = WebViewRequestProxy.interceptRequest(request = request)
                                        return when (result) {
                                            is WebViewInterceptResult.Blocked -> {
                                                if (result.stopNavigation) {
                                                    view?.let { blockedView -> blockedView.post { blockedView.stopLoading() } }
                                                }
                                                result.toWebResourceResponse()
                                            }
                                            is WebViewInterceptResult.Proxied -> {
                                                if (!reqUrl.isNullOrBlank() &&
                                                    !SniffHelper.requiresStructuredTarget(initialUrl) &&
                                                    SniffHelper.looksLikeMediaUrl(reqUrl)
                                                ) {
                                                    val ref = request.requestHeaders?.get("Referer")
                                                    recordVideo(reqUrl, "browser-sniff", refererOverride = ref)
                                                }
                                                result.toWebResourceResponse()
                                            }
                                            is WebViewInterceptResult.NetworkError -> result.toWebResourceResponse()
                                            WebViewInterceptResult.AllowNative -> null
                                        }
                                    }
                                }

                                webViewRef = this
                                if (UrlUtils.isHttpsUrl(initialUrl) && SniffHelper.checkWebViewUrlBlocked(initialUrl) == null) {
                                    loadUrl(initialUrl)
                                }
                            }
                        },
                        onRelease = { wv ->
                            scopedBridgeRef?.detach(wv)
                            scopedBridgeRef = null
                            wv.stopLoading()
                            wv.loadUrl("about:blank")
                            wv.destroy()
                        },
                    )
                }
            }
        }
    }
}

private val ColorBannerBg = Color(0xFF064E3B)
