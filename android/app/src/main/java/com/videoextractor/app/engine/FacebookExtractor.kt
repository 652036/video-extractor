package com.videoextractor.app.engine

import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.core.UrlUtils
import com.videoextractor.app.model.ExtractResult
import com.videoextractor.app.model.ExtractedVideo
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * Facebook public video / Reel extractor.
 * Extracts `browser_native_hd_url` / `playable_url_quality_hd` / `browser_native_sd_url` / `og:video`.
 */
object FacebookExtractor {
    private const val MAX_HTML_BYTES = 2L * 1024 * 1024
    private val MEDIA_FIELDS = listOf("browser_native_hd_url", "playable_url_quality_hd", "hd_src_no_ratelimit", "hd_src",
        "browser_native_sd_url", "playable_url", "sd_src_no_ratelimit", "sd_src")
    private val ID_FIELDS = listOf("id", "video_id", "videoId")
    private val OG_VIDEO_RE = Regex("""<meta[^>]+property=["']og:video(?::secure_url)?["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val OG_TITLE_RE = Regex("""<meta[^>]+property=["']og:title["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val OG_IMAGE_RE = Regex("""<meta[^>]+property=["']og:image["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val OG_URL_RE = Regex("""<meta[^>]+property=["']og:url["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)

    fun parseHtml(html: String, pageUrl: String): ExtractResult? {
        val videoId = UrlUtils.facebookVideoIdOf(pageUrl) ?: return null
        when (TargetItemSelector.pageStatus(html)) {
            PageStatus.LOGIN_WALL -> return ExtractResult.NeedsAuth(
                platform = "Facebook", pageUrl = pageUrl,
                message = "Facebook 返回登录页面，可在内置浏览器中登录后重试",
            )
            PageStatus.UNAVAILABLE -> return null
            PageStatus.OK -> Unit
        }
        val metadataId = OG_URL_RE.find(html)?.groupValues?.getOrNull(1)?.let(UrlUtils::facebookVideoIdOf)
        if (metadataId != null && metadataId != videoId) return null
        var matching: JSONObject? = null
        var explicit: JSONObject? = null
        var explicitCount = 0
        for (root in TargetItemSelector.scriptObjectsSequence(html)) {
            matching = TargetItemSelector.find(root, videoId, ID_FIELDS)
            if (matching != null) break
            if (explicitCount <= 1) {
                for (candidate in arrayOf(
                    root.optJSONObject("video"),
                    root.optJSONObject("data")?.optJSONObject("video"),
                )) {
                    if (candidate != null &&
                        MEDIA_FIELDS.any(candidate::has) &&
                        TargetItemSelector.matchesOrMissing(candidate, videoId, ID_FIELDS)
                    ) {
                        explicitCount++
                        explicit = if (explicitCount == 1) candidate else null
                    }
                }
            }
        }
        val media = matching ?: explicit
        val rawDirect = media?.let { TargetItemSelector.mediaUrl(it, MEDIA_FIELDS, videoId, ID_FIELDS) }
            ?: if (metadataId == videoId) OG_VIDEO_RE.find(html)?.groupValues?.getOrNull(1) else null

        val direct = DouyinExtractor.normalizeUrl(rawDirect)
        if (direct == null) {
            return null
        }
        val title = OG_TITLE_RE.find(html)?.groupValues?.getOrNull(1)?.trim()?.ifBlank { null } ?: "Facebook 视频"
        val cover = DouyinExtractor.normalizeUrl(OG_IMAGE_RE.find(html)?.groupValues?.getOrNull(1))

        return ExtractResult.Success(
            ExtractedVideo(
                title = title.lines().first().take(120),
                directUrl = direct,
                pageUrl = pageUrl,
                platform = "Facebook",
                engine = "facebook-html",
                thumbnailUrl = cover,
                headers = mapOf(
                    "User-Agent" to HttpClients.DESKTOP_UA,
                    "Referer" to "https://www.facebook.com/",
                ),
            )
        )
    }

    fun extract(url: String, client: OkHttpClient = HttpClients.default): ExtractResult? {
        if (!UrlUtils.isFacebook(url)) return null
        val cookies = HttpClients.webViewCookiesFor(url)
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", HttpClients.DESKTOP_UA)
            .header("Accept", "text/html,application/xhtml+xml")
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Sec-Fetch-Mode", "navigate")
            .apply { if (cookies != null) header("Cookie", cookies) }
            .build()

        return try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val finalUrl = resp.request.url.toString()
                val requestedId = UrlUtils.facebookVideoIdOf(url)
                val finalId = UrlUtils.facebookVideoIdOf(finalUrl)
                if (requestedId != null && finalId != null && requestedId != finalId) return null
                parseHtml(HttpClients.readBoundedString(resp, MAX_HTML_BYTES), if (requestedId != null) url else finalUrl)
            }
        } catch (_: Exception) {
            null
        }
    }
}
