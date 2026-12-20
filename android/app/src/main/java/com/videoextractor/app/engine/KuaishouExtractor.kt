package com.videoextractor.app.engine

import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.core.UrlUtils
import com.videoextractor.app.model.ExtractResult
import com.videoextractor.app.model.ExtractedVideo
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

object KuaishouExtractor {
    private const val MAX_HTML_BYTES = 2L * 1024 * 1024
    private val STATE_RE = Regex(
        """window\.(?:__APOLLO_STATE__|INIT_STATE|__INITIAL_STATE__)\s*=\s*(\{.*?\})\s*;?\s*</script>""",
        RegexOption.DOT_MATCHES_ALL,
    )
    private val REJECT_WORDS = listOf("preview", "watermark", "logo", "avatar", "head", "gif")
    private val PHOTO_ID_KEYS = listOf("photoId", "photo_id", "id")

    private val MUXED_URL_KEYS = listOf("mainMvUrls", "photoUrl", "photoH265Url", "playUrl", "mp4Url", "srcNoMark")
    private val PHOTO_PREDICATE_KEYS = listOf(
        "mainMvUrls", "photoUrl", "photoH265Url", "playUrl", "mp4Url", "srcNoMark",
        "manifest", "videoResource", "video", "caption",
    )

    fun parseShareHtml(html: String, pageUrl: String): ExtractResult? {
        val targetId = UrlUtils.kuaishouIdOf(pageUrl) ?: return null
        var title = "快手视频"
        var cover: String? = null
        var muxed: String? = null
        var fallback: String? = null

        for (m in STATE_RE.findAll(html)) {
            try {
                val root = JSONObject(m.groupValues[1])
                val photo = TargetItemSelector.find(root, targetId, PHOTO_ID_KEYS) {
                    PHOTO_PREDICATE_KEYS.any(it::has)
                } ?: explicitDetailPhoto(root)?.takeIf {
                    TargetItemSelector.matchesOrMissing(it, targetId, PHOTO_ID_KEYS)
                } ?: continue
                if (title == "快手视频") {
                    extractTitle(photo)?.let { title = it }
                }
                if (cover == null) {
                    cover = extractCover(photo)
                }
                // A later state block can contain a muxed stream even if a manifest appeared first.
                if (muxed == null) muxed = extractMuxedUrl(photo)
                if (muxed == null && fallback == null) fallback = extractManifestUrl(photo)
                if (muxed != null && title != "快手视频" && cover != null) break
            } catch (_: Exception) {
                // ignore malformed state block
            }
        }

        val directUrl = muxed ?: fallback ?: return null
        return ExtractResult.Success(
            ExtractedVideo(
                title = title.lines().first().take(120),
                directUrl = directUrl,
                pageUrl = pageUrl,
                platform = "快手",
                engine = "kuaishou-share",
                thumbnailUrl = cover,
                headers = mapOf(
                    "User-Agent" to HttpClients.MOBILE_UA,
                    "Referer" to "https://www.kuaishou.com/",
                ),
            )
        )
    }

    private fun explicitDetailPhoto(root: JSONObject): JSONObject? =
        root.optJSONObject("photo")
            ?: root.optJSONObject("visionVideoDetail")?.optJSONObject("photo")
            ?: root.optJSONObject("data")?.optJSONObject("visionVideoDetail")?.optJSONObject("photo")

    fun rankMediaUrls(urls: List<String>): List<String> {
        return urls
            .mapNotNull { DouyinExtractor.normalizeUrl(it) }
            .distinct()
            .filter { u ->
                val low = u.lowercase()
                (low.contains(".mp4") || low.contains(".m3u8")) &&
                    !low.contains("avatar") &&
                    !low.contains("static.")
            }
            .sortedWith(
                compareBy<String>(
                    { u -> if (REJECT_WORDS.any { u.lowercase().contains(it) }) 1 else 0 },
                    { u -> if (u.lowercase().contains(".m3u8")) 1 else 0 },
                    { u -> if (u.lowercase().contains("upic") || u.lowercase().contains("kwaicdn")) 0 else 1 },
                )
            )
    }

    private fun optNonNullString(obj: JSONObject, key: String): String =
        if (obj.isNull(key)) "" else obj.optString(key, "")

    private fun extractTitle(photo: JSONObject): String? {
        for (k in listOf("caption", "title", "desc")) {
            val v = optNonNullString(photo, k).trim()
            if (v.length >= 2) return v
        }
        return null
    }

    private fun extractCover(photo: JSONObject): String? {
        for (k in listOf("coverUrl", "poster", "thumbnailUrl")) {
            val v = DouyinExtractor.normalizeUrl(optNonNullString(photo, k))
            if (v != null) return v
        }
        for (k in listOf("coverUrls", "webpCoverUrls")) {
            val urls = mutableListOf<String>()
            collectHttpUrls(photo.opt(k), urls)
            urls.firstOrNull()?.let { return it }
        }
        return null
    }

