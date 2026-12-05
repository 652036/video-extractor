package com.videoextractor.app

import com.videoextractor.app.core.BlockedUrlException
import com.videoextractor.app.core.PolicyRedirectInterceptor
import com.videoextractor.app.core.UrlUtils
import com.videoextractor.app.engine.ExtractionUrlPolicy
import com.videoextractor.app.model.ExtractResult
import com.videoextractor.app.model.ExtractedVideo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response

class UrlUtilsTest {

    @Test
    fun extractUrlFromChineseShareSlogansAndPreserveSignedQuery() {
        val xianyu = "【闲鱼】https://m.tb.cn/h.jKTfz9p?tk=D3k36h8HJSG CZ057 「快来捡漏」点击链接直接打开"
        assertEquals("https://m.tb.cn/h.jKTfz9p?tk=D3k36h8HJSG", UrlUtils.extractUrl(xianyu))

        val signed = "看看这个 https://cdn.example.com/v/a%2Fb.mp4?sig=abc%2B123%3D&exp=999！"
        assertEquals("https://cdn.example.com/v/a%2Fb.mp4?sig=abc%2B123%3D&exp=999", UrlUtils.extractUrl(signed))
    }

    @Test
    fun strictHostBoundariesAndDnsRootDot() {
        assertTrue(UrlUtils.isDouyin("https://www.douyin.com./video/7321000000000000001"))
        assertFalse(UrlUtils.isDouyin("https://notdouyin.com/video/7321000000000000001"))

        assertTrue(UrlUtils.isXianyu("https://h5.m.goofish.com/item?id=1101224115545"))
        assertTrue(UrlUtils.isXianyu("https://www.goofish.com./item?id=1101224115545"))
        assertFalse(UrlUtils.isXianyu("https://fakegoofish.com/item?id=1101224115545"))
        assertEquals("1101224115545", UrlUtils.xianyuItemIdOf("https://www.goofish.com/item?id=1101224115545"))
    }

    @Test
    fun blocklistEnforcedWithRootDot() {
        assertNotNull(UrlUtils.checkBlocked("https://v.qq.com./x/cover/abc.html"))
        assertNotNull(UrlUtils.checkBlocked("https://www.iqiyi.com/v_123.html"))
        assertNotNull(UrlUtils.checkBlocked("https://channels.weixin.qq.com/web/pages/feed"))
        assertNotNull(UrlUtils.checkBlocked("https://weixin.qq.com/sph/video/123"))
        assertNotNull(UrlUtils.checkBlocked("https://www.amazon.com/gp/video/detail/123"))
        assertNull(UrlUtils.checkBlocked("https://www.bilibili.com/video/BV1xx411c7mD"))
    }

    @Test
    fun redirectPolicyRejectsBlockedTargetBeforeRequest() {
        val response = Response.Builder()
            .request(Request.Builder().url("https://example.com/redirect").build())
            .protocol(Protocol.HTTP_1_1)
            .code(302)
            .message("Found")
            .header("Location", "https://www.netflix.com/title/1")
            .build()

        assertThrows(BlockedUrlException::class.java) {
            PolicyRedirectInterceptor().redirectRequest(response)
        }
    }

    @Test
    fun redirectPolicyPreservesAllowedTargetWithoutCookies() {
        val response = Response.Builder()
            .request(
                Request.Builder()
                    .url("https://example.com/redirect")
                    .header("Cookie", "session=secret")
                    .build()
            )
            .protocol(Protocol.HTTP_1_1)
            .code(302)
            .message("Found")
            .header("Location", "https://cdn.example.net/video.mp4")
            .build()

        val redirected = PolicyRedirectInterceptor().redirectRequest(response)
        assertEquals("https://cdn.example.net/video.mp4", redirected?.url.toString())
        assertNull(redirected?.header("Cookie"))
    }

    @Test
    fun extractorResultsRejectBlockedDerivedUrls() {
        val result = ExtractionUrlPolicy.enforce(
            ExtractResult.Success(
                ExtractedVideo(
                    title = "video",
                    directUrl = "https://www.netflix.com/media/video.mp4",
                    pageUrl = "https://example.com/watch/1",
                    platform = "网页视频",
                    engine = "test",
                )
            )
        )
        assertTrue(result is ExtractResult.Blocked)
    }

