package com.videoextractor.app

import com.videoextractor.app.core.UrlUtils
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ShareLinkExpansionTest {
    @Test
    fun metaSharePathsFollowRealRedirectShapeAndPreserveQuery() {
        val cases = mapOf(
            "https://www.facebook.com/share/v/Example/" to "https://www.facebook.com/reel/123456789/?mibextid=abc",
            "https://www.facebook.com/share/r/Example/" to "https://www.facebook.com/watch/?v=123456789",
            "https://www.instagram.com/share/reel/Example" to "https://www.instagram.com/reel/C9AbCdEf123/?igsh=abc%2B123",
            "https://www.tiktok.com/t/Example/" to "https://www.tiktok.com/@user/video/7321000000000000001",
        )
        for ((input, target) in cases) {
            val requests = mutableListOf<String>()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                requests.add(chain.request().url.toString())
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(302).message("Found").header("Location", target).body("".toResponseBody()).build()
            }.build()
            assertEquals(target, UrlUtils.expandShareUrl(input, client))
            assertEquals(listOf(input), requests)
        }
    }

    @Test
    fun canonicalMetadataOnlyResolvesWithinTheOriginalPlatform() {
        val input = "https://www.instagram.com/share/reel/Example"
        val target = "https://www.instagram.com/reel/C9AbCdEf123/?igsh=a&foo=b"
        val html = """<meta content="https://www.instagram.com/reel/C9AbCdEf123/?igsh=a&amp;foo=b" property="og:url">"""
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(html.toResponseBody()).build()
        }.build()
        assertEquals(target, UrlUtils.expandShareUrl(input, client))
        assertNull(UrlUtils.sharePageCanonicalUrl("""<link rel="canonical" href="https://example.com/reel/C9AbCdEf123/">""", input))
        assertNull(UrlUtils.sharePageCanonicalUrl("""<link rel="canonical" href="http://www.instagram.com/reel/C9AbCdEf123/">""", input))
        assertNull(UrlUtils.sharePageCanonicalUrl("""<link rel="canonical" href="https://www.instagram.com/accounts/login/">""", input))
    }

    @Test
    fun shortLinkExpansionNeverRequestsBlockedOrDowngradedTargets() {
        val input = "https://v.douyin.com/Example/"
        for (target in listOf("https://www.netflix.com/title/1", "http://www.douyin.com/video/7321000000000000001")) {
            val requests = mutableListOf<String>()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                requests.add(chain.request().url.toString())
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(302).message("Found").header("Location", target).body("".toResponseBody()).build()
            }.build()
            val expanded = UrlUtils.expandShareUrl(input, client)
            if (target.startsWith("https:")) assertNotNull(UrlUtils.checkBlocked(expanded))
            else assertEquals(input, expanded)
            assertEquals(listOf(input), requests)
        }
    }

    @Test
    fun loginRedirectKeepsTheShareTokenInsteadOfLosingIt() {
        val input = "https://www.instagram.com/share/reel/Example"
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(302).message("Found").header("Location", "/accounts/login/?next=Example")
                .body("".toResponseBody()).build()
        }.build()
        assertEquals(input, UrlUtils.expandShareUrl(input, client))
    }
}
