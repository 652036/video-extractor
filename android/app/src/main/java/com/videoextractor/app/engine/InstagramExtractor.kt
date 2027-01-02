package com.videoextractor.app.engine

import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.core.UrlUtils
import com.videoextractor.app.model.ExtractResult
import com.videoextractor.app.model.ExtractedVideo
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * Instagram public post / Reel extractor (embed captioned HTML + page HTML with local cookies).
 * Falls back to NeedsAuth / WebView sniffer when Instagram gates content behind login.
 */
object InstagramExtractor {
    private const val MAX_HTML_BYTES = 2L * 1024 * 1024
    private val MEDIA_FIELDS = listOf("playable_url_quality_hd", "video_url", "playable_url", "contentUrl")
    private val ID_FIELDS = listOf("shortcode", "code")
    private val OG_VIDEO_RE = Regex("""<meta[^>]+property=["']og:video["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val OG_TITLE_RE = Regex("""<meta[^>]+property=["']og:title["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val OG_IMAGE_RE = Regex("""<meta[^>]+property=["']og:image["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val OG_URL_RE = Regex("""<meta[^>]+property=["']og:url["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)

    fun parseHtml(html: String, pageUrl: String): ExtractResult? {
        val shortcode = UrlUtils.instagramShortcodeOf(pageUrl) ?: return null
        when (TargetItemSelector.pageStatus(html)) {
            PageStatus.LOGIN_WALL -> return ExtractResult.NeedsAuth(
                platform = "Instagram", pageUrl = pageUrl,
                message = "Instagram 返回登录页面，可在内置浏览器中登录后重试",
            )
            PageStatus.UNAVAILABLE -> return null
            PageStatus.OK -> Unit
        }
        val metadataCode = OG_URL_RE.find(html)?.groupValues?.getOrNull(1)?.let(UrlUtils::instagramShortcodeOf)
        if (metadataCode != null && metadataCode != shortcode) return null
        var matching: JSONObject? = null
        var explicit: JSONObject? = null
        var explicitCount = 0
        for (root in TargetItemSelector.scriptObjectsSequence(html)) {
            matching = TargetItemSelector.find(root, shortcode, ID_FIELDS)
            if (matching != null) break
            if (explicitCount <= 1) {
                for (candidate in arrayOf(
                    root.optJSONObject("graphql")?.optJSONObject("shortcode_media"),
                    root.optJSONObject("data")?.optJSONObject("xdt_shortcode_media"),
                )) {
                    if (candidate != null && TargetItemSelector.matchesOrMissing(candidate, shortcode, ID_FIELDS)) {
                        explicitCount++
                        explicit = if (explicitCount == 1) candidate else null
                    }
                }
            }
        }
        val media = matching ?: explicit
        val rawDirect = media?.let { TargetItemSelector.mediaUrl(it, MEDIA_FIELDS, shortcode, ID_FIELDS) }
            ?: if (metadataCode == shortcode) OG_VIDEO_RE.find(html)?.groupValues?.getOrNull(1) else null

        val direct = DouyinExtractor.normalizeUrl(rawDirect)
        if (direct != null) {
            val title = OG_TITLE_RE.find(html)?.groupValues?.getOrNull(1)?.trim()?.ifBlank { null } ?: "Instagram 视频"
            val cover = DouyinExtractor.normalizeUrl(OG_IMAGE_RE.find(html)?.groupValues?.getOrNull(1))
            return ExtractResult.Success(
                ExtractedVideo(
                    title = title.lines().first().take(120),
                    directUrl = direct,
                    pageUrl = pageUrl,
                    platform = "Instagram",
                    engine = "instagram-html",
                    thumbnailUrl = cover,
                    headers = mapOf(
                        "User-Agent" to HttpClients.DESKTOP_UA,
                        "Referer" to "https://www.instagram.com/",
                    ),
                )
            )
        }

        return null
    }

    fun extract(url: String, client: OkHttpClient = HttpClients.default): ExtractResult? {
        if (!UrlUtils.isInstagram(url)) return null
        val shortcode = UrlUtils.instagramShortcodeOf(url)

        val targets = buildList {
            if (shortcode != null) {
                add("https://www.instagram.com/p/$shortcode/embed/captioned/")
            }
            add(url)
        }

        var lastAuth: ExtractResult.NeedsAuth? = null
        for (target in targets) {
            val cookies = HttpClients.webViewCookiesFor(target)
            val req = Request.Builder()
                .url(target)
                .header("User-Agent", HttpClients.DESKTOP_UA)
                .header("Accept", "text/html,application/xhtml+xml")
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Referer", "https://www.instagram.com/")
                .apply { if (cookies != null) header("Cookie", cookies) }
                .build()
            val res = try {
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) null
                    else {
                        val finalUrl = resp.request.url.toString()
                        val finalCode = UrlUtils.instagramShortcodeOf(finalUrl)
                        if (shortcode != null && finalCode != null && shortcode != finalCode) null
                        else parseHtml(HttpClients.readBoundedString(resp, MAX_HTML_BYTES), if (shortcode != null) url else finalUrl)
                    }
                }
            } catch (_: Exception) {
                null
            }
            when (res) {
                is ExtractResult.Success -> return res
                is ExtractResult.NeedsAuth -> lastAuth = res
                else -> continue
            }
        }
        return lastAuth
    }
}
