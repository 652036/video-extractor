package com.videoextractor.app

import com.videoextractor.app.core.UrlUtils
import com.videoextractor.app.engine.BilibiliExtractor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.regex.Pattern

/**
 * Verifies compatibility across multiple real-world share link & URL formats per platform,
 * including Android ICU UNICODE_CASE safety (`s`/`k` truncation bug) and known-platform http:// upgrade.
 */
class PlatformUrlFormatsTest {

    @Test
    fun extractUrlHandlesLowercaseSAndKAndBarePlatformDomainsAndCjkPunctuation() {
        // Explicit regression check for Android ICU UNICODE_CASE folding U+017F (ſ)->s & U+212A (K)->k
        val icuPattern = Pattern.compile(
            """[hH][tT][tT][pP][sS]?://[^\s<>"'\u0080-\uFFFF]+""",
            Pattern.UNICODE_CASE,
        )
        for (url in listOf(
            "https://x.com/elonmusk/status/1585341984679469056",
            "https://www.kuaishou.com/short-video/3x43cyvcyph57i4",
            "https://www.tiktok.com/@cookierun_dev/video/7039716639834656002",
            "https://www.xiaohongshu.com/explore/66a1b2c3000000001e01abcd?xsec_token=abcSK123",
            "https://www.instagram.com/natgeo/reel/C9AbCdEf123/",
        )) {
            val m = icuPattern.matcher(url)
            assertTrue("ICU matcher failed for $url", m.find())
            assertEquals(url, m.group())
            assertEquals(url, UrlUtils.extractUrl("分享给你 $url、快来看！"))
        }

        // Bare platform domain without scheme
        assertEquals(
            "https://v.douyin.com/L4NpDJ6/",
            UrlUtils.extractUrl("复制打开抖音 v.douyin.com/L4NpDJ6/ 一起看"),
        )
        assertEquals(
            "https://b23.tv/BV1GJ411x7h7",
            UrlUtils.extractUrl("【视频】b23.tv/BV1GJ411x7h7，点击查看"),
        )
        assertEquals(
            "https://x.com/elonmusk/status/1585341984679469056",
            UrlUtils.extractUrl("x.com/elonmusk/status/1585341984679469056"),
        )
        assertNull(UrlUtils.extractUrl("普通中文文本没有任何链接"))
    }

    @Test
    fun upgradeKnownPlatformHttpUpgradesFirstPartyShareLinksOnly() {
        assertEquals(
            "https://xhslink.com/o/38TbUo3BXw0",
            UrlUtils.upgradeKnownPlatformHttp("http://xhslink.com/o/38TbUo3BXw0"),
        )
        assertEquals(
            "https://b23.tv/abc123",
            UrlUtils.upgradeKnownPlatformHttp("http://b23.tv/abc123"),
        )
        assertEquals(
            "https://v.douyin.com/L4NpDJ6/",
            UrlUtils.upgradeKnownPlatformHttp("http://v.douyin.com/L4NpDJ6/"),
        )
        assertEquals(
            "https://m.tb.cn/h.jOY8G3K",
            UrlUtils.upgradeKnownPlatformHttp("http://m.tb.cn/h.jOY8G3K"),
        )
        // Unknown third-party HTTP stays HTTP so VideoExtractorEngine rejects cleartext
        assertEquals(
            "http://example.com/video.mp4",
            UrlUtils.upgradeKnownPlatformHttp("http://example.com/video.mp4"),
        )
    }

    @Test
    fun douyinAllShareAndWebFormats() {
        val id = "7641177391708015907"
        for (url in listOf(
            "https://www.douyin.com/video/$id",
            "https://www.douyin.com/video/$id.html",
            "https://www.douyin.com/note/$id",
            "https://www.douyin.com/slides/$id",
            "https://www.iesdouyin.com/share/video/$id/?region=CN",
            "https://m.douyin.com/share/video/$id",
            "https://www.douyin.com/jingxuan?modal_id=$id",
            "https://www.douyin.com/discover?modal_id=$id",
            "https://www.douyin.com/user/MS4wLjABAAAA?modal_id=$id",
            "https://www.douyin.com/search/git?aid=1&modal_id=$id",
            "https://www.douyin.com/?aweme_id=$id",
            "https://www.douyin.com/?item_id=$id",
        )) {
            assertTrue(url, UrlUtils.isDouyin(url))
            assertEquals(url, id, UrlUtils.awemeIdOf(url))
        }
        assertTrue(UrlUtils.isShareLinkUrl("https://v.douyin.com/Uh08GJJzy1o/"))
        assertTrue(UrlUtils.isShareLinkUrl("https://z.douyin.com/abc123"))
    }