    @Test
    fun extractorResultsPreserveAllowedMedia() {
        val original = ExtractResult.Success(
            ExtractedVideo(
                title = "video",
                directUrl = "https://cdn.example.com/media/video.mp4",
                pageUrl = "https://example.com/watch/1",
                platform = "网页视频",
                engine = "test",
            )
        )
        assertEquals(original, ExtractionUrlPolicy.enforce(original))
    }

    @Test
    fun extractTbJsRedirectParsesVarUrl() {
        val html = """<script>var url = 'https://www.goofish.com/item?id=1101224115545&ut_sk=1';</script>"""
        assertEquals(
            "https://www.goofish.com/item?id=1101224115545&ut_sk=1",
            UrlUtils.extractTbJsRedirect(html),
        )
        assertNull(UrlUtils.extractTbJsRedirect("""<script>var url = 'http://www.goofish.com/item?id=1';</script>"""))
        assertTrue(UrlUtils.isHttpsUrl("https://cdn.example.com/video.mp4"))
        assertFalse(UrlUtils.isHttpsUrl("http://cdn.example.com/video.mp4"))
    }

    @Test
    fun bilibiliAndXhsIdExtraction() {
        assertEquals("BV1xx411c7mD", UrlUtils.bilibiliBvidOf("https://www.bilibili.com/video/BV1xx411c7mD/?p=1"))
        assertEquals("66a1b2c3000000001e01abcd", UrlUtils.xhsNoteIdOf("https://www.xiaohongshu.com/explore/66a1b2c3000000001e01abcd"))
    }

    @Test
    fun overseasPlatformIdsAndBoundaries() {
        assertEquals("dQw4w9WgXcQ", UrlUtils.youtubeVideoIdOf("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=10s"))
        assertEquals("dQw4w9WgXcQ", UrlUtils.youtubeVideoIdOf("https://youtu.be/dQw4w9WgXcQ?si=abc"))
        assertEquals("dQw4w9WgXcQ", UrlUtils.youtubeVideoIdOf("https://youtube.com/shorts/dQw4w9WgXcQ"))
        assertFalse(UrlUtils.isYouTube("https://notyoutube.com/watch?v=dQw4w9WgXcQ"))

        assertEquals("1850000000000000001", UrlUtils.tweetIdOf("https://x.com/user/status/1850000000000000001?s=20"))
        assertEquals("C9AbCdEf123", UrlUtils.instagramShortcodeOf("https://www.instagram.com/reel/C9AbCdEf123/"))
        assertEquals("76979871", UrlUtils.vimeoIdOf("https://vimeo.com/76979871"))
        assertEquals("abcd1234ef", UrlUtils.vimeoHashOf("https://vimeo.com/76979871/abcd1234ef"))
        assertEquals("abcd1234ef", UrlUtils.vimeoHashOf("https://vimeo.com/76979871?h=abcd1234ef"))
        assertTrue(UrlUtils.isTikTok("https://www.tiktok.com/@test/video/7321000000000000001"))
        assertTrue(UrlUtils.isFacebook("https://fb.watch/abc123/"))
        assertTrue(UrlUtils.isReddit("https://www.reddit.com/r/videos/comments/abc123/demo/"))
    }

    @Test
    fun cjkAdjacentUrlAndSameSiteAndProfileIds() {
        assertEquals(
            "https://v.douyin.com/9BV6Ph2Xbgc/",
            UrlUtils.extractUrl("复制此链接https://v.douyin.com/9BV6Ph2Xbgc/直接打开"),
        )
        assertEquals(
            "7703101104885053669",
            UrlUtils.awemeIdOf("https://www.iesdouyin.com/share/slides/7703101104885053669/"),
        )
        assertEquals(
            "66a1b2c3000000001e01abcd",
            UrlUtils.xhsNoteIdOf("https://www.xiaohongshu.com/user/profile/5a1b2c3d/66a1b2c3000000001e01abcd?xsec_token=abc"),
        )
        assertTrue(UrlUtils.sameSite("https://www.douyin.com/video/1", "https://m.douyin.com/share/video/1"))
        assertFalse(UrlUtils.sameSite("https://www.douyin.com/video/1", "https://v5-dy.zjcdn.com/video.mp4"))
        assertTrue(UrlUtils.isXianyu("https://m.tb.cn/h.jKTfz9p?tk=D3k36h8HJSG"))
    }

