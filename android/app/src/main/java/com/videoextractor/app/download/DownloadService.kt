package com.videoextractor.app.download

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.view.accessibility.AccessibilityManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.videoextractor.app.MainActivity
import com.videoextractor.app.VideoExtractorApp
import com.videoextractor.app.model.DownloadState
import com.videoextractor.app.model.ExtractedVideo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Shared state bus between [DownloadService] and UI so background download progress
 * survives app switching, screen lock, and Activity recreation.
 */
object DownloadBus {
    private val _state = MutableStateFlow<DownloadState>(DownloadState.Idle)
    val state: StateFlow<DownloadState> = _state.asStateFlow()

    private val _activeVideo = MutableStateFlow<ExtractedVideo?>(null)
    val activeVideo: StateFlow<ExtractedVideo?> = _activeVideo.asStateFlow()

    internal val currentGen = AtomicLong(0L)

    private val stateLock = Any()
    private val publishLock = Any()
    private var activeJobGen: Long = -1L
    private var activeJob: Job? = null

    internal fun setActive(video: ExtractedVideo?, state: DownloadState) {
        synchronized(stateLock) {
            _activeVideo.value = video
            _state.value = state
        }
    }

    internal fun updateStateIfGen(gen: Long, state: DownloadState) {
        synchronized(stateLock) {
            if (currentGen.get() == gen) {
                _state.value = state
            }
        }
    }

    internal fun registerActiveJob(gen: Long, job: Job): Boolean {
        val registered = synchronized(stateLock) {
            if (currentGen.get() != gen) {
                false
            } else {
                activeJobGen = gen
                activeJob = job
                true
            }
        }
        if (!registered) {
            job.cancel()
        }
        return registered
    }

    internal fun clearActiveJob(job: Job) {
        synchronized(stateLock) {
            if (activeJob === job) {
                activeJob = null
                activeJobGen = -1L
            }
        }
    }

    internal fun cancelActiveDownload(
        emitCancelledState: Boolean,
        pendingQueue: ConcurrentHashMap<Long, ExtractedVideo>,
    ): DownloadService.CancelResult {
        val jobToCancel: Job?
        val result: DownloadService.CancelResult
        synchronized(stateLock) {
            val active = _activeVideo.value
            val cancelGen = currentGen.incrementAndGet()
            pendingQueue.clear()
            if (emitCancelledState) {
                _activeVideo.value = active
                _state.value = DownloadState.Cancelled()
            } else {
                _activeVideo.value = null
                _state.value = DownloadState.Idle
            }
            jobToCancel = if (activeJobGen in 0L until cancelGen) {
                val job = activeJob
                activeJob = null
                activeJobGen = -1L
                job
            } else {
                null
            }
            result = DownloadService.CancelResult(
                generation = cancelGen,
                cancelledTitle = active?.title,
            )
        }
        jobToCancel?.cancel()
        return result
    }

    internal fun startNewGeneration(
        video: ExtractedVideo,
        pendingQueue: ConcurrentHashMap<Long, ExtractedVideo>,
    ): Long {
        val prevJobToCancel: Job?
        val gen: Long
        synchronized(stateLock) {
            gen = currentGen.incrementAndGet()
            pendingQueue[gen] = video
            _activeVideo.value = video
            _state.value = DownloadState.Downloading(-1f, 0L, -1L, 0L, 1, "正在启动后台下载…")
            prevJobToCancel = if (activeJobGen in 0L until gen) {
                val job = activeJob
                activeJob = null
                activeJobGen = -1L
                job
            } else {
                null
            }
        }
        prevJobToCancel?.cancel()
        return gen
    }

    internal fun timeoutCurrentGeneration(
        pendingQueue: ConcurrentHashMap<Long, ExtractedVideo>,
        errorMessage: String,
    ): Job? {
        val jobToCancel: Job?
        synchronized(stateLock) {
            val isDownloading = _state.value is DownloadState.Downloading
            if (!isDownloading && activeJob == null) {
                return null
            }
            if (isDownloading) {
                _state.value = DownloadState.Failed(errorMessage)
            }
            currentGen.incrementAndGet()
            pendingQueue.clear()
            jobToCancel = activeJob
            activeJob = null
            activeJobGen = -1L
        }
        jobToCancel?.cancel()
        return jobToCancel
    }

    internal fun publishIfGenActive(gen: Long, publish: () -> Unit): Boolean = synchronized(publishLock) {
        if (currentGen.get() != gen) return false
        publish()
        currentGen.get() == gen
    }

