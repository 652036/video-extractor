package com.videoextractor.app.engine

import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.core.UrlUtils
import com.videoextractor.app.model.ExtractResult
import com.videoextractor.app.model.ExtractedVideo
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

object XiaohongshuExtractor {
    private val INITIAL_STATE_RE = Regex(
        """window\.__INITIAL_STATE__\s*=\s*(\{.*?\})\s*;?\s*</script>""",
        RegexOption.DOT_MATCHES_ALL,
    )
    private val UNDEFINED_RE = Regex("""(?<=[:,\[])\s*undefined\b""")
    private val OG_VIDEO_RE = Regex("""<meta[^>]+property=["']og:video["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val OG_TITLE_RE = Regex("""<meta[^>]+property=["']og:title["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val OG_IMAGE_RE = Regex("""<meta[^>]+property=["']og:image["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val OG_URL_RE = Regex("""<meta[^>]+property=["']og:url["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)

    fun parseHtml(html: String, pageUrl: String): ExtractResult? {
        val targetId = UrlUtils.xhsNoteIdOf(pageUrl) ?: return null
        val metadataId = OG_URL_RE.find(html)?.groupValues?.getOrNull(1)?.let(UrlUtils::xhsNoteIdOf)
        if (metadataId != null && metadataId != targetId) return null
        var title = OG_TITLE_RE.find(html)?.groupValues?.getOrNull(1)?.trim()?.ifBlank { null } ?: "小红书视频"
        var cover = DouyinExtractor.normalizeUrl(OG_IMAGE_RE.find(html)?.groupValues?.getOrNull(1))
        var direct: String? = null
        var isImageOnlyNote = false

        val stateMatch = INITIAL_STATE_RE.find(html)
        if (stateMatch != null) {
            try {
                val sanitized = UNDEFINED_RE.replace(stateMatch.groupValues[1], "null")
                val root = JSONObject(sanitized)
                val note = selectNote(root, targetId) ?: return null
                val extracted = walkXhsState(note, targetId)
                if (extracted.title != null) title = extracted.title
                if (extracted.cover != null) cover = extracted.cover
                if (extracted.videoUrl != null) direct = extracted.videoUrl
                isImageOnlyNote = extracted.hasImageList && extracted.videoUrl == null
            } catch (_: Exception) {
                // Only page-level Open Graph metadata may be used below.
            }
        }
        if (isImageOnlyNote) return ExtractResult.NoVideo("该小红书笔记为图文内容（无视频）")

        if (direct == null) {
            direct = if (metadataId == targetId) DouyinExtractor.normalizeUrl(OG_VIDEO_RE.find(html)?.groupValues?.getOrNull(1)) else null
        }

        if (direct == null) {
            return if (isImageOnlyNote) ExtractResult.NoVideo("该小红书笔记为图文内容（无视频）") else null
        }
        return ExtractResult.Success(
            ExtractedVideo(
                title = title.lines().first().take(120),
                directUrl = direct,
                pageUrl = pageUrl,
                platform = "小红书",
                engine = "xhs-html",
                thumbnailUrl = cover,
                headers = mapOf(
                    "User-Agent" to HttpClients.MOBILE_UA,
                    "Referer" to "https://www.xiaohongshu.com/",
                ),
            )
        )
    }

    private data class XhsFound(val title: String?, val cover: String?, val videoUrl: String?, val hasImageList: Boolean)

    private val NOTE_ID_KEYS = listOf("noteId", "note_id", "id")

    private fun selectNote(root: JSONObject, targetId: String): JSONObject? {
        TargetItemSelector.find(root, targetId, NOTE_ID_KEYS) { it.has("video") || it.has("imageList") }?.let { return it }
        val noteRoot = root.optJSONObject("note") ?: return null
        val detail = noteRoot.optJSONObject("noteDetailMap")?.optJSONObject(targetId)
        val explicit = detail?.optJSONObject("note") ?: detail
            ?: noteRoot.takeIf { it.has("video") || it.has("imageList") }
        return explicit?.takeIf { TargetItemSelector.matchesOrMissing(it, targetId, NOTE_ID_KEYS) }
    }

    private fun walkXhsState(root: JSONObject, targetId: String): XhsFound {
        var title: String? = null
        var cover: String? = null
        var videoUrl: String? = null
        var hasImageList = false

        fun walk(node: Any?, depth: Int) {
            if (node == null || depth > 12) return
            when (node) {
                is JSONObject -> {
                    if ((node.has("noteId") || node.has("note_id")) &&
                        !TargetItemSelector.matchesOrMissing(node, targetId, NOTE_ID_KEYS)) return
                    if (title == null) {
                        val t = node.optString("title").ifBlank { node.optString("desc") }.trim()
                        if (t.length >= 2) title = t
                    }
                    if (!hasImageList) {
                        val imgs = node.optJSONArray("imageList")
                        if (imgs != null && imgs.length() > 0) hasImageList = true
                    }
                    if (videoUrl == null) {
                        val key = node.optString("originVideoKey").trim().trimStart('/')
                        if (key.isNotEmpty() && key.contains("/")) {
                            videoUrl = "https://sns-video-bd.xhscdn.com/$key"
                        }
                    }
                    if (videoUrl == null) {
                        val m = DouyinExtractor.normalizeUrl(node.optString("masterUrl"))
                        if (m != null && (m.contains(".mp4") || m.contains("xhscdn"))) {
                            videoUrl = m
                        }
                    }
                    if (cover == null) {
                        val c = DouyinExtractor.normalizeUrl(node.optString("urlDefault"))
                            ?: DouyinExtractor.normalizeUrl(node.optString("cover"))
                        if (c != null) cover = c
                    }
                    val keys = node.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        if (key in setOf("recommendations", "recommend", "related", "feeds")) continue
                        walk(node.opt(key), depth + 1)
                    }
                }
                is JSONArray -> {
                    for (i in 0 until minOf(node.length(), 25)) {
                        walk(node.opt(i), depth + 1)
                    }
                }
            }
        }
        walk(root, 0)
        return XhsFound(title, cover, videoUrl, hasImageList)
    }

    fun extract(url: String, client: OkHttpClient = HttpClients.default): ExtractResult? {
        if (!UrlUtils.isXiaohongshu(url)) return null
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", HttpClients.DESKTOP_UA)
            .header("Accept", "text/html,application/xhtml+xml")
            .header("Referer", "https://www.xiaohongshu.com/")
        val cookies = HttpClients.webViewCookiesFor(url)
            ?: HttpClients.webViewCookiesFor("https://www.xiaohongshu.com/")
        cookies?.let { reqBuilder.header("Cookie", it) }

        return try {
            client.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val finalUrl = resp.request.url.toString()
                val requestedId = UrlUtils.xhsNoteIdOf(url)
                val finalId = UrlUtils.xhsNoteIdOf(finalUrl)
                if (requestedId != null && finalId != null && requestedId != finalId) return null
                parseHtml(resp.body?.string().orEmpty(), if (requestedId != null) url else finalUrl)
            }
        } catch (_: Exception) {
            null
        }
    }
}
