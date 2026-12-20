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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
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
internal fun AudioDialog(input: String, onDismiss: () -> Unit, onCopy: (String) -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var source by remember { mutableStateOf<AudioSource?>(null) }
    var status by remember { mutableStateOf("正在解析音频…") }
    var saving by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(false) }
    var player by remember { mutableStateOf<ExoPlayer?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            player?.release()
            player = null
        }
    }

    LaunchedEffect(input) {
        try {
            val extracted = AudioExtractor.extract(context, input)
            source = extracted
            val modeLabel = if (extracted.isAudioOnly) "纯音频直链" else "将从 MP4 无损抽取 AAC 音轨 (.m4a)"
            status = "${extracted.platform} · ${extracted.extension.uppercase()} · $modeLabel"
        } catch (e: CancellationException) {
            throw e
        } catch (e: AudioError) {
            status = e.message.orEmpty()
        } catch (_: Exception) {
            status = "音频解析失败，请检查链接或网络"
        }
    }

    fun togglePreview() {
        val current = source ?: return
        if (playing) {
            player?.stop()
            player?.release()
            player = null
            playing = false
            return
        }
        runCatching {
            val factory = OkHttpDataSource.Factory(HttpClients.playbackCallFactory(current.url)).apply {
                if (current.headers.isNotEmpty()) {
                    setDefaultRequestProperties(current.headers)
                }
            }
            val exo = ExoPlayer.Builder(context)
                .setMediaSourceFactory(DefaultMediaSourceFactory(factory))
                .build()
            exo.setMediaItem(MediaItem.fromUri(current.url))
            exo.prepare()
            exo.playWhenReady = true
            player = exo
            playing = true
        }.onFailure {
            status = "无法在线试听，可直接点击保存音频"
        }
    }

    fun save() {
        val current = source ?: return
        if (saving) return
        saving = true
        scope.launch {
            var tempFile: File? = null
            try {
                tempFile = AudioExtractor.downloadToAudioFile(context, current) { stage ->
                    status = stage
                }
                withContext(Dispatchers.IO) { saveAudio(context, tempFile, current) }
                status = "已保存至音乐目录 Music/VideoExtractor"
            } catch (e: CancellationException) {
                throw e
            } catch (e: AudioError) {
                status = e.message.orEmpty()
            } catch (_: Exception) {
                status = "保存失败，请检查存储权限和剩余空间"
            } finally {
                tempFile?.delete()
                saving = false
            }
        }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) save() else status = "需要存储权限才能保存音频"
    }

    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(source?.title ?: "提取音频") },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(status, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                source?.let { current ->
                    if (current.isAudioOnly) {
                        TextButton(onClick = ::togglePreview, enabled = !saving) {
                            Text(if (playing) "停止试听" else "试听音频")
                        }
                    }
                    TextButton(onClick = {
                        onCopy(current.url)
                        status = "已复制音频直链"
                    }) {
                        Text("复制音频直链")
                    }
                }
            }
        },
        confirmButton = {
            if (source != null) {
                LoadingActionButton(
                    text = "保存音频",
                    isLoading = saving,
                    loadingStateDescription = "正在提取并保存音频",
                    onClick = {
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
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !saving) { Text("关闭") }
        },
    )
}
