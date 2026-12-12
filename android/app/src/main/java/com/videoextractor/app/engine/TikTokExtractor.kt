package com.videoextractor.app.engine

import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.core.UrlUtils
import com.videoextractor.app.model.ExtractResult
import com.videoextractor.app.model.ExtractedVideo
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * TikTok HTML hydration extractor (`__UNIVERSAL_DATA_FOR_REHYDRATION__` / `SIGI_STATE`).
 * Falls back to on-device WebView sniffer when JS/cookies are required.
 */
object TikTokExtractor {
    private val UNIVERSAL_RE = Regex(
        """<script[^>]+id=["']__UNIVERSAL_DATA_FOR_REHYDRATION__["'][^>]*>\s*(\{.*?\})\s*</script>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
    )
    private val SIGI_RE = Regex(
        """<script[^>]+id=["']SIGI_STATE["'][^>]*>\s*(\{.*?\})\s*</script>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
    )

    fun parseHtml(html: String, pageUrl: String): ExtractResult? {
        val targetId = UrlUtils.tiktokVideoIdOf(pageUrl) ?: return null
        UNIVERSAL_RE.find(html)?.groupValues?.getOrNull(1)?.let { raw ->
            try {
                val root = JSONObject(raw)
                val scope = root.optJSONObject("__DEFAULT_SCOPE__")
                val detail = scope?.optJSONObject("webapp.video-detail")
                val itemStruct = detail?.optJSONObject("itemInfo")?.optJSONObject("itemStruct")
                if (itemStruct != null && TargetItemSelector.matchesOrMissing(itemStruct, targetId, listOf("id", "aweme_id"))) {
                    parseItemStruct(itemStruct, pageUrl)?.let { return it }
                }
            } catch (_: Exception) {
                // fall through
            }
        }

        SIGI_RE.find(html)?.groupValues?.getOrNull(1)?.let { raw ->
            try {
                val root = JSONObject(raw)
                val itemModule = root.optJSONObject("ItemModule")
                // The module also contains recommendations; its first key is not the request.
                val item = itemModule?.optJSONObject(targetId)
                    ?: TargetItemSelector.find(itemModule, targetId, listOf("id", "aweme_id"))
                if (item != null && TargetItemSelector.matchesOrMissing(item, targetId, listOf("id", "aweme_id"))) {
                    parseItemStruct(item, pageUrl)?.let { return it }
                }
            } catch (_: Exception) {
                // fall through
            }
        }
        return null
    }

    private fun parseItemStruct(item: JSONObject, pageUrl: String, responseCookies: String? = null): ExtractResult? {
        val video = item.optJSONObject("video")
        if (video == null) {
            return if (item.has("imagePost")) ExtractResult.NoVideo("该 TikTok 帖子为图文内容（无视频）") else null
        }
        val bitrateBest = run {
            val br = video.optJSONArray("bitrateInfo")
            var bestUrl: String? = null
            var bestScore = -1L
            if (br != null) {
                for (i in 0 until br.length()) {
                    val entry = br.optJSONObject(i) ?: continue
                    val urls = entry.optJSONObject("PlayAddr")?.optJSONArray("UrlList")
                    if (urls != null && urls.length() > 0) {
                        val u = DouyinExtractor.normalizeUrl(urls.optString(0)) ?: continue
                        val score = entry.optLong("Bitrate", 0L)
                        if (score > bestScore) {
                            bestScore = score
                            bestUrl = u
                        }
                    }
                }
            }
            bestUrl
        }
        val direct = DouyinExtractor.normalizeUrl(video.optString("playAddr"))
            ?: bitrateBest
            ?: DouyinExtractor.normalizeUrl(video.optString("downloadAddr"))
            ?: return if (item.has("imagePost")) ExtractResult.NoVideo("该 TikTok 帖子为图文内容（无视频）") else null

        val title = item.optString("desc").trim().ifBlank { "TikTok 视频" }.lines().first().take(120)
        val cover = DouyinExtractor.normalizeUrl(video.optString("cover"))
            ?: DouyinExtractor.normalizeUrl(video.optString("originCover"))

        val headers = linkedMapOf(
            "User-Agent" to HttpClients.DESKTOP_UA,
            "Referer" to "https://www.tiktok.com/",
        )
        if (!responseCookies.isNullOrBlank()) {
            headers["Cookie"] = responseCookies
        }

        return ExtractResult.Success(
            ExtractedVideo(
                title = title,
                directUrl = direct,
                pageUrl = pageUrl,
                platform = "TikTok",
                engine = "tiktok-html",
                thumbnailUrl = cover,
                headers = headers,
            )
        )
    }

    fun extract(url: String, client: OkHttpClient = HttpClients.default): ExtractResult? {
        if (!UrlUtils.isTikTok(url)) return null
        val requestedId = UrlUtils.tiktokVideoIdOf(url)
        val targets = buildList {
            add(url)
            if (requestedId != null) {
                val canonical = "https://www.tiktok.com/@_/video/$requestedId"
                if (canonical != url) add(canonical)
            }
        }

        for (target in targets) {
            val targetCookies = HttpClients.webViewCookiesFor(target)
            val reqBuilder = Request.Builder()
                .url(target)
                .header("User-Agent", HttpClients.DESKTOP_UA)
                .header("Accept", "text/html,application/xhtml+xml")
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Referer", "https://www.tiktok.com/")
            targetCookies?.let { reqBuilder.header("Cookie", it) }

            val hit = try {
                client.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val finalUrl = resp.request.url.toString()
                    val finalId = UrlUtils.tiktokVideoIdOf(finalUrl)
                    if (requestedId != null && finalId != null && requestedId != finalId) return@use null
                    val setCookies = resp.headers("Set-Cookie")
                        .mapNotNull { it.substringBefore(';').trim().takeIf { p -> p.contains('=') } }
                    val finalCookies = if (finalUrl == target) targetCookies else HttpClients.webViewCookiesFor(finalUrl)
                    val mergedCookies = listOfNotNull(finalCookies, setCookies.joinToString("; ").ifBlank { null })
                        .joinToString("; ")
                        .ifBlank { null }
                    val res = parseHtml(resp.body?.string().orEmpty(), if (requestedId != null) url else finalUrl)
                    if (res is ExtractResult.Success && !mergedCookies.isNullOrBlank()) {
                        val h = res.video.headers.toMutableMap()
                        h["Cookie"] = mergedCookies
                        ExtractResult.Success(res.video.copy(headers = h))
                    } else {
                        res
                    }
                }
            } catch (_: Exception) {
                null
            }
            if (hit != null) return hit
        }
        return null
    }
}
