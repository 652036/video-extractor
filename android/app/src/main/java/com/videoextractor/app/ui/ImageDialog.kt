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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal const val IMAGE_PAGINATION_FOCUS_TIMEOUT_MS = 500L

private enum class PaginationFocusTarget {
    PREVIOUS,
    NEXT,
}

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
internal fun ImageDialog(
    input: String,
    onDismiss: () -> Unit,
    onCopy: (String) -> Unit,
    extractPage: suspend (String) -> ImagePage = { url ->
        withContext(Dispatchers.IO) { ImageExtractor.extract(url) }
    },
    loadImage: suspend (String) -> ImageFile = { url ->
        withContext(Dispatchers.IO) { ImageExtractor.load(url) }
    },
    saveImageFile: suspend (Context, ImageFile) -> Unit = { ctx, file ->
        withContext(Dispatchers.IO) { saveImage(ctx, file) }
    },
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var page by remember(input) { mutableStateOf<ImagePage?>(null) }
    var index by remember(input) { mutableIntStateOf(0) }
    var image by remember(input, index) { mutableStateOf<ImageFile?>(null) }
    var isLoading by remember(input, index) { mutableStateOf(true) }
    var statusMessage by remember(input, index) { mutableStateOf("正在读取图片…") }
    var errorMessage by remember(input, index) { mutableStateOf<String?>(null) }
    var feedbackAnnouncement by remember(input, index) { mutableStateOf("") }
    var feedbackEventId by remember(input) { mutableIntStateOf(0) }
    var saving by remember { mutableStateOf(false) }

    LaunchedEffect(input, index) {
        isLoading = true
        errorMessage = null
        feedbackAnnouncement = ""
        statusMessage = "正在读取图片…"
        try {
            val source = page ?: extractPage(input).also { page = it }
            val file = source.direct ?: loadImage(source.urls[index])
            image = file
            statusMessage = "${file.extension.uppercase()} · ${file.width} × ${file.height}"
        } catch (e: CancellationException) {
            throw e
        } catch (e: ImageError) {
            statusMessage = ""
            errorMessage = e.message.orEmpty().ifBlank { "图片读取失败，请检查链接或网络" }
        } catch (_: Exception) {
            statusMessage = ""
            errorMessage = "图片读取失败，请检查链接或网络"
        } finally {
            isLoading = false
        }
    }

    fun save() {
        val file = image ?: return
        if (saving) return
        saving = true
        errorMessage = null
        feedbackAnnouncement = ""
        statusMessage = "正在保存图片…"
        scope.launch {
            try {
                saveImageFile(context, file)
                val savedMsg = "已保存至相册 Pictures/VideoExtractor"
                statusMessage = savedMsg
                feedbackAnnouncement = savedMsg
                feedbackEventId += 1
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                statusMessage = ""
                errorMessage = "保存失败，请检查相册权限和剩余空间"
            } finally {
                saving = false
            }
        }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            save()
        } else {
            statusMessage = ""
            errorMessage = "需要存储权限才能保存图片到相册"
        }
    }

    ImageDialogContent(
        index = index,
        count = page?.urls?.size ?: 0,
        image = image,
        isLoading = isLoading,
        saving = saving,
        statusMessage = statusMessage,
        errorMessage = errorMessage,
        feedbackAnnouncement = feedbackAnnouncement,
        feedbackEventId = feedbackEventId,
        onDismiss = onDismiss,
        onPrevious = { if (index > 0 && !saving) index -= 1 },
        onNext = {
            val total = page?.urls?.size ?: 0
            if (index + 1 < total && !saving) index += 1
        },
        onCopy = { url ->
            onCopy(url)
            val copiedMsg = "已复制图片直链"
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
internal fun ImageDialogContent(
    index: Int,
    count: Int,
    image: ImageFile?,
    isLoading: Boolean,
    saving: Boolean,
    statusMessage: String,
    errorMessage: String? = null,
    feedbackAnnouncement: String = "",
    feedbackEventId: Int = 0,
    onDismiss: () -> Unit = {},
    onPrevious: () -> Unit = {},
    onNext: () -> Unit = {},
    onCopy: (String) -> Unit = {},
    onSave: () -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    val prevFocusRequester = remember { FocusRequester() }
    val nextFocusRequester = remember { FocusRequester() }
    var paginationFocusRequestId by remember { mutableIntStateOf(0) }
    var expectedBoundaryIndex by remember { mutableStateOf<Int?>(null) }
    var focusTransferTarget by remember { mutableStateOf<PaginationFocusTarget?>(null) }
    val currentIndex by rememberUpdatedState(index)
    val currentCount by rememberUpdatedState(count)
    val currentSaving by rememberUpdatedState(saving)

    LaunchedEffect(paginationFocusRequestId) {
        val requestId = paginationFocusRequestId
        val targetIndex = expectedBoundaryIndex ?: return@LaunchedEffect
        val targetDirection = focusTransferTarget ?: return@LaunchedEffect
        val matched = try {
            withTimeoutOrNull(IMAGE_PAGINATION_FOCUS_TIMEOUT_MS) {
                snapshotFlow { currentIndex }.first { it == targetIndex }
            } != null
        } finally {
            if (paginationFocusRequestId == requestId) {
                expectedBoundaryIndex = null
                focusTransferTarget = null
            }
        }
        if (matched && !currentSaving && currentCount > 1) {
            when (targetDirection) {
                PaginationFocusTarget.NEXT -> if (currentIndex + 1 < currentCount) {
                    runCatching { nextFocusRequester.requestFocus() }
                }

                PaginationFocusTarget.PREVIOUS -> if (currentIndex > 0) {
                    runCatching { prevFocusRequester.requestFocus() }
                }
            }
        }
    }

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

    val controlsEnabled = image != null && !isLoading && !saving
    val useMountedAnnouncerForStatus = feedbackEventId > 0 &&
        feedbackAnnouncement.isNotBlank() &&
        statusMessage == feedbackAnnouncement

    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = {
            SectionHeading(
                text = if (count > 0) "图片 ${index + 1} / $count" else "提取图片",
                fontSize = 20.sp,
            )
        },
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
                if (isLoading) {
                    AccessibleLinearProgress(
                        contentDescription = "图片加载进度",
                        stateDescription = statusMessage.ifBlank { "正在读取图片…" },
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
                if (count > 1) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(
                            onClick = {
                                if (index - 1 == 0) {
                                    expectedBoundaryIndex = 0
                                    focusTransferTarget = PaginationFocusTarget.NEXT
                                    paginationFocusRequestId += 1
                                }
                                onPrevious()
                            },
                            enabled = index > 0 && !saving,
                            modifier = Modifier.focusRequester(prevFocusRequester),
                        ) {
                            Text("上一张")
                        }
                        TextButton(
                            onClick = {
                                if (index + 1 == count - 1) {
                                    expectedBoundaryIndex = count - 1
                                    focusTransferTarget = PaginationFocusTarget.PREVIOUS
                                    paginationFocusRequestId += 1
                                }
                                onNext()
                            },
                            enabled = index + 1 < count && !saving,
                            modifier = Modifier.focusRequester(nextFocusRequester),
                        ) {
                            Text("下一张")
                        }
                    }
                }
                TextButton(
                    onClick = { image?.let { onCopy(it.url) } },
                    enabled = controlsEnabled,
                ) {
                    Text("复制图片直链")
                }
            }
        },
        confirmButton = {
            LoadingActionButton(
                text = "保存图片",
                isLoading = saving,
                enabled = image != null && !isLoading,
                loadingStateDescription = "正在保存图片",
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
