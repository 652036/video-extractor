package com.videoextractor.app.engine

import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.core.UrlUtils
import com.videoextractor.app.model.ExtractResult
import com.videoextractor.app.model.ExtractedVideo
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * Bilibili direct progressive MP4 extractor using public web-interface APIs.
 * Requests `fnval=1` (muxed MP4 with video+audio) so Android plays and saves directly without FFmpeg.
 */
object BilibiliExtractor {
    private const val MAX_JSON_BYTES = 1L * 1024 * 1024

    data class VideoInfo(
        val bvid: String,
        val cid: Long,
        val title: String,
        val cover: String?,
        val pageIndex: Int? = null,
    ) {
        val pageUrl: String
            get() = "https://www.bilibili.com/video/$bvid/" + (pageIndex?.let { "?p=$it" } ?: "")
    }

    /** A present but invalid p (or player.bilibili.com page) value must never turn into an implicit request for part one. */
    internal fun requestedPageIndex(url: String): Int? {
        val httpUrl = url.toHttpUrlOrNull()
        val pValues = httpUrl?.queryParameterValues("p").orEmpty()
        val usePlayerPage = pValues.isEmpty() && UrlUtils.hostMatches(UrlUtils.hostnameOf(url), "player.bilibili.com")
        val values = if (usePlayerPage) httpUrl?.queryParameterValues("page").orEmpty() else pValues
        val paramName = if (usePlayerPage) "page" else "p"
        if (values.isEmpty()) return null
        require(values.size == 1) { "B站链接包含多个 $paramName 参数，请保留一个有效分P编号" }
        val raw = values.single()
        val pageIndex = raw?.takeIf { it.matches(Regex("[0-9]+")) }?.toIntOrNull()
        require(pageIndex != null && pageIndex >= 1) { "B站 $paramName 参数必须是大于等于 1 的整数" }
        return pageIndex
    }

    fun parseViewPayload(payload: JSONObject, pageIndex: Int? = null): VideoInfo? {
        if (payload.optInt("code", -1) != 0) return null
        val data = payload.optJSONObject("data") ?: return null
        val bvid = data.optString("bvid").ifBlank { return null }
        var cid = data.optLong("cid", 0L)
        var partTitle = ""
        if (pageIndex != null) {
            if (pageIndex < 1) return null
            val pages = data.optJSONArray("pages") ?: return null
            var selectedPage: JSONObject? = null
            for (index in 0 until pages.length()) {
                val candidate = pages.optJSONObject(index) ?: continue
                if (candidate.optInt("page", index + 1) == pageIndex) {
                    // Ambiguous metadata is not a safe basis for selecting a part.
                    if (selectedPage != null) return null
                    selectedPage = candidate
                }
            }
            val pageObj = selectedPage ?: return null
            cid = pageObj.optLong("cid", 0L)
            partTitle = pageObj.optString("part").trim()
        }
        if (cid <= 0L) return null
        val baseTitle = data.optString("title").ifBlank { "B站视频 $bvid" }.trim()
        val title = if (partTitle.isNotEmpty() && partTitle != baseTitle) "$baseTitle - P$pageIndex $partTitle" else baseTitle
        val cover = DouyinExtractor.normalizeUrl(data.optString("pic"))
        return VideoInfo(bvid = bvid, cid = cid, title = title, cover = cover, pageIndex = pageIndex)
    }

    fun parsePlayUrlPayload(payload: JSONObject): Pair<String, Long?>? {
        if (payload.optInt("code", -1) != 0) return null
        val data = payload.optJSONObject("data") ?: return null
        val durl = data.optJSONArray("durl") ?: return null
        // Multiple durl entries are consecutive segments, not alternate qualities.
        // Returning entry zero alone silently truncates the requested video.
        if (durl.length() != 1) return null
        val first = durl.optJSONObject(0) ?: return null
        val url = DouyinExtractor.normalizeUrl(first.optString("url")) ?: return null
        val size = first.optLong("size", 0L).takeIf { it > 0L }
        return url to size
    }

