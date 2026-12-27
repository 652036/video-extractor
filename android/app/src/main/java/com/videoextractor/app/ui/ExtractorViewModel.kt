package com.videoextractor.app.ui

import android.app.Application
import android.webkit.CookieManager
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.videoextractor.app.core.AppUpdate
import com.videoextractor.app.core.GitHubAppUpdates
import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.BuildConfig
import com.videoextractor.app.core.UrlUtils
import com.videoextractor.app.download.DownloadBus
import com.videoextractor.app.download.DownloadService
import com.videoextractor.app.download.MediaDownloader
import com.videoextractor.app.engine.ExtractionUrlPolicy
import com.videoextractor.app.engine.MediaVerifier
import com.videoextractor.app.engine.SniffHelper
import com.videoextractor.app.engine.VideoExtractorEngine
import com.videoextractor.app.model.DownloadState
import com.videoextractor.app.model.ExtractResult
import com.videoextractor.app.model.ExtractedVideo
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Dns
import org.json.JSONException

data class ExtractorUiState(
    val inputText: String = "",
    val isParsing: Boolean = false,
    val stageMessage: String = "",
    val elapsedSeconds: Double? = null,
    val result: ExtractResult? = null,
    val downloadState: DownloadState = DownloadState.Idle,
    val downloadNotificationsEnabled: Boolean = true,
    val previewEnabled: Boolean = false,
    val interactiveBrowserUrl: String? = null,
    val snackbarMessage: String? = null,
)

internal sealed interface AppUpdateState {
    data object Idle : AppUpdateState
    data object Checking : AppUpdateState
    data object UpToDate : AppUpdateState
    data object Unavailable : AppUpdateState
    data class Available(val update: AppUpdate) : AppUpdateState
}

