package com.videoextractor.app.engine

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.core.UrlUtils
import com.videoextractor.app.model.ExtractResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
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

internal object AudioExtractor {
    internal const val MAX_AUDIO_BYTES = 128L * 1024L * 1024L
    private const val SNIFF_BYTES = 4096
    private const val COPY_BUFFER_BYTES = 64 * 1024
    private const val DEFAULT_SAMPLE_BUFFER_BYTES = 256 * 1024
    private val CONTENT_RANGE_PREFIX_RE = Regex("""^bytes\s+0-(\d+)/(\d+|\*)$""", RegexOption.IGNORE_CASE)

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

    private fun allowed(url: String): Boolean =
        url.length <= 8192 && UrlUtils.isHttpsUrl(url) && !UrlUtils.isNonPublicUrl(url) &&
            UrlUtils.checkBlocked(url) == null

    private fun titleFromUrl(url: String): String {
        val segment = url.substringBefore('?').substringBefore('#').substringAfterLast('/')
        return segment.substringBeforeLast('.').takeIf { it.isNotBlank() }?.take(64) ?: "audio"
    }

    private fun parseProbeRange(header: String?): Pair<Long, Long?> {
        val trimmed = header?.trim().orEmpty()
        val match = CONTENT_RANGE_PREFIX_RE.matchEntire(trimmed)
            ?: throw AudioError("音频服务器返回了错误的分段范围")
        val end = match.groupValues[1].toLongOrNull()
            ?: throw AudioError("音频服务器返回了错误的分段范围")
        if (end >= SNIFF_BYTES) throw AudioError("音频服务器返回了错误的分段范围")
        val totalStr = match.groupValues[2]
        if (totalStr == "*") return (end + 1) to null
        val total = totalStr.toLongOrNull()
            ?: throw AudioError("音频服务器返回了错误的分段范围")
        if (total <= end) {
            throw AudioError("音频服务器返回了错误的分段范围")
        }
        return (end + 1) to total
    }

