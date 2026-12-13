package com.videoextractor.app.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import androidx.tracing.Trace
import coil.ImageLoader
import coil.compose.AsyncImage
import com.videoextractor.app.BuildConfig
import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.model.DownloadState
import com.videoextractor.app.model.ExtractResult
import com.videoextractor.app.model.ExtractedVideo
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal const val PREVIEW_TRACE_SECTION = "preview_tap_to_first_frame"
internal const val PREVIEW_PLAY_BUTTON_TAG = "preview_play_button"
internal const val VIDEO_PREVIEW_PLAYER_TAG = "video_preview_player"
internal const val PREVIEW_FIRST_FRAME_DESC = "preview_first_frame_rendered"
internal const val PREVIEW_PLAYBACK_ERROR_DESC = "preview_playback_error"

private val previewTraceCookieCounter = AtomicInteger(0)

internal class PreviewStartupTrace(
    private val beginSection: (String, Int) -> Unit = Trace::beginAsyncSection,
    private val endSection: (String, Int) -> Unit = Trace::endAsyncSection,
) {
    private val cookie = previewTraceCookieCounter.incrementAndGet()
    private val closed = AtomicBoolean(false)

    init {
        beginSection(PREVIEW_TRACE_SECTION, cookie)
    }

    fun finish() {
        if (closed.compareAndSet(false, true)) {
            endSection(PREVIEW_TRACE_SECTION, cookie)
        }
    }

    fun abort() {
        closed.set(true)
    }
}

private fun ExtractedVideo.isBenchmarkFixture(): Boolean =
    BuildConfig.ALLOW_LOOPBACK_FIXTURES && engine == "local-fixture"

@kotlin.OptIn(ExperimentalLayoutApi::class)
@Composable
fun MainScreen(viewModel: ExtractorViewModel) {
    val state by viewModel.state.collectAsState()
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { _ ->
        // Start download regardless; Foreground Service still runs even if notification is denied.
        viewModel.downloadCurrent()
    }

    val storagePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            viewModel.downloadCurrent()
        } else {
            viewModel.showToast("需要存储权限才能保存视频到相册")
        }
    }

    fun requestDownloadWithPermissions() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val storageGranted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_EXTERNAL_STORAGE,
            ) == PackageManager.PERMISSION_GRANTED
            if (!storageGranted) {
                storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                return
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        viewModel.downloadCurrent()
    }

    LaunchedEffect(state.snackbarMessage) {
        val msg = state.snackbarMessage
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            viewModel.clearSnackbar()
        }
    }

    state.interactiveBrowserUrl?.let { browserUrl ->
        InteractiveWebViewDialog(
            initialUrl = browserUrl,
            onCaptured = { viewModel.onInteractiveVideoCaptured(it) },
            onDismiss = { reExtract -> viewModel.closeInteractiveBrowser(reExtract) },
        )
    }

    MainScreenContent(
        state = state,
        snackbarHostState = snackbarHostState,
        onClearLocalCookies = { viewModel.clearLocalCookies() },
        onInputChanged = viewModel::onInputChanged,
        onPasteFromClipboard = {
            val clip = runCatching {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val primary = cm.primaryClip
                if (primary != null && primary.itemCount > 0) {
                    primary.getItemAt(0)?.coerceToText(context)?.toString()
                } else {
                    null
                }
            }.getOrNull()
            if (!clip.isNullOrBlank()) {
                viewModel.onInputChanged(clip)
            } else {
                viewModel.showToast("剪贴板为空")
            }
        },
        onClearInput = { viewModel.clearInput() },
        onStartExtract = { viewModel.startExtract() },
        onEnablePreview = { viewModel.enablePreview() },
        onDisablePreview = { viewModel.disablePreview() },
        onDownload = { requestDownloadWithPermissions() },
        onCancelDownload = { viewModel.cancelDownload() },
        onCopyDirect = { directUrl ->
            copyToClipboard(context, directUrl)
            viewModel.showToast("已复制视频直链")
        },
        onOpenSaved = { uriStr ->
            val parsed = runCatching { Uri.parse(uriStr) }.getOrNull()
            if (parsed == null || parsed.scheme.equals("file", ignoreCase = true)) {
                viewModel.showToast("已保存至相册 Movies/VideoExtractor")
            } else {
                runCatching {
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(parsed, "video/*")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(intent)
                }.onFailure {
                    viewModel.showToast("已保存至相册 Movies/VideoExtractor")
                }
            }
        },
        onOpenInteractiveBrowser = { target -> viewModel.openInteractiveBrowser(target) },
    )
}

