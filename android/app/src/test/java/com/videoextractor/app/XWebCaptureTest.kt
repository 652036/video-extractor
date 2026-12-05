package com.videoextractor.app

import com.videoextractor.app.engine.SniffHelper
import com.videoextractor.app.engine.XWebCapture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class XWebCaptureTest {
    private val id = "7321000000000000001"
    private val other = "7321000000000000002"
    private val page = "https://x.com/example/status/$id"
    private val a = "https://video.twimg.com/ext_tw_video/100/pu/vid/a.mp4"
    private val b = "https://video.twimg.com/ext_tw_video/101/pu/vid/b.mp4"
    private val c = "https://video.twimg.com/ext_tw_video/102/pu/vid/c.mp4"

    private fun video(url: String, high: String = url) = """{"type":"video","video_info":{"variants":[
        {"content_type":"video/mp4","bitrate":100,"url":"$url"},
        {"content_type":"video/mp4","bitrate":200,"url":"$high"}
    ]}}"""

    private fun tweet(rest: String, media: String, legacy: String = rest, sibling: String = "") =
        """{"__typename":"Tweet","rest_id":"$rest","legacy":{
          "id_str":"$legacy","full_text":"tweet $rest","extended_entities":{"media":[$media]}
        }$sibling}"""

    private fun response(vararg tweets: String) =
        """{"data":{"threaded_conversation_with_injections_v2":{"instructions":[{"entries":[
            ${tweets.joinToString(",") { """{"content":{"itemContent":{"tweet_results":{"result":$it}}}}""" }}
        ]}]}}}"""

    @Test
    fun requestedTweetWinsOverRecommendationsAndHighestMp4WinsWithinTheSelectedAttachment() {
        val json = response(tweet(other, video(c)), tweet(id, video(a, b)))
        val result = XWebCapture.parseResponse(json, page)?.video
        assertEquals(b, result?.directUrl)
        assertEquals("tweet $id", result?.title)
        assertEquals("webview-x", result?.engine)
        assertEquals(page, result?.pageUrl)
    }

    @Test
    fun explicitIndexCountsPhotosAndMustNotFallbackToAnotherVideo() {
        val json = response(tweet(id, """{"type":"photo"},${video(a)},${video(b)}"""))
        assertNull(XWebCapture.parseResponse(json, "$page/video/1"))
        assertEquals(a, XWebCapture.parseResponse(json, "$page/video/2")?.video?.directUrl)
        assertEquals(b, XWebCapture.parseResponse(json, "$page/video/3")?.video?.directUrl)
        assertNull(XWebCapture.parseResponse(json, "$page/video/4"))
        assertNull(XWebCapture.parseResponse(json, "$page/video/9999999999999999999999"))
    }

    @Test
    fun quotesAndConflictingIdentityCannotSupplyMediaForTheTarget() {
        val quote = ""","quoted_status_result":{"result":${tweet(other, video(b))}}"""
        assertNull(XWebCapture.parseResponse(response(tweet(id, """{"type":"photo"}""", sibling = quote)), page))
        assertNull(XWebCapture.parseResponse(response(tweet(id, video(b), legacy = other)), page))
        assertNull(XWebCapture.parseResponse(response(tweet(other, video(b))), page))
    }

    @Test
    fun htmlDispatcherUsesOnlyStructuredTweetDataAndStillRequiresIdentity() {
        val exact = response(tweet(id, video(b)))
        val result = SniffHelper.parseStructuredHtml("""<script type="application/json">$exact</script>""", page)
        assertEquals(b, (result as? com.videoextractor.app.model.ExtractResult.Success)?.video?.directUrl)
        assertNull(SniffHelper.parseStructuredHtml("""<video src="$b"></video>""", page))
        assertTrue(SniffHelper.requiresStructuredTarget(page))
    }

    @Test
    fun onlyOfficialMediaAndMatchingMainFrameAreAccepted() {
        assertNull(XWebCapture.parseResponse(response(tweet(id, video("https://video.twimg.com.other.example/a.mp4"))), page))
        assertNull(XWebCapture.parseResponse(response(tweet(id, video("https://video.twimg.com@other.example/a.mp4"))), page))
        assertTrue(XWebCapture.isTargetPage(page, "https://mobile.twitter.com/example/status/$id/video/2"))
        assertFalse(XWebCapture.isTargetPage(page, "https://x.com/example/status/$other"))
        assertFalse(XWebCapture.isTargetPage(page, "https://x.com.other.example/example/status/$id"))
        assertFalse(XWebCapture.isTargetPage(page, "https://x.com/i/flow/login"))
    }

    @Test
    fun oversizeAndNonTweetResponsesDoNotProduceResults() {
        assertNull(XWebCapture.parseResponse(" ".repeat(XWebCapture.MAX_RESPONSE + 1), page))
        assertNull(XWebCapture.parseResponse("""{"data":{"rest_id":"$id","variants":[{"url":"$a"}]}}""", page))
    }
}
