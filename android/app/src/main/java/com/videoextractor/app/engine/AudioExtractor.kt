package com.videoextractor.app.engine

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.core.IsoBmffValidator
import com.videoextractor.app.core.UrlUtils
import com.videoextractor.app.download.MediaDownloader
import com.videoextractor.app.model.DownloadState
import com.videoextractor.app.model.ExtractResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.Closeable
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

internal class AudioError(message: String) : IOException(message)

internal data class AudioSource(
    val title: String,
    val url: String,
    val pageUrl: String,
    val platform: String,
    val engine: String,
    val extension: String,
    val mime: String,
    val headers: Map<String, String> = emptyMap(),
    val isAudioOnly: Boolean = true,
    val filesizeBytes: Long? = null,
)

internal interface AudioOutputStore {
    fun openOutputStream(displayName: String, mimeType: String): MediaDownloader.OutputTarget?
    fun openRandomAccess(displayName: String, mimeType: String): MediaDownloader.RandomAccessTarget?
    fun openMuxTarget(displayName: String, mimeType: String): MediaDownloader.GalleryTarget?
    fun markComplete(target: MediaDownloader.GalleryTarget, mimeType: String)
}

internal class AndroidAudioOutputStore(private val context: Context) : AudioOutputStore {
    override fun openOutputStream(displayName: String, mimeType: String): MediaDownloader.OutputTarget? =
        MediaDownloader.openOutputStream(context, displayName, mimeType)

    override fun openRandomAccess(displayName: String, mimeType: String): MediaDownloader.RandomAccessTarget? =
        MediaDownloader.openRandomAccessOutput(context, displayName, mimeType)

    override fun openMuxTarget(displayName: String, mimeType: String): MediaDownloader.GalleryTarget? =
        if (MediaDownloader.supportsPendingGalleryWrites(Build.VERSION.SDK_INT)) {
            MediaDownloader.openRandomAccessOutput(context, displayName, mimeType)
        } else {
            MediaDownloader.openLegacyMediaFile(displayName, mimeType)
        }

    override fun markComplete(target: MediaDownloader.GalleryTarget, mimeType: String) {
        MediaDownloader.markMediaStoreComplete(context, target, mimeType)
    }
}

internal class AudioDownloadConfig(
    val httpClient: OkHttpClient = HttpClients.downloadH1,
    val singleStreamClient: OkHttpClient = HttpClients.download,
    val cookieProvider: (String) -> String? = HttpClients::webViewCookiesFor,
    val availableBytesProvider: (File) -> Long = MediaDownloader::availableBytesAt,
    val tempDirProvider: () -> File,
    val audioStore: AudioOutputStore,
    val urlValidator: (String) -> Boolean = AudioExtractor::allowed,
    val retryDelayMs: (Int) -> Long = { attempt -> 300L * attempt },
    val muxerRunner: suspend (File, MediaDownloader.GalleryTarget) -> Unit = { src, dest ->
        AudioExtractor.extractAudioTrackToM4a(src, dest)
    },
)

internal object AudioExtractor {
    internal const val MAX_AUDIO_BYTES = 128L * 1024L * 1024L
    private const val SNIFF_BYTES = 4096
    private const val DEFAULT_SAMPLE_BUFFER_BYTES = 256 * 1024
    private const val CACHE_RESERVE_BYTES = 10L * 1024L * 1024L
    private const val AUDIO_SIZE_LIMIT_MSG = "文件超过 128 MiB 上限，已取消"
    private const val INVALID_AUDIO_PREFIX_MSG = "下载地址未返回受支持的音频文件"

    internal val AUDIO_EXTENSIONS = setOf("m4a", "mp3", "opus", "aac", "ogg", "weba", "flac", "wav")

    internal val AUDIO_MIMES = mapOf(
        "m4a" to "audio/mp4",
        "mp3" to "audio/mpeg",
        "opus" to "audio/ogg",
        "ogg" to "audio/ogg",
        "weba" to "audio/webm",
        "aac" to "audio/aac",
        "flac" to "audio/flac",
        "wav" to "audio/wav",
    )

