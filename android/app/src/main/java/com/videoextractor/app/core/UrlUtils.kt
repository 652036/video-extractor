package com.videoextractor.app.core

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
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

    const val NON_PUBLIC_HOST_ERROR = "不支持访问本地或内网地址"

    fun isHttpsUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val parsed = url.toHttpUrlOrNull() ?: return false
        return parsed.isHttps && parsed.encodedUsername.isEmpty() && parsed.encodedPassword.isEmpty()
    }

    fun hostnameOf(url: String?): String {
        if (url.isNullOrBlank()) return ""
        url.toHttpUrlOrNull()?.host?.let { return normalizeHost(it) }
        return try {
            normalizeHost(URI(url).host.orEmpty())
        } catch (_: Exception) {
            ""
        }
    }

    fun hostMatches(host: String, domain: String): Boolean {
        val cleanHost = normalizeHost(host)
        val cleanDomain = normalizeHost(domain)
        if (cleanHost.isEmpty() || cleanDomain.isEmpty()) return false
        return cleanHost == cleanDomain || cleanHost.endsWith(".$cleanDomain")
    }

    fun isNonPublicUrl(url: String?): Boolean {
        val host = hostnameOf(url)
        return host.isNotEmpty() && isNonPublicHost(host)
    }

    fun isNonPublicHost(host: String): Boolean {
        val clean = normalizeHost(host)
        if (clean.isEmpty()) return false
        if (hostMatches(clean, "localhost") ||
            hostMatches(clean, "local") ||
            hostMatches(clean, "internal")
        ) {
            return true
        }
        parseIpLiteralBytes(clean)?.let { return isNonPublicIpBytes(it) }
        return false
    }

    fun isNonPublicAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress ||
            address.isLoopbackAddress ||
            address.isLinkLocalAddress ||
            address.isSiteLocalAddress ||
            address.isMulticastAddress
        ) {
            return true
        }
        return isNonPublicIpBytes(address.address)
    }

    internal fun isNonPublicIpBytes(bytes: ByteArray): Boolean {
        return when (bytes.size) {
            4 -> isNonPublicIpv4Bytes(bytes, 0)
            16 -> isNonPublicIpv6Bytes(bytes)
            else -> true
        }
    }

    private fun isNonPublicIpv4Bytes(bytes: ByteArray, offset: Int): Boolean {
        val b0 = bytes[offset].toInt() and 0xFF
        val b1 = bytes[offset + 1].toInt() and 0xFF
        val b2 = bytes[offset + 2].toInt() and 0xFF
        return when {
            b0 == 0 -> true // 0.0.0.0/8 unspecified
            b0 == 10 -> true // 10.0.0.0/8 RFC1918
            b0 == 100 && (b1 and 0xC0) == 64 -> true // 100.64.0.0/10 CGNAT
            b0 == 127 -> true // 127.0.0.0/8 loopback
            b0 == 169 && b1 == 254 -> true // 169.254.0.0/16 link-local
            b0 == 172 && (b1 and 0xF0) == 16 -> true // 172.16.0.0/12 RFC1918
            b0 == 192 && b1 == 168 -> true // 192.168.0.0/16 RFC1918
            b0 == 192 && b1 == 0 && (b2 == 0 || b2 == 2) -> true // Special use and documentation
            b0 == 192 && b1 == 88 && b2 == 99 -> true // Deprecated transition relay
            b0 == 198 && (b1 == 18 || b1 == 19 || (b1 == 51 && b2 == 100)) -> true
            b0 == 203 && b1 == 0 && b2 == 113 -> true // TEST-NET-3
            b0 >= 224 -> true // 224.0.0.0/4 multicast and 240.0.0.0/4 reserved/broadcast
            else -> false
        }
    }

    private fun isNonPublicIpv6Bytes(bytes: ByteArray): Boolean {
        var allZero = true
        for (i in 0 until 16) {
            if (bytes[i].toInt() != 0) {
                allZero = false
                break
            }
        }
        if (allZero) return true // :: unspecified

        var first15Zero = true
        for (i in 0 until 15) {
            if (bytes[i].toInt() != 0) {
                first15Zero = false
                break
            }
        }
        if (first15Zero && (bytes[15].toInt() and 0xFF) == 1) return true // ::1 loopback

        var first10Zero = true
        for (i in 0 until 10) {
            if (bytes[i].toInt() != 0) {
                first10Zero = false
                break
            }
        }
        // ::ffff:0:0/96 IPv4-mapped IPv6
        if (first10Zero && (bytes[10].toInt() and 0xFF) == 0xFF && (bytes[11].toInt() and 0xFF) == 0xFF) {
            return isNonPublicIpv4Bytes(bytes, 12)
        }
        // ::/96 IPv4-compatible IPv6
        if (first10Zero && bytes[10].toInt() == 0 && bytes[11].toInt() == 0) {
            return isNonPublicIpv4Bytes(bytes, 12)
        }
        // 64:ff9b::/96 NAT64 well-known prefix
        if ((bytes[0].toInt() and 0xFF) == 0x00 &&
            (bytes[1].toInt() and 0xFF) == 0x64 &&
            (bytes[2].toInt() and 0xFF) == 0xFF &&
            (bytes[3].toInt() and 0xFF) == 0x9B &&
            (4 until 12).all { bytes[it].toInt() == 0 }
        ) {
            return isNonPublicIpv4Bytes(bytes, 12)
        }

        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        val b3 = bytes[3].toInt() and 0xFF
        return when {
            (b0 and 0xE0) != 0x20 -> true // Outside global unicast
            b0 == 0x20 && b1 == 0x02 -> true // Deprecated 6to4
            b0 == 0x20 && b1 == 0x01 && (b2 < 2 || (b2 == 0x0D && b3 == 0xB8)) -> true
            b0 == 0x3F && b1 == 0xFF && (b2 and 0xF0) == 0 -> true // Documentation
            else -> false
        }
    }

    private fun normalizeHost(host: String): String {
        var clean = host.trim().lowercase()
        if (clean.startsWith("[") && clean.endsWith("]") && clean.length >= 2) {
            clean = clean.substring(1, clean.length - 1)
        }
        clean = clean.substringBefore('%')
        return clean.trimEnd('.')
    }

    private fun parseIpLiteralBytes(host: String): ByteArray? {
        if (host.contains(':')) return parseIpv6Bytes(host)
        return parseIpv4Bytes(host)
    }

    private fun parseIpv4Bytes(host: String): ByteArray? {
        if (host.isEmpty()) return null
        val parts = host.split('.')
        if (parts.size !in 1..4) return null
        val values = LongArray(parts.size)
        for (i in parts.indices) {
            val part = parts[i]
            if (part.isEmpty()) return null
            val parsed = parseIpv4Part(part) ?: return null
            values[i] = parsed
        }
        val ipLong = when (parts.size) {
            1 -> {
                if (values[0] > 0xFFFFFFFFL) return null
                values[0]
            }
            2 -> {
                if (values[0] > 0xFFL || values[1] > 0xFFFFFFL) return null
                (values[0] shl 24) or values[1]
            }
            3 -> {
                if (values[0] > 0xFFL || values[1] > 0xFFL || values[2] > 0xFFFFL) return null
                (values[0] shl 24) or (values[1] shl 16) or values[2]
            }
            4 -> {
                if (values.any { it > 0xFFL }) return null
                (values[0] shl 24) or (values[1] shl 16) or (values[2] shl 8) or values[3]
            }
            else -> return null
        }
        return byteArrayOf(
            ((ipLong ushr 24) and 0xFFL).toByte(),
            ((ipLong ushr 16) and 0xFFL).toByte(),
            ((ipLong ushr 8) and 0xFFL).toByte(),
            (ipLong and 0xFFL).toByte(),
        )
    }

    private fun parseIpv4Part(part: String): Long? {
        return when {
            part.startsWith("0x") || part.startsWith("0X") -> {
                val hex = part.substring(2)
                if (hex.isEmpty() || hex.any { !it.isDigit() && it !in 'a'..'f' && it !in 'A'..'F' }) return null
                hex.toLongOrNull(16)
            }
            part.length > 1 && part.startsWith("0") -> {
                if (part.any { it !in '0'..'7' }) return null
                part.toLongOrNull(8)
            }
            else -> {
                if (part.any { !it.isDigit() }) return null
                part.toLongOrNull(10)
            }
        }
    }

    private fun parseIpv6Bytes(host: String): ByteArray? {
        if (host.isEmpty()) return null
        val doubleColonIdx = host.indexOf("::")
        if (doubleColonIdx != -1 && host.indexOf("::", doubleColonIdx + 2) != -1) return null

        val headGroups = mutableListOf<Int>()
        val tailGroups = mutableListOf<Int>()

        fun parseSide(side: String, target: MutableList<Int>): Boolean {
            if (side.isEmpty()) return true
            val parts = side.split(':')
            for (i in parts.indices) {
                val part = parts[i]
                if (part.isEmpty()) return false
                if (part.contains('.')) {
                    if (i != parts.lastIndex) return false
                    val ipv4 = parseIpv4Bytes(part) ?: return false
                    target.add(((ipv4[0].toInt() and 0xFF) shl 8) or (ipv4[1].toInt() and 0xFF))
                    target.add(((ipv4[2].toInt() and 0xFF) shl 8) or (ipv4[3].toInt() and 0xFF))
                } else {
                    if (part.length > 4 || part.any { !it.isDigit() && it !in 'a'..'f' && it !in 'A'..'F' }) return false
                    val value = part.toIntOrNull(16) ?: return false
                    target.add(value)
                }
            }
            return true
        }

        if (doubleColonIdx == -1) {
            if (!parseSide(host, headGroups)) return null
            if (headGroups.size != 8) return null
        } else {
            val headStr = host.substring(0, doubleColonIdx)
            val tailStr = host.substring(doubleColonIdx + 2)
            if (!parseSide(headStr, headGroups) || !parseSide(tailStr, tailGroups)) return null
            if (headGroups.size + tailGroups.size > 7) return null
        }

        val fullGroups = IntArray(8)
        for (i in headGroups.indices) {
            fullGroups[i] = headGroups[i]
        }
        val tailStart = 8 - tailGroups.size
        for (i in tailGroups.indices) {
            fullGroups[tailStart + i] = tailGroups[i]
        }
        val out = ByteArray(16)
        for (i in 0 until 8) {
            out[i * 2] = ((fullGroups[i] ushr 8) and 0xFF).toByte()
            out[i * 2 + 1] = (fullGroups[i] and 0xFF).toByte()
        }
        return out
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
        if (isNonPublicHost(host)) {
            return NON_PUBLIC_HOST_ERROR
        }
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

    private const val TB_SHORT_MAX_BODY_BYTES = 32_768L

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
                val body = HttpClients.readBoundedString(resp, TB_SHORT_MAX_BODY_BYTES)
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
