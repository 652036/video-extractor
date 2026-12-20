package com.videoextractor.app.engine

import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.core.UrlUtils
import com.videoextractor.app.model.ExtractResult
import com.videoextractor.app.model.ExtractedVideo
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import kotlin.math.PI

/**
 * X / Twitter public video extractor using official X syndication JSON + FxTwitter fallback.
 * Picks the highest-bitrate MP4 stream without requiring login for public posts.
 */
object XTwitterExtractor {
    private const val MAX_JSON_BYTES = 1L * 1024 * 1024

    fun syndicationToken(tweetId: String): String {
        val num = tweetId.toDoubleOrNull() ?: return "0"
        return ((num / 1e15) * PI).toString()
            .replace("0", "")
            .replace(".", "")
            .ifBlank { "1" }
    }

    fun parseSyndicationPayload(payload: JSONObject, pageUrl: String): ExtractResult? {
        val targetId = UrlUtils.tweetIdOf(pageUrl) ?: return null
        if (!TargetItemSelector.matchesOrMissing(payload, targetId, listOf("id_str", "id"))) return null
        val text = payload.optString("text").trim().ifBlank { "X 视频" }.lines().first().take(120)
        val mediaDetails = payload.optJSONArray("mediaDetails") ?: return null
        val requestedIndex = UrlUtils.tweetMediaIndexOf(pageUrl)
        val media = if (requestedIndex != null) {
            mediaDetails.optJSONObject(requestedIndex - 1)
                ?: return ExtractResult.NoVideo("该推文第 $requestedIndex 项媒体不存在")
        } else {
            (0 until mediaDetails.length()).firstNotNullOfOrNull { index ->
                mediaDetails.optJSONObject(index)?.takeIf { it.has("video_info") }
            } ?: return ExtractResult.NoVideo("该推文没有包含视频（可能为纯文本或图片推文）")
        }
        val variants = media.optJSONObject("video_info")?.optJSONArray("variants")
            ?: return ExtractResult.NoVideo("该推文指定的媒体不是视频")
        var bestUrl: String? = null
        var bestBitrate = -1L
        val cover = DouyinExtractor.normalizeUrl(media.optString("media_url_https"))

        for (j in 0 until variants.length()) {
            val v = variants.optJSONObject(j) ?: continue
            val contentType = v.optString("content_type").lowercase()
            if (!contentType.contains("mp4")) continue
            val u = DouyinExtractor.normalizeUrl(v.optString("url")) ?: continue
            val br = v.optLong("bitrate", 0L)
            if (bestUrl == null || br > bestBitrate) {
                bestUrl = u
                bestBitrate = br
            }
        }
        // A video with no supported variant is not an image-only post; allow API fallback.
        if (bestUrl == null) return null

        return ExtractResult.Success(
            ExtractedVideo(
                title = text,
                directUrl = bestUrl,
                pageUrl = pageUrl,
                platform = "X",
                engine = "x-syndication",
                thumbnailUrl = cover,
                headers = mapOf(
                    "User-Agent" to HttpClients.DESKTOP_UA,
                    "Referer" to "https://x.com/",
                ),
            )
        )
    }

    fun parseFxTwitterPayload(payload: JSONObject, pageUrl: String): ExtractResult? {
        val tweet = payload.optJSONObject("tweet") ?: return null
        val targetId = UrlUtils.tweetIdOf(pageUrl) ?: return null
        if (!TargetItemSelector.matchesOrMissing(tweet, targetId, listOf("id", "id_str"))) return null
        val text = tweet.optString("text").trim().ifBlank { "X 视频" }.lines().first().take(120)
        val media = tweet.optJSONObject("media") ?: return ExtractResult.NoVideo("该推文没有包含视频（可能为纯文本或图片推文）")
        val videos = media.optJSONArray("videos")
        if (videos == null || videos.length() == 0) {
            return ExtractResult.NoVideo("该推文没有包含视频（可能为纯文本或图片推文）")
        }
        val requestedIndex = UrlUtils.tweetMediaIndexOf(pageUrl)
        val allMedia = media.optJSONArray("all")
        val first = when {
            requestedIndex == null -> videos.optJSONObject(0)
            allMedia != null -> {
                val selected = allMedia.optJSONObject(requestedIndex - 1)
                    ?: return ExtractResult.NoVideo("该推文第 $requestedIndex 项媒体不存在")
                if (selected.optString("type") !in setOf("video", "gif", "animated_gif")) {
                    return ExtractResult.NoVideo("该推文指定的媒体不是视频")
                }
                selected
            }
            (media.optJSONArray("photos")?.length() ?: 0) > 0 -> return null // Cannot reconstruct mixed attachment order.
            else -> videos.optJSONObject(requestedIndex - 1)
        } ?: return ExtractResult.NoVideo("该推文指定的视频不存在")
        val direct = DouyinExtractor.normalizeUrl(first.optString("url")) ?: return null
        val cover = DouyinExtractor.normalizeUrl(first.optString("thumbnail_url"))
        return ExtractResult.Success(
            ExtractedVideo(
                title = text,
                directUrl = direct,
                pageUrl = pageUrl,
                platform = "X",
                engine = "x-fxapi",
                thumbnailUrl = cover,
                headers = mapOf("User-Agent" to HttpClients.DESKTOP_UA),
            )
        )
    }

    fun extract(url: String, client: OkHttpClient = HttpClients.default): ExtractResult? {
        val tweetId = UrlUtils.tweetIdOf(url) ?: return null
        val mediaSuffix = UrlUtils.tweetMediaIndexOf(url)?.let { "/video/$it" }.orEmpty()
        val pageUrl = "https://x.com/i/status/$tweetId$mediaSuffix"

        // 1. Official public syndication endpoint
        val token = syndicationToken(tweetId)
        val synReq = Request.Builder()
            .url("https://cdn.syndication.twimg.com/tweet-result?id=$tweetId&lang=en&token=$token")
            .header("User-Agent", HttpClients.DESKTOP_UA)
            .header("Accept", "application/json")
            .build()
        try {
            client.newCall(synReq).execute().use { resp ->
                if (resp.isSuccessful) {
                    val body = HttpClients.readBoundedString(resp, MAX_JSON_BYTES)
                    if (body.startsWith("{")) {
                        parseSyndicationPayload(JSONObject(body), pageUrl)?.let { return it }
                    }
                }
            }
        } catch (_: Exception) {
            // fallback below
        }

        // 2. Public FxTwitter API fallback
        val fxReq = Request.Builder()
            .url("https://api.fxtwitter.com/status/$tweetId")
            .header("User-Agent", HttpClients.DESKTOP_UA)
            .header("Accept", "application/json")
            .build()
        return try {
            client.newCall(fxReq).execute().use { resp ->
                if (!resp.isSuccessful) return null
                parseFxTwitterPayload(JSONObject(HttpClients.readBoundedString(resp, MAX_JSON_BYTES)), pageUrl)
            }
        } catch (_: Exception) {
            null
        }
    }
}