    internal fun mimeForExtension(ext: String): String =
        AUDIO_MIMES[ext.trim().lowercase().removePrefix(".")] ?: "audio/mp4"

    internal fun directAudioExtension(url: String): String? {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        return AUDIO_EXTENSIONS.firstOrNull { path.endsWith(".$it") }
    }

    internal fun classifyAudioPrefix(prefix: ByteArray, contentType: String?): Pair<String, String>? {
        val mime = contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        if (mime.contains("html") || mime.contains("json") || mime.contains("xml") ||
            mime.startsWith("text/") || mime.startsWith("image/")
        ) {
            return null
        }
        val text = prefix.toString(Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (text.startsWith("#EXTM3U") || text.startsWith("<") || text.startsWith("{") || text.startsWith("[")) {
            return null
        }
        if (prefix.size >= 3 && prefix[0] == 'I'.code.toByte() && prefix[1] == 'D'.code.toByte() && prefix[2] == '3'.code.toByte()) {
            return "mp3" to "audio/mpeg"
        }
        if (looksLikeMp3Frame(prefix)) {
            return "mp3" to "audio/mpeg"
        }
        if (prefix.size >= 4 && prefix.copyOfRange(0, 4).contentEquals("fLaC".toByteArray(Charsets.US_ASCII))) {
            return "flac" to "audio/flac"
        }
        if (prefix.size >= 4 && prefix.copyOfRange(0, 4).contentEquals("OggS".toByteArray(Charsets.US_ASCII))) {
            return "ogg" to "audio/ogg"
        }
        if (prefix.size >= 12 &&
            prefix.copyOfRange(0, 4).contentEquals("RIFF".toByteArray(Charsets.US_ASCII)) &&
            prefix.copyOfRange(8, 12).contentEquals("WAVE".toByteArray(Charsets.US_ASCII))
        ) {
            return "wav" to "audio/wav"
        }
        if (prefix.size >= 4 &&
            prefix[0] == 0x1A.toByte() && prefix[1] == 0x45.toByte() &&
            prefix[2] == 0xDF.toByte() && prefix[3] == 0xA3.toByte() &&
            mime.startsWith("audio/")
        ) {
            return "weba" to "audio/webm"
        }
        if (prefix.size >= 12 && prefix.copyOfRange(4, 8).contentEquals("ftyp".toByteArray(Charsets.US_ASCII))) {
            val brand = String(prefix, 8, 4, Charsets.US_ASCII)
            if (brand == "M4A " || brand == "M4B " || brand == "M4P " || mime.startsWith("audio/")) {
                return "m4a" to "audio/mp4"
            }
        }
        if (looksLikeAdtsAac(prefix)) {
            return "aac" to "audio/aac"
        }
        return null
    }

    internal fun audioPrefixError(prefix: ByteArray, contentType: String?): String? =
        if (classifyAudioPrefix(prefix, contentType) != null) null else INVALID_AUDIO_PREFIX_MSG

    private fun looksLikeMp3Frame(prefix: ByteArray): Boolean {
        if (prefix.size < 4) return false
        val b0 = prefix[0].toInt() and 0xFF
        val b1 = prefix[1].toInt() and 0xFF
        val b2 = prefix[2].toInt() and 0xFF
        if (b0 != 0xFF || (b1 and 0xE0) != 0xE0) return false
        val version = (b1 shr 3) and 0x03
        val layer = (b1 shr 1) and 0x03
        val bitrate = (b2 shr 4) and 0x0F
        val sampleRate = (b2 shr 2) and 0x03
        return version != 0x01 && layer != 0x00 && bitrate != 0x0F && sampleRate != 0x03
    }

    private fun looksLikeAdtsAac(prefix: ByteArray): Boolean {
        if (prefix.size < 4) return false
        val b0 = prefix[0].toInt() and 0xFF
        val b1 = prefix[1].toInt() and 0xFF
        val b2 = prefix[2].toInt() and 0xFF
        if (b0 != 0xFF || (b1 and 0xF6) != 0xF0) return false
        val sampleRate = (b2 shr 2) and 0x0F
        return sampleRate != 0x0F
    }

    internal fun allowed(url: String): Boolean =
        url.length <= 8192 && UrlUtils.isHttpsUrl(url) && !UrlUtils.isNonPublicUrl(url) &&
            UrlUtils.checkBlocked(url) == null

    private fun sanitizeHeaders(headers: Map<String, String>): Map<String, String> =
        headers.filter { (k, v) ->
            k.isNotBlank() && v.isNotBlank() &&
                !k.equals("Host", ignoreCase = true) &&
                !k.equals("Accept-Encoding", ignoreCase = true) &&
                !k.equals("Content-Length", ignoreCase = true) &&
                !k.equals("Cookie", ignoreCase = true)
        }

    private fun titleFromUrl(url: String): String {
        val segment = url.substringBefore('?').substringBefore('#').substringAfterLast('/')
        return segment.substringBeforeLast('.').takeIf { it.isNotBlank() }?.take(64) ?: "audio"
    }

    private suspend fun probeDirectAudio(url: String): AudioSource? {
        val hintExt = directAudioExtension(url) ?: return null
        if (!allowed(url)) throw AudioError("不支持该链接或地址不安全")
        val client = HttpClients.default.newBuilder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
        val req = Request.Builder()
            .url(url)
            .header("Accept", "audio/*,*/*;q=0.8")
            .header("Accept-Encoding", "identity")
            .get()
            .build()
        return MediaDownloader.executeCancellable(client, req) { resp ->
            if (!resp.isSuccessful) {
                throw AudioError("无法读取音频直链（HTTP ${resp.code}）")
            }
            val finalUrl = resp.request.url.toString()
            if (!allowed(finalUrl)) {
                throw AudioError("音频跳转到了不受支持的地址")
            }
            val body = resp.body ?: throw AudioError("音频响应为空")
            val source = body.source()
            source.request(SNIFF_BYTES.toLong())
            val peek = source.buffer.clone()
            val prefix = peek.readByteArray(minOf(peek.size, SNIFF_BYTES.toLong()))
            val kind = classifyAudioPrefix(prefix, resp.header("Content-Type"))
                ?: throw AudioError("链接未返回受支持的音频文件")
            val ext = if (kind.first == "ogg" && hintExt == "opus") "opus" else kind.first
            val len = resp.header("Content-Length")?.toLongOrNull()?.takeIf { it > 0 }
            AudioSource(
                title = titleFromUrl(finalUrl),
                url = finalUrl,
                pageUrl = url,
                platform = UrlUtils.platformOf(finalUrl),
                engine = "direct-audio",
                extension = ext,
                mime = mimeForExtension(ext),
                isAudioOnly = true,
                filesizeBytes = len,
            )
        }
    }

    suspend fun extract(appContext: Context, rawInput: String): AudioSource {
        val extracted = UrlUtils.extractUrl(rawInput)
            ?: throw AudioError("未在输入内容中识别到 http(s) 链接，请粘贴完整分享口令或链接")
        val upgraded = UrlUtils.upgradeKnownPlatformHttp(extracted)
        if (!UrlUtils.isHttpsUrl(upgraded)) {
            throw AudioError("仅支持 HTTPS 链接，请使用平台提供的安全分享链接")
        }
        UrlUtils.checkBlocked(upgraded)?.let { throw AudioError(it) }

        val resolved = withContext(Dispatchers.IO) { UrlUtils.expandShareUrl(upgraded) }
        if (!UrlUtils.isHttpsUrl(resolved)) {
            throw AudioError("链接跳转到了不安全的 HTTP 地址，已停止解析")
        }
        UrlUtils.checkBlocked(resolved)?.let { throw AudioError(it) }

        if (directAudioExtension(resolved) != null) {
            return withContext(Dispatchers.IO) {
                probeDirectAudio(resolved) ?: throw AudioError("无法识别该直链音频")
            }
        }

        return when (val res = VideoExtractorEngine(appContext).extract(rawInput)) {
            is ExtractResult.Success -> {
                val video = res.video
                if (video.isHls || video.isDash) {
                    throw AudioError("当前源为分段流（HLS/DASH），暂无法在手机端直接剥离纯音频；可复制链接在桌面端提取")
                }
                val directExt = directAudioExtension(video.directUrl)
                val videoExt = video.ext.trim().lowercase().removePrefix(".")
                val isAudioOnly = directExt != null || videoExt in AUDIO_EXTENSIONS
                val ext = if (isAudioOnly) (directExt ?: videoExt) else "m4a"
                AudioSource(
                    title = video.title.ifBlank { "audio" },
                    url = video.directUrl,
                    pageUrl = video.pageUrl,
                    platform = video.platform,
                    engine = video.engine,
                    extension = ext,
                    mime = mimeForExtension(ext),
                    headers = video.headers,
                    isAudioOnly = isAudioOnly,
                    filesizeBytes = video.filesizeBytes,
                )
            }
            is ExtractResult.NeedsAuth -> throw AudioError("${res.platform} 需要登录或风控验证：${res.message}")
            is ExtractResult.Blocked -> throw AudioError(res.message)
            is ExtractResult.NoVideo -> throw AudioError(res.message)
            is ExtractResult.Failure -> throw AudioError(res.message)
        }
    }

    suspend fun saveToMusic(
        context: Context,
        source: AudioSource,
        onStatus: (String) -> Unit = {},
    ) {
        saveToMusic(
            config = AudioDownloadConfig(
                tempDirProvider = { context.cacheDir },
                audioStore = AndroidAudioOutputStore(context),
            ),
            source = source,
            onStatus = onStatus,
        )
    }

    internal suspend fun saveToMusic(
        config: AudioDownloadConfig,
        source: AudioSource,
        onStatus: (String) -> Unit = {},
    ) = withContext(Dispatchers.IO) {
        if (!config.urlValidator(source.url)) {
            throw AudioError("音频地址不安全或不受支持")
        }
        val cleanHeaders = sanitizeHeaders(source.headers)
        if (source.isAudioOnly) {
            onStatus("正在下载音频…")
            val safeExt = source.extension.ifBlank { "m4a" }
            val displayName = "Audio_${UUID.randomUUID()}.$safeExt"
            val mimeType = source.mime.ifBlank { mimeForExtension(safeExt) }
            downloadWithSharedEngine(
                config = config,
                sourceUrl = source.url,
                headers = cleanHeaders,
                displayName = displayName,
                prefixValidator = ::audioPrefixError,
                openRandomAccess = { config.audioStore.openRandomAccess(displayName, mimeType) },
                openOutput = { config.audioStore.openOutputStream(displayName, mimeType) },
                markComplete = { target -> config.audioStore.markComplete(target, mimeType) },
                openOutputErrorMessage = "无法创建音乐目录文件",
            )
            return@withContext
        }

        onStatus("正在下载媒体以无损抽取音轨…")
        val cacheDir = config.tempDirProvider()
        val tempFile = File(cacheDir, "${MediaDownloader.TMP_PREFIX}audio_src_${UUID.randomUUID()}.tmp")
        MediaDownloader.registerActiveTempFile(tempFile)
        var destTarget: MediaDownloader.GalleryTarget? = null
        var completed = false
        try {
            downloadWithSharedEngine(
                config = config,
                sourceUrl = source.url,
                headers = cleanHeaders,
                displayName = tempFile.name,
                prefixValidator = MediaDownloader::mediaPrefixError,
                openRandomAccess = {
                    runCatching {
                        val raf = RandomAccessFile(tempFile, "rw")
                        val closeAction = {
                            runCatching { raf.close() }
                            Unit
                        }
                        MediaDownloader.RandomAccessTarget(
                            channel = raf.channel,
                            uri = null,
                            uriString = tempFile.absolutePath,
                            legacyFile = tempFile,
                            closeAction = closeAction,
                            cleanup = {
                                closeAction()
                                runCatching { tempFile.delete() }
                                Unit
                            },
                            fileDescriptor = raf.fd,
                        )
                    }.getOrNull()
                },
                openOutput = {
                    runCatching {
                        val fos = FileOutputStream(tempFile)
                        MediaDownloader.OutputTarget(
                            stream = fos,
                            uri = null,
                            uriString = tempFile.absolutePath,
                            legacyFile = tempFile,
                            cleanup = {
                                runCatching { fos.close() }
                                runCatching { tempFile.delete() }
                                Unit
                            },
                        )
                    }.getOrNull()
                },
                markComplete = { /* Keep temp MP4 in cacheDir for demuxing; cleaned up in finally. */ },
                openOutputErrorMessage = "无法创建临时缓存文件",
            )

            coroutineContext.ensureActive()
            onStatus("正在无损抽取 AAC 音轨 (.m4a)…")
            val displayName = "Audio_${UUID.randomUUID()}.m4a"
            val mimeType = "audio/mp4"
            val target = config.audioStore.openMuxTarget(displayName, mimeType)
                ?: throw IOException("无法创建音乐目录文件")
            destTarget = target

            config.muxerRunner(tempFile, target)
            if (target is Closeable) {
                target.close()
            }
            coroutineContext.ensureActive()
            config.audioStore.markComplete(target, mimeType)
            completed = true
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching { tempFile.delete() }
                MediaDownloader.unregisterActiveTempFile(tempFile)
                if (!completed) {
                    runCatching { (destTarget as? Closeable)?.close() }
                    runCatching { destTarget?.cleanup?.invoke() }
                }
            }
        }
    }