    @Test
    fun kuaishouAllShareAndWebFormats() {
        val id = "3xj9brg5m8d9q4g"
        for (url in listOf(
            "https://www.kuaishou.com/short-video/$id",
            "https://www.kuaishou.com/long-video/$id",
            "https://v.m.chenzhongtech.com/fw/photo/$id?cc=share_copylink",
            "https://v.m.chenzhongtech.com/fw/long-video/$id",
            "https://m.gifshow.com/fw/photo/$id",
            "https://www.kwai.com/photo/$id",
            "https://www.kuaishou.com/f/$id",
            "https://www.kuaishou.com/profile/3xsc7ik2tx5gfvs/$id",
            "https://live.kuaishou.com/u/3xsc7ik2tx5gfvs/$id",
            "https://www.kuaishou.com/brilliant?photoId=$id",
            "https://www.kuaishou.com/watch?photo_id=$id",
        )) {
            assertTrue(url, UrlUtils.isKuaishou(url))
            assertEquals(url, id, UrlUtils.kuaishouIdOf(url))
        }
        assertTrue(UrlUtils.isKuaishou("https://v.kuaishouapp.com/s/AbCdEfGh"))
        assertTrue(UrlUtils.isShareLinkUrl("https://v.kuaishou.com/K6J1eHbY"))
        assertTrue(UrlUtils.isShareLinkUrl("https://v.kuaishouapp.com/s/AbCdEfGh"))
        assertTrue(UrlUtils.isShareLinkUrl("https://www.kuaishou.com/s/AbCdEfGh"))
    }

