package com.videoextractor.app

import com.videoextractor.app.engine.ImageError
import com.videoextractor.app.engine.ImageExtractor
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ImageExtractorTest {
    private val page = "https://example.org/posts/1".toHttpUrl()
    private val png = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
    )

    private fun client(data: ByteArray, mime: String, status: Int = 200) =
        OkHttpClient.Builder().addInterceptor { chain ->
            assertNull(chain.request().header("Cookie"))
            assertNull(chain.request().header("Referer"))
            Response.Builder().code(status).request(chain.request()).protocol(Protocol.HTTP_1_1)
                .message("fixture").body(data.toResponseBody(mime.toMediaType())).build()
        }.build()

    @Test
    fun extractsSignedDirectUrlAndKeepsExactBytes() = runBlocking {
        val url = "https://example.org/no-extension?key=a%2Fb"
        val result = ImageExtractor.extract("分享 $url 。", client(png, "image/png"))
        assertEquals(listOf(url), result.urls)
        val file = requireNotNull(result.direct)
        assertEquals("png", file.extension)
        assertEquals(1, file.width)
        assertArrayEquals(png, file.bytes)
    }

    @Test
    fun keepsArticleOrderAndFiltersUnsafeReferencesBeforeLoading() = runBlocking {
        val html = """
            <meta property="og:image" content="/cover">
            <script>var x = '<article><img src="/wrong"></article>'</script>
            <article>
            <img data-original="first?x=1&amp;y=2" src="/placeholder">
            <img src="first?x=1&amp;y=2#crop">
            <img src="http://example.org/clear"><img src="//127.0.0.1/secret">
            <img src="https://user@example.org/not-public">
            <img src="https://www.netflix.com/block"><img src="data:image/png,x">
            <img data-src="//cdn.example.org/second" src="/placeholder">
            </article>
        """.trimIndent()
        val result = ImageExtractor.extract(page.toString(), client(html.toByteArray(), "text/html"))
        assertNull(result.direct)
        assertEquals(listOf("https://example.org/posts/first?x=1&y=2", "https://cdn.example.org/second"), result.urls)
        assertArrayEquals(png, ImageExtractor.load(result.urls[1], client(png, "image/png")).bytes)
    }

    @Test
    fun metaFallbackHonorsPriorityAndLimit() {
        val fallback = """<meta name="twitter:image" content="/twitter">"""
        val og = """<meta content="/og" property="og:image:url">"""
        assertEquals(listOf("https://example.org/og"), ImageExtractor.candidates(fallback + og, page))
        assertEquals(listOf("https://example.org/twitter"), ImageExtractor.candidates(fallback, page))
        val many = (1..45).joinToString("") { """<meta property="og:image" content="/$it">""" }
        assertEquals(30, ImageExtractor.candidates(many, page).size)
        assertTrue(ImageExtractor.candidates("<title>登录</title>$og", page).isEmpty())
    }

    @Test
    fun selectsOnlyTheRequestedPublicPost() {
        val note = "https://www.xiaohongshu.com/explore/abcdef0123456789abcdef01".toHttpUrl()
        val xhs = """
            <script>window.__INITIAL_STATE__ = {"notes":[
              {"noteId":"other","imageList":[{"url":"https://cdn.example.org/wrong"}]},
              {"noteId":"abcdef0123456789abcdef01","imageList":[
                {"urlDefault":"https://cdn.example.org/a","urlPre":"https://cdn.example.org/preview"},
                {"url":"//cdn.example.org/b"}]}]};</script>
        """.trimIndent()
        val expected = listOf("https://cdn.example.org/a", "https://cdn.example.org/b")
        assertEquals(expected, ImageExtractor.candidates(xhs, note))
        val douyin = "https://www.iesdouyin.com/share/slides/1234567890123456789/".toHttpUrl()
        val html = """
            <script>window._ROUTER_DATA={"item_list":[
              {"aweme_id":"1234567890123456789","images":[
                {"url_list":["https://localhost/no","https://cdn.example.org/a"]},
                {"url_list":["https://cdn.example.org/b","https://cdn.example.org/mirror"]}]}]}</script>
            <article><img src="/ad"></article><meta property="og:image" content="/cover">
        """.trimIndent()
        assertEquals(expected, ImageExtractor.candidates(html, douyin))
        assertTrue(ImageExtractor.candidates(html.replace("1234567890123456789", "other"), douyin).isEmpty())
    }

    @Test
    fun rejectsDisallowedUrlsAndMisleadingResponses() {
        listOf("http://example.org/", "https://127.0.0.1/", "https://user@example.org/").forEach { url ->
            assertThrows(ImageError::class.java) {
                runBlocking { ImageExtractor.extract(url, client(png, "image/png")) }
            }
        }
        listOf(
            client(png, "image/png", 206),
            client(png, "image/jpeg"),
            client(png.copyOf(png.size - 1), "image/png"),
            client("<html>login</html>".toByteArray(), "image/png"),
            client("<svg/>".toByteArray(), "image/svg+xml"),
        ).forEach {
            assertThrows(ImageError::class.java) {
                runBlocking { ImageExtractor.load(page.toString(), it) }
            }
        }
    }
}
