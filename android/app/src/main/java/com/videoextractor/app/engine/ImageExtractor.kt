package com.videoextractor.app.engine

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.core.UrlUtils
import com.videoextractor.app.download.MediaDownloader
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import okio.Buffer
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.IOException
import java.util.concurrent.TimeUnit

internal class ImageError(message: String) : IOException(message)

/** Only the current image is held. Saving uses these exact bytes, not another network response. */
internal class ImageFile(
    val url: String,
    val mime: String,
    val bytes: ByteArray,
    val preview: Bitmap,
    val width: Int,
    val height: Int,
) {
    val extension get() = if (mime == "image/jpeg") "jpg" else mime.substringAfter('/')
}

internal class ImagePage(val urls: List<String>, val direct: ImageFile? = null)

internal object ImageExtractor {
    private const val MAX_BYTES = 12L * 1024 * 1024
    private const val MAX_HTML = 1024L * 1024
    private const val MAX_IMAGES = 30

    private fun allowed(url: String) = url.length <= 8192 && UrlUtils.isHttpsUrl(url) &&
        !UrlUtils.isNonPublicUrl(url) && UrlUtils.checkBlocked(url) == null

    internal fun candidates(html: String, page: HttpUrl): List<String> {
        if (TargetItemSelector.hasLoginWall(html) || TargetItemSelector.hasUnavailablePage(html)) return emptyList()
        val doc = Jsoup.parse(html)
        fun resolve(raw: String): String? {
            val value = raw.trim()
            if (value.isEmpty() || value.startsWith('#') || value.length > 8192) return null
            return page.resolve(value)?.newBuilder()?.fragment(null)?.build()?.toString()?.takeIf(::allowed)
        }

        // Do not mix a platform post with the rest of the feed (ads, avatars, recommendations).
        val url = page.toString()
        if (UrlUtils.isDouyin(url) || UrlUtils.isXiaohongshu(url)) {
            return postImages(doc, url, ::resolve)
        }

        val article = doc.select("article img").asSequence().mapNotNull { img ->
            listOf("data-original", "data-src", "src").firstNotNullOfOrNull { resolve(img.attr(it)) }
        }.distinct().take(MAX_IMAGES).toList()
        if (article.isNotEmpty()) return article
        val tags = doc.select("meta[content]")
        fun metadata(vararg names: String) = tags.asSequence().filter {
            it.attr("property").ifBlank { it.attr("name") }.lowercase() in names
        }.mapNotNull { resolve(it.attr("content")) }.distinct().take(MAX_IMAGES).toList()
        return metadata("og:image", "og:image:url").ifEmpty { metadata("twitter:image", "twitter:image:src") }
    }

    private fun postImages(doc: Document, url: String, resolve: (String) -> String?): List<String> {
        val douyin = UrlUtils.isDouyin(url)
        val target = (if (douyin) UrlUtils.awemeIdOf(url) else UrlUtils.xhsNoteIdOf(url)) ?: return emptyList()
        val marker = if (douyin) "window._ROUTER_DATA" else "window.__INITIAL_STATE__"
        val keys = if (douyin) listOf("aweme_id", "awemeId") else listOf("noteId", "note_id", "id")
        val field = if (douyin) "images" else "imageList"
        for (script in doc.select("script").take(200)) {
            val data = script.data().trim()
            if (data.substringBefore('=').trim() != marker) continue
            val root = try {
                JSONObject(data.substringAfter('=').trim().removeSuffix(";"))
            } catch (_: Exception) {
                continue
            } catch (_: StackOverflowError) {
                // Android's JSONTokener recurses on deeply nested untrusted input.
                continue
            }
            val post = TargetItemSelector.find(root, target, keys) {
                it.has(field) && TargetItemSelector.matchesOrMissing(it, target, keys)
            } ?: continue
            val list = post.optJSONArray(field) ?: continue
            val results = linkedSetOf<String>()
            for (i in 0 until minOf(list.length(), 200)) {
                val entry = list.optJSONObject(i) ?: continue
                val raw = if (douyin) {
                    val mirrors = entry.optJSONArray("url_list") ?: continue
                    (0 until minOf(mirrors.length(), 10)).mapNotNull { mirrors.opt(it) as? String }
                } else {
                    listOf("urlDefault", "url", "urlPre").mapNotNull { entry.opt(it) as? String }
                }
                raw.firstNotNullOfOrNull { candidate ->
                    candidate.takeIf { it.startsWith("https://") || it.startsWith("//") }?.let(resolve)
                }?.let(results::add)
                if (results.size == MAX_IMAGES) break
            }
            return results.toList()
        }
        return emptyList()
    }