    @Test
    fun sharePathsUseHostAndPathNotQueryText() {
        for (url in listOf(
            "https://www.facebook.com/share/v/1AQTkKfH1u/",
            "https://m.facebook.com/share/r/1DBzWMsx1W/",
            "https://www.instagram.com/share/reel/_69O6RoGd",
            "https://www.tiktok.com/t/ZExample/",
            "https://www.reddit.com/r/videos/s/Example",
            "https://t.co/OkSqT2fjWJ",
        )) assertTrue(url, UrlUtils.isShareLinkUrl(url))
        assertFalse(UrlUtils.isShareLinkUrl("https://notfacebook.com/share/v/Example"))
        assertFalse(UrlUtils.isShareLinkUrl("https://www.tiktok.com/@user/video/7321000000000000001?next=/t/Example"))
        assertNull(UrlUtils.instagramShortcodeOf("https://www.instagram.com/share/reel/_69O6RoGd"))
    }

    @Test
    fun additionalVideoFormatsPreserveTargetIds() {
        val id = "7321000000000000001"
        assertEquals(id, UrlUtils.awemeIdOf("https://www.douyin.com/?aweme_id=$id"))
        assertEquals("https://www.douyin.com/note/$id", UrlUtils.normalizeCanonicalUrl("https://www.iesdouyin.com/share/note/$id/"))
        assertEquals("3xabc123", UrlUtils.kuaishouIdOf("https://m.gifshow.com/fw/photo/3xabc123"))
        assertEquals("3xabc123", UrlUtils.kuaishouIdOf("https://www.kwai.com/photo/3xabc123"))
        assertEquals("3xabc123", UrlUtils.kuaishouIdOf("https://www.kuaishou.com/f/3xabc123"))
        assertEquals(id, UrlUtils.tiktokVideoIdOf("https://www.tiktok.com/embed/v2/$id"))
        assertEquals(id, UrlUtils.tiktokVideoIdOf("https://www.tiktok.com/player/v1/$id?music_info=1"))
        assertNull(UrlUtils.tiktokVideoIdOf("https://www.tiktok.com/t/Example/?next=/embed/v2/$id"))
        assertEquals("123456789", UrlUtils.facebookVideoIdOf("https://www.facebook.com/video.php?v=123456789"))
        assertEquals("123456789", UrlUtils.facebookVideoIdOf("https://www.facebook.com/user/videos/title/123456789/"))
        assertEquals("C9AbCdEf123", UrlUtils.instagramShortcodeOf("https://www.instagram.com/p/C9AbCdEf123/embed/captioned/"))
        assertEquals(2, UrlUtils.tweetMediaIndexOf("https://x.com/user/status/1850000000000000001/video/2?s=20"))
        assertEquals("dQw4w9WgXcQ", UrlUtils.youtubeVideoIdOf("https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ"))
        assertEquals("76979871", UrlUtils.vimeoIdOf("https://vimeo.com/showcase/123456/video/76979871"))
    }

    @Test
    fun shareTextPreservesBalancedQueryBracketsAndRejectsEmbeddedIds() {
        assertEquals("https://example.com/watch?ids=[1]", UrlUtils.extractUrl("看看 https://example.com/watch?ids=[1]"))
        assertEquals("https://example.com/watch?id=1", UrlUtils.extractUrl("(https://example.com/watch?id=1)"))
        assertNull(UrlUtils.awemeIdOf("https://www.douyin.com/?next=/video/7321000000000000001"))
        assertNull(UrlUtils.tweetIdOf("https://x.com/?next=/status/1850000000000000001"))
        assertNull(UrlUtils.awemeIdOf("https://www.douyin.com/video/7321000000000000001999999999"))
    }
}
