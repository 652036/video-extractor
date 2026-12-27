package com.videoextractor.app.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.download.MediaDownloader
import com.videoextractor.app.engine.AudioError
import com.videoextractor.app.engine.AudioExtractor
import com.videoextractor.app.engine.AudioSource
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val AUDIO_PREVIEW_ERROR_STATUS = "无法在线试听，可直接点击保存音频"

internal interface AudioPreviewPlayer {
    val playbackState: Int
    var playWhenReady: Boolean
    fun setMediaUrl(url: String)
    fun prepare()
    fun pause()
    fun seekTo(positionMs: Long)
    fun release()
    fun addListener(listener: Player.Listener)
}

private class ExoAudioPreviewPlayer(
    private val player: ExoPlayer,
) : AudioPreviewPlayer {
    override val playbackState: Int
        get() = player.playbackState

    override var playWhenReady: Boolean
        get() = player.playWhenReady
        set(value) {
            player.playWhenReady = value
        }

    override fun setMediaUrl(url: String) {
        player.setMediaItem(MediaItem.fromUri(url))
    }

    override fun prepare() {
        player.prepare()
    }

    override fun pause() {
        player.pause()
    }

    override fun seekTo(positionMs: Long) {
        player.seekTo(positionMs)
    }

    override fun release() {
        player.release()
    }

    override fun addListener(listener: Player.Listener) {
        player.addListener(listener)
    }
}

@OptIn(UnstableApi::class)
internal fun buildAudioPreviewPlayer(
    context: Context,
    source: AudioSource,
    loadControl: LoadControl = buildPreviewLoadControl(),
): ExoPlayer {
    val factory = OkHttpDataSource.Factory(HttpClients.playbackCallFactory(source.url)).apply {
        if (source.headers.isNotEmpty()) {
            setDefaultRequestProperties(source.headers)
        }
    }
    return ExoPlayer.Builder(context)
        .setLoadControl(loadControl)
        .setMediaSourceFactory(DefaultMediaSourceFactory(factory))
        .build()
}

@OptIn(UnstableApi::class)
internal class AudioPreviewController(
    private val onPlayingChanged: (Boolean) -> Unit,
    private val onError: (String) -> Unit,
    private val createLoadControl: () -> LoadControl = ::buildPreviewLoadControl,
    private val playerFactory: (AudioSource, LoadControl) -> AudioPreviewPlayer,
) {
    private var player: AudioPreviewPlayer? = null
    private var activeSourceUrl: String? = null
    private var playing: Boolean = false

    fun toggle(source: AudioSource) {
        if (playing) {
            player?.pause()
            playing = false
            onPlayingChanged(false)
            return
        }

        val existing = player
        if (existing != null && activeSourceUrl == source.url) {
            runCatching {
                if (existing.playbackState == Player.STATE_ENDED) {
                    existing.seekTo(0L)
                }
                existing.playWhenReady = true
                playing = true
                onPlayingChanged(true)
            }.onFailure {
                release()
                onError(AUDIO_PREVIEW_ERROR_STATUS)
            }
            return
        }

        if (existing != null) {
            release()
        }

        var created: AudioPreviewPlayer? = null
        runCatching {
            val loadControl = createLoadControl()
            val instance = playerFactory(source, loadControl)
            created = instance
            player = instance
            activeSourceUrl = source.url
            instance.addListener(
                object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (player !== instance) return
                        if (playbackState == Player.STATE_ENDED) {
                            playing = false
                            onPlayingChanged(false)
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        if (player !== instance) return
                        release()
                        onError(AUDIO_PREVIEW_ERROR_STATUS)
                    }
                },
            )
            instance.setMediaUrl(source.url)
            instance.prepare()
            if (player === instance) {
                instance.playWhenReady = true
                playing = true
                onPlayingChanged(true)
            }
        }.onFailure {
            if (player === created) {
                release()
            } else {
                created?.release()
                playing = false
                onPlayingChanged(false)
            }
            onError(AUDIO_PREVIEW_ERROR_STATUS)
        }
    }

    fun release() {
        val current = player
        player = null
        activeSourceUrl = null
        playing = false
        current?.release()
        onPlayingChanged(false)
    }
}

