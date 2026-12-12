package com.videoextractor.app

import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.engine.FacebookExtractor
import com.videoextractor.app.engine.InstagramExtractor
import com.videoextractor.app.engine.TikTokExtractor
import com.videoextractor.app.engine.VimeoExtractor
import com.videoextractor.app.engine.XianyuExtractor
import com.videoextractor.app.engine.XiaohongshuExtractor
import com.videoextractor.app.model.ExtractResult
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class WebViewCookieScopingTest {
    private data class StoredCookie(
        val domain: String,
        val hostOnly: Boolean,
        val pair: String,
        val path: String = "/",
    )

    private class FakeCookieManager {
        private val cookies = mutableListOf<StoredCookie>()

        fun setHostOnlyCookie(host: String, pair: String, path: String = "/") {
            cookies.add(StoredCookie(domain = host.lowercase(), hostOnly = true, pair = pair, path = path))
        }

        fun setDomainCookie(domain: String, pair: String, path: String = "/") {
            cookies.add(StoredCookie(domain = domain.lowercase().trimStart('.'), hostOnly = false, pair = pair, path = path))
        }

        fun getCookie(url: String): String? {
            val parsed = url.toHttpUrlOrNull() ?: return null
            val host = parsed.host.lowercase()
            val reqPath = parsed.encodedPath.ifEmpty { "/" }
            val matched = cookies.filter { c ->
                val hostMatch = if (c.hostOnly) {
                    host == c.domain
                } else {
                    host == c.domain || host.endsWith(".${c.domain}")
                }
                val pathMatch = reqPath == c.path ||
                    (c.path.endsWith("/") && reqPath.startsWith(c.path)) ||
                    reqPath.startsWith("${c.path}/")
                hostMatch && pathMatch
            }.map { it.pair }
            return matched.joinToString("; ").ifBlank { null }
        }
    }

    private lateinit var cm: FakeCookieManager

    @Before
    fun setUp() {
        cm = FakeCookieManager()
        HttpClients.cookieProviderOverride = { url -> cm.getCookie(url) }
    }

    @After
    fun tearDown() {
        HttpClients.cookieProviderOverride = null
    }

    private fun capturingClient(
        captured: MutableList<Request>,
        responder: (Request) -> Response = { req ->
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(404)
                .message("Not Found")
                .body("".toResponseBody())
                .build()
        },
    ): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val req = chain.request()
            captured.add(req)
            responder(req)
        }
        .build()

    @Test
    fun playbackCookiesAreScopedToEachResourceOnTheInitialMediaOrigin() {
        val initial = "https://media.example/manifest.mpd"
        cm.setHostOnlyCookie("media.example", "media=allowed", "/segments")
        cm.setHostOnlyCookie("other.example", "other=private")
        val matching = Request.Builder()
            .url("https://media.example/segments/chunk.m4s")
            .header("Cookie", "old=stale")
            .build()
        val unrelated = matching.newBuilder()
            .url("https://other.example/chunk.m4s")
            .header("Authorization", "Bearer test")
            .header("Referer", "https://media.example/private")
            .build()
        assertEquals("media=allowed", HttpClients.scopedPlaybackRequest(matching, initial).header("Cookie"))
        val foreignRequest = HttpClients.scopedPlaybackRequest(unrelated, initial)
        assertNull(foreignRequest.header("Cookie"))
        assertNull(foreignRequest.header("Authorization"))
        assertNull(foreignRequest.header("Referer"))
    }

    @Test
    fun xianyuDoesNotLeakWwwOrH5HostOnlyCookiesToMtopEndpoint() {
        cm.setHostOnlyCookie("www.goofish.com", "HOST_ONLY_GOOFISH_WWW=marker_www")
        cm.setHostOnlyCookie("h5.m.goofish.com", "HOST_ONLY_GOOFISH_H5=marker_h5")
        cm.setHostOnlyCookie("h5api.m.goofish.com", "HOST_ONLY_GOOFISH_API=marker_api")
        cm.setDomainCookie(".goofish.com", "cookie2=domain_login_token")

        val captured = mutableListOf<Request>()
        val client = capturingClient(captured)
        XianyuExtractor.extract("https://h5.m.goofish.com/item?id=123456789", client)

        assertTrue("Expected outbound MTOP requests", captured.isNotEmpty())
        for (req in captured) {
            assertEquals("h5api.m.goofish.com", req.url.host)
            val cookie = req.header("Cookie").orEmpty()
            assertFalse("www.goofish.com host-only cookie leaked: $cookie", cookie.contains("marker_www"))
            assertFalse("h5.m.goofish.com host-only cookie leaked: $cookie", cookie.contains("marker_h5"))
            assertTrue("h5api.m.goofish.com host-only cookie missing: $cookie", cookie.contains("HOST_ONLY_GOOFISH_API=marker_api"))
            assertTrue("Domain-scoped .goofish.com login cookie missing: $cookie", cookie.contains("cookie2=domain_login_token"))
        }
        // Domain-scoped login cookie should still prioritize PC detail endpoint first.
        assertEquals(XianyuExtractor.MTOP_DETAIL_PC, captured.first().url.queryParameter("api"))
    }

    @Test
    fun tiktokScopesCookiesPerTargetAndDoesNotLeakWwwCookiesIntoResultHeaders() {
        val videoId = "7123456789012345678"
        cm.setHostOnlyCookie("www.tiktok.com", "HOST_ONLY_TIKTOK_WWW=marker_tiktok")
        cm.setHostOnlyCookie("m.tiktok.com", "HOST_ONLY_TIKTOK_M=marker_m")
        cm.setDomainCookie(".tiktok.com", "tt_domain=shared_ok")

        val html = """<script id="SIGI_STATE">{"ItemModule":{"$videoId":{"id":"$videoId","desc":"demo","video":{"playAddr":"https://cdn.example.com/v.mp4"}}}}</script>"""
        val captured = mutableListOf<Request>()
        val client = capturingClient(captured) { req ->
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Set-Cookie", "resp_cookie=from_m; Path=/")
                .body(html.toResponseBody())
                .build()
        }

        val result = TikTokExtractor.extract("https://m.tiktok.com/v/$videoId.html", client)
        assertTrue(result is ExtractResult.Success)
        assertEquals(1, captured.size)
        assertEquals("m.tiktok.com", captured.first().url.host)

        val outboundCookie = captured.first().header("Cookie").orEmpty()
        assertFalse("www.tiktok.com host-only cookie leaked to m.tiktok.com: $outboundCookie", outboundCookie.contains("marker_tiktok"))
        assertTrue("m.tiktok.com host-only cookie missing: $outboundCookie", outboundCookie.contains("HOST_ONLY_TIKTOK_M=marker_m"))
        assertTrue("Domain-scoped .tiktok.com cookie missing: $outboundCookie", outboundCookie.contains("tt_domain=shared_ok"))

        assertNull("Page and response cookies must not be attached to a different media URL",
            (result as ExtractResult.Success).video.headers["Cookie"])
    }

    @Test
    fun tiktokAttachesWwwCookiesOnlyOnCanonicalWwwFallbackTarget() {
        val videoId = "7123456789012345678"
        cm.setHostOnlyCookie("www.tiktok.com", "HOST_ONLY_TIKTOK_WWW=marker_tiktok")

        val captured = mutableListOf<Request>()
        val client = capturingClient(captured)
        TikTokExtractor.extract("https://m.tiktok.com/v/$videoId.html", client)

        assertEquals(2, captured.size)
        assertEquals("m.tiktok.com", captured[0].url.host)
        assertNull("m.tiktok.com request must not receive www.tiktok.com host-only cookie", captured[0].header("Cookie"))
        assertEquals("www.tiktok.com", captured[1].url.host)
        assertEquals("HOST_ONLY_TIKTOK_WWW=marker_tiktok", captured[1].header("Cookie"))
    }

    @Test
    fun facebookScopesCookiesToExactTargetHost() {
        cm.setHostOnlyCookie("www.facebook.com", "HOST_ONLY_FB_WWW=marker_fb")
        cm.setDomainCookie(".facebook.com", "c_user=domain_fb")

        val mobileCaptured = mutableListOf<Request>()
        FacebookExtractor.extract("https://m.facebook.com/watch/?v=111111111", capturingClient(mobileCaptured))
        assertEquals(1, mobileCaptured.size)
        val mobileCookie = mobileCaptured.first().header("Cookie").orEmpty()
        assertFalse("www.facebook.com host-only cookie leaked to m.facebook.com: $mobileCookie", mobileCookie.contains("marker_fb"))
        assertTrue("Domain-scoped .facebook.com cookie missing on m.facebook.com: $mobileCookie", mobileCookie.contains("c_user=domain_fb"))

        val shortCaptured = mutableListOf<Request>()
        FacebookExtractor.extract("https://fb.watch/ExampleToken/", capturingClient(shortCaptured))
        assertEquals(1, shortCaptured.size)
        assertNull("fb.watch short link must not receive facebook.com cookies", shortCaptured.first().header("Cookie"))
    }

    @Test
    fun instagramScopesCookiesPerTargetInLoop() {
        cm.setHostOnlyCookie("www.instagram.com", "HOST_ONLY_IG_WWW=marker_ig")
        cm.setHostOnlyCookie("instagr.am", "HOST_ONLY_IG_SHORT=marker_short")

        val captured = mutableListOf<Request>()
        InstagramExtractor.extract("https://instagr.am/p/TargetCode123/", capturingClient(captured))

        assertEquals(2, captured.size)
        assertEquals("www.instagram.com", captured[0].url.host)
        assertEquals("HOST_ONLY_IG_WWW=marker_ig", captured[0].header("Cookie"))
        assertEquals("instagr.am", captured[1].url.host)
        assertEquals("HOST_ONLY_IG_SHORT=marker_short", captured[1].header("Cookie"))
    }

    @Test
    fun vimeoDoesNotLeakApexVimeoCookiesToPlayerConfigHost() {
        cm.setHostOnlyCookie("vimeo.com", "HOST_ONLY_VIMEO_APEX=marker_vimeo")
        cm.setHostOnlyCookie("player.vimeo.com", "HOST_ONLY_VIMEO_PLAYER=marker_player")
        cm.setDomainCookie(".vimeo.com", "vuid=domain_vimeo")

        val captured = mutableListOf<Request>()
        VimeoExtractor.extract("https://vimeo.com/123456789", capturingClient(captured))

        assertEquals(1, captured.size)
        assertEquals("player.vimeo.com", captured.first().url.host)
        val cookie = captured.first().header("Cookie").orEmpty()
        assertFalse("vimeo.com host-only cookie leaked to player.vimeo.com: $cookie", cookie.contains("marker_vimeo"))
        assertTrue("player.vimeo.com host-only cookie missing: $cookie", cookie.contains("HOST_ONLY_VIMEO_PLAYER=marker_player"))
        assertTrue("Domain-scoped .vimeo.com cookie missing: $cookie", cookie.contains("vuid=domain_vimeo"))
    }

    @Test
    fun xiaohongshuDoesNotFallbackToWwwCookiesForShortLinksOrSubdomains() {
        cm.setHostOnlyCookie("www.xiaohongshu.com", "HOST_ONLY_XHS_WWW=marker_xhs")
        cm.setDomainCookie(".xiaohongshu.com", "web_session=domain_xhs")

        val shortCaptured = mutableListOf<Request>()
        XiaohongshuExtractor.extract("https://xhslink.com/a/Example", capturingClient(shortCaptured))
        assertEquals(1, shortCaptured.size)
        assertNull("xhslink.com must not receive www.xiaohongshu.com fallback cookies", shortCaptured.first().header("Cookie"))

        val mobileCaptured = mutableListOf<Request>()
        XiaohongshuExtractor.extract("https://m.xiaohongshu.com/explore/66a1b2c3000000001e01abcd", capturingClient(mobileCaptured))
        assertEquals(1, mobileCaptured.size)
        val mobileCookie = mobileCaptured.first().header("Cookie")
        assertNotNull(mobileCookie)
        assertFalse("www.xiaohongshu.com host-only cookie leaked to m.xiaohongshu.com: $mobileCookie", mobileCookie!!.contains("marker_xhs"))
        assertTrue("Domain-scoped .xiaohongshu.com cookie missing on m.xiaohongshu.com: $mobileCookie", mobileCookie.contains("web_session=domain_xhs"))
    }
}