    private fun collectHttpUrls(value: Any?, out: MutableList<String>, depth: Int = 0) {
        if (value == null || value === JSONObject.NULL || depth > 4) return
        when (value) {
            is String -> DouyinExtractor.normalizeUrl(value)?.let { out.add(it) }
            is JSONArray -> {
                for (i in 0 until minOf(value.length(), 30)) {
                    collectHttpUrls(value.opt(i), out, depth + 1)
                }
            }
            is JSONObject -> {
                for (key in listOf("url_list", "urlList", "url", "src", "uri")) {
                    if (value.has(key)) {
                        collectHttpUrls(value.opt(key), out, depth + 1)
                    }
                }
            }
        }
    }

    private fun extractMuxedUrl(photo: JSONObject): String? {
        for (key in MUXED_URL_KEYS) {
            if (!photo.has(key)) continue
            val candidates = mutableListOf<String>()
            collectHttpUrls(photo.opt(key), candidates)
            val best = rankMediaUrls(candidates).firstOrNull()
            if (best != null) return best
        }

        return null
    }

    private fun extractManifestUrl(photo: JSONObject): String? {
        urlFromAdaptationSets(photo.optJSONObject("manifest")?.optJSONArray("adaptationSet"))?.let { return it }

        val vrJson = photo.optJSONObject("videoResource")?.optJSONObject("json")
        if (vrJson != null) {
            for (codec in listOf("h264", "hevc")) {
                urlFromAdaptationSets(vrJson.optJSONObject(codec)?.optJSONArray("adaptationSet"))?.let { return it }
            }
        }
        return null
    }

    internal fun adaptationMediaRole(obj: JSONObject): String? {
        val ctype = optNonNullString(obj, "contentType")
            .ifBlank { optNonNullString(obj, "content_type") }
            .trim()
            .lowercase()
        val mtype = optNonNullString(obj, "mimeType")
            .ifBlank { optNonNullString(obj, "mime_type") }
            .trim()
            .lowercase()
        if (ctype == "audio" || mtype.startsWith("audio/")) return "audio"
        if (ctype == "video" || mtype.startsWith("video/")) return "video"
        return null
    }

    internal fun urlFromAdaptationSets(sets: JSONArray?): String? {
        if (sets == null) return null
        var bestUrl: String? = null
        var bestBitrate = -1L
        for (i in 0 until sets.length()) {
            val aset = sets.optJSONObject(i) ?: continue
            if (adaptationMediaRole(aset) == "audio") return null
            val reps = aset.optJSONArray("representation") ?: continue
            for (j in 0 until reps.length()) {
                val rep = reps.optJSONObject(j) ?: continue
                if (adaptationMediaRole(rep) == "audio") return null
                val url = DouyinExtractor.normalizeUrl(optNonNullString(rep, "url")) ?: continue
                val bitrate = parseBitrate(rep)
                if (bitrate >= bestBitrate) {
                    bestUrl = url
                    bestBitrate = bitrate
                }
            }
        }
        return bestUrl
    }

    private fun parseBitrate(rep: JSONObject): Long {
        for (key in listOf("maxBitrate", "avgBitrate")) {
            if (rep.isNull(key)) continue
            val parsed = when (val raw = rep.opt(key)) {
                is Number -> raw.toLong()
                is String -> raw.trim().toLongOrNull() ?: 0L
                else -> 0L
            }
            if (parsed > 0L) return parsed
        }
        return 0L
    }

    fun extract(url: String, client: OkHttpClient = HttpClients.default): ExtractResult? {
        if (!UrlUtils.isKuaishou(url)) return null
        val photoId = UrlUtils.kuaishouIdOf(url)
        val targets = buildList {
            if (photoId != null) {
                add("https://www.kuaishou.com/short-video/$photoId")
                if (url != "https://www.kuaishou.com/short-video/$photoId") add(url)
                val shareTarget = "https://v.m.chenzhongtech.com/fw/photo/$photoId"
                if (shareTarget !in this) add(shareTarget)
            } else {
                add(url)
            }
        }

        for (target in targets) {
            val reqBuilder = Request.Builder()
                .url(target)
                .header("User-Agent", HttpClients.MOBILE_UA)
                .header("Accept", "text/html,application/xhtml+xml")
                .header("Referer", "https://www.kuaishou.com/")
            HttpClients.webViewCookiesFor(target)?.let { reqBuilder.header("Cookie", it) }

            val hit = try {
                client.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) null
                    else parseShareHtml(HttpClients.readBoundedString(resp, MAX_HTML_BYTES), url)
                }
            } catch (_: Exception) {
                null
            }
            if (hit != null) return hit
        }
        return null
    }
}
