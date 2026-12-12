package com.videoextractor.app.download

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.core.MediaContent
import com.videoextractor.app.core.UrlUtils
import com.videoextractor.app.model.DownloadState
import com.videoextractor.app.model.ExtractedVideo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

internal interface GalleryStore {
    interface Entry {
        val stream: OutputStream
        val uriString: String
        fun markComplete()
        fun cleanup()
    }

    fun open(displayName: String, mimeType: String): Entry?
}

internal class AndroidMediaStoreGalleryStore(
    private val context: Context,
) : GalleryStore {
    override fun open(displayName: String, mimeType: String): GalleryStore.Entry? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                    put(MediaStore.Video.Media.MIME_TYPE, mimeType)
                    put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/VideoExtractor")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
                val stream = resolver.openOutputStream(uri) ?: run {
                    resolver.delete(uri, null, null)
                    return null
                }
                object : GalleryStore.Entry {
                    override val stream: OutputStream = stream
                    override val uriString: String = uri.toString()

                    override fun markComplete() {
                        val doneValues = ContentValues().apply {
                            put(MediaStore.Video.Media.IS_PENDING, 0)
                        }
                        if (resolver.update(uri, doneValues, null, null) != 1) {
                            throw IOException("系统相册未能完成文件发布")
                        }
                    }

                    override fun cleanup() {
                        runCatching { stream.close() }
                        runCatching { resolver.delete(uri, null, null) }
                    }
                }
            } else {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                    "VideoExtractor",
                )
                if (!dir.exists()) dir.mkdirs()
                val file = File(dir, displayName)
                val stream = FileOutputStream(file)
                object : GalleryStore.Entry {
                    override val stream: OutputStream = stream
                    override val uriString: String = Uri.fromFile(file).toString()

                    override fun markComplete() {
                        MediaScannerConnection.scanFile(
                            context,
                            arrayOf(file.absolutePath),
                            arrayOf(mimeType),
                            null,
                        )
                    }

                    override fun cleanup() {
                        runCatching { stream.close() }
                        runCatching { file.delete() }
                    }
                }
            }
        } catch (_: Exception) {
            null
        }
    }
}