    fun extract(url: String, client: OkHttpClient = HttpClients.default): ExtractResult? {
        if (!UrlUtils.isBilibili(url)) return null
        val bvid = UrlUtils.bilibiliBvidOf(url)
        val aid = UrlUtils.bilibiliAidOf(url)
        val query = when {
            bvid != null -> "bvid=$bvid"
            aid != null -> "aid=$aid"
            else -> return null
        }
        val pageIndex = try {
            requestedPageIndex(url)
        } catch (e: IllegalArgumentException) {
            return ExtractResult.Failure(
                message = e.message ?: "B站分P参数无效",
                pageUrl = url,
                platform = "B站",
                allowBrowserFallback = false,
            )
        }

        val viewUrl = "https://api.bilibili.com/x/web-interface/view?$query"
        val viewReq = Request.Builder()
            .url(viewUrl)
            .header("User-Agent", HttpClients.DESKTOP_UA)
            .header("Referer", "https://www.bilibili.com/")
            .apply { HttpClients.webViewCookiesFor(viewUrl)?.let { header("Cookie", it) } }
            .build()

        val viewPayload = try {
            client.newCall(viewReq).execute().use { resp ->
                if (!resp.isSuccessful) return null
                JSONObject(HttpClients.readBoundedString(resp, MAX_JSON_BYTES))
            }
        } catch (_: Exception) {
            null
        } ?: return null
        val info = parseViewPayload(viewPayload, pageIndex) ?: run {
            if (pageIndex != null && viewPayload.optInt("code", -1) == 0) {
                return ExtractResult.Failure(
                    message = "无法确认所选第 $pageIndex 分P，已停止解析，避免返回其他分P",
                    pageUrl = url,
                    platform = "B站",
                    allowBrowserFallback = false,
                )
            }
            return null
        }

        val playUrl = "https://api.bilibili.com/x/player/playurl?bvid=${info.bvid}&cid=${info.cid}&qn=80&fnval=1&platform=html5&high_quality=1"
        val playReq = Request.Builder()
            .url(playUrl)
            .header("User-Agent", HttpClients.DESKTOP_UA)
            .header("Referer", info.pageUrl)
            .apply { HttpClients.webViewCookiesFor(playUrl)?.let { header("Cookie", it) } }
            .build()

        val playPayload = try {
            client.newCall(playReq).execute().use { resp ->
                if (!resp.isSuccessful) return null
                JSONObject(HttpClients.readBoundedString(resp, MAX_JSON_BYTES))
            }
        } catch (_: Exception) {
            null
        } ?: return null
        val playData = playPayload.optJSONObject("data")
        val segmentCount = playData?.optJSONArray("durl")?.length() ?: 0
        if (playPayload.optInt("code", -1) == 0 && segmentCount > 1) {
            return ExtractResult.Failure(
                message = "该 B站视频包含 $segmentCount 个连续分段，当前版本尚不支持合并保存；已停止，避免只保存首段",
                pageUrl = info.pageUrl,
                platform = "B站",
                allowBrowserFallback = false,
            )
        }
        if (playPayload.optInt("code", -1) == 0 && segmentCount == 0 && playData?.optJSONObject("dash") != null) {
            return ExtractResult.Failure(
                message = "该 B站视频仅提供分离的音视频轨，当前版本尚不支持合并保存",
                pageUrl = info.pageUrl,
                platform = "B站",
                allowBrowserFallback = false,
            )
        }
        val (directUrl, size) = parsePlayUrlPayload(playPayload) ?: return null

        return ExtractResult.Success(
            ExtractedVideo(
                title = info.title.take(120),
                directUrl = directUrl,
                pageUrl = info.pageUrl,
                platform = "B站",
                engine = "bilibili-api",
                thumbnailUrl = info.cover,
                filesizeBytes = size,
                headers = mapOf(
                    "User-Agent" to HttpClients.DESKTOP_UA,
                    "Referer" to info.pageUrl,
                ),
            )
        )
    }
}
