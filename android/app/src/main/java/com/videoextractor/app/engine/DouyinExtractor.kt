package com.videoextractor.app.engine

import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.core.UrlUtils
import com.videoextractor.app.model.ExtractResult
import com.videoextractor.app.model.ExtractedVideo
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

object DouyinExtractor {
    private const val MAX_HTML_BYTES = 2L * 1024 * 1024
    private val ROUTER_DATA_RE = Regex("""window\._ROUTER_DATA\s*=\s*(\{.*?\})\s*;?\s*</script>""", RegexOption.DOT_MATCHES_ALL)
    private val TTWID_VALUE_RE = Regex("""^[^\s;\r\n]+$""")
    internal const val TTWID_REGISTER_URL = "https://ttwid.bytedance.com/ttwid/union/register/"
    private const val TTWID_REGISTER_BODY =
        """{"region":"cn","aid":6383,"needFid":false,"service":"www.douyin.com","migrate_info":{"ticket":"","source":"node"},"cbUrlProtocol":"https","union":true}"""
    private const val TTWID_TTL_MS = 30L * 60L * 1000L

    @Volatile
    private var cachedGuestTtwid: Pair<String, Long>? = null

    internal fun clearCachedTtwid() {
        cachedGuestTtwid = null
    }

    fun dewatermark(url: String): String {
        val normalized = normalizeUrl(url) ?: return url
        val cleaned = normalized
            .replace("/playwm/", "/play/")
            .replace("/play_wm/", "/play/")
            .replace("/playwm?", "/play?")
            .replace("/play_wm?", "/play?")
        val httpUrl = cleaned.toHttpUrlOrNull() ?: return cleaned
        // m.douyin.com returns HTTP 404 on /aweme/v1/play/; aweme.snssdk.com serves the watermark-free redirect.
        if (httpUrl.host.equals("m.douyin.com", ignoreCase = true) &&
            httpUrl.encodedPath.contains("/aweme/v1/play", ignoreCase = true)
        ) {
            return httpUrl.newBuilder().host("aweme.snssdk.com").build().toString()
        }
        return cleaned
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

    internal fun extractTtwidFromSetCookies(setCookies: List<String>): String? {
        for (raw in setCookies) {
            val first = raw.substringBefore(';').trim()
            val eq = first.indexOf('=')
            if (eq <= 0) continue
            val name = first.substring(0, eq).trim()
            val value = first.substring(eq + 1).trim()
            if (name == "ttwid" && value.isNotEmpty() && TTWID_VALUE_RE.matches(value)) {
                return value
            }
        }
        return null
    }

    internal fun fetchGuestTtwid(client: OkHttpClient): String? {
        return try {
            // Strictly anonymous registration: never attach user WebView cookies.
            val req = Request.Builder()
                .url(TTWID_REGISTER_URL)
                .header(HttpClients.NO_POLICY_REDIRECT_HEADER, "1")
                .header("User-Agent", HttpClients.IPHONE_UA)
                .header("Accept", "application/json, text/plain, */*")
                .post(TTWID_REGISTER_BODY.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) null
                else extractTtwidFromSetCookies(resp.headers("Set-Cookie"))
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun cachedOrFetchGuestTtwid(client: OkHttpClient, forceRefresh: Boolean = false): String? {
        val useCache = client === HttpClients.default
        val now = System.currentTimeMillis()
        if (useCache && !forceRefresh) {
            cachedGuestTtwid?.let { (token, expiresAt) ->
                if (expiresAt > now) return token
            }
        }
        val fresh = fetchGuestTtwid(client) ?: return null
        if (useCache) {
            cachedGuestTtwid = fresh to (now + TTWID_TTL_MS)
        }
        return fresh
    }

    private fun buildShareCookieHeader(
        webViewCookies: String?,
        guestTtwid: String?,
        overrideTtwid: String? = null,
    ): String? {
        val parsed = HttpClients.parseCookieHeader(webViewCookies)
        when {
            !overrideTtwid.isNullOrBlank() -> parsed["ttwid"] = overrideTtwid
            parsed["ttwid"].isNullOrBlank() && !guestTtwid.isNullOrBlank() -> parsed["ttwid"] = guestTtwid
        }
        if (parsed.isEmpty()) return null
        return parsed.entries.joinToString("; ") { (k, v) -> "$k=$v" }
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
            parseRouterDataObject(JSONObject(jsonText), pageUrl)
        } catch (_: Exception) {
            null
        }
    }

    private fun parseRouterDataObject(root: JSONObject, pageUrl: String): ExtractResult? {
        return try {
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
                ?: playAddr?.optString("uri")?.takeIf { it.isNotBlank() && it != "null" }?.let { uri ->
                    if (uri.startsWith("http://") || uri.startsWith("https://") || uri.startsWith("//")) uri
                    else "https://aweme.snssdk.com/aweme/v1/play/?video_id=$uri&ratio=1080p&line=0"
                }
                ?: video?.optString("vid")?.takeIf { it.isNotBlank() && it != "null" }?.let {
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
        val marker = "window._ROUTER_DATA"
        var pos = html.indexOf(marker)
        while (pos >= 0) {
            val eq = html.indexOf('=', pos + marker.length)
            if (eq < 0) break
            val brace = html.indexOf('{', eq + 1)
            if (brace < 0) break
            val sliceEnd = minOf(html.length, brace + 500_000)
            val parsedObj = try {
                JSONTokener(html.substring(brace, sliceEnd)).nextValue() as? JSONObject
            } catch (_: Exception) {
                null
            }
            if (parsedObj != null) {
                parseRouterDataObject(parsedObj, pageUrl)?.let { return it }
            }
            pos = html.indexOf(marker, brace + 1)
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
        val isNote = url.contains("/note/") || url.contains("/slides/")
        val targets = if (isNote) {
            listOf(
                "https://www.iesdouyin.com/share/note/$awemeId",
                "https://www.iesdouyin.com/share/video/$awemeId/",
                "https://m.douyin.com/share/video/$awemeId",
            )
        } else {
            listOf(
                "https://www.iesdouyin.com/share/video/$awemeId/",
                "https://m.douyin.com/share/video/$awemeId",
                "https://www.iesdouyin.com/share/note/$awemeId",
            )
        }

        var guestTtwid: String? = null
        var triedRegister = false
        var refreshedCached = false

        fun fetchShare(shareUrl: String, cookieHeader: String?): Pair<ExtractResult?, String?> {
            val reqBuilder = Request.Builder()
                .url(shareUrl)
                .header("User-Agent", HttpClients.IPHONE_UA)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "zh-CN,zh;q=0.9")
            cookieHeader?.let { reqBuilder.header("Cookie", it) }

            return try {
                client.newCall(reqBuilder.build()).execute().use { resp ->
                    val setTtwid = extractTtwidFromSetCookies(resp.headers("Set-Cookie"))
                    val parsed = if (resp.isSuccessful) {
                        parseShareHtml(HttpClients.readBoundedString(resp, MAX_HTML_BYTES), url)
                    } else null
                    parsed to setTtwid
                }
            } catch (_: Exception) {
                null to null
            }
        }

        for (shareUrl in targets) {
            val webViewCookies = HttpClients.webViewCookiesFor(shareUrl)
            val webViewTtwid = HttpClients.parseCookieHeader(webViewCookies)["ttwid"]?.takeIf { it.isNotBlank() }
            val usedCached = webViewTtwid == null && guestTtwid == null &&
                client === HttpClients.default && cachedGuestTtwid != null
            if (webViewTtwid == null && !triedRegister) {
                triedRegister = true
                guestTtwid = cachedOrFetchGuestTtwid(client)
            }
            val sentTtwid = webViewTtwid ?: guestTtwid
            val initialCookie = buildShareCookieHeader(webViewCookies, guestTtwid)

            val (hit, responseTtwid) = fetchShare(shareUrl, initialCookie)
            if (hit != null) return hit

            // Fallback 1: if ttwid registration failed or was stale, use Set-Cookie: ttwid returned by the share page.
            if (!responseTtwid.isNullOrBlank() && responseTtwid != sentTtwid) {
                guestTtwid = responseTtwid
                if (client === HttpClients.default) {
                    cachedGuestTtwid = responseTtwid to (System.currentTimeMillis() + TTWID_TTL_MS)
                }
                val retryCookie = buildShareCookieHeader(webViewCookies, guestTtwid, overrideTtwid = responseTtwid)
                val (retryHit, _) = fetchShare(shareUrl, retryCookie)
                if (retryHit != null) return retryHit
            } else if ((usedCached || webViewTtwid != null) && !refreshedCached) {
                // Fallback 2: refresh an expired cached or stale WebView ttwid once.
                refreshedCached = true
                triedRegister = true
                val fresh = cachedOrFetchGuestTtwid(client, forceRefresh = true)
                if (!fresh.isNullOrBlank() && fresh != sentTtwid) {
                    guestTtwid = fresh
                    val retryCookie = buildShareCookieHeader(webViewCookies, guestTtwid, overrideTtwid = fresh)
                    val (retryHit, _) = fetchShare(shareUrl, retryCookie)
                    if (retryHit != null) return retryHit
                }
            }
        }
        return null
    }
}
