package com.videoextractor.app.download

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.MediaStore
import com.videoextractor.app.core.BlockedUrlException
import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.core.IsoBmffValidator
import com.videoextractor.app.core.MediaContent
import com.videoextractor.app.core.UrlUtils
import com.videoextractor.app.model.DownloadState
import com.videoextractor.app.model.ExtractedVideo
import com.videoextractor.app.model.VerifiedProbeMetadata
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ProtocolException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

/**
 * High-speed cancellable video downloader:
 * - Probes a bounded media prefix to resolve redirects (e.g. Douyin `/aweme/v1/play/` -> CDN)
 *   and detect total size + true HTTP 206 Range support.
 * - Uses 4–8 parallel HTTP/1.1 workers (independent TCP sockets, bypassing per-socket CDN pacing)
 *   pulling adaptive 512KB–2MB segments dynamically to eliminate slow-tail stalls.
 * - Verifies Content-Type, exact Content-Range bounds and totals, and downloaded byte counts.
 * - Binds every OkHttp Call to coroutine cancellation and guarantees temp/MediaStore cleanup.
 */
internal interface GalleryStore {
    fun open(displayName: String, mimeType: String): MediaDownloader.OutputTarget?
    fun openRandomAccess(displayName: String, mimeType: String): MediaDownloader.RandomAccessTarget?
    fun validateIsoBmff(target: MediaDownloader.GalleryTarget, expectedLength: Long): IsoBmffValidator.ValidationResult
    fun markComplete(target: MediaDownloader.GalleryTarget, mimeType: String)
}

internal class AndroidMediaStoreGalleryStore(private val context: Context) : GalleryStore {
    override fun open(displayName: String, mimeType: String) =
        MediaDownloader.openOutputStream(context, displayName, mimeType)

    override fun openRandomAccess(displayName: String, mimeType: String) =
        MediaDownloader.openRandomAccessOutput(context, displayName, mimeType)

    override fun validateIsoBmff(target: MediaDownloader.GalleryTarget, expectedLength: Long) =
        MediaDownloader.validateWrittenIsoBmff(context, target, expectedLength)

    override fun markComplete(target: MediaDownloader.GalleryTarget, mimeType: String) =
        MediaDownloader.markMediaStoreComplete(context, target, mimeType)
}

internal class MediaDownloaderEngine(
    internal val httpClient: OkHttpClient,
    internal val singleStreamClient: OkHttpClient = httpClient,
    internal val cookieProvider: (String) -> String?,
    internal val availableBytesProvider: (File) -> Long,
    internal val tempDirProvider: () -> File,
    internal val galleryStore: GalleryStore,
    internal val retryDelayMs: (Int) -> Long = { attempt -> 300L * attempt },
    internal val nowNanos: () -> Long = System::nanoTime,
) {
    suspend fun downloadToGallery(
        video: ExtractedVideo,
        onProgress: (DownloadState.Downloading) -> Unit,
    ): DownloadState = MediaDownloader.downloadToGallery(this, video, onProgress)

    suspend fun downloadToGallery(
        video: ExtractedVideo,
        onProgress: (DownloadState.Downloading) -> Unit,
        publishIfAllowed: (() -> Unit) -> Boolean,
    ): DownloadState = MediaDownloader.downloadToGallery(this, video, onProgress, publishIfAllowed)
}

object MediaDownloader {
    private const val IO_BUF_SIZE = 128 * 1024
    private const val COPY_BUF_SIZE = 256 * 1024
    private const val MIN_PARALLEL_BYTES = 512_000L
    internal const val MEDIA_PREFIX_BYTES = 4096
    // Keep aligned with the product limit used by app/config.py and app/download.py.
    internal const val MAX_DOWNLOAD_BYTES = 800L * 1024L * 1024L
    internal const val VERIFIED_PROBE_MAX_AGE_NANOS = 60L * 1_000_000_000L
    private const val CACHE_RESERVE_BYTES = 10L * 1024L * 1024L
    internal const val TMP_PREFIX = "ve_dl_"
    private const val TMP_SUFFIX = ".tmp"
    private const val GALLERY_SUBDIR = "VideoExtractor"
    private val CONTENT_RANGE_RE = Regex("""bytes\s+(\d+)-(\d+)/(\d+)""", RegexOption.IGNORE_CASE)
    private val NON_RETRYABLE_HTTP = setOf(401, 403, 404, 410, 416)
    private const val MAX_SINGLE_STREAM_RETRIES = 2
    private val tempFileSeq = AtomicLong(0L)
    private val activeTempFiles = ConcurrentHashMap.newKeySet<String>()
    private val activePendingUris = ConcurrentHashMap.newKeySet<String>()

    private class HttpStatusException(val code: Int, message: String) : IOException(message)
    private class InvalidMediaException(message: String) : IOException(message)
    private class RangeMismatchException(message: String) : IOException(message)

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

    private const val INVALID_MEDIA_PREFIX_MSG =
        "响应不是可直接保存的视频文件，可能是播放清单、错误页面或已失效的地址，请重新解析"

    internal fun isCompleteSingleResponse(
        code: Int,
        rangeHeader: String?,
        bodyLength: Long,
        expectedTotalBytes: Long = -1L,
    ): Boolean {
        if (code == 200) {
            if (bodyLength in 1L..MAX_DOWNLOAD_BYTES) {
                return expectedTotalBytes <= 0L || bodyLength == expectedTotalBytes
            }
            if (bodyLength < 0L) {
                return expectedTotalBytes in 1L..MAX_DOWNLOAD_BYTES
            }
            return false
        }
        if (code != 206) return false
        val range = parseContentRange(rangeHeader) ?: return false
        return range.first == 0L && range.second == range.third - 1L &&
            (bodyLength < 0L || bodyLength == range.third) &&
            (expectedTotalBytes <= 0L || range.third == expectedTotalBytes)
    }

    internal fun resolveExpectedTotalBytes(
        code: Int,
        rangeHeader: String?,
        bodyLength: Long,
        probeTotalBytes: Long,
    ): Long {
        val fromResponse = when (code) {
            206 -> parseContentRange(rangeHeader)?.third ?: -1L
            200 -> if (bodyLength in 1L..MAX_DOWNLOAD_BYTES) bodyLength else -1L
            else -> -1L
        }
        return when {
            fromResponse in 1L..MAX_DOWNLOAD_BYTES -> fromResponse
            probeTotalBytes in 1L..MAX_DOWNLOAD_BYTES -> probeTotalBytes
            else -> -1L
        }
    }

    internal fun mediaPrefixError(prefix: ByteArray, contentType: String?): String? =
        if (MediaContent.isSingleFile(MediaContent.classify(prefix, contentType))) null
        else INVALID_MEDIA_PREFIX_MSG