    // Use the public-only DNS and per-hop policy; never import WebView cookies or referer.
    suspend fun extract(raw: String, client: OkHttpClient = HttpClients.default): ImagePage {
        val url = UrlUtils.extractUrl(raw)?.let(UrlUtils::upgradeKnownPlatformHttp)
            ?: throw ImageError("请先粘贴图片或图文页面链接")
        return fetch(url, client, allowPage = true)
    }

    suspend fun load(url: String, client: OkHttpClient = HttpClients.default): ImageFile =
        fetch(url, client, allowPage = false).direct ?: throw ImageError("该链接未返回图片")

    private suspend fun fetch(url: String, client: OkHttpClient, allowPage: Boolean): ImagePage {
        if (!allowed(url)) throw ImageError("仅支持允许访问的公开 HTTPS 链接")
        val request = Request.Builder().url(url).header("User-Agent", HttpClients.MOBILE_UA)
            .header("Accept", "image/jpeg,image/png,image/webp,image/gif,text/html;q=0.8").build()
        val bounded = client.newBuilder().callTimeout(30, TimeUnit.SECONDS).build()
        return MediaDownloader.executeCancellable(bounded, request) { response ->
            val finalUrl = response.request.url
            if (!allowed(finalUrl.toString()) || response.code != 200 || response.header("Content-Range") != null) {
                throw ImageError("未取得完整的公开内容")
            }
            val body = response.body ?: throw ImageError("服务器未返回内容")
            val type = body.contentType()?.let { it.type + "/" + it.subtype }
            if (allowPage && type in listOf("text/html", "application/xhtml+xml")) {
                val post = UrlUtils.awemeIdOf(url) ?: UrlUtils.xhsNoteIdOf(url)
                if (post != null && post != (UrlUtils.awemeIdOf(finalUrl.toString()) ?: UrlUtils.xhsNoteIdOf(finalUrl.toString()))) {
                    throw ImageError("跳转后的作品与分享链接不符")
                }
                val urls = candidates(HttpClients.readBoundedString(response, MAX_HTML), finalUrl)
                if (urls.isEmpty()) throw ImageError("未找到公开图片，请尝试图片直链")
                ImagePage(urls)
            } else {
                val file = readImage(body, type, finalUrl.toString())
                ImagePage(listOf(file.url), file)
            }
        }
    }

    private fun readImage(body: ResponseBody, type: String?, url: String): ImageFile {
        val length = body.contentLength()
        if (length > MAX_BYTES) throw ImageError("单张图片不能超过 12 MiB")
        val buffer = Buffer()
        val source = body.source()
        while (buffer.size <= MAX_BYTES && source.read(buffer, MAX_BYTES + 1 - buffer.size) != -1L) {
            if (buffer.size > MAX_BYTES) throw ImageError("单张图片不能超过 12 MiB")
        }
        if (length >= 0 && length != buffer.size) throw ImageError("图片传输不完整")
        val bytes = buffer.readByteArray()
        val mime = format(bytes) ?: throw ImageError("图片不完整或格式不支持，仅支持 JPEG、PNG、WebP、GIF")
        if (type != null && type != "application/octet-stream" && mime != type) {
            throw ImageError("图片类型与内容不符")
        }
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        val width = options.outWidth
        val height = options.outHeight
        if (width !in 1..16384 || height !in 1..16384 || width.toLong() * height > 64_000_000) {
            throw ImageError("无法读取图片尺寸或尺寸过大")
        }
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        while (maxOf(width, height) / options.inSampleSize > 1024) {
            options.inSampleSize *= 2
        }
        val preview = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            ?: throw ImageError("预览解码失败")
        return ImageFile(url, mime, bytes, preview, width, height)
    }

    internal fun format(data: ByteArray): String? {
        fun matches(offset: Int, vararg values: Int) =
            values.indices.all { data[offset + it] == values[it].toByte() }
        val n = data.size
        if (n < 20) return null
        return when {
            matches(0, 0xff, 0xd8, 0xff) && matches(n - 2, 0xff, 0xd9) -> "image/jpeg"
            matches(0, 137, 80, 78, 71, 13, 10, 26, 10) &&
                matches(n - 12, 0, 0, 0, 0, 73, 69, 78, 68, 174, 66, 96, 130) -> "image/png"
            matches(0, 71, 73, 70, 56) && (data[4].toInt() == 55 || data[4].toInt() == 57) && data[5].toInt() == 97 &&
                data.last().toInt() == 59 -> "image/gif"
            matches(0, 82, 73, 70, 70) && matches(8, 87, 69, 66, 80) &&
                matches(4, n - 8, (n - 8) shr 8, (n - 8) shr 16, (n - 8) shr 24) -> "image/webp"
            else -> null
        }
    }
}