    private suspend fun downloadWithSharedEngine(
        config: AudioDownloadConfig,
        sourceUrl: String,
        headers: Map<String, String>,
        displayName: String,
        prefixValidator: (ByteArray, String?) -> String?,
        openRandomAccess: () -> MediaDownloader.RandomAccessTarget?,
        openOutput: () -> MediaDownloader.OutputTarget?,
        markComplete: (MediaDownloader.GalleryTarget) -> Unit,
        openOutputErrorMessage: String,
    ) {
        val originCookie = config.cookieProvider(sourceUrl)
        val cacheDir = config.tempDirProvider()
        val probeResult = MediaDownloader.probe(
            client = config.singleStreamClient,
            url = sourceUrl,
            headers = headers,
            cookieHeader = originCookie,
            maxBytes = MAX_AUDIO_BYTES,
            prefixValidator = prefixValidator,
        )
        val probeInfo = probeResult.info
        var liveProbeResponse = probeResult.openResponse
        val availBytes: Long
        try {
            coroutineContext.ensureActive()

            if (!config.urlValidator(probeInfo.resolvedUrl)) {
                throw AudioError("音频地址不安全或不受支持")
            }
            if (probeInfo.invalidContentType != null) {
                throw AudioError(INVALID_AUDIO_PREFIX_MSG)
            }
            probeInfo.invalidMediaReason?.let { throw AudioError(it) }

            if (probeInfo.totalBytes > MAX_AUDIO_BYTES) {
                throw AudioError(AUDIO_SIZE_LIMIT_MSG)
            }

            availBytes = config.availableBytesProvider(cacheDir)
            if (probeInfo.totalBytes > 0L && !MediaDownloader.hasStorageCapacity(
                    availableBytes = availBytes,
                    totalBytes = probeInfo.totalBytes,
                    copies = 1,
                    reserveBytes = CACHE_RESERVE_BYTES,
                )
            ) {
                throw AudioError("设备可用存储空间不足，无法保存该音频")
            }

            if (liveProbeResponse != null) {
                val initialResponse = liveProbeResponse
                liveProbeResponse = null
                val state = try {
                    MediaDownloader.downloadSingleStreamWithTarget(
                        targetUrl = sourceUrl,
                        headers = headers,
                        cookieHeader = originCookie,
                        displayName = displayName,
                        expectedTotalBytes = probeInfo.totalBytes,
                        client = config.singleStreamClient,
                        openOutput = openOutput,
                        validateIsoBmff = { _, _ -> IsoBmffValidator.ValidationResult.Valid },
                        markComplete = markComplete,
                        onProgress = {},
                        retryDelayMs = config.retryDelayMs,
                        firstResponse = initialResponse,
                        maxBytes = MAX_AUDIO_BYTES,
                        prefixValidator = prefixValidator,
                        allowUnknownLength = true,
                        sizeLimitErrorMessage = AUDIO_SIZE_LIMIT_MSG,
                        openOutputErrorMessage = openOutputErrorMessage,
                        shouldValidateIsoBmff = { _, _ -> false },
                    )
                } catch (t: Throwable) {
                    initialResponse.close()
                    throw t
                }
                if (state is DownloadState.Failed) {
                    throw AudioError(state.error)
                }
                return
            }
        } finally {
            liveProbeResponse?.close()
        }

        val effectiveUrl = probeInfo.resolvedUrl
        val effectiveCookies = config.cookieProvider(effectiveUrl)
        val canUseParallel = MediaDownloader.hasStorageCapacity(
            availableBytes = availBytes,
            totalBytes = probeInfo.totalBytes,
            copies = 1,
            reserveBytes = CACHE_RESERVE_BYTES,
        )
        val threads = if (probeInfo.supportsRange && canUseParallel) {
            MediaDownloader.chooseThreadCount(probeInfo.totalBytes)
        } else {
            1
        }

        var fallbackUrl = effectiveUrl
        var fallbackCookies = effectiveCookies

        if (threads > 1 && probeInfo.totalBytes >= MediaDownloader.MIN_PARALLEL_BYTES) {
            val target = try {
                openRandomAccess()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                null
            }
            if (target != null) {
                var completed = false
                try {
                    val result = MediaDownloader.downloadParallelToTarget(
                        client = config.httpClient,
                        retryDelayMs = config.retryDelayMs,
                        targetUrl = effectiveUrl,
                        headers = headers,
                        cookieHeader = effectiveCookies,
                        totalBytes = probeInfo.totalBytes,
                        threads = threads,
                        target = target,
                        onProgress = {},
                        maxBytes = MAX_AUDIO_BYTES,
                        prefixValidator = prefixValidator,
                    )
                    coroutineContext.ensureActive()
                    prefixValidator(result.prefix, result.contentType)?.let { reason ->
                        throw AudioError(reason)
                    }
                    coroutineContext.ensureActive()
                    markComplete(target)
                    completed = true
                    return
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: AudioError) {
                    throw e
                } catch (e: MediaDownloader.InvalidMediaException) {
                    throw AudioError(e.message ?: INVALID_AUDIO_PREFIX_MSG)
                } catch (e: MediaDownloader.HttpStatusException) {
                    coroutineContext.ensureActive()
                    if (e.code == 403 || e.code == 410) {
                        fallbackUrl = sourceUrl
                        fallbackCookies = originCookie
                    }
                } catch (e: IOException) {
                    coroutineContext.ensureActive()
                    val msg = e.message.orEmpty()
                    if (msg.contains("ENOSPC", ignoreCase = true) || msg.contains("No space", ignoreCase = true)) {
                        throw AudioError("设备存储空间不足")
                    }
                    // Fall back to single-stream download.
                } catch (_: Exception) {
                    coroutineContext.ensureActive()
                } finally {
                    if (!completed) {
                        withContext(NonCancellable + Dispatchers.IO) {
                            runCatching { target.close() }
                            runCatching { target.cleanup() }
                        }
                    }
                }
            }
        }

        val state = MediaDownloader.downloadSingleStreamWithTarget(
            targetUrl = fallbackUrl,
            headers = headers,
            cookieHeader = fallbackCookies,
            displayName = displayName,
            expectedTotalBytes = probeInfo.totalBytes,
            client = config.singleStreamClient,
            openOutput = openOutput,
            validateIsoBmff = { _, _ -> IsoBmffValidator.ValidationResult.Valid },
            markComplete = markComplete,
            onProgress = {},
            retryDelayMs = config.retryDelayMs,
            maxBytes = MAX_AUDIO_BYTES,
            prefixValidator = prefixValidator,
            allowUnknownLength = true,
            sizeLimitErrorMessage = AUDIO_SIZE_LIMIT_MSG,
            openOutputErrorMessage = openOutputErrorMessage,
            shouldValidateIsoBmff = { _, _ -> false },
        )
        if (state is DownloadState.Failed) {
            throw AudioError(state.error)
        }
    }