class ExtractorViewModel internal constructor(
    application: Application,
    private val extractAction: suspend (String, (String) -> Unit) -> ExtractResult,
    observeDownloads: Boolean,
    private val checkForUpdate: suspend () -> AppUpdate? = GitHubAppUpdates::check,
    private val webViewDns: Dns? = null,
    private val cancelDownloadAction: (Boolean) -> Unit = { emitCancelled ->
        DownloadService.cancel(
            application.applicationContext,
            emitCancelledState = emitCancelled,
        )
    },
    private val cleanupStaleTempFilesAction: () -> Unit = {
        MediaDownloader.cleanupStaleTempFiles(application.applicationContext)
    },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val cleanupScope: CoroutineScope? = null,
    private val flushCookiesAction: () -> Unit = {
        CookieManager.getInstance().flush()
    },
    private val clearCookiesAction: ((Boolean) -> Unit) -> Unit = { onComplete ->
        CookieManager.getInstance().removeAllCookies { removed ->
            onComplete(removed)
        }
    },
) : AndroidViewModel(application) {
    constructor(application: Application) : this(
        application = application,
        extractAction = VideoExtractorEngine(application.applicationContext)::extract,
        observeDownloads = true,
    )

    private val _state = MutableStateFlow(ExtractorUiState())
    val state: StateFlow<ExtractorUiState> = _state.asStateFlow()
    private val _appUpdateState = MutableStateFlow<AppUpdateState>(AppUpdateState.Idle)
    internal val appUpdateState = _appUpdateState.asStateFlow()

    private var parseJob: Job? = null
    internal var openBrowserJob: Job? = null
    internal var cookieFlushJob: Job? = null
    internal var clearCookiesFlushJob: Job? = null
    private var updateCheckJob: Job? = null

    init {
        if (observeDownloads) {
            // Sync live background download state from DownloadService so progress survives
            // app switching, screen lock, and Activity recreation.
            viewModelScope.launch {
                DownloadBus.state.collect { dlState ->
                    _state.update { cur ->
                        val shouldRestore = !cur.isParsing &&
                            cur.result == null &&
                            cur.inputText.isBlank() &&
                            dlState !is DownloadState.Idle
                        val restoredResult = if (shouldRestore) {
                            DownloadBus.activeVideo.value?.let { ExtractResult.Success(it) }
                        } else {
                            cur.result
                        }
                        cur.copy(
                            result = restoredResult,
                            downloadState = dlState,
                        )
                    }
                }
            }
        }
    }

    fun onInputChanged(text: String) {
        _state.update { it.copy(inputText = text) }
    }

    internal fun checkForUpdates() {
        if (_appUpdateState.value == AppUpdateState.Checking) return
        _appUpdateState.value = AppUpdateState.Checking
        updateCheckJob = viewModelScope.launch {
            _appUpdateState.value = try {
                val update = checkForUpdate()
                if (update == null) AppUpdateState.UpToDate else AppUpdateState.Available(update)
            } catch (_: IOException) {
                AppUpdateState.Unavailable
            } catch (_: JSONException) {
                AppUpdateState.Unavailable
            }
        }
    }

    internal fun dismissUpdateCheck() {
        updateCheckJob?.cancel()
        _appUpdateState.value = AppUpdateState.Idle
    }

    fun enablePreview() {
        _state.update { it.copy(previewEnabled = true) }
    }

    fun disablePreview() {
        _state.update { it.copy(previewEnabled = false) }
    }

    internal fun loadBenchmarkFixture(video: ExtractedVideo) {
        if (!BuildConfig.ALLOW_LOOPBACK_FIXTURES) return
        parseJob?.cancel()
        openBrowserJob?.cancel()
        _state.update {
            it.copy(
                inputText = video.directUrl,
                isParsing = false,
                stageMessage = "",
                elapsedSeconds = 0.0,
                result = ExtractResult.Success(video),
                previewEnabled = false,
            )
        }
    }

    fun clearInput() {
        parseJob?.cancel()
        openBrowserJob?.cancel()
        val wasDownloading = _state.value.downloadState is DownloadState.Downloading ||
            DownloadBus.state.value is DownloadState.Downloading
        if (wasDownloading) {
            cancelDownloadAction(false)
        } else {
            DownloadBus.resetIfNotDownloading()
            (cleanupScope ?: viewModelScope).launch(ioDispatcher) {
                cleanupStaleTempFilesAction()
            }
        }
        _state.update {
            it.copy(
                inputText = "",
                isParsing = false,
                stageMessage = "",
                elapsedSeconds = null,
                result = null,
                previewEnabled = false,
                downloadState = DownloadState.Idle,
                snackbarMessage = if (wasDownloading) "已取消未完成的下载并清理临时文件" else it.snackbarMessage,
            )
        }
    }

    fun onSharedTextReceived(sharedText: String) {
        if (sharedText.isBlank()) return
        parseJob?.cancel()
        openBrowserJob?.cancel()
        _state.update {
            it.copy(
                inputText = sharedText.trim(),
                isParsing = false,
                stageMessage = "",
                elapsedSeconds = null,
                result = null,
                previewEnabled = false,
                snackbarMessage = "已接收分享链接",
            )
        }
    }

    fun startExtract() {
        val raw = _state.value.inputText.trim()
        if (raw.isEmpty()) {
            _state.update {
                it.copy(result = ExtractResult.Failure("请先粘贴分享口令或视频链接"))
            }
            return
        }
        parseJob?.cancel()
        openBrowserJob?.cancel()
        if (_state.value.downloadState !is DownloadState.Downloading) {
            DownloadBus.resetIfNotDownloading()
        }
        val startMs = System.currentTimeMillis()
        _state.update {
            it.copy(
                isParsing = true,
                stageMessage = "正在识别链接…",
                elapsedSeconds = null,
                result = null,
                previewEnabled = false,
            )
        }

        parseJob = viewModelScope.launch {
            val outcome = try {
                extractAction(raw) { stage ->
                    _state.update { it.copy(stageMessage = stage) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ExtractResult.Failure("解析遇到网络或页面响应错误，请稍后重试")
            }
            val elapsed = (System.currentTimeMillis() - startMs) / 1000.0
            _state.update {
                it.copy(
                    isParsing = false,
                    stageMessage = "",
                    elapsedSeconds = elapsed,
                    result = outcome,
                    previewEnabled = false,
                )
            }
        }
    }

    fun downloadCurrent() {
        if (_state.value.downloadState is DownloadState.Downloading ||
            DownloadBus.state.value is DownloadState.Downloading
        ) {
            return
        }
        val video = (_state.value.result as? ExtractResult.Success)?.video ?: return
        video.downloadUnavailableReason?.let {
            showToast(it)
            return
        }
        // Release ExoPlayer preview before downloading so it doesn't compete for bandwidth or CDN slots.
        _state.update { it.copy(previewEnabled = false) }
        DownloadService.start(getApplication<Application>().applicationContext, video)
    }

    fun cancelDownload() {
        DownloadService.cancel(getApplication<Application>().applicationContext)
        _state.update {
            it.copy(
                downloadState = DownloadState.Cancelled(),
                snackbarMessage = "已取消下载并清理临时文件",
            )
        }
    }

    fun setDownloadNotificationsEnabled(enabled: Boolean) {
        _state.update { it.copy(downloadNotificationsEnabled = enabled) }
    }

    fun openInteractiveBrowser(targetUrl: String? = null) {
        val url = targetUrl ?: run {
            val extracted = UrlUtils.extractUrl(_state.value.inputText)?.let(UrlUtils::upgradeKnownPlatformHttp)
            if (extracted == null) {
                null
            } else {
                if (!UrlUtils.isHttpsUrl(extracted)) {
                    showToast("仅支持 HTTPS 链接")
                    return
                }
                SniffHelper.buildSniffTargetUrl(UrlUtils.normalizeCanonicalUrl(extracted))
            }
        }
        if (url.isNullOrBlank()) {
            showToast("请先输入有效链接")
            return
        }
        if (!UrlUtils.isHttpsUrl(url)) {
            showToast("仅支持 HTTPS 链接")
            return
        }
        UrlUtils.checkBlocked(url)?.let { blocked ->
            openBrowserJob?.cancel()
            _state.update {
                it.copy(
                    interactiveBrowserUrl = null,
                    result = ExtractResult.Blocked(blocked),
                )
            }
            return
        }
        openBrowserJob?.cancel()
        openBrowserJob = viewModelScope.launch {
            val dnsBlocked = withContext(ioDispatcher) {
                SniffHelper.checkWebViewUrlBlockedWithDns(url, webViewDns ?: HttpClients.webViewProxy.dns)
            }
            if (dnsBlocked != null) {
                _state.update {
                    it.copy(
                        interactiveBrowserUrl = null,
                        result = ExtractResult.Blocked(dnsBlocked),
                    )
                }
            } else {
                _state.update { it.copy(interactiveBrowserUrl = url) }
            }
        }
    }

    private fun flushCookiesAsync() {
        cookieFlushJob?.cancel()
        cookieFlushJob = viewModelScope.launch(ioDispatcher) {
            try {
                flushCookiesAction()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // ignore background cookie flush failures
            }
        }
    }

    fun closeInteractiveBrowser(reExtractAfterClose: Boolean = false) {
        openBrowserJob?.cancel()
        flushCookiesAsync()
        HttpClients.invalidateCookieCache()
        _state.update { it.copy(interactiveBrowserUrl = null) }
        if (reExtractAfterClose && _state.value.inputText.isNotBlank()) {
            startExtract()
        }
    }

    fun onInteractiveVideoCaptured(video: ExtractedVideo) {
        parseJob?.cancel()
        openBrowserJob?.cancel()
        flushCookiesAsync()
        HttpClients.invalidateCookieCache()
        if (_state.value.downloadState !is DownloadState.Downloading) {
            DownloadBus.resetIfNotDownloading()
        }
        _state.update {
            it.copy(
                interactiveBrowserUrl = null,
                isParsing = true,
                stageMessage = "正在检查捕获的视频地址…",
                result = null,
                previewEnabled = false,
            )
        }
        parseJob = viewModelScope.launch {
            val checked = withContext(ioDispatcher) { MediaVerifier.verify(ExtractResult.Success(video)) }
            _state.update { it.copy(isParsing = false, stageMessage = "", result = checked) }
        }
    }

    fun clearLocalCookies() {
        HttpClients.invalidateCookieCache()
        try {
            clearCookiesAction {
                HttpClients.invalidateCookieCache()
                clearCookiesFlushJob = viewModelScope.launch {
                    try {
                        withContext(ioDispatcher) {
                            flushCookiesAction()
                        }
                        showToast("已清除本地 WebView 登录 Cookie")
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Throwable) {
                        showToast("清除 Cookie 失败")
                    }
                }
            }
        } catch (_: Throwable) {
            HttpClients.invalidateCookieCache()
            showToast("清除 Cookie 失败")
        }
    }

    fun showToast(msg: String) {
        _state.update { it.copy(snackbarMessage = msg) }
    }

    fun clearSnackbar() {
        _state.update { it.copy(snackbarMessage = null) }
    }

    @VisibleForTesting
    internal fun setStateForTesting(state: ExtractorUiState) {
        _state.value = state
    }
}