    internal fun probeDirectAudio(
        url: String,
        httpClient: OkHttpClient = HttpClients.default,
    ): AudioSource? {
        val hintExt = directAudioExtension(url) ?: return null
        if (!allowed(url)) throw AudioError("不支持该链接或地址不安全")
        val client = httpClient.newBuilder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
        val req = Request.Builder()
            .url(url)
            .header("Accept", "audio/*,*/*;q=0.8")
            .header("Accept-Encoding", "identity")
            .header("Range", "bytes=0-${SNIFF_BYTES - 1}")
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            if (resp.code !in setOf(200, 206)) {
                throw AudioError("无法读取音频直链（HTTP ${resp.code}）")
            }
            val range = if (resp.code == 206) parseProbeRange(resp.header("Content-Range")) else null
            val len = if (range != null) range.second else resp.header("Content-Length")?.toLongOrNull()?.takeIf { it > 0 }
            val finalUrl = resp.request.url.toString()
            if (!allowed(finalUrl)) {
                throw AudioError("音频跳转到了不受支持的地址")
            }
            val body = resp.body ?: throw AudioError("音频响应为空")
            val source = body.source()
            val prefixBuffer = Buffer()
            var remaining = range?.first ?: SNIFF_BYTES.toLong()
            while (remaining > 0L) {
                val read = source.read(prefixBuffer, remaining)
                if (read == -1L) break
                remaining -= read
            }
            if (range != null && (remaining != 0L || !source.exhausted())) {
                throw AudioError("音频服务器返回的分段长度不符")
            }
            val prefix = prefixBuffer.readByteArray()
            val kind = classifyAudioPrefix(prefix, resp.header("Content-Type"))
                ?: throw AudioError("链接未返回受支持的音频文件")
            val ext = if (kind.first == "ogg" && hintExt == "opus") "opus" else kind.first
            return AudioSource(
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

    suspend fun extract(
        appContext: Context,
        rawInput: String,
        httpClient: OkHttpClient = HttpClients.default,
        videoExtractor: suspend (String) -> ExtractResult = { resolvedUrl ->
            VideoExtractorEngine(appContext).extractResolved(resolvedUrl)
        },
    ): AudioSource {
        val extracted = UrlUtils.extractUrl(rawInput)
            ?: throw AudioError("未在输入内容中识别到 http(s) 链接，请粘贴完整分享口令或链接")
        val upgraded = UrlUtils.upgradeKnownPlatformHttp(extracted)
        if (!UrlUtils.isHttpsUrl(upgraded)) {
            throw AudioError("仅支持 HTTPS 链接，请使用平台提供的安全分享链接")
        }
        UrlUtils.checkBlocked(upgraded)?.let { throw AudioError(it) }

        val resolved = withContext(Dispatchers.IO) { UrlUtils.expandShareUrl(upgraded, httpClient) }
        if (!UrlUtils.isHttpsUrl(resolved)) {
            throw AudioError("链接跳转到了不安全的 HTTP 地址，已停止解析")
        }
        UrlUtils.checkBlocked(resolved)?.let { throw AudioError(it) }

        if (directAudioExtension(resolved) != null) {
            return withContext(Dispatchers.IO) {
                probeDirectAudio(resolved, httpClient) ?: throw AudioError("无法识别该直链音频")
            }
        }

        return when (val res = videoExtractor(resolved)) {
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

    suspend fun downloadToAudioFile(
        context: Context,
        source: AudioSource,
        onStatus: (String) -> Unit = {},
    ): File = withContext(Dispatchers.IO) {
        if (!allowed(source.url)) {
            throw AudioError("音频地址不安全或不受支持")
        }
        val cacheDir = context.cacheDir
        val token = UUID.randomUUID().toString()
        val srcExt = if (source.isAudioOnly) source.extension else "mp4"
        val tempFile = File(cacheDir, "ve_audio_src_$token.$srcExt")
        val outFile = if (source.isAudioOnly) tempFile else File(cacheDir, "ve_audio_$token.m4a")
        try {
            onStatus(if (source.isAudioOnly) "正在下载音频…" else "正在下载媒体以无损抽取音轨…")
            val parsedUrl = source.url.toHttpUrlOrNull()
                ?: throw AudioError("无效的音频链接")
            val client = HttpClients.playback(source.url)
            val reqBuilder = Request.Builder()
                .url(parsedUrl)
                .header("Accept-Encoding", "identity")
                .get()
            source.headers.forEach { (k, v) ->
                if (k.isNotBlank() && v.isNotBlank() && !k.equals("Host", true) &&
                    !k.equals("Accept-Encoding", true) && !k.equals("Content-Length", true)
                ) {
                    reqBuilder.header(k, v)
                }
            }
            val scopedReq = HttpClients.scopedPlaybackRequest(reqBuilder.build(), source.url)
            client.newCall(scopedReq).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw AudioError("音频下载失败（HTTP ${resp.code}）")
                }
                val declared = resp.header("Content-Length")?.toLongOrNull()
                if (declared != null && declared > MAX_AUDIO_BYTES) {
                    throw AudioError("文件超过 128 MiB 上限，已取消")
                }
                val body = resp.body ?: throw AudioError("服务器未返回内容")
                val input = body.byteStream()
                val buf = ByteArray(COPY_BUFFER_BYTES)
                var written = 0L
                val prefix = ByteArray(SNIFF_BYTES)
                var prefixLen = 0
                var checked = false
                FileOutputStream(tempFile).use { os ->
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buf)
                        if (n <= 0) break
                        written += n
                        if (written > MAX_AUDIO_BYTES) {
                            throw AudioError("文件超过 128 MiB 上限，已取消")
                        }
                        if (!checked && prefixLen < SNIFF_BYTES) {
                            val take = minOf(n, SNIFF_BYTES - prefixLen)
                            System.arraycopy(buf, 0, prefix, prefixLen, take)
                            prefixLen += take
                            if (prefixLen >= 64) {
                                if (source.isAudioOnly && classifyAudioPrefix(prefix.copyOf(prefixLen), resp.header("Content-Type")) == null) {
                                    throw AudioError("下载地址未返回受支持的音频文件")
                                }
                                checked = true
                            }
                        }
                        os.write(buf, 0, n)
                    }
                    os.flush()
                }
                if (written <= 0L) {
                    throw AudioError("下载内容为空")
                }
                if (declared != null && declared > 0L && written != declared) {
                    throw AudioError("音频文件下载不完整")
                }
            }
            if (!source.isAudioOnly) {
                coroutineContext.ensureActive()
                onStatus("正在无损抽取 AAC 音轨 (.m4a)…")
                extractAudioTrackToM4a(tempFile, outFile)
                tempFile.delete()
            }
            outFile
        } catch (t: Throwable) {
            tempFile.delete()
            if (outFile != tempFile) outFile.delete()
            throw t
        }
    }

    internal suspend fun extractAudioTrackToM4a(srcFile: File, destFile: File) {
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
            muxer = MediaMuxer(destFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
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
        } catch (e: AudioError) {
            destFile.delete()
            throw e
        } catch (e: Exception) {
            destFile.delete()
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
