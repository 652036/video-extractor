package com.videoextractor.app.engine

import com.videoextractor.app.core.BlockedUrlException
import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.core.MediaContent
import com.videoextractor.app.core.MediaContent.MediaKind
import com.videoextractor.app.core.UrlUtils
import com.videoextractor.app.download.MediaDownloader
import com.videoextractor.app.model.ExtractResult
import com.videoextractor.app.model.VerifiedProbeMetadata
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** Bounded GET checks also cover servers which reject HEAD or label an HTML error as video/mp4. */
object MediaVerifier {
    fun verify(
        result: ExtractResult,
        client: OkHttpClient = HttpClients.default,
        nowNanos: () -> Long = System::nanoTime,
    ): ExtractResult {
        val checked = ExtractionUrlPolicy.enforce(result)
        if (checked !is ExtractResult.Success) return checked
        val original = checked.video
        val reddit = UrlUtils.isReddit(original.pageUrl) || UrlUtils.hostMatches(UrlUtils.hostnameOf(original.directUrl), "redd.it")
        val bilibili = UrlUtils.isBilibili(original.pageUrl) || UrlUtils.hostMatches(UrlUtils.hostnameOf(original.directUrl), "bilivideo.com")
        val kuaishou = UrlUtils.isKuaishou(original.pageUrl)
        val video = if (original.downloadRestriction == null &&
            ((reddit && original.engine != "reddit-json") ||
                (bilibili && original.engine != "bilibili-api") ||
                (kuaishou && original.engine != "kuaishou-share"))
        ) {
            original.copy(downloadRestriction = "浏览器捕获的地址无法确认音视频轨道完整性，当前仅供预览和复制")
        } else original
        fun failure(message: String) = ExtractResult.Failure(message, video.pageUrl, video.platform)
        if (!UrlUtils.isHttpsUrl(video.directUrl)) return failure("视频地址不是 HTTPS，已停止解析")
        if (reddit && SniffHelper.isRedditVariantHlsUrl(video.directUrl)) {
            return failure("Reddit 分轨 HLS 播放列表缺少完整音视频轨道，已忽略")
        }

        val probeClient = client.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
        val request = Request.Builder().url(video.directUrl)
        video.headers.filterKeys { !it.equals("Cookie", ignoreCase = true) }.forEach { (key, value) -> request.header(key, value) }
        HttpClients.webViewCookiesFor(video.directUrl)?.let { request.header("Cookie", it) }
        if (request.build().header("User-Agent") == null) request.header("User-Agent", HttpClients.MOBILE_UA)
        request.header("Range", "bytes=0-${MediaDownloader.MEDIA_PREFIX_BYTES - 1}").header("Accept-Encoding", "identity")
        return try {
            probeClient.newCall(request.build()).execute().use { response ->
                if (response.code !in setOf(200, 206)) {
                    return failure("候选视频地址返回 HTTP ${response.code}，暂时无法读取。可重试解析或在内置浏览器中播放后重试。")
                }
                if (response.code == 206 && !response.header("Content-Range").orEmpty().startsWith("bytes 0-")) {
                    return failure("视频服务器返回了错误的分段范围，未确认媒体内容")
                }
                val source = response.body?.source() ?: return failure("视频服务器返回空内容")
                source.request(MediaDownloader.MEDIA_PREFIX_BYTES.toLong())
                val prefix = source.readByteArray(minOf(MediaDownloader.MEDIA_PREFIX_BYTES.toLong(), source.buffer.size))
                val contentType = response.header("Content-Type") ?: response.body?.contentType()?.toString()
                val kind = MediaContent.classify(prefix, contentType)
                val (totalBytes, supportsRange) = when (response.code) {
                    206 -> {
                        val range = MediaDownloader.parseContentRange(response.header("Content-Range"))
                            ?.takeIf {
                                it.first == 0L &&
                                    it.second == minOf(MediaDownloader.MEDIA_PREFIX_BYTES - 1L, it.third - 1L)
                            }
                        if (range != null) range.third to true else -1L to false
                    }
                    else -> {
                        val length = response.header("Content-Length")
                            ?.toLongOrNull()
                            ?.takeIf { it in 1L..MediaDownloader.MAX_DOWNLOAD_BYTES }
                            ?: -1L
                        length to false
                    }
                }
                fun verifiedSingleFile(resolvedExt: String): ExtractResult.Success {
                    val metadata = VerifiedProbeMetadata(
                        originUrl = video.directUrl,
                        resolvedUrl = response.request.url.toString(),
                        totalBytes = totalBytes,
                        supportsRange = supportsRange,
                        contentType = contentType,
                        verifiedAtNanos = nowNanos(),
                    )
                    return checked.copy(
                        video = video.copy(
                            ext = resolvedExt,
                            filesizeBytes = totalBytes.takeIf { it > 0L } ?: video.filesizeBytes,
                            verifiedProbe = metadata,
                        )
                    )
                }
                when (kind) {
                    MediaKind.MP4 -> verifiedSingleFile(if (video.ext in setOf("mp4", "mov", "m4v")) video.ext else "mp4")
                    MediaKind.WEBM -> verifiedSingleFile("webm")
                    MediaKind.FLV -> verifiedSingleFile("flv")
                    MediaKind.OGG -> verifiedSingleFile("ogg")
                    MediaKind.HLS -> {
                        if (reddit && MediaContent.isHlsMediaPlaylist(prefix)) {
                            failure("Reddit 单轨 HLS 子列表不包含完整音视频轨道，请重新捕获主播放列表")
                        } else {
                            checked.copy(video = video.copy(ext = "m3u8"))
                        }
                    }
                    MediaKind.DASH -> checked.copy(video = video.copy(ext = "mpd"))
                    MediaKind.UNKNOWN -> failure("候选地址没有返回可识别的视频内容，可能是失效链接或网页响应")
                }
            }
        } catch (error: BlockedUrlException) {
            ExtractResult.Blocked(error.message ?: "视频跳转到了不支持的平台")
        } catch (_: Exception) {
            failure("视频地址读取失败或超时，未确认媒体可用；请重试或使用内置浏览器")
        }
    }
}
