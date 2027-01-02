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
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.webkit.ScriptHandler
import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.core.UrlUtils
import com.videoextractor.app.engine.DouyinExtractor
import com.videoextractor.app.engine.ExtractionUrlPolicy
import com.videoextractor.app.engine.ScopedWebViewBridge
import com.videoextractor.app.engine.SniffHelper
import com.videoextractor.app.engine.WebViewInterceptResult
import com.videoextractor.app.engine.WebViewRequestProxy
import com.videoextractor.app.engine.WebViewSessionCoordinator
import com.videoextractor.app.model.ExtractResult
import com.videoextractor.app.model.ExtractedVideo
import org.json.JSONObject
import org.json.JSONTokener
import java.util.concurrent.atomic.AtomicReference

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
    var canGoBack by remember { mutableStateOf(false) }
    var capturedVideo by remember { mutableStateOf<ExtractedVideo?>(null) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var scopedBridgeRef by remember { mutableStateOf<ScopedWebViewBridge?>(null) }
    var wsBlockScriptRef by remember { mutableStateOf<ScriptHandler?>(null) }
    val interactiveNonGetPolicy = remember(initialUrl) {
        WebViewRequestProxy.interactiveNonGetPolicyFor(initialUrl)
    }
    val observedHlsMediaPlaylistUrls = remember { LinkedHashSet<String>() }
    val recordedVideoKeys = remember { GenerationVideoDeduplicator() }
    var coordinatorRef by remember { mutableStateOf<WebViewSessionCoordinator?>(null) }
    val latestTitleRef = remember { AtomicReference("内置浏览器嗅探") }

    DisposableEffect(Unit) {
        onDispose {
            coordinatorRef?.cancel()
            coordinatorRef = null
        }
    }

    Dialog(
        onDismissRequest = {
            val webView = webViewRef
            if (webView != null && webView.canGoBack()) {
                webView.goBack()
                canGoBack = webView.canGoBack()
            } else {
                onDismiss(false)
            }
        },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        InteractiveWebViewDialogContent(
            currentTitle = currentTitle,
            loadProgress = loadProgress,
            capturedVideo = capturedVideo,
            canGoBack = canGoBack,
            onClose = { onDismiss(false) },
            onBack = {
                webViewRef?.let { webView ->
                    webView.goBack()
                    canGoBack = webView.canGoBack()
                }
            },
            onReload = {
                capturedVideo = null
                synchronized(observedHlsMediaPlaylistUrls) {
                    observedHlsMediaPlaylistUrls.clear()
                }
                val nextGeneration = coordinatorRef?.advanceGeneration()
                recordedVideoKeys.reset(nextGeneration)
                webViewRef?.reload()
            },
            onRetryExtract = { onDismiss(true) },
            onCaptured = onCaptured,
        ) {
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
                                settings.setSupportZoom(true)
                                settings.builtInZoomControls = true
                                settings.displayZoomControls = false
                                settings.mediaPlaybackRequiresUserGesture = false
                                settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                settings.userAgentString = uaString
                                CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)

                                val platform = UrlUtils.platformOf(initialUrl)
                                val coordinator = WebViewSessionCoordinator()
                                coordinatorRef = coordinator

                                suspend fun updateCaptured(
                                    video: ExtractedVideo,
                                    isStructured: Boolean,
                                    expectedGeneration: Long,
                                    isHlsMediaPlaylist: Boolean = false,
                                ) {
                                    if (!UrlUtils.isHttpsUrl(video.directUrl)) return
                                    val checked = ExtractionUrlPolicy.enforce(ExtractResult.Success(video))
                                    if (checked !is ExtractResult.Success) return
                                    val safeVideo = checked.video
                                    coordinator.runOnMainIfActive(expectedGeneration) {
                                        val candidateIsMediaPlaylist = isHlsMediaPlaylist ||
                                            synchronized(observedHlsMediaPlaylistUrls) {
                                                safeVideo.directUrl in observedHlsMediaPlaylistUrls
                                            }
                                        if (SniffHelper.shouldReplaceCapturedVideo(
                                                capturedVideo,
                                                safeVideo,
                                                isStructured,
                                                candidateIsMediaPlaylist,
                                            )
                                        ) {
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
                                    expectedGeneration: Long = coordinator.currentGeneration(),
                                    isHlsMediaPlaylist: Boolean = false,
                                ) {
                                    if (!coordinator.isGenerationActive(expectedGeneration)) return
                                    if (SniffHelper.requiresStructuredTarget(initialUrl) &&
                                        engineTag in setOf("browser-dom", "browser-sniff")
                                    ) return
                                    val clean = if (UrlUtils.isDouyin(initialUrl)) DouyinExtractor.dewatermark(rawUrl) else rawUrl
                                    if (!UrlUtils.isHttpsUrl(clean) || SniffHelper.checkWebViewUrlBlocked(clean) != null) return
                                    if (!recordedVideoKeys.markIfNew(expectedGeneration, engineTag, clean)) return
                                    val resolvedTitle = (titleOverride ?: latestTitleRef.get())
                                        .trim()
                                        .ifBlank { "${platform}视频" }
                                        .take(120)
                                    coordinator.launchIo(expectedGeneration = expectedGeneration) {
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
                                            title = resolvedTitle,
                                            directUrl = clean,
                                            pageUrl = initialUrl,
                                            platform = platform,
                                            engine = engineTag,
                                            thumbnailUrl = thumb,
                                            headers = headers,
                                        )
                                        updateCaptured(
                                            video = vid,
                                            isStructured = engineTag.endsWith("mtop") || engineTag.endsWith("router"),
                                            expectedGeneration = expectedGeneration,
                                            isHlsMediaPlaylist = isHlsMediaPlaylist,
                                        )
                                    }
                                }

                                val scopedBridge = ScopedWebViewBridge(initialUrl, coordinator) { type, value, observedUrl, generation ->
                                    if (!coordinator.isGenerationActive(generation)) return@ScopedWebViewBridge
                                    when (type) {
                                        "douyin_router" -> {
                                            val parsed = SniffHelper.parseDouyinRouter(value, initialUrl, observedUrl)
                                            if (parsed is ExtractResult.Success) {
                                                updateCaptured(
                                                    video = parsed.video.copy(engine = "browser-router"),
                                                    isStructured = true,
                                                    expectedGeneration = generation,
                                                )
                                            }
                                        }
                                        "video" -> {
                                            if (!SniffHelper.requiresStructuredTarget(initialUrl) &&
                                                SniffHelper.looksLikeMediaUrl(value)
                                            ) {
                                                val isMediaPlaylist = synchronized(observedHlsMediaPlaylistUrls) {
                                                    value in observedHlsMediaPlaylistUrls
                                                }
                                                recordVideo(
                                                    value,
                                                    "browser-dom",
                                                    expectedGeneration = generation,
                                                    isHlsMediaPlaylist = isMediaPlaylist,
                                                )
                                            }
                                        }
                                        "mtop" -> {
                                            if (!UrlUtils.isXianyu(initialUrl)) return@ScopedWebViewBridge
                                            try {
                                                val json = JSONObject(value)
                                                val res = SniffHelper.parseXianyuDetailForTarget(json, initialUrl)
                                                if (res is ExtractResult.Success && UrlUtils.isHttpsUrl(res.video.directUrl)) {
                                                    updateCaptured(
                                                        video = res.video.copy(engine = "browser-mtop"),
                                                        isStructured = true,
                                                        expectedGeneration = generation,
                                                    )
                                                }
                                            } catch (_: Exception) {
                                                // ignore
                                            }
                                        }
                                    }
                                }
                                scopedBridge.attach(this)
                                scopedBridgeRef = scopedBridge
                                wsBlockScriptRef = WebViewRequestProxy.installWebSocketBlocker(this)

                                webChromeClient = object : WebChromeClient() {
                                    override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                        loadProgress = newProgress
                                    }

                                    override fun onReceivedTitle(view: WebView?, title: String?) {
                                        if (!title.isNullOrBlank()) {
                                            latestTitleRef.set(title)
                                            currentTitle = title
                                        }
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
                                        canGoBack = view?.canGoBack() == true
                                        val nextGeneration = coordinator.advanceGeneration()
                                        recordedVideoKeys.reset(nextGeneration)
                                        scopedBridge.onNavigationStarted()
                                        if (!UrlUtils.isHttpsUrl(url) || SniffHelper.checkWebViewUrlBlocked(url) != null) {
                                            view?.stopLoading()
                                            return
                                        }
                                        scopedBridge.injectIfTrusted(view, url)
                                    }

                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        super.onPageFinished(view, url)
                                        canGoBack = view?.canGoBack() == true
                                        if (!UrlUtils.isHttpsUrl(url) || SniffHelper.checkWebViewUrlBlocked(url) != null) return
                                        coordinator.launchLatestIo(WebViewSessionCoordinator.LANE_COOKIE_FLUSH) {
                                            runCatching { CookieManager.getInstance().flush() }
                                        }
                                        val generation = coordinator.currentGeneration()
                                        scopedBridge.injectIfTrusted(view, url)
                                        if (UrlUtils.isDouyin(initialUrl) &&
                                            SniffHelper.isTrustedBridgeOrigin(initialUrl, url)
                                        ) {
                                            val currentUrl = url
                                            view?.evaluateJavascript(
                                                "(function(){try{return window._ROUTER_DATA?JSON.stringify(window._ROUTER_DATA):'';}catch(e){return '';}})()",
                                            ) { raw ->
                                                if (!coordinator.isGenerationActive(generation) ||
                                                    view.url != currentUrl || raw.isNullOrBlank() ||
                                                    raw == "null" || raw == "\"\""
                                                ) {
                                                    return@evaluateJavascript
                                                }
                                                coordinator.launchLatest(
                                                    lane = WebViewSessionCoordinator.LANE_DOUYIN_ROUTER,
                                                    expectedGeneration = generation,
                                                ) {
                                                    try {
                                                        val unescaped = JSONTokener(raw).nextValue() as? String
                                                            ?: return@launchLatest
                                                        val parsed = SniffHelper.parseDouyinRouter(unescaped, initialUrl, currentUrl)
                                                        if (parsed is ExtractResult.Success) {
                                                            updateCaptured(
                                                                video = parsed.video.copy(engine = "browser-router"),
                                                                isStructured = true,
                                                                expectedGeneration = generation,
                                                            )
                                                        }
                                                    } catch (_: Exception) {
                                                        // ignore
                                                    }
                                                }
                                            }
                                        }
                                    }

                                    override fun doUpdateVisitedHistory(
                                        view: WebView?,
                                        url: String?,
                                        isReload: Boolean,
                                    ) {
                                        super.doUpdateVisitedHistory(view, url, isReload)
                                        canGoBack = view?.canGoBack() == true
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
                                        val result = WebViewRequestProxy.interceptRequest(
                                            request = request,
                                            nonGetPolicy = interactiveNonGetPolicy,
                                        )
                                        return when (result) {
                                            is WebViewInterceptResult.Blocked -> {
                                                if (result.stopNavigation) {
                                                    view?.let { blockedView -> blockedView.post { blockedView.stopLoading() } }
                                                }
                                                result.toWebResourceResponse()
                                            }
                                            is WebViewInterceptResult.Proxied -> {
                                                val responseResult = if (!reqUrl.isNullOrBlank() &&
                                                    !SniffHelper.requiresStructuredTarget(initialUrl)
                                                ) {
                                                    val (inspected, isHlsMediaPlaylist) = result.inspectHlsMediaPlaylist(reqUrl)
                                                    if (isHlsMediaPlaylist) {
                                                        synchronized(observedHlsMediaPlaylistUrls) {
                                                            if (observedHlsMediaPlaylistUrls.size >= MAX_TRACKED_HLS_MEDIA_PLAYLIST_URLS &&
                                                                reqUrl !in observedHlsMediaPlaylistUrls
                                                            ) {
                                                                val oldest = observedHlsMediaPlaylistUrls.iterator()
                                                                if (oldest.hasNext()) {
                                                                    oldest.next()
                                                                    oldest.remove()
                                                                }
                                                            }
                                                            observedHlsMediaPlaylistUrls.add(reqUrl)
                                                        }
                                                    }
                                                    if (SniffHelper.looksLikeMediaUrl(reqUrl)) {
                                                        val ref = request.requestHeaders?.get("Referer")
                                                        recordVideo(
                                                            reqUrl,
                                                            "browser-sniff",
                                                            refererOverride = ref,
                                                            isHlsMediaPlaylist = isHlsMediaPlaylist,
                                                        )
                                                    }
                                                    inspected
                                                } else {
                                                    result
                                                }
                                                responseResult.toWebResourceResponse()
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
                            runCatching { wsBlockScriptRef?.remove() }
                            wsBlockScriptRef = null
                            coordinatorRef?.cancel()
                            coordinatorRef = null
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

private const val MAX_TRACKED_HLS_MEDIA_PLAYLIST_URLS = 128
private const val MAX_TRACKED_VIDEO_KEYS = 512

internal class GenerationVideoDeduplicator(
    private val maxEntries: Int = MAX_TRACKED_VIDEO_KEYS,
) {
    private val lock = Any()
    private var activeGeneration: Long = Long.MIN_VALUE
    private val seen = LinkedHashSet<Pair<String, String>>()

    fun markIfNew(generation: Long, engineTag: String, cleanUrl: String): Boolean {
        val key = engineTag to cleanUrl
        synchronized(lock) {
            if (generation < activeGeneration) return false
            if (generation > activeGeneration) {
                activeGeneration = generation
                seen.clear()
            }
            if (key in seen) return false
            if (seen.size >= maxEntries) {
                val oldest = seen.iterator()
                if (oldest.hasNext()) {
                    oldest.next()
                    oldest.remove()
                }
            }
            seen.add(key)
            return true
        }
    }

    fun reset(newGeneration: Long? = null) {
        synchronized(lock) {
            if (newGeneration != null && newGeneration > activeGeneration) {
                activeGeneration = newGeneration
            }
            seen.clear()
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun InteractiveWebViewDialogContent(
    currentTitle: String,
    loadProgress: Int,
    capturedVideo: ExtractedVideo?,
    onClose: () -> Unit,
    onReload: () -> Unit,
    onRetryExtract: () -> Unit,
    onCaptured: (ExtractedVideo) -> Unit,
    modifier: Modifier = Modifier,
    canGoBack: Boolean = false,
    onBack: () -> Unit = {},
    webViewContent: @Composable BoxScope.() -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.fillMaxSize(),
        color = colors.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.surfaceContainer)
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    IconButton(onClick = onClose) {
                        Icon(Icons.Default.Close, contentDescription = "关闭", tint = colors.onSurface)
                    }
                    IconButton(
                        onClick = onBack,
                        enabled = canGoBack,
                        colors = IconButtonDefaults.iconButtonColors(contentColor = colors.onSurface),
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "返回上一页",
                        )
                    }
                    IconButton(onClick = onReload) {
                        Icon(Icons.Default.Refresh, contentDescription = "刷新", tint = colors.onSurface)
                    }
                    TextButton(onClick = onRetryExtract) {
                        Text("重试解析", color = colors.primary, fontWeight = FontWeight.SemiBold)
                    }
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    SectionHeading(
                        text = currentTitle,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        color = colors.onSurface,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "本地登录 Cookie 仅存于本机；播放视频即可自动嗅探",
                        color = colors.onSurfaceVariant,
                        fontSize = 11.sp,
                    )
                }
            }

            if (loadProgress in 1..99) {
                AccessibleLinearProgress(
                    contentDescription = "网页加载进度",
                    stateDescription = "$loadProgress%",
                    progress = { loadProgress / 100f },
                    modifier = Modifier.fillMaxWidth(),
                    color = colors.primary,
                    trackColor = colors.surfaceVariant,
                )
            }

            capturedVideo?.let { video ->
                AccessibleActionBanner(
                    containerColor = colors.primaryContainer,
                    liveRegionMode = LiveRegionMode.Polite,
                    messageContent = {
                        Text(
                            text = "已捕获 ${video.platform} 视频候选，请预览确认",
                            color = colors.onPrimaryContainer,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = video.title,
                            color = colors.onPrimaryContainer,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    actionContent = {
                        Button(
                            onClick = { onCaptured(video) },
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = colors.primary),
                        ) {
                            Text("立即提取", fontWeight = FontWeight.Bold)
                        }
                    },
                )
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                content = webViewContent,
            )
        }
    }
}