internal fun saveAudio(context: Context, file: File, source: AudioSource) {
    val safeExt = source.extension.ifBlank { "m4a" }
    val name = "Audio_${UUID.randomUUID()}.$safeExt"
    val target = MediaDownloader.openOutputStream(context, name, source.mime)
        ?: throw IOException("无法创建音乐目录文件")
    try {
        target.stream.use { out ->
            FileInputStream(file).use { input ->
                input.copyTo(out, bufferSize = 64 * 1024)
            }
        }
        MediaDownloader.markMediaStoreComplete(context, target, source.mime)
    } catch (failure: Exception) {
        target.cleanup()
        throw failure
    }
}

@OptIn(UnstableApi::class)
@Composable
internal fun AudioDialog(
    input: String,
    onDismiss: () -> Unit,
    onCopy: (String) -> Unit,
    extractAudio: suspend (Context, String) -> AudioSource = { ctx, url ->
        AudioExtractor.extract(ctx, url)
    },
    downloadAudio: suspend (Context, AudioSource, (String) -> Unit) -> File = { ctx, src, onStage ->
        AudioExtractor.downloadToAudioFile(ctx, src, onStage)
    },
    saveAudioFile: suspend (Context, File, AudioSource) -> Unit = { ctx, file, src ->
        withContext(Dispatchers.IO) { saveAudio(ctx, file, src) }
    },
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var source by remember(input) { mutableStateOf<AudioSource?>(null) }
    var isLoading by remember(input) { mutableStateOf(true) }
    var statusMessage by remember(input) { mutableStateOf("正在解析音频…") }
    var errorMessage by remember(input) { mutableStateOf<String?>(null) }
    var feedbackAnnouncement by remember(input) { mutableStateOf("") }
    var feedbackEventId by remember(input) { mutableIntStateOf(0) }
    var saving by remember { mutableStateOf(false) }
    var playing by remember(input) { mutableStateOf(false) }
    val previewController = remember(input) {
        AudioPreviewController(
            onPlayingChanged = { playing = it },
            onError = { message ->
                statusMessage = ""
                errorMessage = message
            },
            playerFactory = { current, loadControl ->
                ExoAudioPreviewPlayer(buildAudioPreviewPlayer(context, current, loadControl))
            },
        )
    }

    DisposableEffect(input) {
        onDispose {
            previewController.release()
        }
    }

    LaunchedEffect(input) {
        isLoading = true
        errorMessage = null
        feedbackAnnouncement = ""
        statusMessage = "正在解析音频…"
        try {
            val extracted = extractAudio(context, input)
            source = extracted
            val modeLabel = if (extracted.isAudioOnly) "纯音频直链" else "将从 MP4 无损抽取 AAC 音轨 (.m4a)"
            statusMessage = "${extracted.platform} · ${extracted.extension.uppercase()} · $modeLabel"
        } catch (e: CancellationException) {
            throw e
        } catch (e: AudioError) {
            statusMessage = ""
            errorMessage = e.message.orEmpty().ifBlank { "音频解析失败，请检查链接或网络" }
        } catch (_: Exception) {
            statusMessage = ""
            errorMessage = "音频解析失败，请检查链接或网络"
        } finally {
            isLoading = false
        }
    }

    fun togglePreview() {
        val current = source ?: return
        errorMessage = null
        previewController.toggle(current)
    }

    fun save() {
        val current = source ?: return
        if (saving) return
        saving = true
        errorMessage = null
        feedbackAnnouncement = ""
        statusMessage = "正在提取并保存音频…"
        scope.launch {
            var tempFile: File? = null
            try {
                tempFile = downloadAudio(context, current) { stage ->
                    statusMessage = stage
                }
                saveAudioFile(context, tempFile, current)
                val savedMsg = "已保存至音乐目录 Music/VideoExtractor"
                statusMessage = savedMsg
                feedbackAnnouncement = savedMsg
                feedbackEventId += 1
            } catch (e: CancellationException) {
                throw e
            } catch (e: AudioError) {
                statusMessage = ""
                errorMessage = e.message.orEmpty().ifBlank { "保存失败，请检查存储权限和剩余空间" }
            } catch (_: Exception) {
                statusMessage = ""
                errorMessage = "保存失败，请检查存储权限和剩余空间"
            } finally {
                tempFile?.delete()
                saving = false
            }
        }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            save()
        } else {
            statusMessage = ""
            errorMessage = "需要存储权限才能保存音频"
        }
    }

    AudioDialogContent(
        source = source,
        isLoading = isLoading,
        saving = saving,
        playing = playing,
        statusMessage = statusMessage,
        errorMessage = errorMessage,
        feedbackAnnouncement = feedbackAnnouncement,
        feedbackEventId = feedbackEventId,
        onDismiss = onDismiss,
        onTogglePreview = ::togglePreview,
        onCopy = { url ->
            onCopy(url)
            val copiedMsg = "已复制音频直链"
            errorMessage = null
            statusMessage = copiedMsg
            feedbackAnnouncement = copiedMsg
            feedbackEventId += 1
        },
        onSave = {
            val storage = Manifest.permission.WRITE_EXTERNAL_STORAGE
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
                ContextCompat.checkSelfPermission(context, storage) != PackageManager.PERMISSION_GRANTED
            ) {
                permission.launch(storage)
            } else {
                save()
            }
        },
    )
}