    fun resetIfNotDownloading() {
        synchronized(stateLock) {
            if (_state.value !is DownloadState.Downloading) {
                _activeVideo.value = null
                _state.value = DownloadState.Idle
            }
        }
    }
}

/**
 * Coordinates download generations, cancellation/join ordering, and service stop decisions
 * so [DownloadService] behavior can be verified deterministically in JVM unit tests.
 */
internal class DownloadCoordinator(
    private val scope: CoroutineScope,
    private val pendingQueue: ConcurrentHashMap<Long, ExtractedVideo>,
    private val onEnsureForeground: (title: String, text: String) -> Unit,
    private val onStartForeground: (title: String, text: String, progressPercent: Int) -> Unit,
    private val onProgressNotification: (title: String, progress: DownloadState.Downloading) -> Unit,
    private val onStopForegroundAndSelf: (startId: Int) -> Unit,
    private val onPostDone: (title: String, displayName: String, uriStr: String) -> Unit,
    private val onPostFailed: (title: String, error: String) -> Unit,
    private val downloader: suspend (
        ExtractedVideo,
        (DownloadState.Downloading) -> Unit,
        (() -> Unit) -> Boolean,
    ) -> DownloadState,
) {
    internal constructor(
        scope: CoroutineScope,
        pendingQueue: ConcurrentHashMap<Long, ExtractedVideo>,
        onEnsureForeground: (title: String, text: String) -> Unit,
        onStartForeground: (title: String, text: String, progressPercent: Int) -> Unit,
        onProgressNotification: (title: String, progress: DownloadState.Downloading) -> Unit,
        onStopForegroundAndSelf: (startId: Int) -> Unit,
        onPostDone: (title: String, displayName: String, uriStr: String) -> Unit,
        onPostFailed: (title: String, error: String) -> Unit,
        downloader: suspend (ExtractedVideo, (DownloadState.Downloading) -> Unit) -> DownloadState,
    ) : this(
        scope = scope,
        pendingQueue = pendingQueue,
        onEnsureForeground = onEnsureForeground,
        onStartForeground = onStartForeground,
        onProgressNotification = onProgressNotification,
        onStopForegroundAndSelf = onStopForegroundAndSelf,
        onPostDone = onPostDone,
        onPostFailed = onPostFailed,
        downloader = { video, onProgress, _ -> downloader(video, onProgress) },
    )

    @Volatile
    internal var activeJob: Job? = null
        private set

    fun handleCancel(
        startId: Int,
        preAdvancedGen: Long = -1L,
        onCancelled: () -> Unit = {},
    ): Job? {
        val prevJob: Job?
        val cancelGen = if (preAdvancedGen < 0L) {
            prevJob = activeJob
            DownloadBus.cancelActiveDownload(
                emitCancelledState = false,
                pendingQueue = pendingQueue,
            ).generation
        } else {
            if (DownloadBus.currentGen.get() != preAdvancedGen) {
                // A newer download generation was already requested after cancel(context).
                return null
            }
            prevJob = activeJob
            preAdvancedGen
        }

        onEnsureForeground("视频提取", "正在取消下载…")
        prevJob?.cancel()
        return scope.launch {
            prevJob?.cancelAndJoin()
            if (activeJob === prevJob) {
                activeJob = null
            }
            if (DownloadBus.currentGen.get() == cancelGen) {
                onStopForegroundAndSelf(startId)
                onCancelled()
            }
        }
    }

    fun handleStart(startId: Int, gen: Long): Job? {
        val video = pendingQueue.remove(gen)
        if (video == null || gen != DownloadBus.currentGen.get()) {
            onEnsureForeground("视频提取", "准备完成")
            if (activeJob?.isActive != true && pendingQueue.isEmpty()) {
                onStopForegroundAndSelf(startId)
            }
            return null
        }

        val prevJob = activeJob
        prevJob?.cancel()
        onStartForeground(video.title, "正在连接服务器…", -1)

        val newJob = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (prevJob != null) {
                    prevJob.cancel()
                    withContext(NonCancellable) { prevJob.join() }
                }
                coroutineContext.ensureActive()
                if (DownloadBus.currentGen.get() != gen) return@launch

                val result = downloader(
                    video,
                    { p ->
                        if (!isActive || DownloadBus.currentGen.get() != gen) return@downloader
                        DownloadBus.updateStateIfGen(gen, p)
                        onProgressNotification(video.title, p)
                    },
                    { publish -> DownloadBus.publishIfGenActive(gen, publish) },
                )
                if (DownloadBus.currentGen.get() == gen) {
                    DownloadBus.updateStateIfGen(gen, result)
                    when (result) {
                        is DownloadState.Saved -> onPostDone(video.title, result.displayName, result.uriString)
                        is DownloadState.Failed -> onPostFailed(video.title, result.error)
                        else -> Unit
                    }
                }
            } catch (_: CancellationException) {
                if (DownloadBus.currentGen.get() == gen) {
                    DownloadBus.setActive(null, DownloadState.Idle)
                }
            } finally {
                coroutineContext[Job]?.let { DownloadBus.clearActiveJob(it) }
                if (activeJob === coroutineContext[Job]) {
                    activeJob = null
                }
                if (DownloadBus.currentGen.get() == gen) {
                    onStopForegroundAndSelf(startId)
                }
            }
        }
        if (!DownloadBus.registerActiveJob(gen, newJob)) {
            return null
        }
        activeJob = newJob
        if (!newJob.start() && newJob.isCompleted && activeJob === newJob) {
            activeJob = null
        }
        return newJob
    }

    fun handleTimeout(startId: Int, onScheduleRecovery: (Job?) -> Unit) {
        handleTimeoutJobs(startId) { priorJobs ->
            val priorJob = when (priorJobs.size) {
                0 -> null
                1 -> priorJobs[0]
                else -> scope.launch {
                    for (job in priorJobs) {
                        runCatching { job.join() }
                    }
                }
            }
            onScheduleRecovery(priorJob)
        }
    }

    internal fun handleTimeoutJobs(startId: Int, onScheduleRecovery: (List<Job>) -> Unit) {
        val prevJob = activeJob
        activeJob = null
        val busJob = DownloadBus.timeoutCurrentGeneration(
            pendingQueue = pendingQueue,
            errorMessage = "系统限制后台服务时长，下载已暂停，请重新下载",
        )
        val distinctJobs = buildList {
            if (prevJob != null) add(prevJob)
            if (busJob != null && busJob !== prevJob) add(busJob)
        }
        distinctJobs.forEach { it.cancel() }
        onScheduleRecovery(distinctJobs)
        onStopForegroundAndSelf(startId)
    }

    fun cancelActive() {
        val job = activeJob
        job?.let { DownloadBus.clearActiveJob(it) }
        job?.cancel()
    }
}

