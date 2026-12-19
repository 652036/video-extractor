package com.videoextractor.app.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.videoextractor.app.download.MediaDownloader
import com.videoextractor.app.engine.ImageError
import com.videoextractor.app.engine.ImageExtractor
import com.videoextractor.app.engine.ImageFile
import com.videoextractor.app.engine.ImagePage
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun saveImage(context: Context, image: ImageFile) {
    val name = "Image_${UUID.randomUUID()}.${image.extension}"
    val target = MediaDownloader.openOutputStream(context, name, image.mime)
        ?: throw IOException("无法创建相册文件")
    try {
        target.stream.use { it.write(image.bytes) }
        MediaDownloader.markMediaStoreComplete(context, target, image.mime)
    } catch (failure: Exception) {
        target.cleanup()
        throw failure
    }
}

@Composable
internal fun ImageDialog(input: String, onDismiss: () -> Unit, onCopy: (String) -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var page by remember { mutableStateOf<ImagePage?>(null) }
    var index by remember { mutableStateOf(0) }
    var image by remember(index) { mutableStateOf<ImageFile?>(null) }
    var status by remember(index) { mutableStateOf("正在读取图片…") }
    var saving by remember { mutableStateOf(false) }
    LaunchedEffect(index) {
        try {
            val source = page ?: withContext(Dispatchers.IO) { ImageExtractor.extract(input) }
            page = source
            val file = source.direct ?: withContext(Dispatchers.IO) { ImageExtractor.load(source.urls[index]) }
            image = file
            status = "${file.extension.uppercase()} · ${file.width} × ${file.height}"
        } catch (e: CancellationException) {
            throw e
        } catch (e: ImageError) {
            status = e.message.orEmpty()
        } catch (_: Exception) {
            status = "图片读取失败，请检查链接或网络"
        }
    }

    fun save() {
        val file = image ?: return
        if (saving) return
        saving = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { saveImage(context, file) }
                status = "已保存至相册 Pictures/VideoExtractor"
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                status = "保存失败，请检查相册权限和剩余空间"
            } finally {
                saving = false
            }
        }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) save() else status = "需要存储权限才能保存图片到相册"
    }
    val count = page?.urls?.size ?: 0
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(if (count > 0) "图片 ${index + 1} / $count" else "提取图片") },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                image?.let {
                    Image(
                        bitmap = it.preview.asImageBitmap(),
                        contentDescription = "第 ${index + 1} 张图片预览",
                        modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp),
                    )
                }
                Text(status, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                if (count > 1) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(onClick = { index-- }, enabled = index > 0 && !saving) { Text("上一张") }
                        TextButton(onClick = { index++ }, enabled = index + 1 < count && !saving) { Text("下一张") }
                    }
                }
                image?.let { file ->
                    TextButton(onClick = {
                        onCopy(file.url)
                        status = "已复制图片直链"
                    }) { Text("复制图片直链") }
                }
            }
        },
        confirmButton = {
            if (image != null) {
                LoadingActionButton("保存图片", isLoading = saving, onClick = {
                    val storage = Manifest.permission.WRITE_EXTERNAL_STORAGE
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
                        ContextCompat.checkSelfPermission(context, storage) != PackageManager.PERMISSION_GRANTED
                    ) {
                        permission.launch(storage)
                    } else {
                        save()
                    }
                })
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !saving) { Text("关闭") } },
    )
}
