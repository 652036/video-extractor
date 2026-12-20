package com.videoextractor.app.ui

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.tracing.Trace
import coil.compose.AsyncImage
import com.videoextractor.app.BuildConfig
import com.videoextractor.app.R
import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.download.DownloadService
import com.videoextractor.app.model.DownloadState
import com.videoextractor.app.model.ExtractResult
import com.videoextractor.app.model.ExtractedVideo
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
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
        // Always balance beginAsyncSection. The benchmark separately requires a rendered frame.
        finish()
    }
}

private fun ExtractedVideo.isBenchmarkFixture(): Boolean =
    BuildConfig.ALLOW_LOOPBACK_FIXTURES && engine == "local-fixture"

@kotlin.OptIn(ExperimentalLayoutApi::class)
@Composable
fun MainScreen(viewModel: ExtractorViewModel) {
    val state by viewModel.state.collectAsState()
    val appUpdateState by viewModel.appUpdateState.collectAsState()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val snackbarHostState = remember { SnackbarHostState() }

    DisposableEffect(lifecycleOwner, context, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.setDownloadNotificationsEnabled(
                    DownloadService.areDownloadNotificationsEnabled(context),
                )
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        viewModel.setDownloadNotificationsEnabled(
            granted && DownloadService.areDownloadNotificationsEnabled(context),
        )
        // Start download regardless; Foreground Service still runs even if notification is denied.
        viewModel.downloadCurrent()
    }

    val storagePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            viewModel.setDownloadNotificationsEnabled(
                DownloadService.areDownloadNotificationsEnabled(context),
            )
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
        viewModel.setDownloadNotificationsEnabled(
            DownloadService.areDownloadNotificationsEnabled(context),
        )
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

    AppUpdateDialog(
        state = appUpdateState,
        onDismiss = viewModel::dismissUpdateCheck,
        onOpenLink = { url ->
            viewModel.dismissUpdateCheck()
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (_: ActivityNotFoundException) {
                viewModel.showToast("当前设备无法打开 GitHub 链接")
            }
        },
    )

    var imageInput by remember(state.inputText) { mutableStateOf<String?>(null) }
    imageInput?.let { input ->
        ImageDialog(input, onDismiss = { imageInput = null }, onCopy = { copyToClipboard(context, it) })
    }

    var audioInput by remember(state.inputText) { mutableStateOf<String?>(null) }
    audioInput?.let { input ->
        AudioDialog(input, onDismiss = { audioInput = null }, onCopy = { copyToClipboard(context, it) })
    }

    MainScreenContent(
        state = state,
        onExtractImages = {
            viewModel.disablePreview()
            imageInput = state.inputText
        },
        onExtractAudio = {
            viewModel.disablePreview()
            audioInput = state.inputText
        },
        snackbarHostState = snackbarHostState,
        onClearLocalCookies = { viewModel.clearLocalCookies() },
        onCheckForUpdates = viewModel::checkForUpdates,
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
                viewModel.showToast("已粘贴剪贴板内容")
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
        onOpenNotificationSettings = {
            if (!openAppNotificationSettings(context)) {
                viewModel.showToast("无法打开通知设置，请在系统设置中开启通知权限")
            }
        },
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
    onCheckForUpdates: () -> Unit = {},
    onInputChanged: (String) -> Unit = {},
    onPasteFromClipboard: () -> Unit = {},
    onClearInput: () -> Unit = {},
    onStartExtract: () -> Unit = {},
    onExtractImages: () -> Unit = {},
    onExtractAudio: () -> Unit = {},
    onEnablePreview: () -> Unit = {},
    onDisablePreview: () -> Unit = {},
    onDownload: () -> Unit = {},
    onCancelDownload: () -> Unit = {},
    onOpenNotificationSettings: () -> Unit = {},
    onCopyDirect: (String) -> Unit = {},
    onOpenSaved: (String) -> Unit = {},
    onOpenInteractiveBrowser: (String) -> Unit = {},
) {
    var actionsExpanded by remember { mutableStateOf(false) }
    val urlFieldFocusRequester = remember { FocusRequester() }
    var clearAnnouncement by remember { mutableStateOf("") }
    val colors = MaterialTheme.colorScheme

    LaunchedEffect(
        state.inputText,
        state.isParsing,
        state.result,
        state.downloadState,
        state.snackbarMessage,
    ) {
        if (
            state.inputText.isNotEmpty() ||
            state.isParsing ||
            state.result != null ||
            state.downloadState is DownloadState.Downloading ||
            !state.snackbarMessage.isNullOrBlank()
        ) {
            clearAnnouncement = ""
        }
    }
    Scaffold(
        modifier = if (BuildConfig.ALLOW_LOOPBACK_FIXTURES) {
            Modifier.semantics { testTagsAsResourceId = true }
        } else {
            Modifier
        },
        containerColor = colors.background,
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .consumeWindowInsets(padding)
                .padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Image(
                    painter = painterResource(R.drawable.ic_launcher_foreground),
                    contentDescription = null,
                    modifier = Modifier.size(44.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(colorResource(R.color.ic_launcher_background)),
                )
                Spacer(modifier = Modifier.width(4.dp))
                SectionHeading(
                    text = stringResource(R.string.app_name),
                    modifier = Modifier.weight(1f),
                    color = colors.onBackground,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                )
                Box {
                    IconButton(onClick = { actionsExpanded = true }) {
                        Icon(Icons.Filled.MoreVert, contentDescription = "更多操作", tint = colors.onBackground)
                    }
                    DropdownMenu(
                        expanded = actionsExpanded,
                        onDismissRequest = { actionsExpanded = false },
                    ) {
                        DropdownMenuItem(
                            text = { Text("检查更新") },
                            onClick = {
                                actionsExpanded = false
                                onCheckForUpdates()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("清除登录态") },
                            onClick = {
                                actionsExpanded = false
                                onClearLocalCookies()
                            },
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))
            LabeledOutlinedTextField(
                value = state.inputText,
                onValueChange = {
                    clearAnnouncement = ""
                    onInputChanged(it)
                },
                label = "视频、图片链接或分享口令",
                placeholder = "粘贴分享口令或链接",
                modifier = Modifier.fillMaxWidth(),
                maxLines = 4,
                leadingIcon = {
                    Icon(Icons.Default.Link, contentDescription = null, tint = colors.onSurfaceVariant)
                },
                trailingIcon = if (state.inputText.isNotEmpty() || state.result != null) {
                    {
                        IconButton(
                            onClick = {
                                val wasDownloading = state.downloadState is DownloadState.Downloading
                                onClearInput()
                                clearAnnouncement = if (wasDownloading) "" else "已清空链接"
                                runCatching { urlFieldFocusRequester.requestFocus() }
                            },
                        ) {
                            Icon(Icons.Default.Close, contentDescription = "清空", tint = colors.onSurface)
                        }
                    }
                } else {
                    null
                },
                textFieldModifier = Modifier.focusRequester(urlFieldFocusRequester),
            )

            Spacer(modifier = Modifier.height(10.dp))
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                TextButton(
                    onClick = {
                        clearAnnouncement = ""
                        onPasteFromClipboard()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurfaceVariant),
                ) {
                    Icon(Icons.Default.ContentPaste, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("粘贴")
                }
                LoadingActionButton(
                    text = "提取图片",
                    isLoading = false,
                    enabled = !state.isParsing,
                    onClick = onExtractImages,
                )
                LoadingActionButton(
                    text = "提取音频",
                    isLoading = false,
                    enabled = !state.isParsing,
                    onClick = onExtractAudio,
                )
                LoadingActionButton(
                    text = "提取视频",
                    isLoading = state.isParsing,
                    loadingStateDescription = "正在解析视频链接",
                    onClick = {
                        clearAnnouncement = ""
                        onStartExtract()
                    },
                    border = BorderStroke(1.25.dp, colors.primary),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color.Transparent,
                        disabledContainerColor = colors.surfaceVariant,
                    ),
                    textColor = colors.primary,
                )
            }

            val politeAnnouncement = when {
                state.isParsing && state.stageMessage.isNotBlank() -> state.stageMessage
                else -> when (val res = state.result) {
                    is ExtractResult.Success -> "提取成功，${res.video.platform}，${res.video.title}"
                    is ExtractResult.NeedsAuth -> "${res.platform} 需要登录或风控验证，${res.message}"
                    is ExtractResult.NoVideo -> "未发现视频内容，${res.message}"
                    is ExtractResult.Blocked, is ExtractResult.Failure -> ""
                    null -> if (state.snackbarMessage.isNullOrBlank()) clearAnnouncement else ""
                }
            }
            val assertiveAnnouncement = if (!state.isParsing) {
                when (val res = state.result) {
                    is ExtractResult.Blocked -> "不支持该平台，${res.message}"
                    is ExtractResult.Failure -> "解析未成功，${res.message}"
                    else -> ""
                }
            } else {
                ""
            }

            // Keep polite and assertive announcers persistently mounted so TalkBack announces
            // parsing stage changes and extraction outcomes without moving focus.
            MountedLiveAnnouncer(
                announcement = politeAnnouncement,
                liveRegionMode = LiveRegionMode.Polite,
            )
            MountedLiveAnnouncer(
                announcement = assertiveAnnouncement,
                liveRegionMode = LiveRegionMode.Assertive,
            )

            if (state.isParsing && state.stageMessage.isNotBlank()) {
                Spacer(modifier = Modifier.height(10.dp))
                AccessibleLinearProgress(
                    contentDescription = "视频解析进度",
                    stateDescription = state.stageMessage,
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)),
                    color = colors.primary,
                    trackColor = colors.surfaceVariant,
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = state.stageMessage,
                    color = colors.primary,
                    fontSize = 13.sp,
                )
            }

            if (state.result != null) {
                Spacer(modifier = Modifier.height(16.dp))
                HorizontalDivider(color = colors.outlineVariant)
                Spacer(modifier = Modifier.height(16.dp))
            }

            // Keep the result container wrapper mounted alongside the persistent announcers.
            Box(modifier = Modifier.fillMaxWidth()) {
                when (val res = state.result) {
                    is ExtractResult.Success -> {
                        ResultSuccessCard(
                            video = res.video,
                            previewEnabled = state.previewEnabled,
                            downloadState = state.downloadState,
                            downloadNotificationsEnabled = state.downloadNotificationsEnabled,
                            onEnablePreview = onEnablePreview,
                            onDisablePreview = onDisablePreview,
                            onDownload = onDownload,
                            onCancelDownload = onCancelDownload,
                            onOpenNotificationSettings = onOpenNotificationSettings,
                            onCopyDirect = { onCopyDirect(res.video.directUrl) },
                            onOpenSaved = onOpenSaved,
                        )
                    }

                    is ExtractResult.NeedsAuth -> {
                        StatusCard(
                            title = "${res.platform} 需要登录或风控验证",
                            message = res.message,
                            accentColor = colors.tertiary,
                            liveRegionMode = null,
                            actionLabel = "在内置浏览器打开",
                            onAction = { onOpenInteractiveBrowser(res.pageUrl) },
                        )
                    }

                    is ExtractResult.NoVideo -> {
                        StatusCard(
                            title = "未发现视频内容",
                            message = res.message,
                            accentColor = colors.tertiary,
                            liveRegionMode = null,
                        )
                    }

                    is ExtractResult.Blocked -> {
                        StatusCard(
                            title = "不支持该平台",
                            message = res.message,
                            accentColor = colors.error,
                            liveRegionMode = null,
                        )
                    }

                    is ExtractResult.Failure -> {
                        StatusCard(
                            title = "解析未成功",
                            message = res.message,
                            accentColor = colors.error,
                            liveRegionMode = null,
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
    previewEnabled: Boolean,
    downloadState: DownloadState,
    downloadNotificationsEnabled: Boolean = true,
    onEnablePreview: () -> Unit,
    onDisablePreview: () -> Unit,
    onDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onOpenNotificationSettings: () -> Unit = {},
    onCopyDirect: () -> Unit,
    onOpenSaved: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val fixture = video.isBenchmarkFixture()
    var previewTrace by remember(video.directUrl) { mutableStateOf<PreviewStartupTrace?>(null) }
    DisposableEffect(video.directUrl) {
        onDispose { previewTrace?.abort() }
    }
    val openPreviewFocusRequester = remember { FocusRequester() }
    val closePreviewFocusRequester = remember { FocusRequester() }
    var previewFocusRequestId by remember(video.directUrl) { mutableIntStateOf(0) }
    var expectedPreviewEnabled by remember(video.directUrl) { mutableStateOf<Boolean?>(null) }
    val currentPreviewEnabled by rememberUpdatedState(previewEnabled)

    LaunchedEffect(video.directUrl, previewFocusRequestId) {
        val requestId = previewFocusRequestId
        val targetPreviewEnabled = expectedPreviewEnabled ?: return@LaunchedEffect
        val matched = try {
            withTimeoutOrNull(PREVIEW_FOCUS_REQUEST_TIMEOUT_MS) {
                snapshotFlow { currentPreviewEnabled }.first { it == targetPreviewEnabled }
            } != null
        } finally {
            if (previewFocusRequestId == requestId) {
                expectedPreviewEnabled = null
            }
        }
        if (matched) {
            if (targetPreviewEnabled) {
                runCatching { closePreviewFocusRequester.requestFocus() }
            } else {
                runCatching { openPreviewFocusRequester.requestFocus() }
            }
        }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(Icons.Default.CheckCircle, contentDescription = null, tint = colors.primary)
                SectionHeading(text = "提取成功", color = colors.onBackground, fontSize = 18.sp)
            }
            if (previewEnabled) {
                TextButton(
                    onClick = {
                        expectedPreviewEnabled = false
                        previewFocusRequestId += 1
                        onDisablePreview()
                    },
                    modifier = Modifier.focusRequester(closePreviewFocusRequester),
                ) {
                    Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("关闭预览")
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))
        val previewModifier = Modifier
            .fillMaxWidth()
            .aspectRatio(16f / 9f)
            .clip(RoundedCornerShape(16.dp))

        // The player starts only after a tap, so fetching a stream does not delay extraction.
        if (previewEnabled) {
            VideoPreviewPlayer(video, previewTrace, previewModifier)
        } else {
            Box(
                modifier = previewModifier.background(colors.surfaceVariant),
                contentAlignment = Alignment.Center,
            ) {
                if (!video.thumbnailUrl.isNullOrBlank()) {
                    AsyncImage(
                        model = video.thumbnailUrl,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                Button(
                    onClick = {
                        expectedPreviewEnabled = true
                        previewFocusRequestId += 1
                        if (fixture) {
                            previewTrace?.abort()
                            previewTrace = PreviewStartupTrace()
                        }
                        onEnablePreview()
                    },
                    modifier = Modifier.focusRequester(openPreviewFocusRequester)
                        .then(if (fixture) Modifier.testTag(PREVIEW_PLAY_BUTTON_TAG) else Modifier),
                ) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(22.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("在线播放", fontWeight = FontWeight.SemiBold)
                }
            }
        }

        Spacer(modifier = Modifier.height(14.dp))
        SectionHeading(
            text = video.title,
            color = colors.onBackground,
            fontSize = 20.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        val sizeLabel = video.filesizeBytes?.let { formatBytes(it) } ?: "大小未知"
        Text(
            text = "${video.platform} · ${video.ext.uppercase()} · $sizeLabel",
            color = colors.onSurfaceVariant,
            fontSize = 13.sp,
            modifier = Modifier.padding(top = 4.dp),
        )

        Spacer(modifier = Modifier.height(16.dp))
        video.downloadUnavailableReason?.let { reason ->
            Text(text = reason, color = colors.onSurfaceVariant, fontSize = 13.sp)
            Spacer(modifier = Modifier.height(8.dp))
        }
        val isDownloading = downloadState is DownloadState.Downloading
        OutlinedButton(
            onClick = if (isDownloading) onCancelDownload else onDownload,
            enabled = isDownloading || video.canDownload,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            colors = if (isDownloading) {
                ButtonDefaults.outlinedButtonColors(contentColor = colors.error)
            } else {
                ButtonDefaults.outlinedButtonColors()
            },
            border = if (isDownloading) {
                ButtonDefaults.outlinedButtonBorder(enabled = true)
            } else {
                BorderStroke(1.25.dp, if (video.canDownload) colors.primary else colors.outlineVariant)
            },
        ) {
            Icon(
                imageVector = if (isDownloading) Icons.Default.Close else Icons.Default.Download,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = when {
                    isDownloading -> "取消下载"
                    video.canDownload -> "保存到相册"
                    else -> "当前资源仅供预览"
                },
                fontWeight = FontWeight.SemiBold,
            )
        }

        DownloadStatusSection(
            downloadState = downloadState,
            onOpenSaved = onOpenSaved,
            notificationsEnabled = downloadNotificationsEnabled,
            onOpenNotificationSettings = onOpenNotificationSettings,
        )
        TextButton(
            onClick = onCopyDirect,
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurfaceVariant),
        ) {
            Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text("复制直链")
        }
    }
}

internal const val PREVIEW_FOCUS_REQUEST_TIMEOUT_MS = 500L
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
    var videoSize by remember(playbackKey) { mutableStateOf(VideoSize.UNKNOWN) }
    var playbackSpeed by remember(playbackKey) { mutableStateOf(1f) }
    var isFullscreen by remember(playbackKey) { mutableStateOf(false) }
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
        val playbackCallFactory: Call.Factory = HttpClients.playbackCallFactory(playbackKey.directUrl)
        val dataSourceFactory = OkHttpDataSource.Factory(playbackCallFactory)
            .setDefaultRequestProperties(playbackKey.headers)
        ExoPlayer.Builder(context)
            .setLoadControl(buildPreviewLoadControl())
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .build()
            .apply {
                addListener(object : Player.Listener {
                    override fun onVideoSizeChanged(size: VideoSize) {
                        videoSize = size
                    }

                    override fun onPlaybackParametersChanged(parameters: PlaybackParameters) {
                        playbackSpeed = parameters.speed
                    }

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
    VideoPlaybackDisplay(
        player = player,
        videoSize = videoSize,
        speed = playbackSpeed,
        isFullscreen = isFullscreen,
        isTouchExplorationEnabled = isTouchExplorationEnabled,
        playbackError = playbackError,
        onSpeedChange = player::setPlaybackSpeed,
        onFullscreenChange = { isFullscreen = it },
        modifier = modifier.then(fixtureSemantics),
    )
}

private fun copyToClipboard(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("video_url", text))
}

internal fun openAppNotificationSettings(context: Context): Boolean {
    val extraFlags = if (context !is Activity) Intent.FLAG_ACTIVITY_NEW_TASK else 0
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val notifIntent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            addFlags(extraFlags)
        }
        if (runCatching { context.startActivity(notifIntent) }.isSuccess) {
            return true
        }
    }
    val detailsIntent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null),
    ).apply {
        addFlags(extraFlags)
    }
    return runCatching { context.startActivity(detailsIntent) }.isSuccess
}