    internal suspend fun extractAudioTrackToM4a(srcFile: File, destFile: File) {
        extractAudioTrackToM4a(srcFile = srcFile, destFd = null, destFile = destFile)
    }

    internal suspend fun extractAudioTrackToM4a(srcFile: File, destTarget: MediaDownloader.GalleryTarget) {
        val destFd = (destTarget as? MediaDownloader.RandomAccessTarget)?.fileDescriptor
        extractAudioTrackToM4a(srcFile = srcFile, destFd = destFd, destFile = destTarget.legacyFile)
    }

    private suspend fun extractAudioTrackToM4a(
        srcFile: File,
        destFd: FileDescriptor?,
        destFile: File?,
    ) {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var started = false
        try {
            extractor.setDataSource(srcFile.absolutePath)
            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    audioFormat = format
                    break
                }
            }
            if (audioTrackIndex < 0 || audioFormat == null) {
                throw AudioError("该视频未包含音频轨道")
            }
            val trackMime = audioFormat.getString(MediaFormat.KEY_MIME).orEmpty()
            if (trackMime != MediaFormat.MIMETYPE_AUDIO_AAC) {
                throw AudioError("当前音轨编码（$trackMime）暂不支持在手机端无损封装为 M4A")
            }
            extractor.selectTrack(audioTrackIndex)
            muxer = when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && destFd != null ->
                    MediaMuxer(destFd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                destFile != null ->
                    MediaMuxer(destFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                else ->
                    throw AudioError("无法创建音乐目录文件")
            }
            val muxTrack = muxer.addTrack(audioFormat)
            muxer.start()
            started = true

            val maxInput = if (audioFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                audioFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceIn(64 * 1024, 2 * 1024 * 1024)
            } else {
                DEFAULT_SAMPLE_BUFFER_BYTES
            }
            val buffer = ByteBuffer.allocate(maxInput)
            val info = MediaCodec.BufferInfo()
            var totalBytes = 0L
            while (true) {
                coroutineContext.ensureActive()
                info.offset = 0
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                totalBytes += size
                if (totalBytes > MAX_AUDIO_BYTES) {
                    throw AudioError("抽取的音频超过 128 MiB 上限")
                }
                info.size = size
                info.presentationTimeUs = extractor.sampleTime
                info.flags = extractor.sampleFlags
                muxer.writeSampleData(muxTrack, buffer, info)
                extractor.advance()
            }
            if (totalBytes <= 0L) {
                throw AudioError("未能从视频中读取到音频采样")
            }
            muxer.stop()
            started = false
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: AudioError) {
            destFile?.delete()
            throw e
        } catch (e: Exception) {
            destFile?.delete()
            throw AudioError("音频轨道抽取失败：${e.message ?: "格式不支持"}")
        } finally {
            runCatching { extractor.release() }
            if (muxer != null) {
                if (started) runCatching { muxer.stop() }
                runCatching { muxer.release() }
            }
        }
    }
}
