package com.videoextractor.app

import com.videoextractor.app.engine.BilibiliExtractor
import com.videoextractor.app.model.ExtractResult
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BilibiliPartsTest {
    private val viewPayload = """
        {"code":0,"data":{"bvid":"BV1xx411c7mD","cid":11,"title":"Parts","pages":[
          {"page":2,"cid":22,"part":"Second"},{"page":1,"cid":11,"part":"First"}
        ]}}
    """.trimIndent()
    private val singleFilePayload = """
        {"code":0,"data":{"durl":[{"url":"https://media.example.invalid/full.mp4","size":1000}]}}
    """.trimIndent()

    private fun client(playPayload: String, requests: MutableList<Request>): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            val payload = if (request.url.encodedPath.endsWith("/view")) viewPayload else playPayload
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(payload.toResponseBody("application/json".toMediaType())).build()
        }.build()

    @Test
    fun selectedPartControlsCidPageUrlAndReferer() {
        val requests = mutableListOf<Request>()
        val result = BilibiliExtractor.extract(
            "https://www.bilibili.com/video/BV1xx411c7mD/?p=2&share_source=copy_web",
            client(singleFilePayload, requests),
        )
        assertTrue(result is ExtractResult.Success)
        val video = (result as ExtractResult.Success).video
        assertEquals("22", requests[1].url.queryParameter("cid"))
        assertEquals("https://www.bilibili.com/video/BV1xx411c7mD/?p=2", video.pageUrl)
        assertEquals(video.pageUrl, video.headers["Referer"])
        assertEquals(video.pageUrl, requests[1].header("Referer"))
        assertTrue(video.title.contains("P2 Second"))
    }

    @Test
    fun malformedOrAmbiguousPartIsRejectedBeforeNetworking() {
        for (query in listOf("p=0", "p=-1", "p=abc", "p=", "p", "p=999999999999999", "p=1&p=2")) {
            val requests = mutableListOf<Request>()
            val result = BilibiliExtractor.extract(
                "https://www.bilibili.com/video/BV1xx411c7mD/?$query", client(singleFilePayload, requests),
            )
            assertTrue("Expected failure for $query", result is ExtractResult.Failure)
            assertFalse((result as ExtractResult.Failure).allowBrowserFallback)
            assertTrue("Unexpected request for $query", requests.isEmpty())
        }
    }

    @Test
    fun outOfRangePartDoesNotReuseDefaultCidOrRequestPlayback() {
        val requests = mutableListOf<Request>()
        val result = BilibiliExtractor.extract(
            "https://www.bilibili.com/video/BV1xx411c7mD/?p=3", client(singleFilePayload, requests),
        )
        assertTrue(result is ExtractResult.Failure)
        assertFalse((result as ExtractResult.Failure).allowBrowserFallback)
        assertEquals(1, requests.size)
        assertNull(BilibiliExtractor.parseViewPayload(JSONObject(viewPayload), 0))
        assertNull(BilibiliExtractor.parseViewPayload(JSONObject(viewPayload), 3))
    }

    @Test
    fun consecutiveDurlSegmentsNeverBecomeAFirstSegmentSuccess() {
        val play = """{"code":0,"data":{"durl":[
          {"url":"https://media.example.invalid/part1.mp4","size":1000},
          {"url":"https://media.example.invalid/part2.mp4","size":2000}
        ]}}"""
        assertNull(BilibiliExtractor.parsePlayUrlPayload(JSONObject(play)))
        val result = BilibiliExtractor.extract(
            "https://www.bilibili.com/video/BV1xx411c7mD/?p=2", client(play, mutableListOf()),
        )
        assertTrue(result is ExtractResult.Failure)
        val failure = result as ExtractResult.Failure
        assertFalse(failure.allowBrowserFallback)
        assertTrue(failure.message.contains("2 个连续分段"))
        assertTrue(failure.pageUrl.orEmpty().endsWith("?p=2"))
    }

    @Test
    fun separatedDashTracksDoNotFallBackToAVideoOnlySave() {
        val result = BilibiliExtractor.extract(
            "https://www.bilibili.com/video/BV1xx411c7mD/",
            client("""{"code":0,"data":{"dash":{"video":[{}],"audio":[{}]}}}""", mutableListOf()),
        )
        assertTrue(result is ExtractResult.Failure)
        assertFalse((result as ExtractResult.Failure).allowBrowserFallback)
    }
}
