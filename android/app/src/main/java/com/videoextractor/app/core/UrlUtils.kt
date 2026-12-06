package com.videoextractor.app.core

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URI

/**
 * Share-text extraction, host validation, VIP/DRM blocklist, and hop-by-hop short-link expansion.
 * - Stops URL matching before non-ASCII/CJK characters so adjacent Chinese share text is never glued on.
 * - Uses OkHttp HttpUrl parsing so unescaped `[` `]` `{` `}` in query strings don't fail.
 * - Expands short links hop-by-hop without falling into cookieless login/captcha redirects.
 */
object UrlUtils {
    // Avoid RegexOption.IGNORE_CASE on \u0080-\uFFFF: Android ICU implies UNICODE_CASE,
    // which folds U+017F (ſ) -> s/S and U+212A (K) -> k/K and truncates URLs at 's'/'k'.
    private val URL_RE = Regex("""[hH][tT][tT][pP][sS]?://[^\s<>"'\u0080-\uFFFF]+""")
    private val BARE_PLATFORM_URL_RE = Regex(
        """(?<![A-Za-z0-9@:/._-])(?:[A-Za-z0-9-]+\.)*(?:douyin\.com|iesdouyin\.com|kuaishou\.com|kuaishouapp\.com|chenzhongtech\.com|gifshow\.com|kwai\.com|xiaohongshu\.com|xhslink\.com|goofish\.com|idlefish\.com|2\.taobao\.com|m\.tb\.cn|bilibili\.com|b23\.tv|bili2233\.cn|acg\.tv|youtube\.com|youtu\.be|youtube-nocookie\.com|tiktok\.com|tiktokv\.com|x\.com|twitter\.com|fxtwitter\.com|vxtwitter\.com|fixupx\.com|fixvx\.com|t\.co|instagram\.com|instagr\.am|facebook\.com|fb\.watch|fb\.com|reddit\.com|redd\.it|vimeo\.com)/[^\s<>"'\u0080-\uFFFF]+"""
    )
    private const val TRAILING_PUNCT = ".,;:!?'\">」』】）》，。！？；：、～》〕〉”’"

    private val DOUYIN_ID_RE = Regex("/(?:video|note|slides|share/video|share/note|share/slides)/(\\d{10,25})(?=/|\\.html|$)")
    private val KUAISHOU_ID_RE = Regex("/(?:short-video|long-video|fw/long-video|photo|fw/photo|f|profile/[^/]+|u/[^/]+)/([A-Za-z0-9_-]{6,32})(?=/|$)")
    private val XIANYU_ID_RE = Regex("(?:[?&](?:id|itemId|item_id)=|/item/|share\\.detail\\.)(\\d{6,20})")
    private val XHS_ID_RE = Regex("/(?:explore|discovery/item|item|notes|user/profile/[A-Za-z0-9_-]+|board/[A-Za-z0-9_-]+)/([A-Za-z0-9]{16,32})(?=/|$)")
    private val BV_ID_RE = Regex("\\b([bB][vV][0-9A-Za-z]{10})\\b")
    private val AV_ID_RE = Regex("\\bav(\\d{3,15})\\b", RegexOption.IGNORE_CASE)
    private val YT_ID_RE = Regex("^/(?:shorts/|embed/|live/|watch/|v/|e/)([A-Za-z0-9_-]{11})(?=/|$)")
    private val TWEET_ID_RE = Regex("/status(?:es)?/(\\d{5,25})(?=/|$)")
    private val TWEET_MEDIA_RE = Regex("/status(?:es)?/\\d{5,25}/video/(\\d+)(?=/|$)")
    private val IG_CODE_RE = Regex("^/(?:(?!share/)[^/]+/)?(?:p|reel|reels|tv)/([A-Za-z0-9_-]{5,24})(?=/|$)")
    private val TIKTOK_ID_RE = Regex("^/(?:@[^/]*/(?:video|photo)/|v/|share/video/|i18n/share/video/|embed/(?:v[23]/)?|player/v1/)(\\d{10,25})(?:\\.html)?(?=/|$)")
    private val FACEBOOK_ID_RE = Regex("/(?:reels?|videos)/(?:[^/]+/)?(\\d{1,25})(?=/|$)")
    private val VIMEO_ID_RE = Regex("^/(?:video/|channels/[^/]+/|groups/[^/]+/videos/|manage/videos/|showcase/\\d+/video/|album/\\d+/video/|[^/]+/review/|ondemand/[^/]+/)?(\\d{5,15})(?=/|$)")
    private val VIMEO_HASH_RE = Regex("^/(?:video/|channels/[^/]+/|[^/]+/review/)?\\d{5,15}/([A-Za-z0-9]{6,20})(?=/|$)")
    private val TB_JS_URL_RE = Regex(
        """(?:var\s+url|location\.href|targetUrl)\s*=\s*['"](https?://[^'"]+)['"]|location\.replace\(\s*['"](https?://[^'"]+)['"]\s*\)""",
        RegexOption.IGNORE_CASE,
    )