    /** Peek without consuming bytes that the subsequent download still needs. */
    private fun responsePrefix(body: ResponseBody): ByteArray {
        val source = body.source()
        source.request(MEDIA_PREFIX_BYTES.toLong())
        return source.buffer.clone().readByteArray(minOf(source.buffer.size, MEDIA_PREFIX_BYTES.toLong()))
    }

    internal fun registerActiveTempFile(file: File) {
        activeTempFiles.add(file.name)
    }

    internal fun unregisterActiveTempFile(file: File) {
        activeTempFiles.remove(file.name)
    }

    internal fun isActiveTempFile(file: File): Boolean = activeTempFiles.contains(file.name)

    internal fun registerActivePendingUri(uriString: String) {
        activePendingUris.add(uriString)
    }

    internal fun unregisterActivePendingUri(uriString: String) {
        activePendingUris.remove(uriString)
    }

    internal fun isActivePendingUri(uriString: String): Boolean = activePendingUris.contains(uriString)

    internal fun filterOrphanedPendingUris(candidateUris: Iterable<String>): List<String> =
        candidateUris.filterNot { activePendingUris.contains(it) }

    /** Removes orphaned temp files in [cacheDir] older than [minAgeMs] (or all when 0), skipping active files. */
    internal fun cleanupStaleTempFilesInDir(cacheDir: File, minAgeMs: Long = 0L): Int {
        var deleted = 0
        try {
            val cutoff = System.currentTimeMillis() - minAgeMs
            cacheDir.listFiles()?.forEach { f ->
                if (f.isFile &&
                    f.name.startsWith(TMP_PREFIX) &&
                    f.name.endsWith(TMP_SUFFIX) &&
                    !activeTempFiles.contains(f.name) &&
                    (minAgeMs <= 0L || f.lastModified() < cutoff)
                ) {
                    if (f.delete()) {
                        deleted++
                    }
                }
            }
        } catch (_: Throwable) {
            // ignore
        }
        return deleted
    }

    /** Removes orphaned temp files in cacheDir older than [minAgeMs] (or all when 0), skipping active files. */
    fun cleanupStaleTempFiles(context: Context, minAgeMs: Long = 0L) {
        cleanupStaleTempFilesInDir(context.cacheDir, minAgeMs)
    }

    /**
     * Sweeps orphaned `ve_dl_*.tmp` cache files and `IS_PENDING = 1` MediaStore rows under
     * `Movies/VideoExtractor` and `Pictures/VideoExtractor` (API 29+) off the main thread without touching active downloads
     * or completed (`IS_PENDING = 0`) files.
     */
    suspend fun recoverOrphanedArtifacts(context: Context) = withContext(Dispatchers.IO) {
        cleanupStaleTempFiles(context, minAgeMs = 0L)
        cleanupOrphanedPendingMediaStoreRows(context, images = false)
        cleanupOrphanedPendingMediaStoreRows(context, images = true)
    }

    private val pendingRowsLock = Any()

