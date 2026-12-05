package com.videoextractor.app.engine

import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.core.UrlUtils
import com.videoextractor.app.model.ExtractResult
import com.videoextractor.app.model.ExtractedVideo
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

object DouyinExtractor {
    private val ROUTER_DATA_RE = Regex("""window\._ROUTER_DATA\s*=\s*(\{.*?\})\s*;?\s*</script>""", RegexOption.DOT_MATCHES_ALL)

    fun dewatermark(url: String): String {
        val normalized = normalizeUrl(url) ?: return url
        return normalized.replace("/playwm/", "/play/")
    }

    fun normalizeUrl(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val u = raw.trim()
            .replace("\\u002F", "/", ignoreCase = true)
            .replace("\\u0026", "&", ignoreCase = true)
            .replace("\\u003D", "=", ignoreCase = true)
            .replace("\\/", "/")
            .replace("&amp;", "&")
        return when {
            u.startsWith("https://") -> u
            u.startsWith("http://") -> "https://" + u.removePrefix("http://")
            u.startsWith("//") -> "https:$u"
            else -> null
        }
    }

    private fun bestBitRateUrl(video: JSONObject?): String? {
        val arr = video?.optJSONArray("bit_rate") ?: return null
        var bestUrl: String? = null
        var bestScore = -1L
        for (i in 0 until arr.length()) {
            val br = arr.optJSONObject(i) ?: continue
            val playAddr = br.optJSONObject("play_addr") ?: continue
            val candidate = firstHttp(playAddr.optJSONArray("url_list")) ?: continue
            val bitRate = br.optLong("bit_rate", 0L)
            val isH264Bonus = if (br.optInt("is_h265", 0) == 0) 10_000_000_000L else 0L
            val score = isH264Bonus + bitRate
            if (score > bestScore) {
                bestScore = score
                bestUrl = candidate
            }
        }
        return bestUrl
    }

    fun parseRouterDataJson(jsonText: String, pageUrl: String): ExtractResult? {
        return try {
            val root = JSONObject(jsonText)
            val targetId = UrlUtils.awemeIdOf(pageUrl) ?: return null
            val item = TargetItemSelector.find(root, targetId, listOf("aweme_id", "awemeId")) {
                it.has("video") || it.has("images") || it.has("aweme_type")
            } ?: return null
            val title = item.optString("desc").ifBlank { "抖音视频" }.lines().first().take(120)
            val video = item.optJSONObject("video")
            val playAddr = video?.optJSONObject("play_addr")
            val urlList = playAddr?.optJSONArray("url_list")
            val rawDirect = bestBitRateUrl(video)
                ?: firstHttp(urlList)
                ?: video?.optString("vid")?.takeIf { it.isNotBlank() }?.let {
                    "https://aweme.snssdk.com/aweme/v1/play/?video_id=$it&ratio=1080p&line=0"
                }
            val cover = firstHttp(video?.optJSONObject("cover")?.optJSONArray("url_list"))
                ?: firstHttp(video?.optJSONObject("origin_cover")?.optJSONArray("url_list"))

            if (rawDirect.isNullOrBlank()) {
                val isImages = item.optInt("aweme_type", -1) == 68 ||
                    (item.optJSONArray("images")?.length() ?: 0) > 0
                return if (isImages) ExtractResult.NoVideo("该抖音作品为图文内容（无视频）") else null
            }
            ExtractResult.Success(
                ExtractedVideo(
                    title = title,
                    directUrl = dewatermark(rawDirect),
                    pageUrl = pageUrl,
                    platform = "抖音",
                    engine = "douyin-share",
                    thumbnailUrl = cover,
                    headers = mapOf(
                        "User-Agent" to HttpClients.IPHONE_UA,
                    ),
                )
            )
        } catch (_: Exception) {
            null
        }
    }

    fun parseShareHtml(html: String, pageUrl: String): ExtractResult? {
        for (match in ROUTER_DATA_RE.findAll(html)) {
            parseRouterDataJson(match.groupValues[1], pageUrl)?.let { return it }
        }
        // A page-wide play URL can belong to an advertisement or a recommended item.
        return null
    }

    private fun firstHttp(arr: JSONArray?): String? {
        if (arr == null) return null
        for (i in 0 until arr.length()) {
            val u = normalizeUrl(arr.optString(i))
            if (u != null) return u
        }
        return null
    }

    fun extract(url: String, client: OkHttpClient = HttpClients.default): ExtractResult? {
        val awemeId = UrlUtils.awemeIdOf(url) ?: return null
        val targets = listOf(
            "https://m.douyin.com/share/video/$awemeId",
            "https://www.iesdouyin.com/share/video/$awemeId/",
        )
        for (shareUrl in targets) {
            val reqBuilder = Request.Builder()
                .url(shareUrl)
                .header("User-Agent", HttpClients.IPHONE_UA)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "zh-CN,zh;q=0.9")
            val cookies = HttpClients.webViewCookiesFor(shareUrl)
                ?: HttpClients.webViewCookiesFor("https://www.douyin.com/")
            cookies?.let { reqBuilder.header("Cookie", it) }

            val hit = try {
                client.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) null
                    else parseShareHtml(resp.body?.string().orEmpty(), url)
                }
            } catch (_: Exception) {
                null
            }
            if (hit != null) return hit
        }
        return null
    }
}