    val SHORT_LINK_HOSTS = setOf(
        "v.douyin.com",
        "z.douyin.com",
        "v.kuaishou.com",
        "c.kuaishou.com",
        "v.kuaishouapp.com",
        "chenzhongtech.com",
        "b23.tv",
        "bili2233.cn",
        "acg.tv",
        "xhslink.com",
        "t.cn",
        "dwz.cn",
        "m.tb.cn",
        "vm.tiktok.com",
        "vt.tiktok.com",
        "t.co",
        "fb.watch",
        "redd.it",
        "v.redd.it",
        "instagr.am",
        "v.ixigua.com",
    )

    private val KNOWN_HTTPS_UPGRADE_HOSTS = setOf(
        "douyin.com",
        "iesdouyin.com",
        "kuaishou.com",
        "kuaishouapp.com",
        "chenzhongtech.com",
        "gifshow.com",
        "kwai.com",
        "xiaohongshu.com",
        "xhslink.com",
        "goofish.com",
        "idlefish.com",
        "2.taobao.com",
        "m.tb.cn",
        "bilibili.com",
        "b23.tv",
        "bili2233.cn",
        "acg.tv",
        "youtube.com",
        "youtube-nocookie.com",
        "youtu.be",
        "tiktok.com",
        "tiktokv.com",
        "x.com",
        "twitter.com",
        "fxtwitter.com",
        "vxtwitter.com",
        "fixupx.com",
        "fixvx.com",
        "t.co",
        "instagram.com",
        "instagr.am",
        "facebook.com",
        "fb.watch",
        "fb.com",
        "reddit.com",
        "redd.it",
        "vimeo.com",
    )

    private val LOGIN_REDIRECT_HINTS = listOf(
        "/login", "/accounts/login", "/website-login", "/passport", "/punish",
        "/captcha", "consent.youtube.com", "/404", "mini_login",
    )

    private val BLOCKED_HOSTS = linkedMapOf(
        "v.qq.com" to "腾讯视频",
        "film.qq.com" to "腾讯视频",
        "wetv.vip" to "腾讯视频",
        "wetv.video" to "腾讯视频",
        "iqiyi.com" to "爱奇艺",
        "iq.com" to "爱奇艺",
        "youku.com" to "优酷",
        "soku.com" to "优酷",
        "mgtv.com" to "芒果TV",
        "hunantv.com" to "芒果TV",
        "netflix.com" to "Netflix",
        "disneyplus.com" to "Disney+",
        "disney.com" to "Disney+",
        "hbo.com" to "HBO",
        "hbomax.com" to "HBO",
        "max.com" to "HBO",
        "primevideo.com" to "Prime Video",
        "hulu.com" to "Hulu",
        "spotify.com" to "Spotify",
        "tv.apple.com" to "Apple TV+",
        "paramountplus.com" to "Paramount+",
        "peacocktv.com" to "Peacock",
        "crunchyroll.com" to "Crunchyroll",
        "channels.weixin.qq.com" to "微信视频号",
        "finder.video.qq.com" to "微信视频号",
    )