    private fun cleanupOrphanedPendingMediaStoreRows(context: Context, images: Boolean) = synchronized(pendingRowsLock) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return@synchronized
        runCatching {
            val resolver = context.contentResolver
            val collection = if (images) {
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            }
            val directory = if (images) Environment.DIRECTORY_PICTURES else Environment.DIRECTORY_MOVIES
            val projection = arrayOf(
                MediaStore.Video.Media._ID,
                MediaStore.Video.Media.IS_PENDING,
            )
            val relativePathWithSlash = "$directory/$GALLERY_SUBDIR/"
            val relativePathNoSlash = "$directory/$GALLERY_SUBDIR"
            val selection =
                "${MediaStore.Video.Media.IS_PENDING} = 1 AND " +
                    "${MediaStore.Video.Media.OWNER_PACKAGE_NAME} = ? AND " +
                    "(${MediaStore.Video.Media.RELATIVE_PATH} = ? OR ${MediaStore.Video.Media.RELATIVE_PATH} = ?)"
            val selectionArgs = arrayOf(context.packageName, relativePathWithSlash, relativePathNoSlash)

            val cursor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val queryArgs = Bundle().apply {
                    putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                    putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                    putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, selectionArgs)
                }
                resolver.query(collection, projection, queryArgs, null)
            } else {
                @Suppress("DEPRECATION")
                val pendingUri = MediaStore.setIncludePending(collection)
                resolver.query(pendingUri, projection, selection, selectionArgs, null)
            }

            val urisToDelete = mutableListOf<Uri>()
            cursor?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val pendingCol = c.getColumnIndex(MediaStore.Video.Media.IS_PENDING)
                while (c.moveToNext()) {
                    if (pendingCol >= 0 && c.getInt(pendingCol) != 1) continue
                    val id = c.getLong(idCol)
                    val rowUri = ContentUris.withAppendedId(collection, id)
                    if (!isActivePendingUri(rowUri.toString())) {
                        urisToDelete.add(rowUri)
                    }
                }
            }
            for (uri in urisToDelete) {
                if (!isActivePendingUri(uri.toString())) {
                    runCatching { resolver.delete(uri, null, null) }
                }
            }
        }
        Unit
    }

    private fun isBadMediaContentType(ct: String?): Boolean {
        val low = ct.orEmpty().lowercase()
        return low.startsWith("text/") || low.startsWith("application/json") || low.startsWith("application/xml")
    }

    internal fun isValidSingleFileContentType(ct: String?): Boolean {
        val mime = ct?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        if (mime.isEmpty() || isBadMediaContentType(mime)) return false
        if (mime.contains("html") || mime.contains("json") || mime.contains("xml") ||
            mime.contains("mpegurl") || mime.startsWith("audio/")
        ) {
            return false
        }
        return mime.startsWith("video/") ||
            mime == "application/octet-stream" ||
            mime == "binary/octet-stream" ||
            mime == "application/mp4" ||
            mime == "application/ogg"
    }

    private fun freshVerifiedProbe(video: ExtractedVideo, nowNanos: Long): VerifiedProbeMetadata? {
        val meta = video.verifiedProbe ?: return null
        if (meta.originUrl != video.directUrl || meta.resolvedUrl.isBlank()) return null
        val ageNanos = nowNanos - meta.verifiedAtNanos
        if (ageNanos < 0L || ageNanos >= VERIFIED_PROBE_MAX_AGE_NANOS) return null
        if (!meta.supportsRange) return null
        if (meta.totalBytes !in MIN_PARALLEL_BYTES..MAX_DOWNLOAD_BYTES) return null
        if (!isValidSingleFileContentType(meta.contentType)) return null
        return meta
    }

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

    internal class CancellableResponse(
        val response: Response,
        private val cancellationHandle: DisposableHandle?,
    ) : Closeable {
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            try {
                response.close()
            } finally {
                cancellationHandle?.dispose()
            }
        }
    }

    private data class ProbeResult(
        val info: ProbeInfo,
        val openResponse: CancellableResponse? = null,
    )

    private suspend fun openCancellable(
        client: OkHttpClient,
        req: Request,
    ): CancellableResponse {
        coroutineContext.ensureActive()
        val call: Call = client.newCall(req)
        val handle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) {
                call.cancel()
            }
        }
        return try {
            val resp = call.execute()
            try {
                coroutineContext.ensureActive()
                CancellableResponse(resp, handle)
            } catch (t: Throwable) {
                runCatching { resp.close() }
                throw t
            }
        } catch (ce: CancellationException) {
            handle?.dispose()
            throw ce
        } catch (e: IOException) {
            handle?.dispose()
            coroutineContext.ensureActive()
            throw e
        } catch (t: Throwable) {
            handle?.dispose()
            throw t
        }
    }

    /** Executes an OkHttp request while binding cancellation directly to `call.cancel()`. */
    internal suspend inline fun <T> executeCancellable(
        client: OkHttpClient,
        req: Request,
        block: (Response) -> T,
    ): T {
        coroutineContext.ensureActive()
        val call: Call = client.newCall(req)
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
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: IOException) {
            coroutineContext.ensureActive()
            throw e
        } finally {
            handle?.dispose()
        }
    }

    private suspend fun probe(
        client: OkHttpClient,
        video: ExtractedVideo,
        cookieHeader: String?,
    ): ProbeResult {
        var openResp: CancellableResponse? = null
        return try {
            val req = baseRequestBuilder(video.directUrl, video.headers, cookieHeader)
                .header("Range", "bytes=0-${MEDIA_PREFIX_BYTES - 1}")
                .get()
                .build()
            val cancellable = openCancellable(client, req)
            openResp = cancellable
            val resp = cancellable.response
            val finalUrl = resp.request.url.toString()
            val ct = resp.header("Content-Type")
            if (resp.isSuccessful && isBadMediaContentType(ct)) {
                return ProbeResult(
                    ProbeInfo(
                        resolvedUrl = finalUrl,
                        totalBytes = -1L,
                        supportsRange = false,
                        invalidContentType = ct,
                    )
                )
            }
            if (resp.code == 200 || resp.code == 206) {
                val prefix = resp.body?.let(::responsePrefix) ?: byteArrayOf()
                mediaPrefixError(prefix, ct)?.let { reason ->
                    return ProbeResult(
                        ProbeInfo(
                            resolvedUrl = finalUrl,
                            totalBytes = -1L,
                            supportsRange = false,
                            invalidMediaReason = reason,
                        )
                    )
                }
            }
            when (resp.code) {
                206 -> {
                    val range = parseContentRange(resp.header("Content-Range"))
                        ?.takeIf { it.first == 0L && it.second == minOf(MEDIA_PREFIX_BYTES - 1L, it.third - 1L) }
                    val total = range?.third ?: -1L
                    ProbeResult(ProbeInfo(resolvedUrl = finalUrl, totalBytes = total, supportsRange = total > 0L))
                }
                200 -> {
                    val total = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                    // Server ignored Range and returned 200 -> keep open for direct single-stream reuse.
                    ProbeResult(
                        info = ProbeInfo(resolvedUrl = finalUrl, totalBytes = total, supportsRange = false),
                        openResponse = cancellable,
                    ).also { openResp = null }
                }
                else -> {
                    ProbeResult(ProbeInfo(resolvedUrl = finalUrl, totalBytes = -1L, supportsRange = false))
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            coroutineContext.ensureActive()
            ProbeResult(ProbeInfo(resolvedUrl = video.directUrl, totalBytes = -1L, supportsRange = false))
        } finally {
            // Only a successful 200 response transfers ownership to the caller.
            openResp?.close()
        }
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

    suspend fun downloadToGallery(
        context: Context,
        video: ExtractedVideo,
        onProgress: (DownloadState.Downloading) -> Unit,
        publishIfAllowed: (() -> Unit) -> Boolean = { publish ->
            publish()
            true
        },
    ): DownloadState = MediaDownloaderEngine(
        httpClient = HttpClients.downloadH1,
        singleStreamClient = HttpClients.download,
        cookieProvider = HttpClients::webViewCookiesFor,
        availableBytesProvider = ::availableBytesAt,
        tempDirProvider = { context.cacheDir },
        galleryStore = AndroidMediaStoreGalleryStore(context),
    ).downloadToGallery(video, onProgress, publishIfAllowed)

    internal suspend fun downloadToGallery(
        engine: MediaDownloaderEngine,
        video: ExtractedVideo,
        onProgress: (DownloadState.Downloading) -> Unit,
        publishIfAllowed: (() -> Unit) -> Boolean = { publish ->
            publish()
            true
        },
    ): DownloadState = withContext(Dispatchers.IO) {
        video.downloadUnavailableReason?.let { reason ->
            return@withContext DownloadState.Failed(reason)
        }

        val ext = video.ext.lowercase().ifBlank { "mp4" }
        val baseName = UrlUtils.sanitizeFilename(video.title)
        val displayName = "${baseName}_${System.currentTimeMillis() % 10000}.$ext"
        val mimeType = when (ext) {
            "webm" -> "video/webm"
            "flv" -> "video/x-flv"
            "ogg", "ogv" -> "video/ogg"
            "mov" -> "video/quicktime"
            else -> "video/mp4"
        }
        val cacheDir = engine.tempDirProvider()
        val verifiedProbe = freshVerifiedProbe(video, engine.nowNanos())

        onProgress(DownloadState.Downloading(-1f, 0L, verifiedProbe?.totalBytes ?: -1L, 0L, 1, "正在连接并探测多线程加速…"))

        if (verifiedProbe != null) {
            coroutineContext.ensureActive()
            val availCache = engine.availableBytesProvider(cacheDir)
            if (!hasStorageCapacity(
                    availableBytes = availCache,
                    totalBytes = verifiedProbe.totalBytes,
                    copies = 1,
                    reserveBytes = CACHE_RESERVE_BYTES,
                )
            ) {
                return@withContext DownloadState.Failed("设备可用存储空间不足，无法保存该视频")
            }

            val effectiveUrl = verifiedProbe.resolvedUrl
            // CookieManager re-evaluates domain, path and Secure attributes for this exact URL.
            val effectiveCookies = engine.cookieProvider(effectiveUrl)
            val threads = chooseThreadCount(verifiedProbe.totalBytes)

            if (threads > 1) {
                when (
                    val outcome = attemptParallelDownload(
                        engine = engine,
                        video = video,
                        effectiveUrl = effectiveUrl,
                        effectiveCookies = effectiveCookies,
                        totalBytes = verifiedProbe.totalBytes,
                        threads = threads,
                        displayName = displayName,
                        mimeType = mimeType,
                        usedVerifiedProbe = true,
                        onProgress = onProgress,
                        publishIfAllowed = publishIfAllowed,
                    )
                ) {
                    is ParallelAttemptOutcome.Finished -> return@withContext outcome.state
                    ParallelAttemptOutcome.RetryWithLiveProbe -> {
                        // Cached redirect or range metadata failed (403/410/416/range mismatch);
                        // fall through cleanly to a live probe against video.directUrl.
                    }
                    is ParallelAttemptOutcome.FallbackSingleStream -> {
                        return@withContext downloadSingleStreamWithTarget(
                            targetUrl = if (outcome.resetToOriginUrl) video.directUrl else effectiveUrl,
                            headers = video.headers,
                            cookieHeader = if (outcome.resetToOriginUrl) engine.cookieProvider(video.directUrl) else effectiveCookies,
                            displayName = displayName,
                            expectedTotalBytes = verifiedProbe.totalBytes,
                            client = engine.singleStreamClient,
                            openOutput = { engine.galleryStore.open(displayName, mimeType) },
                            validateIsoBmff = engine.galleryStore::validateIsoBmff,
                            markComplete = { engine.galleryStore.markComplete(it, mimeType) },
                            onProgress = onProgress,
                            publishIfAllowed = publishIfAllowed,
                            retryDelayMs = engine.retryDelayMs,
                        )
                    }
                }
            }
        }

        val originCookie = engine.cookieProvider(video.directUrl)
        val probeResult = probe(engine.singleStreamClient, video, originCookie)
        val probeInfo = probeResult.info
        val availCache: Long
        var liveProbeResponse = probeResult.openResponse
        try {
            coroutineContext.ensureActive()

            if (probeInfo.invalidContentType != null) {
                return@withContext DownloadState.Failed("视频直链已失效或返回非视频内容（${probeInfo.invalidContentType}），请重新解析")
            }
            probeInfo.invalidMediaReason?.let { return@withContext DownloadState.Failed(it) }

            if (probeInfo.totalBytes > MAX_DOWNLOAD_BYTES) {
                return@withContext DownloadState.Failed("视频超过 800 MB 下载上限")
            }

            availCache = engine.availableBytesProvider(cacheDir)
            if (probeInfo.totalBytes > 0L && !hasStorageCapacity(
                    availableBytes = availCache,
                    totalBytes = probeInfo.totalBytes,
                    copies = 1,
                    reserveBytes = CACHE_RESERVE_BYTES,
                )
            ) {
                return@withContext DownloadState.Failed("设备可用存储空间不足，无法保存该视频")
            }

            if (liveProbeResponse != null) {
                val initialResponse = liveProbeResponse
                liveProbeResponse = null
                return@withContext try {
                    downloadSingleStreamWithTarget(
                        targetUrl = video.directUrl,
                        headers = video.headers,
                        cookieHeader = originCookie,
                        client = engine.singleStreamClient,
                        retryDelayMs = engine.retryDelayMs,
                        firstResponse = initialResponse,
                        displayName = displayName,
                        expectedTotalBytes = probeInfo.totalBytes,
                        openOutput = { engine.galleryStore.open(displayName, mimeType) },
                        validateIsoBmff = engine.galleryStore::validateIsoBmff,
                        markComplete = { engine.galleryStore.markComplete(it, mimeType) },
                        onProgress = onProgress,
                        publishIfAllowed = publishIfAllowed,
                    )
                } catch (t: Throwable) {
                    initialResponse.close()
                    throw t
                }
            }
        } finally {
            liveProbeResponse?.close()
        }

        val effectiveUrl = probeInfo.resolvedUrl
        // CookieManager re-evaluates domain, path and Secure attributes for this exact URL.
        val effectiveCookies = engine.cookieProvider(effectiveUrl)

        val canUseParallelDisk = hasStorageCapacity(
            availableBytes = availCache,
            totalBytes = probeInfo.totalBytes,
            copies = 1,
            reserveBytes = CACHE_RESERVE_BYTES,
        )
        val threads = if (probeInfo.supportsRange && canUseParallelDisk) {
            chooseThreadCount(probeInfo.totalBytes)
        } else {
            1
        }

        var fallbackUrl = effectiveUrl
        var fallbackCookies = effectiveCookies

        if (threads > 1 && probeInfo.totalBytes >= MIN_PARALLEL_BYTES) {
            when (
                val outcome = attemptParallelDownload(
                    engine = engine,
                    video = video,
                    effectiveUrl = effectiveUrl,
                    effectiveCookies = effectiveCookies,
                    totalBytes = probeInfo.totalBytes,
                    threads = threads,
                    displayName = displayName,
                    mimeType = mimeType,
                    usedVerifiedProbe = false,
                    onProgress = onProgress,
                    publishIfAllowed = publishIfAllowed,
                )
            ) {
                is ParallelAttemptOutcome.Finished -> return@withContext outcome.state
                ParallelAttemptOutcome.RetryWithLiveProbe -> Unit
                is ParallelAttemptOutcome.FallbackSingleStream -> {
                    if (outcome.resetToOriginUrl) {
                        fallbackUrl = video.directUrl
                        fallbackCookies = originCookie
                    }
                }
            }
        }

        downloadSingleStreamWithTarget(
            targetUrl = fallbackUrl,
            headers = video.headers,
            cookieHeader = fallbackCookies,
            displayName = displayName,
            expectedTotalBytes = probeInfo.totalBytes,
            client = engine.singleStreamClient,
            openOutput = { engine.galleryStore.open(displayName, mimeType) },
            validateIsoBmff = engine.galleryStore::validateIsoBmff,
            markComplete = { engine.galleryStore.markComplete(it, mimeType) },
            onProgress = onProgress,
            publishIfAllowed = publishIfAllowed,
            retryDelayMs = engine.retryDelayMs,
        )
    }

    private sealed interface ParallelAttemptOutcome {
        data class Finished(val state: DownloadState) : ParallelAttemptOutcome
        data object RetryWithLiveProbe : ParallelAttemptOutcome
        data class FallbackSingleStream(val resetToOriginUrl: Boolean = false) : ParallelAttemptOutcome
    }

    private suspend fun attemptParallelDownload(
        engine: MediaDownloaderEngine,
        video: ExtractedVideo,
        effectiveUrl: String,
        effectiveCookies: String?,
        totalBytes: Long,
        threads: Int,
        displayName: String,
        mimeType: String,
        usedVerifiedProbe: Boolean,
        onProgress: (DownloadState.Downloading) -> Unit,
        publishIfAllowed: (() -> Unit) -> Boolean,
    ): ParallelAttemptOutcome {
        val target = try {
            engine.galleryStore.openRandomAccess(displayName, mimeType)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        } ?: return ParallelAttemptOutcome.FallbackSingleStream()

        var completed = false
        try {
            val result = downloadParallelToTarget(
                client = engine.httpClient,
                retryDelayMs = engine.retryDelayMs,
                targetUrl = effectiveUrl,
                headers = video.headers,
                cookieHeader = effectiveCookies,
                totalBytes = totalBytes,
                threads = threads,
                target = target,
                onProgress = onProgress,
            )
            coroutineContext.ensureActive()
            onProgress(
                DownloadState.Downloading(
                    progress = 1f,
                    bytesRead = totalBytes,
                    totalBytes = totalBytes,
                    speedBytesPerSec = 0L,
                    threads = threads,
                    stage = "正在校验视频文件…",
                )
            )
            val mediaKind = MediaContent.classify(result.prefix, result.contentType)
            if (!MediaContent.isSingleFile(mediaKind)) {
                return ParallelAttemptOutcome.Finished(DownloadState.Failed(INVALID_MEDIA_PREFIX_MSG))
            }
            if (mediaKind == MediaContent.MediaKind.MP4) {
                val validation = engine.galleryStore.validateIsoBmff(target, totalBytes)
                if (validation is IsoBmffValidator.ValidationResult.Invalid) {
                    return ParallelAttemptOutcome.Finished(
                        DownloadState.Failed("视频文件结构不完整或已截断，已自动清理残余文件，请重试")
                    )
                }
            }
            val publishContext = coroutineContext
            publishContext.ensureActive()
            val published = try {
                publishIfAllowed {
                    publishContext.ensureActive()
                    engine.galleryStore.markComplete(target, mimeType)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                coroutineContext.ensureActive()
                return ParallelAttemptOutcome.Finished(DownloadState.Failed("写入相册失败：${e.message ?: "未知错误"}"))
            }
            if (!published) {
                throw CancellationException("Download generation superseded before publish")
            }
            completed = true
            return ParallelAttemptOutcome.Finished(
                DownloadState.Saved(displayName = displayName, uriString = target.uriString)
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: InvalidMediaException) {
            return ParallelAttemptOutcome.Finished(DownloadState.Failed(e.message ?: "下载内容不是有效视频"))
        } catch (e: RangeMismatchException) {
            coroutineContext.ensureActive()
            return if (usedVerifiedProbe) {
                ParallelAttemptOutcome.RetryWithLiveProbe
            } else {
                ParallelAttemptOutcome.FallbackSingleStream()
            }
        } catch (e: HttpStatusException) {
            coroutineContext.ensureActive()
            if (usedVerifiedProbe && (e.code == 403 || e.code == 410 || e.code == 416)) {
                return ParallelAttemptOutcome.RetryWithLiveProbe
            }
            return ParallelAttemptOutcome.FallbackSingleStream(resetToOriginUrl = e.code == 403 || e.code == 410)
        } catch (e: IOException) {
            coroutineContext.ensureActive()
            val msg = e.message.orEmpty()
            if (msg.contains("ENOSPC", true) || msg.contains("No space", true)) {
                return ParallelAttemptOutcome.Finished(DownloadState.Failed("设备存储空间不足"))
            }
            return ParallelAttemptOutcome.FallbackSingleStream()
        } catch (_: Exception) {
            coroutineContext.ensureActive()
            return ParallelAttemptOutcome.FallbackSingleStream()
        } finally {
            if (!completed) {
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { target.close() }
                    runCatching { target.cleanup() }
                }
            }
        }
    }

    private class ParallelDownloadResult(
        val prefix: ByteArray,
        val contentType: String?,
    )

    private suspend fun downloadParallelToTarget(
        client: OkHttpClient,
        retryDelayMs: (Int) -> Long,
        targetUrl: String,
        headers: Map<String, String>,
        cookieHeader: String?,
        totalBytes: Long,
        threads: Int,
        target: RandomAccessTarget,
        onProgress: (DownloadState.Downloading) -> Unit,
    ): ParallelDownloadResult {
        if (totalBytes !in 1L..MAX_DOWNLOAD_BYTES) throw IOException("Media exceeds download limit")
        val segments = computeSegments(totalBytes, threads)
        val nextIndex = AtomicInteger(0)
        val downloaded = AtomicLong(0L)
        val lastReportTime = AtomicLong(System.currentTimeMillis())
        val lastReportBytes = AtomicLong(0L)
        var emaSpeed = 0.0
        val reportLock = Any()
        val capturedPrefix = AtomicReference<ByteArray?>(null)
        val capturedContentType = AtomicReference<String?>(null)

        // Keep coroutineScope INSIDE target.use so all child workers terminate before closing the write descriptor.
        target.use { rwTarget ->
            val channel = rwTarget.channel

            coroutineScope {
                val workerCount = minOf(threads, segments.size)
                val workers = (0 until workerCount).map {
                    async(Dispatchers.IO) {
                        val buf = ByteArray(IO_BUF_SIZE)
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
                                    val req = baseRequestBuilder(targetUrl, headers, cookieHeader)
                                        .header("Range", "bytes=$offset-$end")
                                        .get()
                                        .build()
                                    executeCancellable(client, req) { resp ->
                                        if (resp.code != 206) {
                                            throw HttpStatusException(resp.code, "HTTP ${resp.code} on range $offset-$end")
                                        }
                                        if (!contentRangeMatches(resp.header("Content-Range"), offset, end, totalBytes)) {
                                            throw RangeMismatchException("Range mismatch: expected bytes $offset-$end/$totalBytes")
                                        }
                                        val body = resp.body ?: throw IOException("Empty chunk body")
                                        val contentType = resp.header("Content-Type")
                                        if (isBadMediaContentType(contentType)) {
                                            throw InvalidMediaException("视频分段返回了错误页面，请重新解析")
                                        }
                                        val declaredBytes = body.contentLength()
                                        if (declaredBytes >= 0L && declaredBytes != end - offset + 1L) {
                                            throw InvalidMediaException("视频分段长度与请求不一致，已停止保存")
                                        }
                                        if (offset == 0L) {
                                            val prefix = responsePrefix(body)
                                            mediaPrefixError(prefix, contentType)?.let {
                                                throw InvalidMediaException(it)
                                            }
                                            capturedPrefix.set(prefix)
                                            capturedContentType.set(contentType)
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
                                                    if (written <= 0) {
                                                        throw IOException("Failed to write to target channel at $pos")
                                                    }
                                                    pos += written
                                                }
                                                offset += n
                                                val totalRead = downloaded.addAndGet(n.toLong())
                                                val now = System.currentTimeMillis()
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
                                } catch (e: RangeMismatchException) {
                                    throw e
                                } catch (e: HttpStatusException) {
                                    if (e.code in NON_RETRYABLE_HTTP) throw e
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

            val totalDownloaded = downloaded.get()
            if (totalDownloaded != totalBytes) {
                throw IOException("Parallel download incomplete: downloaded=$totalDownloaded expected=$totalBytes")
            }
            val finalSize = channel.size()
            if (finalSize != totalBytes) {
                throw IOException("Parallel channel size mismatch: actual=$finalSize expected=$totalBytes")
            }
            channel.force(false)
        }

        val prefix = capturedPrefix.get()
            ?: throw InvalidMediaException(INVALID_MEDIA_PREFIX_MSG)
        return ParallelDownloadResult(prefix = prefix, contentType = capturedContentType.get())
    }

    private fun isRetryableSingleStreamHttp(code: Int): Boolean =
        code !in NON_RETRYABLE_HTTP && (code == 408 || code == 429 || code in 500..599)

    private fun isPrematureEofProtocolException(e: ProtocolException): Boolean =
        e.message.orEmpty().contains("unexpected end of stream", ignoreCase = true)

    private fun isDiskFullError(e: Throwable): Boolean {
        var cur: Throwable? = e
        while (cur != null) {
            val msg = cur.message.orEmpty()
            if (msg.contains("ENOSPC", ignoreCase = true) || msg.contains("No space", ignoreCase = true)) {
                return true
            }
            cur = cur.cause
        }
        return false
    }

    // First use an already-open 200 body (closing it and disposing its cancellation handle
    // as soon as attempt 0 finishes). A retry always uses a fresh single-stream call.
    private suspend inline fun <T> singleAttempt(
        response: CancellableResponse?,
        client: OkHttpClient,
        request: Request,
        block: (Response) -> T,
    ): T = if (response != null) {
        response.use { block(it.response) }
    } else {
        executeCancellable(client, request, block)
    }

    internal suspend fun downloadSingleStreamWithTarget(
        targetUrl: String,
        headers: Map<String, String>,
        cookieHeader: String?,
        displayName: String,
        expectedTotalBytes: Long,
        client: OkHttpClient,
        openOutput: () -> OutputTarget?,
        validateIsoBmff: (OutputTarget, Long) -> IsoBmffValidator.ValidationResult,
        markComplete: (OutputTarget) -> Unit,
        onProgress: (DownloadState.Downloading) -> Unit,
        publishIfAllowed: (() -> Unit) -> Boolean = { publish ->
            publish()
            true
        },
        retryDelayMs: (Int) -> Long = { attempt -> 300L * attempt },
        firstResponse: CancellableResponse? = null,
    ): DownloadState = withContext(Dispatchers.IO) {
        var pendingFirstResponse = firstResponse
        var lastFailure = DownloadState.Failed("网络下载失败：未知错误")
        for (attempt in 0..MAX_SINGLE_STREAM_RETRIES) {
            if (!coroutineContext.isActive) {
                pendingFirstResponse?.close()
                coroutineContext.ensureActive()
            }
            var target: OutputTarget? = null
            var completed = false
            var retryFailure: DownloadState.Failed? = null
            // Once a gallery target exists, retry only failures reading the network.
            // Writes, flushes, closes and local validation can all throw IOException.
            var networkIo = true
            try {
                val initialResponse = pendingFirstResponse
                pendingFirstResponse = null
                val req = try {
                    baseRequestBuilder(targetUrl, headers, cookieHeader).get().build()
                } catch (t: Throwable) {
                    initialResponse?.close()
                    throw t
                }
                val attemptResult: DownloadState? = singleAttempt(
                    initialResponse, client, req,
                ) executeCancellable@{ resp ->
                    if (!resp.isSuccessful) {
                        val failed = DownloadState.Failed("下载失败（HTTP ${resp.code}）")
                        if (isRetryableSingleStreamHttp(resp.code)) {
                            retryFailure = failed
                            return@executeCancellable null
                        }
                        return@executeCancellable failed
                    }
                    val ct = resp.header("Content-Type")
                    if (isBadMediaContentType(ct)) {
                        return@executeCancellable DownloadState.Failed("视频直链已失效（返回 $ct），请重新解析")
                    }
                    val body = resp.body ?: return@executeCancellable DownloadState.Failed("响应体为空")
                    val declaredLength = body.contentLength()
                    if (declaredLength > MAX_DOWNLOAD_BYTES || expectedTotalBytes > MAX_DOWNLOAD_BYTES) {
                        return@executeCancellable DownloadState.Failed("视频超过 800 MB 下载上限")
                    }
                    val rangeHeader = resp.header("Content-Range")
                    if (!isCompleteSingleResponse(resp.code, rangeHeader, declaredLength, expectedTotalBytes)) {
                        return@executeCancellable DownloadState.Failed("服务器只返回了部分视频内容或未提供文件大小，已停止保存，请重新解析")
                    }
                    val total = resolveExpectedTotalBytes(resp.code, rangeHeader, declaredLength, expectedTotalBytes)
                    if (total !in 1L..MAX_DOWNLOAD_BYTES) {
                        return@executeCancellable DownloadState.Failed("无法确认视频总大小，已停止保存，请重新解析")
                    }
                    val prefix = responsePrefix(body)
                    val mediaKind = MediaContent.classify(prefix, ct)
                    if (!MediaContent.isSingleFile(mediaKind)) {
                        return@executeCancellable DownloadState.Failed(INVALID_MEDIA_PREFIX_MSG)
                    }
                    val outTarget = try {
                        openOutput()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        coroutineContext.ensureActive()
                        null
                    } ?: return@executeCancellable DownloadState.Failed("无法创建系统相册视频文件（请检查存储权限）")
                    target = outTarget
                    networkIo = false

                    outTarget.stream.use { os ->
                        body.byteStream().use { input ->
                            val buf = ByteArray(IO_BUF_SIZE)
                            var readTotal = 0L
                            var lastTime = System.currentTimeMillis()
                            var lastBytes = 0L
                            var emaSpeed = 0.0
                            while (true) {
                                coroutineContext.ensureActive()
                                networkIo = true
                                val n = input.read(buf)
                                networkIo = false
                                if (n <= 0) break
                                if (readTotal > MAX_DOWNLOAD_BYTES - n.toLong()) {
                                    return@executeCancellable DownloadState.Failed("视频超过 800 MB 下载上限，已自动清理残余文件")
                                }
                                if (readTotal + n.toLong() > total) {
                                    return@executeCancellable DownloadState.Failed("下载字节数超出预期（已收 ${readTotal + n} / $total 字节），已自动清理残余文件")
                                }
                                os.write(buf, 0, n)
                                readTotal += n
                                val now = System.currentTimeMillis()
                                val dt = now - lastTime
                                if (dt >= 250L || readTotal >= total) {
                                    if (dt >= 250L) {
                                        val instant = ((readTotal - lastBytes) * 1000.0) / dt
                                        emaSpeed = if (emaSpeed <= 0.0) instant else (0.3 * instant + 0.7 * emaSpeed)
                                        lastTime = now
                                        lastBytes = readTotal
                                    }
                                    val progress = (readTotal.toFloat() / total.toFloat()).coerceIn(0f, 1f)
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
                            if (readTotal != total) {
                                retryFailure = DownloadState.Failed("下载中断（已收 $readTotal / $total 字节），已自动清理残余文件")
                                return@executeCancellable null
                            }
                        }
                    }
                    coroutineContext.ensureActive()
                    if (mediaKind == MediaContent.MediaKind.MP4) {
                        val validation = validateIsoBmff(outTarget, total)
                        if (validation is IsoBmffValidator.ValidationResult.Invalid) {
                            return@executeCancellable DownloadState.Failed("视频文件结构不完整或已截断，已自动清理残余文件，请重试")
                        }
                    }
                    coroutineContext.ensureActive()
                    val published = try {
                        publishIfAllowed {
                            coroutineContext.ensureActive()
                            markComplete(outTarget)
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        coroutineContext.ensureActive()
                        return@executeCancellable DownloadState.Failed("网络下载失败：${e.message ?: "未知错误"}")
                    }
                    if (!published) {
                        throw CancellationException("Download generation superseded before publish")
                    }
                    completed = true
                    DownloadState.Saved(displayName = displayName, uriString = outTarget.uriString)
                }
                if (attemptResult != null) {
                    return@withContext attemptResult
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: BlockedUrlException) {
                coroutineContext.ensureActive()
                return@withContext DownloadState.Failed("网络下载失败：${e.message ?: "未知错误"}")
            } catch (e: ProtocolException) {
                coroutineContext.ensureActive()
                if (!networkIo || !isPrematureEofProtocolException(e)) {
                    return@withContext DownloadState.Failed("网络下载失败：${e.message ?: "未知错误"}")
                }
                retryFailure = DownloadState.Failed("网络下载失败：${e.message ?: "未知错误"}")
            } catch (e: IOException) {
                coroutineContext.ensureActive()
                if (!networkIo || isDiskFullError(e)) {
                    return@withContext DownloadState.Failed("保存视频失败：${e.message ?: "未知错误"}")
                }
                if (e is javax.net.ssl.SSLPeerUnverifiedException || e is javax.net.ssl.SSLHandshakeException) {
                    return@withContext DownloadState.Failed("网络下载失败：${e.message ?: "未知错误"}")
                }
                retryFailure = DownloadState.Failed("网络下载失败：${e.message ?: "未知错误"}")
            } catch (e: Exception) {
                coroutineContext.ensureActive()
                return@withContext DownloadState.Failed("网络下载失败：${e.message ?: "未知错误"}")
            } finally {
                if (!completed) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        target?.cleanup?.invoke()
                    }
                }
            }

            lastFailure = retryFailure ?: DownloadState.Failed("网络下载失败：未知错误")
            if (attempt < MAX_SINGLE_STREAM_RETRIES) {
                delay(retryDelayMs(attempt + 1))
            }
        }
        lastFailure
    }

    internal fun validateWrittenIsoBmff(
        context: Context,
        target: GalleryTarget,
        expectedLength: Long,
    ): IsoBmffValidator.ValidationResult {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val uri = target.uri
                    ?: return IsoBmffValidator.ValidationResult.Invalid("Missing pending MediaStore URI")
                val pfd = context.contentResolver.openFileDescriptor(uri, "r")
                    ?: return IsoBmffValidator.ValidationResult.Invalid("Unable to open pending MediaStore file descriptor")
                ParcelFileDescriptor.AutoCloseInputStream(pfd).use { fis ->
                    IsoBmffValidator.validate(fis.channel, expectedLength = expectedLength)
                }
            } else {
                val file = target.legacyFile
                    ?: return IsoBmffValidator.ValidationResult.Invalid("Missing legacy output file")
                IsoBmffValidator.validate(file, expectedLength = expectedLength)
            }
        } catch (e: Exception) {
            IsoBmffValidator.ValidationResult.Invalid("ISO-BMFF validation failed: ${e.message ?: "I/O error"}")
        }
    }

    internal suspend fun saveTempFileWithTarget(
        srcFile: File,
        displayName: String,
        expectedTotalBytes: Long,
        openOutput: () -> OutputTarget?,
        markComplete: (OutputTarget) -> Unit,
        openSourceStream: (File) -> InputStream = ::FileInputStream,
        publishIfAllowed: (() -> Unit) -> Boolean = { publish ->
            publish()
            true
        },
    ): DownloadState {
        var target: OutputTarget? = null
        var completed = false
        return try {
            coroutineContext.ensureActive()
            if (expectedTotalBytes !in 1L..MAX_DOWNLOAD_BYTES) {
                return DownloadState.Failed("无法确认视频总大小，已停止保存")
            }
            val srcLength = srcFile.length()
            if (srcLength !in 1L..MAX_DOWNLOAD_BYTES || srcLength != expectedTotalBytes) {
                return DownloadState.Failed("下载文件大小不完整（实际 $srcLength / 预期 $expectedTotalBytes 字节），已停止保存")
            }
            val prefix = FileInputStream(srcFile).use { input ->
                val bytes = ByteArray(MEDIA_PREFIX_BYTES)
                var count = 0
                while (count < bytes.size) {
                    val read = input.read(bytes, count, bytes.size - count)
                    if (read <= 0) break
                    count += read
                }
                bytes.copyOf(count)
            }
            val mediaKind = MediaContent.classify(prefix, null)
            if (!MediaContent.isSingleFile(mediaKind)) {
                return DownloadState.Failed(INVALID_MEDIA_PREFIX_MSG)
            }
            if (mediaKind == MediaContent.MediaKind.MP4) {
                val validation = IsoBmffValidator.validate(srcFile, expectedLength = srcLength)
                if (validation is IsoBmffValidator.ValidationResult.Invalid) {
                    return DownloadState.Failed("视频文件结构不完整或已截断，已停止保存，请重试")
                }
            }
            val outTarget = openOutput()
                ?: return DownloadState.Failed("无法创建系统相册视频文件（请检查存储权限）")
            target = outTarget
            var copiedBytes = 0L
            outTarget.stream.use { os ->
                openSourceStream(srcFile).use { input ->
                    val buf = ByteArray(COPY_BUF_SIZE)
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buf)
                        if (n <= 0) break
                        if (n.toLong() > srcLength - copiedBytes) {
                            return DownloadState.Failed("写入系统相册超出预期，已自动清理残余文件")
                        }
                        os.write(buf, 0, n)
                        copiedBytes += n.toLong()
                    }
                    os.flush()
                }
            }
            if (copiedBytes != srcLength) {
                return DownloadState.Failed("写入系统相册不完整（已写入 $copiedBytes / $srcLength 字节），已自动清理残余文件")
            }
            val publishContext = coroutineContext
            publishContext.ensureActive()
            val published = publishIfAllowed {
                publishContext.ensureActive()
                markComplete(outTarget)
            }
            if (!published) {
                throw CancellationException("Download generation superseded before publish")
            }
            completed = true
            DownloadState.Saved(displayName = displayName, uriString = outTarget.uriString)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            coroutineContext.ensureActive()
            DownloadState.Failed("写入相册失败：${e.message ?: "未知错误"}")
        } finally {
            if (!completed) {
                withContext(NonCancellable + Dispatchers.IO) {
                    target?.cleanup?.invoke()
                }
            }
        }
    }

    internal fun markMediaStoreComplete(context: Context, target: GalleryTarget, mimeType: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val uri = target.uri ?: throw IOException("系统相册未能完成文件发布")
            val doneValues = ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
            }
            if (context.contentResolver.update(uri, doneValues, null, null) != 1) {
                throw IOException("系统相册未能完成文件发布")
            }
            synchronized(pendingRowsLock) { unregisterActivePendingUri(target.uriString) }
        } else {
            target.legacyFile?.let { file ->
                MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf(mimeType), null)
            }
        }
    }

    internal interface GalleryTarget {
        val uri: Uri?
        val uriString: String
        val legacyFile: File?
        val cleanup: () -> Unit
    }

    internal data class OutputTarget(
        val stream: OutputStream,
        override val uri: Uri?,
        override val uriString: String = uri?.toString().orEmpty(),
        override val legacyFile: File? = null,
        override val cleanup: () -> Unit,
    ) : GalleryTarget

    internal class RandomAccessTarget(
        val channel: FileChannel,
        override val uri: Uri?,
        override val uriString: String = uri?.toString().orEmpty(),
        override val legacyFile: File? = null,
        private val closeAction: () -> Unit,
        override val cleanup: () -> Unit,
    ) : GalleryTarget, Closeable {
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                closeAction()
            }
        }
    }

    internal fun supportsPendingGalleryWrites(sdk: Int): Boolean = sdk >= Build.VERSION_CODES.Q

    internal fun openRandomAccessOutput(context: Context, displayName: String, mimeType: String): RandomAccessTarget? {
        // Legacy public Movies files have no IS_PENDING isolation. Use the existing
        // sequential fallback instead of exposing an unvalidated sparse target.
        if (!supportsPendingGalleryWrites(Build.VERSION.SDK_INT)) return null
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, mimeType)
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/$GALLERY_SUBDIR")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = synchronized(pendingRowsLock) {
                val pendingUri = resolver.insert(collection, values) ?: return null
                registerActivePendingUri(pendingUri.toString())
                pendingUri
            }
            val uriStr = uri.toString()
            var pfd: ParcelFileDescriptor? = null
            val stream = try {
                pfd = resolver.openFileDescriptor(uri, "rw")
                    ?: throw IOException("无法打开系统相册文件")
                ParcelFileDescriptor.AutoCloseOutputStream(pfd)
            } catch (_: Exception) {
                runCatching { pfd?.close() }
                runCatching { resolver.delete(uri, null, null) }
                synchronized(pendingRowsLock) { unregisterActivePendingUri(uriStr) }
                return null
            }
            val closeAction = {
                runCatching { stream.close() }
                runCatching { pfd?.close() }
                Unit
            }
            RandomAccessTarget(
                channel = stream.channel,
                uri = uri,
                uriString = uriStr,
                legacyFile = null,
                closeAction = closeAction,
                cleanup = {
                    closeAction()
                    runCatching { resolver.delete(uri, null, null) }
                    synchronized(pendingRowsLock) { unregisterActivePendingUri(uriStr) }
                },
            )
        } catch (_: Exception) {
            null
        }
    }

    internal fun openOutputStream(context: Context, displayName: String, mimeType: String): OutputTarget? {
        val images = mimeType.startsWith("image/")
        val audio = mimeType.startsWith("audio/")
        val directory = when {
            images -> Environment.DIRECTORY_PICTURES
            audio -> Environment.DIRECTORY_MUSIC
            else -> Environment.DIRECTORY_MOVIES
        }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                    put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "$directory/$GALLERY_SUBDIR")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val collection = when {
                    images -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                    audio -> MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                    else -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                }
                val uri = synchronized(pendingRowsLock) {
                    val pendingUri = resolver.insert(collection, values) ?: return null
                    registerActivePendingUri(pendingUri.toString())
                    pendingUri
                }
                val uriStr = uri.toString()
                val stream = try {
                    resolver.openOutputStream(uri) ?: throw IOException("无法打开系统相册文件")
                } catch (_: Exception) {
                    runCatching { resolver.delete(uri, null, null) }
                    synchronized(pendingRowsLock) { unregisterActivePendingUri(uriStr) }
                    return null
                }
                OutputTarget(stream, uri, uriString = uriStr) {
                    runCatching { stream.close() }
                    runCatching { resolver.delete(uri, null, null) }
                    synchronized(pendingRowsLock) { unregisterActivePendingUri(uriStr) }
                }
            } else {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(directory),
                    GALLERY_SUBDIR,
                )
                if (!dir.exists()) dir.mkdirs()
                val file = File(dir, displayName)
                val stream = FileOutputStream(file)
                val uri = Uri.fromFile(file)
                OutputTarget(stream, uri, uri.toString(), legacyFile = file) {
                    runCatching { stream.close() }
                    runCatching { file.delete() }
                }
            }
        } catch (_: Exception) {
            null
        }
    }
}
