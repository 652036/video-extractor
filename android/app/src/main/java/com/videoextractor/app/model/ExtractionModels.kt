package com.videoextractor.app.model

data class VerifiedProbeMetadata(
    val originUrl: String,
    val resolvedUrl: String,
    val totalBytes: Long,
    val supportsRange: Boolean,
    val contentType: String?,
    val verifiedAtNanos: Long,
)

data class ExtractedVideo(
    val title: String,
    val directUrl: String,
    val pageUrl: String,
    val platform: String,
    val engine: String,
    val ext: String = if (directUrl.lowercase().contains(".m3u8")) "m3u8" else "mp4",
    val thumbnailUrl: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val filesizeBytes: Long? = null,
    /** Why this result is available for preview but cannot be saved as a complete file. */
    val downloadRestriction: String? = null,
    val verifiedProbe: VerifiedProbeMetadata? = null,
) {
    val isHls: Boolean
        get() = ext.equals("m3u8", ignoreCase = true) || directUrl.lowercase().contains(".m3u8")

    val isDash: Boolean
        get() = ext.equals("mpd", ignoreCase = true) ||
            directUrl.substringBefore('?').substringBefore('#').endsWith(".mpd", ignoreCase = true)

    val downloadUnavailableReason: String?
        get() = downloadRestriction?.takeIf { it.isNotBlank() } ?: when {
            isHls -> "这是 HLS 分段流，可预览或复制链接；当前版本尚不支持合并保存为完整视频"
            isDash -> "这是 DASH 分段流，当前版本尚不支持合并保存为完整视频"
            else -> null
        }

    val canDownload: Boolean
        get() = downloadUnavailableReason == null
}

sealed interface ExtractResult {
    data class Success(val video: ExtractedVideo) : ExtractResult
    data class NeedsAuth(
        val platform: String,
        val pageUrl: String,
        val message: String,
    ) : ExtractResult
    data class NoVideo(val message: String) : ExtractResult
    data class Blocked(val message: String) : ExtractResult
    data class Failure(
        val message: String,
        val pageUrl: String? = null,
        val platform: String? = null,
        /** False when a fallback could silently return a different part or incomplete video. */
        val allowBrowserFallback: Boolean = true,
    ) : ExtractResult
}

sealed interface DownloadState {
    data object Idle : DownloadState
    data class Downloading(
        val progress: Float,
        val bytesRead: Long,
        val totalBytes: Long,
        val speedBytesPerSec: Long = 0L,
        val threads: Int = 1,
        val stage: String = "下载中",
    ) : DownloadState
    data class Saved(val displayName: String, val uriString: String) : DownloadState
    data class Failed(val error: String) : DownloadState
    data class Cancelled(val message: String = "已取消下载并清理临时文件") : DownloadState
}