    private val PLATFORM_HINTS = listOf(
        "douyin.com" to "抖音",
        "iesdouyin.com" to "抖音",
        "tiktok.com" to "TikTok",
        "tiktokv.com" to "TikTok",
        "bilibili.com" to "B站",
        "b23.tv" to "B站",
        "bili2233.cn" to "B站",
        "acg.tv" to "B站",
        "kuaishou.com" to "快手",
        "kuaishouapp.com" to "快手",
        "chenzhongtech.com" to "快手",
        "gifshow.com" to "快手",
        "kwai.com" to "快手",
        "xiaohongshu.com" to "小红书",
        "xhslink.com" to "小红书",
        "goofish.com" to "闲鱼",
        "idlefish.com" to "闲鱼",
        "2.taobao.com" to "闲鱼",
        "m.tb.cn" to "闲鱼",
        "weibo.com" to "微博",
        "weibo.cn" to "微博",
        "youtube.com" to "YouTube",
        "youtube-nocookie.com" to "YouTube",
        "youtu.be" to "YouTube",
        "ixigua.com" to "西瓜视频",
        "acfun.cn" to "AcFun",
        "twitter.com" to "X",
        "x.com" to "X",
        "fxtwitter.com" to "X",
        "vxtwitter.com" to "X",
        "fixupx.com" to "X",
        "fixvx.com" to "X",
        "instagram.com" to "Instagram",
        "instagr.am" to "Instagram",
        "facebook.com" to "Facebook",
        "fb.watch" to "Facebook",
        "fb.com" to "Facebook",
        "reddit.com" to "Reddit",
        "redd.it" to "Reddit",
        "vimeo.com" to "Vimeo",
    )

    fun extractUrl(rawText: String?): String? {
        if (rawText.isNullOrBlank()) return null
        val trimmed = rawText.trim()
        val rawCandidate = URL_RE.find(trimmed)?.value
            ?: BARE_PLATFORM_URL_RE.find(trimmed)?.value?.let { "https://$it" }
            ?: return null
        var candidate = rawCandidate.trimEnd { it in TRAILING_PUNCT }
        for ((close, open) in listOf(')' to '(', ']' to '[', '}' to '{')) {
            while (candidate.endsWith(close) && candidate.count { it == close } > candidate.count { it == open }) {
                candidate = candidate.dropLast(1)
            }
        }
        return candidate.ifBlank { null }
    }

    /**
     * Real mobile share texts from platforms like Xiaohongshu (`http://xhslink.com/o/...`)
     * emit `http://`. Upgrade only recognized first-party platform/short-link hosts so
     * arbitrary cleartext HTTP URLs remain rejected.
     */
    fun upgradeKnownPlatformHttp(url: String): String {
        if (!url.startsWith("http://", ignoreCase = true)) return url
        val host = hostnameOf(url)
        val known = KNOWN_HTTPS_UPGRADE_HOSTS.any { hostMatches(host, it) } || isXianyu(url)
        return if (known) "https://" + url.substring(7) else url
    }

