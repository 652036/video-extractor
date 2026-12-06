package com.videoextractor.app.engine

import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.core.UrlUtils
import com.videoextractor.app.model.ExtractResult
import com.videoextractor.app.model.ExtractedVideo
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/**
 * Reddit public video extractor via Reddit's public post `.json` endpoint.
 */
object RedditExtractor {

    fun parseListingJson(rawJson: String, pageUrl: String): ExtractResult? {
        val postData = try {
            val trimmed = rawJson.trim()
            if (trimmed.startsWith("[")) {
                JSONArray(trimmed)
                    .optJSONObject(0)
                    ?.optJSONObject("data")
                    ?.optJSONArray("children")
                    ?.optJSONObject(0)
                    ?.optJSONObject("data")
            } else {
                JSONObject(trimmed)
                    .optJSONObject("data")
                    ?.optJSONArray("children")
                    ?.optJSONObject(0)
                    ?.optJSONObject("data")
            }
        } catch (_: Exception) {
            null
        } ?: return null

        val title = postData.optString("title").trim().ifBlank { "Reddit 视频" }.take(120)
        val thumb = DouyinExtractor.normalizeUrl(postData.optString("thumbnail"))

        // Check post itself and crosspost parent
        val candidates = buildList {
            add(postData)
            val crossposts = postData.optJSONArray("crosspost_parent_list")
            if (crossposts != null && crossposts.length() > 0) {
                crossposts.optJSONObject(0)?.let { add(it) }
            }
        }

        for (post in candidates) {
            val media = post.optJSONObject("secure_media") ?: post.optJSONObject("media")
            val redditVideo = media?.optJSONObject("reddit_video")
                ?: post.optJSONObject("preview")?.optJSONObject("reddit_video_preview")
                ?: continue

            val fallbackMp4 = DouyinExtractor.normalizeUrl(redditVideo.optString("fallback_url"))
            val hlsUrl = DouyinExtractor.normalizeUrl(redditVideo.optString("hls_url"))
            // Reddit's fallback_url is normally a video-only DASH representation.
            // A missing has_audio field does NOT establish that the original was silent.
            val audioFlag = redditVideo.opt("has_audio")
            val hasAudio = audioFlag == true
            val explicitlySilent = audioFlag == false || (!hasAudio && redditVideo.opt("is_gif") == true)

            // The HLS master can describe both audio and video, making it the useful
            // preview when we cannot safely save a complete progressive file.
            val chosen = if (explicitlySilent) fallbackMp4 ?: hlsUrl else hlsUrl ?: fallbackMp4
            if (chosen == null) continue
            val ext = if (chosen == hlsUrl) "m3u8" else "mp4"
            val restriction = when {
                ext == "m3u8" -> "已取得 Reddit HLS 播放流，可预览或复制链接；当前版本尚不支持合并音视频保存"
                hasAudio -> "当前只取得 Reddit 视频轨，缺少原帖音频；可预览画面，暂不能保存完整视频"
                !explicitlySilent -> "无法确认 Reddit 音轨是否完整；可预览画面，暂不能保存，避免丢失音频"
                else -> null
            }

            return ExtractResult.Success(
                ExtractedVideo(
                    title = title,
                    directUrl = chosen,
                    pageUrl = pageUrl,
                    platform = "Reddit",
                    engine = "reddit-json",
                    ext = ext,
                    thumbnailUrl = thumb,
                    headers = mapOf("User-Agent" to HttpClients.DESKTOP_UA),
                    downloadRestriction = restriction,
                )
            )
        }
        return ExtractResult.NoVideo("该 Reddit 帖子没有包含视频")
    }

    fun extract(url: String, client: OkHttpClient = HttpClients.default): ExtractResult? {
        if (!UrlUtils.isReddit(url)) return null
        val cleanBase = url.substringBefore('#').substringBefore('?').trimEnd('/')
        val primary = if (cleanBase.endsWith(".json")) cleanBase else "$cleanBase.json"
        val targets = buildList {
            add(primary)
            val altOld = primary.replace(Regex("^https://(?:www|m|sh|new|np)\\.reddit\\.com/"), "https://old.reddit.com/")
            if (altOld != primary) add(altOld)
        }
        for (jsonUrl in targets) {
            val req = Request.Builder()
                .url(jsonUrl)
                .header("User-Agent", "android:com.videoextractor.app:v1.0.0")
                .header("Accept", "application/json")
                .build()

            val hit = try {
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) null
                    else parseListingJson(resp.body?.string().orEmpty(), url)
                }
            } catch (_: Exception) {
                null
            }
            if (hit != null) return hit
        }
        return null
    }
}