@kotlin.OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)
@Composable
internal fun MainScreenContent(
    state: ExtractorUiState,
    snackbarHostState: SnackbarHostState = remember { SnackbarHostState() },
    onClearLocalCookies: () -> Unit = {},
    onInputChanged: (String) -> Unit = {},
    onPasteFromClipboard: () -> Unit = {},
    onClearInput: () -> Unit = {},
    onStartExtract: () -> Unit = {},
    onEnablePreview: () -> Unit = {},
    onDisablePreview: () -> Unit = {},
    onDownload: () -> Unit = {},
    onCancelDownload: () -> Unit = {},
    onCopyDirect: (String) -> Unit = {},
    onOpenSaved: (String) -> Unit = {},
    onOpenInteractiveBrowser: (String) -> Unit = {},
) {
    Scaffold(
        modifier = if (BuildConfig.ALLOW_LOOPBACK_FIXTURES) {
            Modifier.semantics { testTagsAsResourceId = true }
        } else {
            Modifier
        },
        containerColor = BgDark,
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .padding(padding)
                .padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Spacer(modifier = Modifier.height(14.dp))

            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = SurfaceVariantDark,
                ) {
                    Text(
                        text = "PUBLIC UGC ONLY · 本地多线程直提",
                        color = AccentSky,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
                TextButton(onClick = onClearLocalCookies) {
                    Text("清除登录态", color = TextMuted, fontSize = 12.sp)
                }
            }

            Spacer(modifier = Modifier.height(6.dp))
            SectionHeading(
                text = "公开视频提取",
                color = TextPrimary,
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "纯手机本地多线程加速下载，支持后台/锁屏下载与系统「分享」直达。",
                color = TextMuted,
                fontSize = 13.sp,
                lineHeight = 19.sp,
            )

            Spacer(modifier = Modifier.height(10.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                listOf(
                    "抖音", "快手", "闲鱼", "小红书", "B站",
                    "YouTube", "TikTok", "X", "Instagram", "Facebook", "Reddit", "Vimeo", "网页嗅探",
                ).forEach { tag ->
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = SurfaceDark,
                    ) {
                        Text(
                            text = tag,
                            color = TextMuted,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Input card
            Card(
                colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    LabeledOutlinedTextField(
                        value = state.inputText,
                        onValueChange = onInputChanged,
                        label = "视频链接或分享口令",
                        placeholder = "粘贴分享口令或视频链接…\n支持抖音/快手/闲鱼/小红书/B站/YouTube/TikTok/X/Instagram/Facebook/Reddit/Vimeo",
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 3,
                        maxLines = 5,
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = onPasteFromClipboard,
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Icon(Icons.Default.ContentPaste, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("粘贴")
                        }

                        OutlinedButton(
                            onClick = onClearInput,
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Icon(Icons.Default.DeleteOutline, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("清空")
                        }

                        LoadingActionButton(
                            text = "提取视频",
                            isLoading = state.isParsing,
                            loadingStateDescription = "正在解析视频链接",
                            onClick = onStartExtract,
                            modifier = Modifier.weight(1f),
                        )
                    }

                    if (state.isParsing && state.stageMessage.isNotBlank()) {
                        Spacer(modifier = Modifier.height(12.dp))
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(4.dp)),
                            color = AccentSky,
                            trackColor = SurfaceVariantDark,
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        AccessibleStatusText(
                            text = state.stageMessage,
                            liveRegionMode = LiveRegionMode.Polite,
                            color = AccentSky,
                            fontSize = 12.sp,
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Keep the result container wrapper mounted so TalkBack reliably announces live-region transitions.
            Box(modifier = Modifier.fillMaxWidth()) {
                when (val res = state.result) {
                    is ExtractResult.Success -> {
                        ResultSuccessCard(
                            video = res.video,
                            elapsedSeconds = state.elapsedSeconds,
                            previewEnabled = state.previewEnabled,
                            downloadState = state.downloadState,
                            onEnablePreview = onEnablePreview,
                            onDisablePreview = onDisablePreview,
                            onDownload = onDownload,
                            onCancelDownload = onCancelDownload,
                            onCopyDirect = { onCopyDirect(res.video.directUrl) },
                            onOpenSaved = onOpenSaved,
                        )
                    }

                    is ExtractResult.NeedsAuth -> {
                        StatusCard(
                            title = "${res.platform} 需要登录或风控验证",
                            message = res.message,
                            accentColor = WarningAmber,
                            liveRegionMode = LiveRegionMode.Polite,
                            actionLabel = "在内置浏览器打开",
                            onAction = { onOpenInteractiveBrowser(res.pageUrl) },
                        )
                    }

                    is ExtractResult.NoVideo -> {
                        StatusCard(
                            title = "未发现视频内容",
                            message = res.message,
                            accentColor = WarningAmber,
                            liveRegionMode = LiveRegionMode.Polite,
                        )
                    }

                    is ExtractResult.Blocked -> {
                        StatusCard(
                            title = "不支持该平台",
                            message = res.message,
                            accentColor = ErrorCoral,
                            liveRegionMode = LiveRegionMode.Assertive,
                        )
                    }

                    is ExtractResult.Failure -> {
                        StatusCard(
                            title = "解析未成功",
                            message = res.message,
                            accentColor = ErrorCoral,
                            liveRegionMode = LiveRegionMode.Assertive,
                            actionLabel = if (res.allowBrowserFallback && !res.pageUrl.isNullOrBlank()) "在内置浏览器打开嗅探" else null,
                            onAction = res.pageUrl?.takeIf { res.allowBrowserFallback }?.let { target -> { onOpenInteractiveBrowser(target) } },
                        )
                    }

                    null -> Unit
                }
            }

            Spacer(modifier = Modifier.height(28.dp))
        }
    }
}

@Composable
internal fun ResultSuccessCard(
    video: ExtractedVideo,
    elapsedSeconds: Double?,
    previewEnabled: Boolean,
    downloadState: DownloadState,
    onEnablePreview: () -> Unit,
    onDisablePreview: () -> Unit,
    onDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onCopyDirect: () -> Unit,
    onOpenSaved: (String) -> Unit,
) {
    val context = LocalContext.current
    val fixture = video.isBenchmarkFixture()
    var previewTrace by remember(video.directUrl) { mutableStateOf<PreviewStartupTrace?>(null) }
    DisposableEffect(video.directUrl) {
        onDispose { previewTrace?.abort() }
    }
    val imageLoader = remember(context) {
        ImageLoader.Builder(context)
            .okHttpClient(HttpClients.default)
            .build()
    }
    DisposableEffect(imageLoader) {
        onDispose { imageLoader.shutdown() }
    }
    val openPreviewFocusRequester = remember { FocusRequester() }
    val closePreviewFocusRequester = remember { FocusRequester() }
    var hasToggledPreview by remember(video.directUrl) { mutableStateOf(false) }

    LaunchedEffect(previewEnabled) {
        if (hasToggledPreview) {
            if (previewEnabled) {
                runCatching { closePreviewFocusRequester.requestFocus() }
            } else {
                runCatching { openPreviewFocusRequester.requestFocus() }
            }
        }
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = SurfaceDark),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            LiveStatusRegion(
                liveRegionMode = LiveRegionMode.Polite,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Surface(shape = RoundedCornerShape(8.dp), color = SurfaceVariantDark) {
                            Text(
                                text = video.platform,
                                color = AccentSky,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            )
                        }
                        Surface(shape = RoundedCornerShape(8.dp), color = SurfaceVariantDark) {
                            Text(
                                text = video.engine,
                                color = SuccessGreen,
                                fontSize = 11.sp,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            )
                        }
                        if (elapsedSeconds != null) {
                            Text(
                                text = "%.1fs".format(elapsedSeconds),
                                color = TextMuted,
                                fontSize = 11.sp,
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                    SectionHeading(
                        text = video.title,
                        color = TextPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )

                    val sizeLabel = video.filesizeBytes?.let { formatBytes(it) } ?: "大小未知"
                    Text(
                        text = "${video.ext.uppercase()} · $sizeLabel",
                        color = TextMuted,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Load ExoPlayer strictly on-demand so preview doesn't compete with download bandwidth / CDN limits.
            if (previewEnabled) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp),
                    horizontalArrangement = Arrangement.End,
                ) {
                    OutlinedButton(
                        onClick = {
                            hasToggledPreview = true
                            onDisablePreview()
                        },
                        modifier = Modifier.focusRequester(closePreviewFocusRequester),
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("关闭预览", fontSize = 12.sp)
                    }
                }
                VideoPreviewPlayer(
                    video = video,
                    previewTrace = previewTrace,
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(16f / 9f)
                        .clip(RoundedCornerShape(12.dp)),
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(16f / 9f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF090E1A)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (!video.thumbnailUrl.isNullOrBlank()) {
                        AsyncImage(
                            model = video.thumbnailUrl,
                            contentDescription = video.title,
                            imageLoader = imageLoader,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color.Black.copy(alpha = 0.42f)),
                        )
                    }
                    Button(
                        onClick = {
                            hasToggledPreview = true
                            if (fixture) {
                                previewTrace?.abort()
                                previewTrace = PreviewStartupTrace()
                            }
                            onEnablePreview()
                        },
                        modifier = Modifier.focusRequester(openPreviewFocusRequester)
                            .then(if (fixture) Modifier.testTag(PREVIEW_PLAY_BUTTON_TAG) else Modifier),
                        shape = RoundedCornerShape(999.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = SurfaceDark.copy(alpha = 0.9f)),
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, tint = AccentSky, modifier = Modifier.size(20.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("点击在线预览", color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            video.downloadUnavailableReason?.let { reason ->
                Text(text = reason, color = TextMuted, fontSize = 12.sp)
                Spacer(modifier = Modifier.height(8.dp))
            }
            val isDownloading = downloadState is DownloadState.Downloading
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (isDownloading) {
                    OutlinedButton(
                        onClick = onCancelDownload,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = ErrorCoral),
                    ) {
                        Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("取消下载", fontWeight = FontWeight.Bold)
                    }
                } else {
                    Button(
                        onClick = onDownload,
                        enabled = video.canDownload,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = SuccessGreen),
                    ) {
                        Icon(Icons.Default.Download, contentDescription = null, tint = BgDark, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(if (video.canDownload) "多线程保存到相册" else "当前资源仅供预览", color = BgDark, fontWeight = FontWeight.Bold)
                    }
                }

                OutlinedButton(
                    onClick = onCopyDirect,
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("复制直链")
                }
            }

            DownloadStatusSection(
                downloadState = downloadState,
                onOpenSaved = onOpenSaved,
            )
        }
    }
}

internal const val PREVIEW_MIN_BUFFER_MS = 10_000
internal const val PREVIEW_MAX_BUFFER_MS = 20_000
internal const val PREVIEW_BUFFER_FOR_PLAYBACK_MS = 500
internal const val PREVIEW_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS = 1_000

internal data class PreviewPlaybackKey(
    val directUrl: String,
    val isHls: Boolean,
    val isDash: Boolean,
    val headers: Map<String, String>,
)

internal fun ExtractedVideo.toPreviewPlaybackKey(): PreviewPlaybackKey = PreviewPlaybackKey(
    directUrl = directUrl,
    isHls = isHls,
    isDash = isDash,
    headers = headers.filterKeys { !it.equals("Cookie", ignoreCase = true) },
)

@OptIn(UnstableApi::class)
internal fun buildPreviewLoadControl(): DefaultLoadControl = DefaultLoadControl.Builder()
    .setBufferDurationsMs(
        PREVIEW_MIN_BUFFER_MS,
        PREVIEW_MAX_BUFFER_MS,
        PREVIEW_BUFFER_FOR_PLAYBACK_MS,
        PREVIEW_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
    )
    .setPrioritizeTimeOverSizeThresholds(true)
    .build()

@OptIn(UnstableApi::class)
@Composable
private fun VideoPreviewPlayer(
    video: ExtractedVideo,
    previewTrace: PreviewStartupTrace?,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val playbackKey = video.toPreviewPlaybackKey()
    val latestDownloadUnavailableReason by rememberUpdatedState(video.downloadUnavailableReason)
    var playbackError by remember(playbackKey) { mutableStateOf<String?>(null) }
    var firstFrameRendered by remember(playbackKey) { mutableStateOf(false) }
    val fixture = video.isBenchmarkFixture()

    val accessibilityManager = remember(context) {
        context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
    }
    var isTouchExplorationEnabled by remember(accessibilityManager) {
        mutableStateOf(accessibilityManager?.isTouchExplorationEnabled == true)
    }

    DisposableEffect(accessibilityManager) {
        val listener = AccessibilityManager.TouchExplorationStateChangeListener { enabled ->
            isTouchExplorationEnabled = enabled
        }
        accessibilityManager?.addTouchExplorationStateChangeListener(listener)
        onDispose {
            accessibilityManager?.removeTouchExplorationStateChangeListener(listener)
        }
    }

    val player = remember(playbackKey, fixture, previewTrace) {
        val playbackClient = HttpClients.playback(playbackKey.directUrl)
        val dataSourceFactory = OkHttpDataSource.Factory(playbackClient)
            .setDefaultRequestProperties(playbackKey.headers)
        ExoPlayer.Builder(context)
            .setLoadControl(buildPreviewLoadControl())
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .build()
            .apply {
                addListener(object : Player.Listener {
                    override fun onRenderedFirstFrame() {
                        if (fixture) firstFrameRendered = true
                        previewTrace?.finish()
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        previewTrace?.abort()
                        playbackError = "预览加载失败 (${error.errorCodeName})。" +
                            (latestDownloadUnavailableReason ?: "可以尝试重新解析或下载，结果以实际下载为准。")
                    }
                })
                val mediaItem = MediaItem.Builder().setUri(playbackKey.directUrl).apply {
                    when {
                        playbackKey.isDash -> setMimeType("application/dash+xml")
                        playbackKey.isHls -> setMimeType("application/x-mpegURL")
                    }
                }.build()
                setMediaItem(mediaItem)
                prepare()
                playWhenReady = true
            }
    }

    DisposableEffect(lifecycleOwner, player) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                player.pause()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            previewTrace?.abort()
            lifecycleOwner.lifecycle.removeObserver(observer)
            player.release()
        }
    }

    val fixtureSemantics = if (fixture) {
        Modifier.testTag(VIDEO_PREVIEW_PLAYER_TAG).semantics {
            when {
                playbackError != null -> contentDescription = "$PREVIEW_PLAYBACK_ERROR_DESC: $playbackError"
                firstFrameRendered -> contentDescription = PREVIEW_FIRST_FRAME_DESC
            }
        }
    } else {
        Modifier
    }
    Box(modifier = modifier.then(fixtureSemantics).background(Color.Black)) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                PlayerView(ctx).apply {
                    this.player = player
                    useController = true
                    controllerShowTimeoutMs = PreviewAccessibilityPolicy.controllerShowTimeoutMs(isTouchExplorationEnabled)
                    controllerHideOnTouch = PreviewAccessibilityPolicy.controllerHideOnTouch(isTouchExplorationEnabled)
                    if (isTouchExplorationEnabled) {
                        showController()
                    }
                }
            },
            update = { view ->
                view.player = player
                view.controllerShowTimeoutMs = PreviewAccessibilityPolicy.controllerShowTimeoutMs(isTouchExplorationEnabled)
                view.controllerHideOnTouch = PreviewAccessibilityPolicy.controllerHideOnTouch(isTouchExplorationEnabled)
                val hasError = playbackError != null
                view.importantForAccessibility = PreviewAccessibilityPolicy.playerImportantForAccessibility(hasError)
                if (hasError) {
                    view.hideController()
                } else if (isTouchExplorationEnabled) {
                    view.showController()
                }
            },
            onRelease = { view ->
                view.player = null
            },
        )
        playbackError?.let { errMsg ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.78f))
                    .padding(16.dp)
                    .semantics {
                        liveRegion = LiveRegionMode.Assertive
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = errMsg,
                    color = WarningAmber,
                    fontSize = 12.sp,
                )
            }
        }
    }
}

private fun copyToClipboard(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("video_url", text))
}