/**
 * Adaptive throttle for download progress notifications so TalkBack users can focus
 * and activate the notification cancel action without constant focus resets.
 */
internal class DownloadNotificationThrottle {
    companion object {
        const val DEFAULT_INTERVAL_MS = 2000L
        const val TALKBACK_INTERVAL_MS = 5000L
    }

    private var lastNotifyMs: Long = 0L
    private var lastStage: String? = null
    private var hasNotified: Boolean = false

    @Synchronized
    fun reset() {
        lastNotifyMs = 0L
        lastStage = null
        hasNotified = false
    }

    @Synchronized
    fun shouldNotify(
        nowMs: Long,
        progressPercent: Int,
        stage: String,
        isTouchExplorationEnabled: Boolean,
    ): Boolean {
        val intervalMs = if (isTouchExplorationEnabled) TALKBACK_INTERVAL_MS else DEFAULT_INTERVAL_MS
        val stageChanged = !hasNotified || stage != lastStage
        val completed = progressPercent >= 100
        val intervalElapsed = nowMs - lastNotifyMs >= intervalMs
        if (stageChanged || completed || intervalElapsed) {
            lastNotifyMs = nowMs
            lastStage = stage
            hasNotified = true
            return true
        }
        return false
    }
}

/**
 * Foreground Service keeping video downloads alive in the background with a real-time
 * progress notification (percentage, speed MB/s, thread count, and Cancel action).
 */
class DownloadService : Service() {
    internal data class CancelResult(
        val generation: Long,
        val cancelledTitle: String?,
    )