internal class MediaDownloaderEngine(
    private val httpClient: OkHttpClient,
    private val cookieProvider: (String) -> String?,
    private val availableBytesProvider: (File) -> Long,
    private val tempDirProvider: () -> File,
    private val galleryStore: GalleryStore,
    private val retryDelayMs: (Int) -> Long = { attempt -> 300L * attempt },
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private class HttpStatusException(val code: Int, message: String) : IOException(message)
    private class InvalidMediaException(message: String) : IOException(message)

    /** Removes orphaned temp files in [tempDirProvider] older than [minAgeMs] (or all when 0). */
    fun cleanupStaleTempFiles(minAgeMs: Long = 0L) {
        try {
            val cutoff = nowMs() - minAgeMs
            tempDirProvider().listFiles()?.forEach { f ->
                if (f.isFile && f.name.startsWith(MediaDownloader.TMP_PREFIX) && (minAgeMs <= 0L || f.lastModified() < cutoff)) {
                    f.delete()
                }
            }
        } catch (_: Throwable) {
            // ignore
        }
    }

    /** Peek without consuming bytes that the subsequent download still needs. */
    private fun responsePrefix(body: ResponseBody): ByteArray {
        val source = body.source()
        source.request(MediaDownloader.MEDIA_PREFIX_BYTES.toLong())
        return source.buffer.clone().readByteArray(minOf(source.buffer.size, MediaDownloader.MEDIA_PREFIX_BYTES.toLong()))
    }

    private fun isBadMediaContentType(ct: String?): Boolean {
        val low = ct.orEmpty().lowercase()
        return low.startsWith("text/") || low.startsWith("application/json") || low.startsWith("application/xml")
    }

    /** Executes an OkHttp request while binding cancellation directly to `call.cancel()`. */
    private suspend inline fun <T> executeCancellable(
        req: Request,
        block: (Response) -> T,
    ): T {
        coroutineContext.ensureActive()
        val call: Call = httpClient.newCall(req)
        val handle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) {
                call.cancel()
            }
        }
        return try {
            call.execute().use { resp ->
                coroutineContext.ensureActive()
                block(resp)
            }
        } finally {
            handle?.dispose()
        }
    }

    private suspend fun probe(video: ExtractedVideo, cookieHeader: String?): MediaDownloader.ProbeInfo {
        return try {
            val req = MediaDownloader.baseRequestBuilder(video.directUrl, video.headers, cookieHeader)
                .header("Range", "bytes=0-${MediaDownloader.MEDIA_PREFIX_BYTES - 1}")
                .get()
                .build()
            executeCancellable(req) { resp ->
                val finalUrl = resp.request.url.toString()
                val ct = resp.header("Content-Type")
                if (resp.isSuccessful && isBadMediaContentType(ct)) {
                    return@executeCancellable MediaDownloader.ProbeInfo(
                        resolvedUrl = finalUrl,
                        totalBytes = -1L,
                        supportsRange = false,
                        invalidContentType = ct,
                    )
                }
                if (resp.code == 200 || resp.code == 206) {
                    val prefix = resp.body?.let(::responsePrefix) ?: byteArrayOf()
                    MediaDownloader.mediaPrefixError(prefix, ct)?.let { reason ->
                        return@executeCancellable MediaDownloader.ProbeInfo(
                            resolvedUrl = finalUrl,
                            totalBytes = -1L,
                            supportsRange = false,
                            invalidMediaReason = reason,
                        )
                    }
                }
                when (resp.code) {
                    206 -> {
                        val range = MediaDownloader.parseContentRange(resp.header("Content-Range"))
                            ?.takeIf { it.first == 0L && it.second == minOf(MediaDownloader.MEDIA_PREFIX_BYTES - 1L, it.third - 1L) }
                        val total = range?.third ?: -1L
                        MediaDownloader.ProbeInfo(resolvedUrl = finalUrl, totalBytes = total, supportsRange = total > 0L)
                    }
                    200 -> {
                        val total = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                        // Server ignored Range and returned 200 -> do NOT attempt parallel Range.
                        MediaDownloader.ProbeInfo(resolvedUrl = finalUrl, totalBytes = total, supportsRange = false)
                    }
                    else -> MediaDownloader.ProbeInfo(resolvedUrl = finalUrl, totalBytes = -1L, supportsRange = false)
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            MediaDownloader.ProbeInfo(resolvedUrl = video.directUrl, totalBytes = -1L, supportsRange = false)
        }
    }

    suspend fun downloadToGallery(
        video: ExtractedVideo,
        onProgress: (DownloadState.Downloading) -> Unit,
    ): DownloadState = withContext(Dispatchers.IO) {
        video.downloadUnavailableReason?.let { reason ->
            return@withContext DownloadState.Failed(reason)
        }

        val ext = video.ext.lowercase().ifBlank { "mp4" }
        val baseName = UrlUtils.sanitizeFilename(video.title)
        val displayName = "${baseName}_${nowMs() % 10000}.$ext"
        val mimeType = when (ext) {
            "webm" -> "video/webm"
            "flv" -> "video/x-flv"
            "ogg", "ogv" -> "video/ogg"
            "mov" -> "video/quicktime"
            else -> "video/mp4"
        }
        val originCookie = cookieProvider(video.directUrl)

        onProgress(DownloadState.Downloading(-1f, 0L, -1L, 0L, 1, "正在连接并探测多线程加速…"))

        val probeInfo = probe(video, originCookie)
        coroutineContext.ensureActive()

        if (probeInfo.invalidContentType != null) {
            return@withContext DownloadState.Failed("视频直链已失效或返回非视频内容（${probeInfo.invalidContentType}），请重新解析")
        }
        probeInfo.invalidMediaReason?.let { return@withContext DownloadState.Failed(it) }

        val effectiveUrl = probeInfo.resolvedUrl
        // Cookie provider re-evaluates domain, path and Secure attributes for this exact URL.
        val effectiveCookies = cookieProvider(effectiveUrl)

        if (probeInfo.totalBytes > MediaDownloader.MAX_DOWNLOAD_BYTES) {
            return@withContext DownloadState.Failed("视频超过 800 MB 下载上限")
        }

        val tempDir = tempDirProvider()
        val availCache = availableBytesProvider(tempDir)
        if (probeInfo.totalBytes > 0L && !MediaDownloader.hasStorageCapacity(
                availableBytes = availCache,
                totalBytes = probeInfo.totalBytes,
                copies = 1,
                reserveBytes = MediaDownloader.CACHE_RESERVE_BYTES,
            )
        ) {
            return@withContext DownloadState.Failed("设备可用存储空间不足，无法保存该视频")
        }

        val canUseParallelDisk = MediaDownloader.hasStorageCapacity(
            availableBytes = availCache,
            totalBytes = probeInfo.totalBytes,
            copies = 2,
            reserveBytes = MediaDownloader.PARALLEL_CACHE_RESERVE_BYTES,
        )
        val threads = if (probeInfo.supportsRange && canUseParallelDisk) {
            MediaDownloader.chooseThreadCount(probeInfo.totalBytes)
        } else {
            1
        }

        var fallbackUrl = effectiveUrl
        var fallbackCookies = effectiveCookies

        if (threads > 1 && probeInfo.totalBytes >= MediaDownloader.MIN_PARALLEL_BYTES) {
            val tmpFile = File(tempDir, "${MediaDownloader.TMP_PREFIX}${nowMs()}_${Thread.currentThread().id}.$ext.tmp")
            try {
                downloadParallelToFile(
                    targetUrl = effectiveUrl,
                    headers = video.headers,
                    cookieHeader = effectiveCookies,
                    totalBytes = probeInfo.totalBytes,
                    threads = threads,
                    destFile = tmpFile,
                    onProgress = onProgress,
                )
                coroutineContext.ensureActive()
                onProgress(
                    DownloadState.Downloading(
                        progress = 1f,
                        bytesRead = probeInfo.totalBytes,
                        totalBytes = probeInfo.totalBytes,
                        speedBytesPerSec = 0L,
                        threads = threads,
                        stage = "正在写入系统相册…",
                    )
                )
                return@withContext saveTempFileToGallery(tmpFile, displayName, mimeType)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: InvalidMediaException) {
                return@withContext DownloadState.Failed(e.message ?: "下载内容不是有效视频")
            } catch (e: HttpStatusException) {
                coroutineContext.ensureActive()
                if (e.code == 403 || e.code == 410) {
                    // Signed 302 CDN URL may have expired; fall back to original URL.
                    fallbackUrl = video.directUrl
                    fallbackCookies = originCookie
                }
            } catch (e: IOException) {
                coroutineContext.ensureActive()
                val msg = e.message.orEmpty()
                if (msg.contains("ENOSPC", true) || msg.contains("No space", true)) {
                    return@withContext DownloadState.Failed("设备存储空间不足")
                }
                // Otherwise fall back to single-stream download
            } catch (_: Exception) {
                coroutineContext.ensureActive()
            } finally {
                tmpFile.delete()
            }
        }

        downloadSingleStreamToGallery(
            targetUrl = fallbackUrl,
            headers = video.headers,
            cookieHeader = fallbackCookies,
            displayName = displayName,
            mimeType = mimeType,
            onProgress = onProgress,
        )
    }

    private suspend fun downloadParallelToFile(
        targetUrl: String,
        headers: Map<String, String>,
        cookieHeader: String?,
        totalBytes: Long,
        threads: Int,
        destFile: File,
        onProgress: (DownloadState.Downloading) -> Unit,
    ) {
        if (totalBytes !in 1L..MediaDownloader.MAX_DOWNLOAD_BYTES) throw IOException("Media exceeds download limit")
        val segments = MediaDownloader.computeSegments(totalBytes, threads)
        val nextIndex = AtomicInteger(0)
        val downloaded = AtomicLong(0L)
        val lastReportTime = AtomicLong(nowMs())
        val lastReportBytes = AtomicLong(0L)
        var emaSpeed = 0.0
        val reportLock = Any()

        // Keep coroutineScope INSIDE RandomAccessFile.use so all child workers terminate before raf.close().
        RandomAccessFile(destFile, "rw").use { raf ->
            raf.setLength(totalBytes)
            val channel = raf.channel

            coroutineScope {
                val workerCount = minOf(threads, segments.size)
                val workers = (0 until workerCount).map {
                    async(Dispatchers.IO) {
                        val buf = ByteArray(MediaDownloader.IO_BUF_SIZE)
                        while (true) {
                            coroutineContext.ensureActive()
                            val idx = nextIndex.getAndIncrement()
                            if (idx >= segments.size) break
                            val range = segments[idx]
                            var offset = range.first
                            val end = range.last
                            var attempt = 0
                            while (offset <= end) {
                                coroutineContext.ensureActive()
                                try {
                                    val req = MediaDownloader.baseRequestBuilder(targetUrl, headers, cookieHeader)
                                        .header("Range", "bytes=$offset-$end")
                                        .get()
                                        .build()
                                    executeCancellable(req) { resp ->
                                        if (resp.code != 206) {
                                            throw HttpStatusException(resp.code, "HTTP ${resp.code} on range $offset-$end")
                                        }
                                        if (!MediaDownloader.contentRangeMatches(resp.header("Content-Range"), offset, end, totalBytes)) {
                                            throw IOException("Range mismatch: expected bytes $offset-$end/$totalBytes")
                                        }
                                        val body = resp.body ?: throw IOException("Empty chunk body")
                                        if (isBadMediaContentType(resp.header("Content-Type"))) {
                                            throw InvalidMediaException("视频分段返回了错误页面，请重新解析")
                                        }
                                        val declaredBytes = body.contentLength()
                                        if (declaredBytes >= 0L && declaredBytes != end - offset + 1L) {
                                            throw InvalidMediaException("视频分段长度与请求不一致，已停止保存")
                                        }
                                        if (offset == 0L) {
                                            MediaDownloader.mediaPrefixError(responsePrefix(body), resp.header("Content-Type"))?.let {
                                                throw InvalidMediaException(it)
                                            }
                                        }
                                        body.byteStream().use { input ->
                                            while (offset <= end) {
                                                coroutineContext.ensureActive()
                                                val remaining = (end - offset + 1).coerceAtMost(buf.size.toLong()).toInt()
                                                val n = input.read(buf, 0, remaining)
                                                if (n <= 0) break
                                                val bb = ByteBuffer.wrap(buf, 0, n)
                                                var pos = offset
                                                while (bb.hasRemaining()) {
                                                    val written = channel.write(bb, pos)
                                                    pos += written
                                                }
                                                offset += n
                                                val totalRead = downloaded.addAndGet(n.toLong())
                                                val now = nowMs()
                                                if (now - lastReportTime.get() >= 250L || totalRead >= totalBytes) {
                                                    synchronized(reportLock) {
                                                        val prevTime = lastReportTime.get()
                                                        val dt = now - prevTime
                                                        if (dt >= 250L || totalRead >= totalBytes) {
                                                            val prevBytes = lastReportBytes.get()
                                                            if (dt >= 250L) {
                                                                val instant = ((totalRead - prevBytes) * 1000.0) / dt
                                                                emaSpeed = if (emaSpeed <= 0.0) instant else (0.3 * instant + 0.7 * emaSpeed)
                                                                lastReportTime.set(now)
                                                                lastReportBytes.set(totalRead)
                                                            }
                                                            onProgress(
                                                                DownloadState.Downloading(
                                                                    progress = (totalRead.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f),
                                                                    bytesRead = totalRead,
                                                                    totalBytes = totalBytes,
                                                                    speedBytesPerSec = emaSpeed.toLong().coerceAtLeast(0L),
                                                                    threads = workerCount,
                                                                    stage = "${workerCount}线程并发下载中",
                                                                )
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                            if (offset > end && declaredBytes < 0L && input.read() != -1) {
                                                throw InvalidMediaException("视频分段返回了多余内容，已停止保存")
                                            }
                                        }
                                    }
                                    if (offset <= end) {
                                        throw IOException("Premature EOF at $offset/$end")
                                    }
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (e: InvalidMediaException) {
                                    throw e
                                } catch (e: HttpStatusException) {
                                    if (e.code in MediaDownloader.NON_RETRYABLE_HTTP) throw e
                                    attempt++
                                    if (attempt > 2) throw e
                                    delay(retryDelayMs(attempt))
                                } catch (e: Exception) {
                                    coroutineContext.ensureActive()
                                    attempt++
                                    if (attempt > 2) throw e
                                    delay(retryDelayMs(attempt))
                                }
                            }
                        }
                    }
                }
                workers.awaitAll()
            }
        }
    }

    private suspend fun downloadSingleStreamToGallery(
        targetUrl: String,
        headers: Map<String, String>,
        cookieHeader: String?,
        displayName: String,
        mimeType: String,
        onProgress: (DownloadState.Downloading) -> Unit,
    ): DownloadState = withContext(Dispatchers.IO) {
        var target: GalleryStore.Entry? = null
        var completed = false
        try {
            val req = MediaDownloader.baseRequestBuilder(targetUrl, headers, cookieHeader).get().build()
            executeCancellable(req) { resp ->
                if (!resp.isSuccessful) {
                    return@executeCancellable DownloadState.Failed("下载失败（HTTP ${resp.code}）")
                }
                val ct = resp.header("Content-Type")
                if (isBadMediaContentType(ct)) {
                    return@executeCancellable DownloadState.Failed("视频直链已失效（返回 $ct），请重新解析")
                }
                val body = resp.body ?: return@executeCancellable DownloadState.Failed("响应体为空")
                val declaredLength = body.contentLength()
                if (!MediaDownloader.isCompleteSingleResponse(resp.code, resp.header("Content-Range"), declaredLength)) {
                    return@executeCancellable DownloadState.Failed("服务器只返回了部分视频内容，已停止保存，请重新解析")
                }
                val total = if (resp.code == 206) {
                    MediaDownloader.parseContentRange(resp.header("Content-Range"))?.third ?: declaredLength
                } else declaredLength
                if (total > MediaDownloader.MAX_DOWNLOAD_BYTES) {
                    return@executeCancellable DownloadState.Failed("视频超过 800 MB 下载上限")
                }
                MediaDownloader.mediaPrefixError(responsePrefix(body), ct)?.let {
                    return@executeCancellable DownloadState.Failed(it)
                }
                val outTarget = galleryStore.open(displayName, mimeType)
                    ?: return@executeCancellable DownloadState.Failed("无法创建系统相册视频文件（请检查存储权限）")
                target = outTarget

                outTarget.stream.use { os ->
                    body.byteStream().use { input ->
                        val buf = ByteArray(MediaDownloader.IO_BUF_SIZE)
                        var readTotal = 0L
                        var lastTime = nowMs()
                        var lastBytes = 0L
                        var emaSpeed = 0.0
                        while (true) {
                            coroutineContext.ensureActive()
                            val n = input.read(buf)
                            if (n <= 0) break
                            if (readTotal > MediaDownloader.MAX_DOWNLOAD_BYTES - n.toLong()) {
                                return@executeCancellable DownloadState.Failed("视频超过 800 MB 下载上限，已自动清理残余文件")
                            }
                            os.write(buf, 0, n)
                            readTotal += n
                            val now = nowMs()
                            val dt = now - lastTime
                            if (dt >= 250L || (total > 0 && readTotal >= total)) {
                                if (dt >= 250L) {
                                    val instant = ((readTotal - lastBytes) * 1000.0) / dt
                                    emaSpeed = if (emaSpeed <= 0.0) instant else (0.3 * instant + 0.7 * emaSpeed)
                                    lastTime = now
                                    lastBytes = readTotal
                                }
                                val progress = if (total > 0) (readTotal.toFloat() / total.toFloat()).coerceIn(0f, 1f) else -1f
                                onProgress(
                                    DownloadState.Downloading(
                                        progress = progress,
                                        bytesRead = readTotal,
                                        totalBytes = total,
                                        speedBytesPerSec = emaSpeed.toLong().coerceAtLeast(0L),
                                        threads = 1,
                                        stage = "单线程下载中",
                                    )
                                )
                            }
                        }
                        os.flush()
                        if (readTotal <= 0L || (total >= 0L && readTotal != total)) {
                            return@executeCancellable DownloadState.Failed("下载中断（已收 $readTotal / $total 字节），已自动清理残余文件")
                        }
                    }
                }
                coroutineContext.ensureActive()
                outTarget.markComplete()
                completed = true
                DownloadState.Saved(displayName = displayName, uriString = outTarget.uriString)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            DownloadState.Failed("网络下载失败：${e.message ?: "未知错误"}")
        } finally {
            if (!completed) {
                target?.cleanup()
            }
        }
    }

    private suspend fun saveTempFileToGallery(
        srcFile: File,
        displayName: String,
        mimeType: String,
    ): DownloadState {
        var target: GalleryStore.Entry? = null
        var completed = false
        return try {
            coroutineContext.ensureActive()
            if (srcFile.length() !in 1L..MediaDownloader.MAX_DOWNLOAD_BYTES) {
                return DownloadState.Failed("下载文件为空或超过大小上限")
            }
            val prefix = FileInputStream(srcFile).use { input ->
                val bytes = ByteArray(MediaDownloader.MEDIA_PREFIX_BYTES)
                var count = 0
                while (count < bytes.size) {
                    val read = input.read(bytes, count, bytes.size - count)
                    if (read <= 0) break
                    count += read
                }
                bytes.copyOf(count)
            }
            MediaDownloader.mediaPrefixError(prefix, null)?.let { return DownloadState.Failed(it) }
            val outTarget = galleryStore.open(displayName, mimeType)
                ?: return DownloadState.Failed("无法创建系统相册视频文件（请检查存储权限）")
            target = outTarget
            outTarget.stream.use { os ->
                FileInputStream(srcFile).use { input ->
                    val buf = ByteArray(MediaDownloader.COPY_BUF_SIZE)
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buf)
                        if (n <= 0) break
                        os.write(buf, 0, n)
                    }
                    os.flush()
                }
            }
            outTarget.markComplete()
            completed = true
            DownloadState.Saved(displayName = displayName, uriString = outTarget.uriString)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            DownloadState.Failed("写入相册失败：${e.message ?: "未知错误"}")
        } finally {
            if (!completed) {
                target?.cleanup()
            }
        }
    }
}

/**
 * High-speed cancellable video downloader:
 * - Probes a bounded media prefix to resolve redirects (e.g. Douyin `/aweme/v1/play/` -> CDN)
 *   and detect total size + true HTTP 206 Range support.
 * - Uses 4–8 parallel HTTP/1.1 workers (independent TCP sockets, bypassing per-socket CDN pacing)
 *   pulling adaptive 512KB–2MB segments dynamically to eliminate slow-tail stalls.
 * - Verifies Content-Type, exact Content-Range bounds and totals, and downloaded byte counts.
 * - Binds every OkHttp Call to coroutine cancellation and guarantees temp/MediaStore cleanup.
 */
object MediaDownloader {
    internal const val IO_BUF_SIZE = 128 * 1024
    internal const val COPY_BUF_SIZE = 256 * 1024
    internal const val MIN_PARALLEL_BYTES = 512_000L
    internal const val MEDIA_PREFIX_BYTES = 4096
    // Keep aligned with the product limit used by app/config.py and app/download.py.
    internal const val MAX_DOWNLOAD_BYTES = 800L * 1024L * 1024L
    internal const val CACHE_RESERVE_BYTES = 10L * 1024L * 1024L
    internal const val PARALLEL_CACHE_RESERVE_BYTES = 20L * 1024L * 1024L
    internal const val TMP_PREFIX = "ve_dl_"
    private val CONTENT_RANGE_RE = Regex("""bytes\s+(\d+)-(\d+)/(\d+)""", RegexOption.IGNORE_CASE)
    internal val NON_RETRYABLE_HTTP = setOf(401, 403, 404, 410, 416)

    data class ProbeInfo(
        val resolvedUrl: String,
        val totalBytes: Long,
        val supportsRange: Boolean,
        val invalidContentType: String? = null,
        val invalidMediaReason: String? = null,
    )

    fun chooseThreadCount(totalBytes: Long): Int = when {
        totalBytes >= 15L * 1024 * 1024 -> 8
        totalBytes >= 4L * 1024 * 1024 -> 6
        totalBytes >= MIN_PARALLEL_BYTES -> 4
        else -> 1
    }

    private class SegmentList(
        private val totalBytes: Long,
        private val segmentSize: Long,
    ) : AbstractList<LongRange>() {
        override val size: Int = (((totalBytes - 1L) / segmentSize) + 1L).toInt()

        override fun get(index: Int): LongRange {
            if (index < 0 || index >= size) throw IndexOutOfBoundsException("Segment index: $index")
            val start = index.toLong() * segmentSize
            val end = minOf(start + segmentSize - 1L, totalBytes - 1L)
            return start..end
        }
    }

    /**
     * Splits [totalBytes] into adaptive work-stealing segments (512 KB – 2 MB) so fast
     * TCP connections automatically pick up remaining segments if one CDN connection slows down.
     */
    fun computeSegments(totalBytes: Long, threads: Int): List<LongRange> {
        if (totalBytes <= 0L) return emptyList()
        require(totalBytes <= MAX_DOWNLOAD_BYTES) { "Media exceeds download limit" }
        val n = threads.coerceIn(1, 8)
        val targetSegmentSize = if (n == 1) {
            totalBytes
        } else {
            (totalBytes / (n * 3L)).coerceIn(512L * 1024L, 2L * 1024L * 1024L)
        }
        return SegmentList(totalBytes, targetSegmentSize)
    }

    fun parseContentRange(header: String?): Triple<Long, Long, Long>? {
        if (header.isNullOrBlank()) return null
        val m = CONTENT_RANGE_RE.matchEntire(header.trim()) ?: return null
        val start = m.groupValues[1].toLongOrNull() ?: return null
        val end = m.groupValues[2].toLongOrNull() ?: return null
        val total = m.groupValues[3].toLongOrNull() ?: return null
        if (start > end || total <= end || total > MAX_DOWNLOAD_BYTES) return null
        return Triple(start, end, total)
    }

    fun parseTotalFromContentRange(header: String?): Long? = parseContentRange(header)?.third

    internal fun contentRangeMatches(
        header: String?,
        expectedStart: Long,
        expectedEnd: Long,
        expectedTotal: Long,
    ): Boolean {
        val actual = parseContentRange(header) ?: return false
        return actual.first == expectedStart && actual.second == expectedEnd && actual.third == expectedTotal
    }

    internal fun isCompleteSingleResponse(code: Int, rangeHeader: String?, bodyLength: Long): Boolean {
        if (code == 200) return true
        if (code != 206) return false
        val range = parseContentRange(rangeHeader) ?: return false
        return range.first == 0L && range.second == range.third - 1L &&
            (bodyLength < 0L || bodyLength == range.third)
    }

    internal fun mediaPrefixError(prefix: ByteArray, contentType: String?): String? =
        if (MediaContent.isSingleFile(MediaContent.classify(prefix, contentType))) null
        else "响应不是可直接保存的视频文件，可能是播放清单、错误页面或已失效的地址，请重新解析"

    internal fun baseRequestBuilder(url: String, headers: Map<String, String>, cookieHeader: String?): Request.Builder {
        val builder = Request.Builder().url(url)
        var hasUa = false
        for ((k, v) in headers) {
            when {
                k.equals("User-Agent", ignoreCase = true) -> {
                    hasUa = true
                    builder.header(k, v)
                }
                // Cookie strings attached to extraction metadata have no domain/path scope.
                k.equals("Cookie", ignoreCase = true) -> Unit
                else -> builder.header(k, v)
            }
        }
        if (!hasUa) {
            builder.header("User-Agent", HttpClients.MOBILE_UA)
        }
        cookieHeader?.takeIf { it.isNotBlank() }?.let { builder.header("Cookie", it) }
        builder.header("Accept-Encoding", "identity")
        return builder
    }

    internal fun availableBytesAt(dir: File): Long {
        return try {
            val stat = StatFs(dir.absolutePath)
            stat.availableBytes
        } catch (_: Throwable) {
            Long.MAX_VALUE
        }
    }

    internal fun hasStorageCapacity(
        availableBytes: Long,
        totalBytes: Long,
        copies: Int,
        reserveBytes: Long,
    ): Boolean {
        if (availableBytes < 0L || totalBytes <= 0L || copies <= 0 || reserveBytes < 0L) return false
        if (availableBytes < reserveBytes) return false
        return totalBytes <= (availableBytes - reserveBytes) / copies.toLong()
    }

    private fun defaultEngine(context: Context): MediaDownloaderEngine = MediaDownloaderEngine(
        httpClient = HttpClients.downloadH1,
        cookieProvider = HttpClients::webViewCookiesFor,
        availableBytesProvider = ::availableBytesAt,
        tempDirProvider = { context.cacheDir },
        galleryStore = AndroidMediaStoreGalleryStore(context),
    )

    /** Removes orphaned temp files in cacheDir older than [minAgeMs] (or all when 0). */
    fun cleanupStaleTempFiles(context: Context, minAgeMs: Long = 0L) {
        defaultEngine(context).cleanupStaleTempFiles(minAgeMs = minAgeMs)
    }

    suspend fun downloadToGallery(
        context: Context,
        video: ExtractedVideo,
        onProgress: (DownloadState.Downloading) -> Unit,
    ): DownloadState = defaultEngine(context).downloadToGallery(video = video, onProgress = onProgress)
}