    fun isHttpsUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return url.toHttpUrlOrNull()?.isHttps == true
    }

    fun hostnameOf(url: String?): String {
        if (url.isNullOrBlank()) return ""
        url.toHttpUrlOrNull()?.host?.let { return it.lowercase().trimEnd('.') }
        return try {
            URI(url).host.orEmpty().lowercase().trimEnd('.')
        } catch (_: Exception) {
            ""
        }
    }

    fun hostMatches(host: String, domain: String): Boolean {
        val cleanHost = host.lowercase().trimEnd('.')
        val cleanDomain = domain.lowercase().trimEnd('.')
        if (cleanHost.isEmpty() || cleanDomain.isEmpty()) return false
        return cleanHost == cleanDomain || cleanHost.endsWith(".$cleanDomain")
    }

    fun sameSite(urlA: String, urlB: String): Boolean {
        val a = hostnameOf(urlA)
        val b = hostnameOf(urlB)
        if (a.isEmpty() || b.isEmpty()) return false
        if (a == b) return true
        val partsA = a.split('.')
        val partsB = b.split('.')
        if (partsA.size < 2 || partsB.size < 2) return false
        return partsA.takeLast(2) == partsB.takeLast(2)
    }

    fun checkBlocked(url: String): String? {
        val host = hostnameOf(url)
        if (host.isEmpty()) return null
        val lowered = url.lowercase()
        if (hostMatches(host, "weixin.qq.com") && ("/sph" in lowered || "/tv" in lowered)) {
            return "不支持微信视频号（需要登录态/抓包，本项目仅支持公开 UGC 视频）"
        }
        if (hostMatches(host, "amazon.com") && listOf("/prime", "/gp/video", "/amazonvideo").any { it in lowered }) {
            return "不支持 Prime Video（会员/DRM 版权平台，本项目仅支持公开 UGC 视频）"
        }
        for ((suffix, label) in BLOCKED_HOSTS) {
            if (hostMatches(host, suffix)) {
                return if (label == "微信视频号") {
                    "不支持微信视频号（需要登录态/抓包，本项目仅支持公开 UGC 视频）"
                } else {
                    "不支持 $label（会员/DRM 版权平台，本项目仅支持公开 UGC 视频）"
                }
            }
        }
        return null
    }

    fun platformOf(url: String): String {
        val host = hostnameOf(url)
        for ((suffix, label) in PLATFORM_HINTS) {
            if (hostMatches(host, suffix)) return label
        }
        return host.ifEmpty { "网页视频" }
    }

    fun isDouyin(url: String): Boolean {
        val host = hostnameOf(url)
        return hostMatches(host, "douyin.com") || hostMatches(host, "iesdouyin.com")
    }

    fun isKuaishou(url: String): Boolean {
        val host = hostnameOf(url)
        return hostMatches(host, "kuaishou.com") || hostMatches(host, "kuaishouapp.com") ||
            hostMatches(host, "chenzhongtech.com") || hostMatches(host, "gifshow.com") ||
            hostMatches(host, "kwai.com")
    }

    fun isXianyu(url: String): Boolean {
        val host = hostnameOf(url)
        val lowered = url.lowercase()
        return hostMatches(host, "goofish.com") ||
            hostMatches(host, "idlefish.com") ||
            hostMatches(host, "2.taobao.com") ||
            hostMatches(host, "m.tb.cn") ||
            (hostMatches(host, "taobao.com") && (
                "idlefish" in lowered || "xianyu" in lowered || "goofish" in lowered
            ))
    }

    fun isXiaohongshu(url: String): Boolean {
        val host = hostnameOf(url)
        return hostMatches(host, "xiaohongshu.com") || hostMatches(host, "xhslink.com")
    }

    fun isBilibili(url: String): Boolean {
        val host = hostnameOf(url)
        return hostMatches(host, "bilibili.com") || hostMatches(host, "b23.tv") ||
            hostMatches(host, "bili2233.cn") || hostMatches(host, "acg.tv")
    }

    fun isYouTube(url: String): Boolean {
        val host = hostnameOf(url)
        return hostMatches(host, "youtube.com") || hostMatches(host, "youtube-nocookie.com") || hostMatches(host, "youtu.be")
    }

    fun isTikTok(url: String): Boolean {
        val host = hostnameOf(url)
        return hostMatches(host, "tiktok.com") || hostMatches(host, "tiktokv.com")
    }

    fun isXTwitter(url: String): Boolean {
        val host = hostnameOf(url)
        return hostMatches(host, "x.com") ||
            hostMatches(host, "twitter.com") ||
            hostMatches(host, "fxtwitter.com") ||
            hostMatches(host, "vxtwitter.com") ||
            hostMatches(host, "fixupx.com") ||
            hostMatches(host, "fixvx.com")
    }

    fun isInstagram(url: String): Boolean {
        val host = hostnameOf(url)
        return hostMatches(host, "instagram.com") || hostMatches(host, "instagr.am")
    }

    fun isFacebook(url: String): Boolean {
        val host = hostnameOf(url)
        return hostMatches(host, "facebook.com") || hostMatches(host, "fb.watch") || hostMatches(host, "fb.com")
    }

    fun isReddit(url: String): Boolean {
        val host = hostnameOf(url)
        return hostMatches(host, "reddit.com") || hostMatches(host, "redd.it")
    }

    fun isVimeo(url: String): Boolean {
        val host = hostnameOf(url)
        return hostMatches(host, "vimeo.com")
    }

    fun awemeIdOf(url: String): String? {
        if (!isDouyin(url)) return null
        DOUYIN_ID_RE.find(pathOf(url))?.groupValues?.getOrNull(1)?.let { return it }
        return listOf("modal_id", "aweme_id", "item_id").firstNotNullOfOrNull { key ->
            queryParam(url, key)?.takeIf { it.all(Char::isDigit) && it.length in 10..25 }
        }
    }

    fun kuaishouIdOf(url: String): String? {
        if (!isKuaishou(url)) return null
        KUAISHOU_ID_RE.find(pathOf(url))?.groupValues?.getOrNull(1)?.let { return it }
        return listOf("photoId", "photo_id").firstNotNullOfOrNull { key ->
            queryParam(url, key)?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{6,32}")) }
        }
    }

    fun xianyuItemIdOf(url: String): String? {
        if (!isXianyu(url)) return null
        for (key in listOf("id", "itemId", "item_id")) {
            queryParam(url, key)?.takeIf { it.all(Char::isDigit) && it.length in 6..20 }?.let { return it }
        }
        return XIANYU_ID_RE.find(url)?.groupValues?.getOrNull(1)
    }

    fun xhsNoteIdOf(url: String): String? {
        if (!isXiaohongshu(url)) return null
        return XHS_ID_RE.find(pathOf(url))?.groupValues?.getOrNull(1)
    }

    fun bilibiliBvidOf(url: String): String? {
        if (!isBilibili(url)) return null
        queryParam(url, "bvid")?.takeIf { it.matches(Regex("[bB][vV][0-9A-Za-z]{10}")) }?.let {
            return "BV" + it.substring(2)
        }
        val match = BV_ID_RE.find(url)?.groupValues?.getOrNull(1) ?: return null
        return "BV" + match.substring(2)
    }

    fun bilibiliAidOf(url: String): String? {
        if (!isBilibili(url)) return null
        queryParam(url, "aid")?.takeIf { it.all(Char::isDigit) && it.length in 3..15 }?.let { return it }
        return AV_ID_RE.find(url)?.groupValues?.getOrNull(1)
    }

    fun youtubeVideoIdOf(url: String): String? {
        if (!isYouTube(url)) return null
        queryParam(url, "v")?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{11}")) }?.let { return it }
        val path = pathOf(url)
        if (path == "/attribution_link") {
            val nested = queryParam(url, "u")
            if (!nested.isNullOrBlank()) {
                val resolved = "https://www.youtube.com".toHttpUrlOrNull()?.resolve(nested)?.toString()
                if (resolved != null && isYouTube(resolved)) {
                    queryParam(resolved, "v")?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{11}")) }?.let { return it }
                    YT_ID_RE.find(pathOf(resolved))?.groupValues?.getOrNull(1)?.let { return it }
                }
            }
        }
        if (hostMatches(hostnameOf(url), "youtu.be")) {
            Regex("^/(?:shorts/)?([A-Za-z0-9_-]{11})(?=/|$)").find(path)?.groupValues?.getOrNull(1)?.let { return it }
        }
        return YT_ID_RE.find(path)?.groupValues?.getOrNull(1)
    }

    fun tiktokVideoIdOf(url: String): String? {
        if (!isTikTok(url)) return null
        return TIKTOK_ID_RE.find(pathOf(url))?.groupValues?.getOrNull(1)
    }

    fun tweetIdOf(url: String): String? {
        if (!isXTwitter(url)) return null
        return TWEET_ID_RE.find(pathOf(url))?.groupValues?.getOrNull(1)
    }

    /** X numbers attachments from one, including photos before the requested video. */
    fun tweetMediaIndexOf(url: String): Int? {
        if (!isXTwitter(url)) return null
        return TWEET_MEDIA_RE.find(pathOf(url))?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    fun instagramShortcodeOf(url: String): String? {
        if (!isInstagram(url)) return null
        return IG_CODE_RE.find(pathOf(url))?.groupValues?.getOrNull(1)
    }

    fun facebookVideoIdOf(url: String): String? {
        if (!isFacebook(url)) return null
        if (pathOf(url) == "/plugins/video.php") {
            val href = queryParam(url, "href")
            if (!href.isNullOrBlank() && isHttpsUrl(href) && isFacebook(href) && pathOf(href) != "/plugins/video.php") {
                return facebookVideoIdOf(href)
            }
        }
        queryParam(url, "v")?.takeIf { it.matches(Regex("[0-9]{1,25}")) }?.let { return it }
        return FACEBOOK_ID_RE.find(pathOf(url))?.groupValues?.getOrNull(1)
    }

    fun vimeoIdOf(url: String): String? {
        if (!isVimeo(url)) return null
        return VIMEO_ID_RE.find(pathOf(url))?.groupValues?.getOrNull(1)
    }

    fun vimeoHashOf(url: String): String? {
        if (!isVimeo(url)) return null
        queryParam(url, "h")?.takeIf { it.isNotBlank() }?.let { return it }
        return VIMEO_HASH_RE.find(pathOf(url))?.groupValues?.getOrNull(1)
    }

    fun extractTbJsRedirect(html: String): String? {
        val m = TB_JS_URL_RE.find(html) ?: return null
        val raw = (m.groupValues[1].ifBlank { m.groupValues[2] }).trim()
            .replace("\\/", "/")
            .replace("&amp;", "&")
        return raw.takeIf(::isHttpsUrl)
    }

    fun normalizeCanonicalUrl(url: String): String {
        xianyuItemIdOf(url)?.let { return "https://h5.m.goofish.com/item?id=$it" }
        awemeIdOf(url)?.let {
            val kind = when {
                pathOf(url).contains("/slides/") -> "slides"
                pathOf(url).contains("/note/") -> "note"
                else -> "video"
            }
            return "https://www.douyin.com/$kind/$it"
        }
        if (isFacebook(url) && pathOf(url) == "/plugins/video.php") {
            val href = queryParam(url, "href")
            if (!href.isNullOrBlank() && isHttpsUrl(href) && isFacebook(href) && checkBlocked(href) == null) {
                return href
            }
        }
        if (isXiaohongshu(url) && pathOf(url).startsWith("/user/profile/")) {
            val noteId = xhsNoteIdOf(url)
            val parsed = url.toHttpUrlOrNull()
            if (noteId != null && parsed != null) {
                return parsed.newBuilder()
                    .scheme("https")
                    .host("www.xiaohongshu.com")
                    .encodedPath("/explore/$noteId")
                    .build()
                    .toString()
            }
        }
        if (hostMatches(hostnameOf(url), "instagr.am") && instagramShortcodeOf(url) != null) {
            url.toHttpUrlOrNull()?.let { parsed ->
                return parsed.newBuilder().scheme("https").host("www.instagram.com").build().toString()
            }
        }
        return url
    }

    fun isShareLinkUrl(url: String): Boolean {
        val host = hostnameOf(url)
        if (SHORT_LINK_HOSTS.any { hostMatches(host, it) }) return true
        val path = pathOf(url)
        if ((hostMatches(host, "tiktok.com") || hostMatches(host, "tiktokv.com")) && path.startsWith("/t/")) return true
        if ((hostMatches(host, "kuaishou.com") || hostMatches(host, "kuaishouapp.com")) && path.startsWith("/s/")) return true
        if (hostMatches(host, "reddit.com") && Regex("^/(?:r|u|user)/[^/]+/s/[^/]+").containsMatchIn(path)) return true
        if ((hostMatches(host, "facebook.com") || hostMatches(host, "fb.com")) &&
            Regex("^/share/(?:(?:v|r|p)/)?[A-Za-z0-9_-]+(?:/|$)").containsMatchIn(path)
        ) return true
        if (hostMatches(host, "instagram.com") &&
            Regex("^/share/(?:(?:reel|p)/)?[A-Za-z0-9_-]+(?:/|$)").containsMatchIn(path)
        ) return true
        return false
    }

    /**
     * Xiaohongshu's `xhslink.com` short links often redirect anonymous requests to
     * `/404/sec_...?originalUrl=http%3A%2F%2Fwww.xiaohongshu.com%2Fdiscovery%2Fitem%2F...%26xsec_token%3D...`.
     * Unwrapping `originalUrl` (only within xiaohongshu.com) recovers both the note ID and `xsec_token`.
     */
    internal fun recoverXhsOriginalUrl(redirectUrl: String): String? {
        if (!hostMatches(hostnameOf(redirectUrl), "xiaohongshu.com")) return null
        val orig = queryParam(redirectUrl, "originalUrl") ?: return null
        val upgraded = upgradeKnownPlatformHttp(orig.trim())
        if (!isHttpsUrl(upgraded) || !hostMatches(hostnameOf(upgraded), "xiaohongshu.com")) return null
        return if (xhsNoteIdOf(upgraded) != null) upgraded else null
    }

    fun expandShareUrl(url: String, client: OkHttpClient = HttpClients.default): String {
        if (!isHttpsUrl(url)) return url
        var current = url
        val noRedirectClient = client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        for (hop in 0 until 5) {
            // Return a blocked destination to the coordinator, without requesting it.
            if (checkBlocked(current) != null) return current
            val host = hostnameOf(current)
            if (hostMatches(host, "m.tb.cn")) {
                val next = followTbShort(current, noRedirectClient) ?: break
                if (next == current) break
                current = next
                continue
            }
            if (!isShareLinkUrl(current)) break
            val next = followSingleHop(current, noRedirectClient) ?: break
            if (next == current) break
            // Stop before cookieless login/captcha walls so we preserve noteId/xsec_token/shortcode
            val lowNext = next.lowercase()
            if (LOGIN_REDIRECT_HINTS.any { lowNext.contains(it) }) {
                recoverXhsOriginalUrl(next)?.let { current = it }
                break
            }
            current = next
        }
        return normalizeCanonicalUrl(current)
    }

    private fun pathOf(url: String): String = url.toHttpUrlOrNull()?.encodedPath.orEmpty()

    private fun followSingleHop(url: String, noRedirectClient: OkHttpClient): String? {
        return try {
            val req = Request.Builder()
                .url(url)
                .header(HttpClients.NO_POLICY_REDIRECT_HEADER, "1")
                .header("User-Agent", HttpClients.MOBILE_UA)
                .get()
                .build()
            noRedirectClient.newCall(req).execute().use { resp ->
                if (resp.code in 300..399) {
                    val loc = resp.header("Location") ?: return null
                    resp.request.url.resolve(loc)?.takeIf { it.isHttps }?.toString()
                } else {
                    if (resp.isSuccessful && (isFacebook(url) || isInstagram(url))) {
                        sharePageCanonicalUrl(resp.peekBody(65_536).string(), url)
                    } else null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    internal fun sharePageCanonicalUrl(html: String, pageUrl: String): String? {
        val base = pageUrl.toHttpUrlOrNull() ?: return null
        val tagPattern = Regex("""<(?:meta|link)\b[^>]*>""", RegexOption.IGNORE_CASE)
        val attributePattern = Regex("""([\w:-]+)\s*=\s*(["'])(.*?)\2""", RegexOption.DOT_MATCHES_ALL)
        for (tag in tagPattern.findAll(html)) {
            val attrs = attributePattern.findAll(tag.value).associate { it.groupValues[1].lowercase() to it.groupValues[3] }
            val raw = when {
                attrs["property"]?.lowercase() == "og:url" -> attrs["content"]
                attrs["rel"]?.lowercase()?.split(' ')?.contains("canonical") == true -> attrs["href"]
                else -> null
            } ?: continue
            val destination = base.resolve(raw.replace("&amp;", "&"))?.takeIf { it.isHttps }?.toString() ?: continue
            if (isFacebook(pageUrl) && isFacebook(destination) && facebookVideoIdOf(destination) != null) return destination
            if (isInstagram(pageUrl) && isInstagram(destination) && instagramShortcodeOf(destination) != null) return destination
        }
        return null
    }

    private fun followTbShort(url: String, noRedirectClient: OkHttpClient): String? {
        return try {
            val req = Request.Builder()
                .url(url)
                .header(HttpClients.NO_POLICY_REDIRECT_HEADER, "1")
                .header("User-Agent", HttpClients.MOBILE_UA)
                .header("Accept", "text/html,application/xhtml+xml")
                .get()
                .build()
            noRedirectClient.newCall(req).execute().use { resp ->
                if (resp.code in 300..399) {
                    val loc = resp.header("Location")
                    if (!loc.isNullOrBlank()) {
                        return resp.request.url.resolve(loc)?.takeIf { it.isHttps }?.toString()
                    }
                }
                val body = resp.body?.string()?.take(32_768).orEmpty()
                extractTbJsRedirect(body)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun queryParam(url: String, key: String): String? {
        url.toHttpUrlOrNull()?.queryParameter(key)?.let { return it }
        return try {
            val rawQuery = URI(url).rawQuery ?: return null
            for (pair in rawQuery.split('&')) {
                val idx = pair.indexOf('=')
                if (idx <= 0) continue
                if (pair.substring(0, idx) == key) {
                    return pair.substring(idx + 1)
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    fun sanitizeFilename(name: String, maxLen: Int = 80): String {
        val cleaned = name
            .replace(Regex("[\\\\/:*?\"<>|\\r\\n\\t]+"), "_")
            .trim()
            .trim('.')
            .take(maxLen)
        return cleaned.ifBlank { "video_${System.currentTimeMillis()}" }
    }
}