    @Test
    fun xiaohongshuAllFormatsAndSecRedirectRecovery() {
        val id = "68453070000000000f03ac00"
        for (url in listOf(
            "https://www.xiaohongshu.com/explore/$id?xsec_token=abc",
            "https://www.xiaohongshu.com/discovery/item/$id?xsec_token=abc",
            "https://www.xiaohongshu.com/item/$id",
            "https://www.xiaohongshu.com/notes/$id",
            "https://www.xiaohongshu.com/user/profile/5a1b2c3d_1/$id?xsec_token=abc",
            "https://www.xiaohongshu.com/board/5a1b2c3d/$id",
        )) {
            assertTrue(url, UrlUtils.isXiaohongshu(url))
            assertEquals(url, id, UrlUtils.xhsNoteIdOf(url))
        }

        // Canonicalization preserves xsec_token when converting profile note URL
        assertEquals(
            "https://www.xiaohongshu.com/explore/$id?xsec_token=tok123",
            UrlUtils.normalizeCanonicalUrl("https://www.xiaohongshu.com/user/profile/5a1b2c3d/$id?xsec_token=tok123"),
        )

        // Sec redirect recovery preserves both noteId and xsec_token
        val secRedirect = "https://www.xiaohongshu.com/404/sec_abc?source=xhs_sec_server" +
            "&originalUrl=http%3A%2F%2Fwww.xiaohongshu.com%2Fdiscovery%2Fitem%2F$id%3Ftype%3Dvideo%26xsec_token%3DCBX123"
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(302).message("Found").header("Location", secRedirect).body("".toResponseBody()).build()
        }.build()
        val expanded = UrlUtils.expandShareUrl("https://xhslink.com/o/38TbUo3BXw0", client)
        assertEquals("https://www.xiaohongshu.com/discovery/item/$id?type=video&xsec_token=CBX123", expanded)
    }

    @Test
    fun xianyuAllShareAndWebFormats() {
        val id = "1101224115545"
        for (url in listOf(
            "https://www.goofish.com/item?id=$id",
            "https://h5.m.goofish.com/item?id=$id",
            "https://pages.goofish.com/wow/z/detail?itemId=$id",
            "https://pages.goofish.com/wow/z/detail?item_id=$id",
            "https://2.taobao.com/item.htm?id=$id",
            "https://www.idlefish.com/item/$id",
            "https://market.m.taobao.com/app/idleFish-F2e/widle-taobao-rax/page-detail?wh_weex=true&id=$id",
            "https://h5.m.taobao.com/xianyu/detail?share.detail.$id",
        )) {
            assertTrue(url, UrlUtils.isXianyu(url))
            assertEquals(url, id, UrlUtils.xianyuItemIdOf(url))
        }
    }

    @Test
    fun bilibiliAllShareWebEmbedAndListFormats() {
        val bvid = "BV1GJ411x7h7"
        for (url in listOf(
            "https://www.bilibili.com/video/$bvid/",
            "https://m.bilibili.com/video/$bvid?p=2",
            "https://www.bilibili.com/s/video/$bvid",
            "https://www.bilibili.com/festival/2026bnj?bvid=$bvid",
            "https://www.bilibili.com/list/watchlater?bvid=$bvid",
            "https://www.bilibili.com/list/ml123456?bvid=$bvid",
            "https://player.bilibili.com/player.html?bvid=$bvid&page=2",
            "https://b23.tv/$bvid",
            "https://acg.tv/$bvid",
            "https://www.bilibili.com/video/bv1GJ411x7h7",
        )) {
            assertTrue(url, UrlUtils.isBilibili(url))
            assertEquals(url, bvid, UrlUtils.bilibiliBvidOf(url))
        }
        assertEquals("170001", UrlUtils.bilibiliAidOf("https://player.bilibili.com/player.html?aid=170001&page=3"))
        assertEquals("170001", UrlUtils.bilibiliAidOf("https://acg.tv/av170001"))
        assertEquals("170001", UrlUtils.bilibiliAidOf("https://www.bilibili.com/video/av170001"))
        assertTrue(UrlUtils.isShareLinkUrl("https://b23.tv/abcXYZ"))
        assertTrue(UrlUtils.isShareLinkUrl("https://bili2233.cn/abcXYZ"))
        assertTrue(UrlUtils.isShareLinkUrl("https://acg.tv/av170001"))

        assertEquals(2, BilibiliExtractor.requestedPageIndex("https://player.bilibili.com/player.html?bvid=$bvid&page=2"))
        assertEquals(3, BilibiliExtractor.requestedPageIndex("https://www.bilibili.com/video/$bvid/?p=3&page=9"))
    }

    @Test
    fun internationalPlatformsAllFormats() {
        // YouTube
        val yt = "jNQXAC9IVRw"
        for (url in listOf(
            "https://www.youtube.com/watch?v=$yt",
            "https://m.youtube.com/watch?v=$yt&feature=share",
            "https://music.youtube.com/watch?v=$yt",
            "https://youtu.be/$yt?si=xyz",
            "https://youtu.be/shorts/$yt",
            "https://www.youtube.com/shorts/$yt",
            "https://www.youtube.com/live/$yt",
            "https://www.youtube.com/embed/$yt",
            "https://www.youtube.com/v/$yt",
            "https://www.youtube.com/e/$yt",
            "https://www.youtube.com/watch/$yt",
            "https://www.youtube-nocookie.com/embed/$yt",
            "https://www.youtube.com/attribution_link?a=abc&u=%2Fwatch%3Fv%3D$yt%26feature%3Dshare",
        )) {
            assertTrue(url, UrlUtils.isYouTube(url))
            assertEquals(url, yt, UrlUtils.youtubeVideoIdOf(url))
        }

        // TikTok
        val tt = "7039716639834656002"
        for (url in listOf(
            "https://www.tiktok.com/@cookierun_dev/video/$tt",
            "https://www.tiktok.com/@/video/$tt",
            "https://www.tiktok.com/@user/photo/$tt",
            "https://m.tiktok.com/v/$tt.html",
            "https://www.tiktok.com/v/$tt.html",
            "https://www.tiktok.com/share/video/$tt",
            "https://www.tiktok.com/i18n/share/video/$tt",
            "https://www.tiktokv.com/share/video/$tt",
            "https://www.tiktok.com/embed/$tt",
            "https://www.tiktok.com/embed/v2/$tt",
            "https://www.tiktok.com/embed/v3/$tt",
            "https://www.tiktok.com/player/v1/$tt",
        )) {
            assertTrue(url, UrlUtils.isTikTok(url))
            assertEquals(url, tt, UrlUtils.tiktokVideoIdOf(url))
        }

        // X (Twitter)
        val tw = "1585341984679469056"
        for (url in listOf(
            "https://x.com/elonmusk/status/$tw",
            "https://twitter.com/elonmusk/status/$tw",
            "https://mobile.twitter.com/elonmusk/statuses/$tw",
            "https://mobile.x.com/i/web/status/$tw",
            "https://x.com/i/status/$tw/video/1",
            "https://fxtwitter.com/elonmusk/status/$tw",
            "https://vxtwitter.com/elonmusk/status/$tw",
            "https://fixupx.com/elonmusk/status/$tw",
            "https://fixvx.com/elonmusk/status/$tw",
        )) {
            assertTrue(url, UrlUtils.isXTwitter(url))
            assertEquals(url, tw, UrlUtils.tweetIdOf(url))
        }

        // Instagram
        val ig = "C9AbCdEf123"
        for (url in listOf(
            "https://www.instagram.com/p/$ig/",
            "https://www.instagram.com/reel/$ig/",
            "https://www.instagram.com/reels/$ig/",
            "https://www.instagram.com/tv/$ig/",
            "https://www.instagram.com/natgeo/reel/$ig/",
            "https://www.instagram.com/natgeo/p/$ig/",
            "https://instagr.am/p/$ig/",
        )) {
            assertTrue(url, UrlUtils.isInstagram(url))
            assertEquals(url, ig, UrlUtils.instagramShortcodeOf(url))
        }
        assertTrue(UrlUtils.isShareLinkUrl("https://www.instagram.com/share/BAabcdef12"))
        assertTrue(UrlUtils.isShareLinkUrl("https://www.instagram.com/share/p/BAabcdef12"))
        assertTrue(UrlUtils.isShareLinkUrl("https://www.instagram.com/share/reel/BAabcdef12"))
        assertNull(UrlUtils.instagramShortcodeOf("https://www.instagram.com/share/reel/BAabcdef12"))

        // Facebook
        val fb = "123456789012"
        for (url in listOf(
            "https://www.facebook.com/watch/?v=$fb",
            "https://m.facebook.com/watch?v=$fb",
            "https://www.facebook.com/reel/$fb",
            "https://www.facebook.com/reels/$fb/",
            "https://fb.com/reel/$fb",
            "https://www.facebook.com/video.php?v=$fb",
            "https://www.facebook.com/user/videos/$fb/",
            "https://www.facebook.com/user/videos/my-title/$fb/",
            "https://www.facebook.com/plugins/video.php?href=https%3A%2F%2Fwww.facebook.com%2Freel%2F$fb%2F",
        )) {
            assertTrue(url, UrlUtils.isFacebook(url))
            assertEquals(url, fb, UrlUtils.facebookVideoIdOf(url))
        }
        assertTrue(UrlUtils.isShareLinkUrl("https://www.facebook.com/share/1AbCdEfG/"))
        assertTrue(UrlUtils.isShareLinkUrl("https://www.facebook.com/share/v/1AbCdEfG/"))
        assertTrue(UrlUtils.isShareLinkUrl("https://www.facebook.com/share/r/1AbCdEfG/"))
        assertTrue(UrlUtils.isShareLinkUrl("https://fb.com/share/r/1AbCdEfG/"))

        // Reddit
        assertTrue(UrlUtils.isShareLinkUrl("https://www.reddit.com/r/videos/s/abc123"))
        assertTrue(UrlUtils.isShareLinkUrl("https://www.reddit.com/u/demo/s/abc123"))
        assertTrue(UrlUtils.isShareLinkUrl("https://www.reddit.com/user/demo/s/abc123"))
        assertTrue(UrlUtils.isShareLinkUrl("https://redd.it/abc123"))
        assertTrue(UrlUtils.isShareLinkUrl("https://v.redd.it/abc123"))

        // Vimeo
        val vm = "76979871"
        for (url in listOf(
            "https://vimeo.com/$vm",
            "https://vimeo.com/$vm/abcd1234ef",
            "https://vimeo.com/video/$vm",
            "https://player.vimeo.com/video/$vm?h=abcd1234ef",
            "https://vimeo.com/channels/staffpicks/$vm",
            "https://vimeo.com/groups/shortfilms/videos/$vm",
            "https://vimeo.com/album/123456/video/$vm",
            "https://vimeo.com/showcase/123456/video/$vm",
            "https://vimeo.com/manage/videos/$vm",
            "https://vimeo.com/creator/review/$vm/abcd1234ef",
            "https://vimeo.com/ondemand/filmname/$vm",
        )) {
            assertTrue(url, UrlUtils.isVimeo(url))
            assertEquals(url, vm, UrlUtils.vimeoIdOf(url))
        }
        assertEquals("abcd1234ef", UrlUtils.vimeoHashOf("https://vimeo.com/creator/review/$vm/abcd1234ef"))
        assertEquals("abcd1234ef", UrlUtils.vimeoHashOf("https://vimeo.com/video/$vm/abcd1234ef"))
        assertFalse(UrlUtils.isHttpsUrl("http://example.com/a.mp4"))
    }
}