@Composable
internal fun AudioDialogContent(
    source: AudioSource?,
    isLoading: Boolean,
    saving: Boolean,
    playing: Boolean,
    statusMessage: String,
    errorMessage: String? = null,
    feedbackAnnouncement: String = "",
    feedbackEventId: Int = 0,
    onDismiss: () -> Unit = {},
    onTogglePreview: () -> Unit = {},
    onCopy: (String) -> Unit = {},
    onSave: () -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    var announcedFeedback by remember { mutableStateOf("") }
    LaunchedEffect(feedbackEventId, feedbackAnnouncement) {
        if (feedbackEventId > 0 && feedbackAnnouncement.isNotBlank()) {
            if (announcedFeedback == feedbackAnnouncement) {
                announcedFeedback = ""
                withFrameNanos { }
            }
            announcedFeedback = feedbackAnnouncement
        } else {
            announcedFeedback = ""
        }
    }

    val controlsEnabled = source != null && !isLoading && !saving
    val useMountedAnnouncerForStatus = feedbackEventId > 0 &&
        feedbackAnnouncement.isNotBlank() &&
        statusMessage == feedbackAnnouncement

    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = {
            SectionHeading(
                text = source?.title?.ifBlank { "提取音频" } ?: "提取音频",
                fontSize = 20.sp,
            )
        },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (isLoading) {
                    AccessibleLinearProgress(
                        contentDescription = "音频解析进度",
                        stateDescription = statusMessage.ifBlank { "正在解析音频…" },
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)),
                        color = colors.primary,
                        trackColor = colors.surfaceVariant,
                    )
                }
                MountedLiveAnnouncer(
                    announcement = announcedFeedback,
                    liveRegionMode = LiveRegionMode.Polite,
                )
                if (!errorMessage.isNullOrBlank()) {
                    AccessibleStatusText(
                        text = errorMessage,
                        liveRegionMode = LiveRegionMode.Assertive,
                        color = colors.error,
                        fontSize = 13.sp,
                    )
                } else if (statusMessage.isNotBlank()) {
                    if (useMountedAnnouncerForStatus) {
                        Text(
                            text = statusMessage,
                            color = colors.onSurface,
                            fontSize = 13.sp,
                        )
                    } else {
                        AccessibleStatusText(
                            text = statusMessage,
                            liveRegionMode = LiveRegionMode.Polite,
                            color = colors.onSurface,
                            fontSize = 13.sp,
                        )
                    }
                }
                if (source?.isAudioOnly == true) {
                    TextButton(
                        onClick = onTogglePreview,
                        enabled = controlsEnabled,
                        modifier = Modifier.semantics {
                            stateDescription = if (playing) "正在试听" else "未播放"
                        },
                    ) {
                        Text(if (playing) "停止试听" else "试听音频")
                    }
                }
                TextButton(
                    onClick = { source?.let { onCopy(it.url) } },
                    enabled = controlsEnabled,
                ) {
                    Text("复制音频直链")
                }
            }
        },
        confirmButton = {
            LoadingActionButton(
                text = "保存音频",
                isLoading = saving,
                enabled = source != null && !isLoading,
                loadingStateDescription = "正在提取并保存音频",
                onClick = onSave,
            )
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !saving) {
                Text("关闭")
            }
        },
    )
}