    companion object {
        private const val CHANNEL_PROGRESS = "video_extractor_progress"
        private const val CHANNEL_DONE = "video_extractor_done"
        private const val NOTIF_PROGRESS_ID = 1001
        private const val NOTIF_DONE_ID = 1002

        const val ACTION_START = "com.videoextractor.app.action.DOWNLOAD_START"
        const val ACTION_CANCEL = "com.videoextractor.app.action.DOWNLOAD_CANCEL"
        private const val EXTRA_DOWNLOAD_GEN = "extra_download_gen"

        internal val pendingQueue = ConcurrentHashMap<Long, ExtractedVideo>()

        internal fun cancelSynchronously(emitCancelledState: Boolean = true): CancelResult {
            // Advance generation, update bus state, and cancel any active in-process download job synchronously.
            return DownloadBus.cancelActiveDownload(
                emitCancelledState = emitCancelledState,
                pendingQueue = pendingQueue,
            )
        }

        fun start(context: Context, video: ExtractedVideo) {
            video.downloadUnavailableReason?.let { reason ->
                // Reject preview-only results before starting a foreground service or
                // disturbing an existing download. The downloader checks this again.
                if (DownloadBus.state.value !is DownloadState.Downloading) {
                    DownloadBus.setActive(video, DownloadState.Failed(reason))
                }
                return
            }
            val gen = DownloadBus.startNewGeneration(video, pendingQueue)
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_DOWNLOAD_GEN, gen)
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                pendingQueue.remove(gen)
                if (DownloadBus.currentGen.get() == gen) {
                    DownloadBus.setActive(null, DownloadState.Failed("无法启动后台下载服务：${e.message ?: "请保持前台重试"}"))
                }
            }
        }

        fun areDownloadNotificationsEnabled(context: Context): Boolean {
            if (!appNotificationsEnabled(context)) return false
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            // A channel is absent until the service creates it on the first download.
            return listOf(CHANNEL_PROGRESS, CHANNEL_DONE).none { id ->
                manager.getNotificationChannel(id)?.importance == NotificationManager.IMPORTANCE_NONE
            }
        }

        private fun appNotificationsEnabled(context: Context): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) return false
            }
            return NotificationManagerCompat.from(context).areNotificationsEnabled()
        }

        fun cancel(context: Context, emitCancelledState: Boolean = true) {
            val result = cancelSynchronously(emitCancelledState)
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_CANCEL
                putExtra(EXTRA_DOWNLOAD_GEN, result.generation)
            }
            runCatching { context.startService(intent) }
        }
    }

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        val gen = DownloadBus.currentGen.get()
        DownloadBus.updateStateIfGen(gen, DownloadState.Failed("下载异常：${throwable.message ?: "未知错误"}"))
        stopForegroundCompat()
        stopSelf()
    }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + exceptionHandler)
    private val notificationThrottle = DownloadNotificationThrottle()
    private var isInForeground = false

    private val coordinator by lazy {
        DownloadCoordinator(
            scope = serviceScope,
            pendingQueue = pendingQueue,
            onEnsureForeground = { title, text ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !isInForeground) {
                    startForegroundCompat(buildProgressNotification(title, text, -1))
                }
            },
            onStartForeground = { title, text, progressPercent ->
                notificationThrottle.reset()
                startForegroundCompat(buildProgressNotification(title, text, progressPercent))
            },
            onProgressNotification = { title, p ->
                val pct = if (p.progress >= 0f) (p.progress * 100).toInt().coerceIn(0, 100) else -1
                if (notificationThrottle.shouldNotify(
                        android.os.SystemClock.elapsedRealtime(), pct, p.stage, isTouchExplorationEnabled(),
                    )
                ) {
                    val speed = if (p.speedBytesPerSec > 0L) " · ${formatSpeed(p.speedBytesPerSec)}" else ""
                    val size = if (p.totalBytes > 0L) {
                        "${formatBytes(p.bytesRead)} / ${formatBytes(p.totalBytes)}"
                    } else {
                        formatBytes(p.bytesRead)
                    }
                    safeNotify(NOTIF_PROGRESS_ID, buildProgressNotification(title, "${p.stage} · $size$speed", pct))
                }
            },
            onStopForegroundAndSelf = { startId ->
                stopForegroundCompat()
                stopSelf(startId)
            },
            onPostDone = { title, displayName, uriStr ->
                postDoneNotification(title, displayName, uriStr)
            },
            onPostFailed = { title, error ->
                postFailedNotification(title, error)
            },
            downloader = { video, onProgress, publishIfAllowed ->
                MediaDownloader.downloadToGallery(
                    context = applicationContext,
                    video = video,
                    onProgress = onProgress,
                    publishIfAllowed = publishIfAllowed,
                )
            },
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                val preAdvancedGen = intent.getLongExtra(EXTRA_DOWNLOAD_GEN, -1L)
                if (preAdvancedGen < 0L) {
                    val result = cancelSynchronously()
                    coordinator.handleCancel(startId, result.generation) {
                        postCancelledNotification(result.cancelledTitle)
                    }
                } else {
                    coordinator.handleCancel(startId, preAdvancedGen)
                }
                return START_NOT_STICKY
            }

            ACTION_START -> {
                val gen = intent.getLongExtra(EXTRA_DOWNLOAD_GEN, -1L)
                coordinator.handleStart(startId = startId, gen = gen)
            }

            else -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !isInForeground) {
                    startForegroundCompat(buildProgressNotification("视频提取", "待机", -1))
                }
                stopForegroundCompat()
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        coordinator.handleTimeoutJobs(startId) { priorJobs ->
            VideoExtractorApp.scheduleRecoveryAfter(applicationContext, priorJobs)
        }
    }

    override fun onDestroy() {
        coordinator.cancelActive()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_PROGRESS_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIF_PROGRESS_ID, notification)
        }
        isInForeground = true
    }

    private fun stopForegroundCompat() {
        isInForeground = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        } else {
            @Suppress("DEPRECATION")
            runCatching { stopForeground(true) }
        }
        runCatching { notifyManager().cancel(NOTIF_PROGRESS_ID) }
    }

    private fun safeNotify(id: Int, notification: Notification) {
        // Android filters each channel separately. A blocked progress channel must not
        // suppress a completion notification (and vice versa).
        if (!appNotificationsEnabled(this)) return
        runCatching { notifyManager().notify(id, notification) }
    }

    private fun ensureChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = notifyManager()
            val progressCh = NotificationChannel(
                CHANNEL_PROGRESS,
                "视频下载进度",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "后台视频下载实时进度"
                setShowBadge(false)
            }
            val doneCh = NotificationChannel(
                CHANNEL_DONE,
                "视频下载结果",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "视频下载完成或失败通知"
            }
            nm.createNotificationChannel(progressCh)
            nm.createNotificationChannel(doneCh)
        }
    }

    internal fun buildProgressNotification(title: String, text: String, progressPercent: Int): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val cancelIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, DownloadService::class.java).apply { action = ACTION_CANCEL },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title.take(40))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .setProgress(100, progressPercent.coerceAtLeast(0), progressPercent < 0)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "取消下载", cancelIntent)
            .build()
    }

    private fun postDoneNotification(title: String, displayName: String, uriStr: String) {
        val targetIntent = if (uriStr.startsWith("content://")) {
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(uriStr), "video/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            // Avoid FileUriExposedException on Android 7-9 for legacy file:// URIs
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
        }
        val pi = PendingIntent.getActivity(
            this,
            2,
            targetIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = NotificationCompat.Builder(this, CHANNEL_DONE)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("下载完成 · 已存入相册")
            .setContentText("$title ($displayName)")
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        safeNotify(NOTIF_DONE_ID, notif)
    }

    internal fun buildMainActivityPendingIntent(requestCode: Int): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    internal fun buildFailedNotification(title: String, error: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_DONE)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle("下载失败：$title")
            .setContentText(error)
            .setAutoCancel(true)
            .setContentIntent(buildMainActivityPendingIntent(3))
            .build()
    }

    internal fun buildCancelledNotification(title: String?): Notification {
        val body = if (!title.isNullOrBlank()) {
            "已取消「${title.take(30)}」的下载并清理临时文件"
        } else {
            "已取消下载并清理临时文件"
        }
        return NotificationCompat.Builder(this, CHANNEL_DONE)
            .setSmallIcon(android.R.drawable.ic_menu_close_clear_cancel)
            .setContentTitle("下载已取消")
            .setContentText(body)
            .setAutoCancel(true)
            .setContentIntent(buildMainActivityPendingIntent(4))
            .build()
    }

    private fun postFailedNotification(title: String, error: String) {
        safeNotify(NOTIF_DONE_ID, buildFailedNotification(title, error))
    }

    private fun postCancelledNotification(title: String?) {
        safeNotify(NOTIF_DONE_ID, buildCancelledNotification(title))
    }

    private fun isTouchExplorationEnabled(): Boolean {
        val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        return am?.isTouchExplorationEnabled == true
    }

    private fun notifyManager(): NotificationManager =
        getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        if (bytes < 1024 * 1024) return "%.1f KB".format(bytes / 1024.0)
        return "%.1f MB".format(bytes / 1024.0 / 1024.0)
    }

    private fun formatSpeed(bps: Long): String {
        if (bps < 1024) return "$bps B/s"
        if (bps < 1024 * 1024) return "%.0f KB/s".format(bps / 1024.0)
        return "%.1f MB/s".format(bps / 1024.0 / 1024.0)
    }
}
