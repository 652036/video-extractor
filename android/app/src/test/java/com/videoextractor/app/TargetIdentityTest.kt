package com.videoextractor.app

import android.webkit.JavascriptInterface
import com.videoextractor.app.engine.DouyinExtractor
import com.videoextractor.app.engine.FacebookExtractor
import com.videoextractor.app.engine.ImageExtractor
import com.videoextractor.app.engine.InstagramExtractor
import com.videoextractor.app.engine.KuaishouExtractor
import com.videoextractor.app.engine.PageStatus
import com.videoextractor.app.engine.SniffHelper
import com.videoextractor.app.engine.TargetItemSelector
import com.videoextractor.app.engine.TikTokExtractor
import com.videoextractor.app.engine.WebViewSniffer
import com.videoextractor.app.engine.XTwitterExtractor
import com.videoextractor.app.engine.XWebCapture
import com.videoextractor.app.engine.XianyuExtractor
import com.videoextractor.app.engine.XiaohongshuExtractor
import com.videoextractor.app.model.ExtractResult
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TargetIdentityTest {
    private val requested = "7321000000000000001"
    private val other = "7321000000000000002"
    private val rightUrl = "https://cdn.example.com/requested.mp4"
    private val wrongUrl = "https://cdn.example.com/recommended.mp4"

    private fun direct(result: ExtractResult?): String = (result as ExtractResult.Success).video.directUrl

    @Test
    fun douyinSelectsTheRequestedItemInsteadOfTheFirstRecommendation() {
        val json = """{"items":[
            {"aweme_id":"$other","desc":"recommendation","video":{"play_addr":{"url_list":["$wrongUrl"]}}},
            {"aweme_id":"$requested","desc":"requested","video":{"play_addr":{"url_list":["$rightUrl"]}}}
        ]}"""
        val result = DouyinExtractor.parseRouterDataJson(json, "https://www.douyin.com/video/$requested")
        assertEquals(rightUrl, direct(result))
        assertEquals("requested", (result as ExtractResult.Success).video.title)
    }

    @Test
    fun douyinDoesNotAcceptAnUnrelatedItemOrPageWidePlayUrl() {
        val json = """{"item_list":[{"aweme_id":"$other","desc":"wrong","video":{"play_addr":{"url_list":["$wrongUrl"]}}}]}"""
        assertNull(DouyinExtractor.parseRouterDataJson(json, "https://www.douyin.com/video/$requested"))
        assertNull(DouyinExtractor.parseShareHtml(
            """<script>var ad="https://aweme.snssdk.com/aweme/v1/play/?video_id=unrelated"</script>""",
            "https://www.douyin.com/video/$requested",
        ))
    }

    @Test
    fun douyinTargetImagePostIsNotReplacedByRecommendedVideo() {
        val json = """{"items":[
            {"aweme_id":"$other","desc":"recommendation","video":{"play_addr":{"url_list":["$wrongUrl"]}}},
            {"aweme_id":"$requested","desc":"photos","images":[{"url_list":["https://img.example.com/a.jpg"]}]}
        ]}"""
        assertTrue(DouyinExtractor.parseRouterDataJson(json, "https://www.douyin.com/note/$requested") is ExtractResult.NoVideo)
    }

    @Test
    fun kuaishouKeepsTitleAndVideoWithinRequestedPhoto() {
        val html = """<script>window.INIT_STATE={"items":[
            {"id":"3xother123","caption":"recommendation","photoUrl":"$wrongUrl"},
            {"id":"3xrequest1","caption":"requested","photoUrl":"$rightUrl"}
        ]};</script>"""
        val result = KuaishouExtractor.parseShareHtml(html, "https://www.kuaishou.com/short-video/3xrequest1")
        assertEquals(rightUrl, direct(result))
        assertEquals("requested", (result as ExtractResult.Success).video.title)
    }

    @Test
    fun kuaishouRejectsLoginPageAdsAndConflictingDetailId() {
        assertNull(KuaishouExtractor.parseShareHtml(
            """<html><title>登录</title><script>var ad="$wrongUrl";</script></html>""",
            "https://www.kuaishou.com/short-video/3xrequest1",
        ))
        assertNull(KuaishouExtractor.parseShareHtml(
            """<script>window.INIT_STATE={"photo":{"id":"3xother123","caption":"wrong","photoUrl":"$wrongUrl"}};</script>""",
            "https://www.kuaishou.com/short-video/3xrequest1",
        ))
    }

    @Test
    fun tiktokSigiModuleUsesRequestedKeyAndRejectsConflictingItemId() {
        val html = """<script id="SIGI_STATE">{"ItemModule":{
            "$other":{"id":"$other","desc":"wrong","video":{"playAddr":"$wrongUrl"}},
            "$requested":{"id":"$requested","desc":"requested","video":{"playAddr":"$rightUrl"}}
        }}</script>"""
        assertEquals(rightUrl, direct(TikTokExtractor.parseHtml(html, "https://www.tiktok.com/embed/v2/$requested")))
        val conflict = """<script id="SIGI_STATE">{"ItemModule":{"$requested":{"id":"$other","video":{"playAddr":"$wrongUrl"}}}}</script>"""
        assertNull(TikTokExtractor.parseHtml(conflict, "https://www.tiktok.com/@user/video/$requested"))
    }

    @Test
    fun tiktokUniversalDetailDoesNotOverrideAnExplicitlyDifferentItemId() {
        val html = """<script id="__UNIVERSAL_DATA_FOR_REHYDRATION__">{"__DEFAULT_SCOPE__":{"webapp.video-detail":{"itemInfo":{"itemStruct":{
            "id":"$other","desc":"wrong","video":{"playAddr":"$wrongUrl"}
        }}}}}</script>"""
        assertNull(TikTokExtractor.parseHtml(html, "https://www.tiktok.com/@user/video/$requested"))
    }

    @Test
    fun xiaohongshuSelectsNoteDetailMapByRequestedNoteId() {
        val target = "66a1b2c3000000001e01abcd"
        val wrong = "66a1b2c3000000001e01abce"
        val html = """<script>window.__INITIAL_STATE__={"note":{"noteDetailMap":{
            "$wrong":{"note":{"noteId":"$wrong","title":"wrong","video":{"masterUrl":"$wrongUrl"}}},
            "$target":{"note":{"title":"requested","video":{"masterUrl":"$rightUrl"}}}
        }}};</script>"""
        val result = XiaohongshuExtractor.parseHtml(html, "https://www.xiaohongshu.com/explore/$target")
        assertEquals(rightUrl, direct(result))
        assertEquals("requested", (result as ExtractResult.Success).video.title)
    }

    @Test
    fun xiaohongshuImageNoteAndUnrelatedInlineVideoRemainDistinct() {
        val target = "66a1b2c3000000001e01abcd"
        val html = """<script>window.__INITIAL_STATE__={
            "recommendations":[{"noteId":"66a1b2c3000000001e01abce","video":{"masterUrl":"$wrongUrl"}}],
            "note":{"noteId":"$target","title":"photos","imageList":[{"urlDefault":"https://img.example.com/a.jpg"}]}
        };</script>"""
        assertTrue(XiaohongshuExtractor.parseHtml(html, "https://www.xiaohongshu.com/explore/$target") is ExtractResult.NoVideo)
        assertNull(XiaohongshuExtractor.parseHtml(
            """<script>{"advert":{"originVideoKey":"ads/unrelated.mp4"}}</script>""",
            "https://www.xiaohongshu.com/explore/$target",
        ))
    }

    @Test
    fun instagramMatchesShortcodeAndRejectsMismatchedPageMetadata() {
        val html = """<script>{"recommendations":[{"shortcode":"OtherCode123","video_url":"$wrongUrl"}],
            "graphql":{"shortcode_media":{"shortcode":"TargetCode123","video_url":"$rightUrl"}}}</script>"""
        assertEquals(rightUrl, direct(InstagramExtractor.parseHtml(html, "https://www.instagram.com/reel/TargetCode123/")))
        val mismatch = """<meta property="og:url" content="https://www.instagram.com/reel/OtherCode123/">$html"""
        assertNull(InstagramExtractor.parseHtml(mismatch, "https://www.instagram.com/reel/TargetCode123/"))
        assertNull(InstagramExtractor.parseHtml(html, "https://www.instagram.com/share/reel/UnknownToken"))
    }

    @Test
    fun facebookMatchesRequestedVideoInsteadOfFirstHydrationCandidate() {
        val html = """<script>{"videos":[
            {"id":"222222222","browser_native_hd_url":"$wrongUrl"},
            {"id":"111111111","browser_native_hd_url":"$rightUrl"}
        ]}</script>"""
        assertEquals(rightUrl, direct(FacebookExtractor.parseHtml(html, "https://www.facebook.com/video.php?v=111111111")))
        assertNull(FacebookExtractor.parseHtml(html, "https://www.facebook.com/share/v/UnknownToken/"))
    }

    @Test
    fun metaLoginPagesCannotReturnUnscopedAdvertisementUrlsAsVideos() {
        val fb = """<form id="login_form"></form><script>{"browser_native_hd_url":"$wrongUrl"}</script>"""
        assertTrue(FacebookExtractor.parseHtml(fb, "https://www.facebook.com/reel/111111111/") is ExtractResult.NeedsAuth)
        val ig = """<script>{"message":"login_required","video_url":"$wrongUrl"}</script>"""
        assertTrue(InstagramExtractor.parseHtml(ig, "https://www.instagram.com/reel/TargetCode123/") is ExtractResult.NeedsAuth)
        assertNull(InstagramExtractor.parseHtml("""<script>{"video_url":"$wrongUrl"}</script>""", "https://www.instagram.com/reel/TargetCode123/"))
        assertNull(FacebookExtractor.parseHtml("""<script>{"browser_native_hd_url":"$wrongUrl"}</script>""", "https://www.facebook.com/reel/111111111/"))
    }

    @Test
    fun explicitLegacyDetailNodesWithoutIdsRemainSupported() {
        val ig = """<script>{"graphql":{"shortcode_media":{"video_url":"$rightUrl"}}}</script>"""
        assertEquals(rightUrl, direct(InstagramExtractor.parseHtml(ig, "https://www.instagram.com/reel/TargetCode123/")))
        val fb = """<script>{"data":{"video":{"browser_native_hd_url":"$rightUrl"}}}</script>"""
        assertEquals(rightUrl, direct(FacebookExtractor.parseHtml(fb, "https://www.facebook.com/reel/111111111/")))
    }

    @Test
    fun targetParentCannotDonateItsIdentityToUnrelatedChildren() {
        val fb = """<script>{"id":"111111111","other_video":{"browser_native_hd_url":"$wrongUrl"}}</script>"""
        assertNull(FacebookExtractor.parseHtml(fb, "https://www.facebook.com/reel/111111111/"))
        val ig = """<script>{"shortcode":"TargetCode123","other_video":{"video_url":"$wrongUrl"}}</script>"""
        assertNull(InstagramExtractor.parseHtml(ig, "https://www.instagram.com/reel/TargetCode123/"))
    }

    @Test
    fun targetPlaybackStructuresRetainTheirMediaWithoutScanningOtherData() {
        val fb = """<script>{"id":"111111111","videoDeliveryLegacyFields":{"browser_native_hd_url":"$rightUrl"}}</script>"""
        assertEquals(rightUrl, direct(FacebookExtractor.parseHtml(fb, "https://www.facebook.com/reel/111111111/")))
        val ig = """<script>{"shortcode":"TargetCode123","video_versions":[{"url":"$rightUrl"}]}</script>"""
        assertEquals(rightUrl, direct(InstagramExtractor.parseHtml(ig, "https://www.instagram.com/reel/TargetCode123/")))
    }

    @Test
    fun loginAndSoft404PagesBlockEvenMatchingHydrationAndOpenGraph() {
        val fb = """<meta property="og:url" content="https://www.facebook.com/reel/111111111/">
            <meta property="og:video" content="$wrongUrl"><script>{"id":"111111111","browser_native_hd_url":"$wrongUrl"}</script>"""
        val ig = """<meta property="og:url" content="https://www.instagram.com/reel/TargetCode123/">
            <meta property="og:video" content="$wrongUrl"><script>{"shortcode":"TargetCode123","video_url":"$wrongUrl"}</script>"""
        assertNull(FacebookExtractor.parseHtml("<title>404 Not Found</title>$fb", "https://www.facebook.com/reel/111111111/"))
        assertNull(InstagramExtractor.parseHtml("<h2>Sorry, this page isn't available.</h2>$ig", "https://www.instagram.com/reel/TargetCode123/"))
        assertTrue(FacebookExtractor.parseHtml("""<form id="login_form"></form>$fb""", "https://www.facebook.com/reel/111111111/") is ExtractResult.NeedsAuth)
        assertTrue(InstagramExtractor.parseHtml("""<script>{"message":"login_required"}</script>$ig""", "https://www.instagram.com/reel/TargetCode123/") is ExtractResult.NeedsAuth)
    }

    @Test
    fun matchingOpenGraphCanWorkWithoutTreatingEveryLoginLinkAsAWall() {
        val fb = """<a href="/login/?next=example">Log in</a><meta property="og:url" content="https://www.facebook.com/reel/111111111/">
            <meta property="og:video" content="$rightUrl">"""
        val ig = """<a href="/accounts/login/">Log in</a><meta property="og:url" content="https://www.instagram.com/reel/TargetCode123/">
            <meta property="og:video" content="$rightUrl">"""
        assertEquals(rightUrl, direct(FacebookExtractor.parseHtml(fb, "https://www.facebook.com/reel/111111111/")))
        assertEquals(rightUrl, direct(InstagramExtractor.parseHtml(ig, "https://www.instagram.com/reel/TargetCode123/")))
    }

    private fun xPayload(): JSONObject = JSONObject("""{
        "id_str":"1850000000000000001","text":"Requested post","mediaDetails":[
            {"type":"photo","media_url_https":"https://img.example.com/photo.jpg"},
            {"type":"video","media_url_https":"https://img.example.com/second.jpg","video_info":{"variants":[
                {"content_type":"video/mp4","bitrate":100,"url":"https://video.twimg.com/second-sd.mp4"},
                {"content_type":"video/mp4","bitrate":200,"url":"https://video.twimg.com/second-hd.mp4"}
            ]}},
            {"type":"video","media_url_https":"https://img.example.com/third.jpg","video_info":{"variants":[
                {"content_type":"video/mp4","bitrate":999999,"url":"https://video.twimg.com/third.mp4"}
            ]}}
        ]
    }""")

    @Test
    fun xVideoIndexCountsPhotosAndRanksOnlyWithinSelectedVideo() {
        val result = XTwitterExtractor.parseSyndicationPayload(xPayload(), "https://x.com/user/status/1850000000000000001/video/2")
        assertEquals("https://video.twimg.com/second-hd.mp4", direct(result))
        assertEquals("https://img.example.com/second.jpg", (result as ExtractResult.Success).video.thumbnailUrl)
        assertEquals("https://video.twimg.com/second-hd.mp4", direct(XTwitterExtractor.parseSyndicationPayload(xPayload(), "https://x.com/user/status/1850000000000000001")))
    }

    @Test
    fun xRejectsPhotoOutOfRangeAndWrongTweetInsteadOfReturningAnotherVideo() {
        for (index in listOf(0, 1, 9)) {
            assertTrue(XTwitterExtractor.parseSyndicationPayload(xPayload(), "https://x.com/user/status/1850000000000000001/video/$index") is ExtractResult.NoVideo)
        }
        assertNull(XTwitterExtractor.parseSyndicationPayload(xPayload(), "https://x.com/user/status/1850000000000000002"))
    }

    @Test
    fun fxTwitterUsesAllMediaOrderAndRefusesAmbiguousMixedAttachments() {
        val payload = JSONObject("""{"tweet":{"id":"1850000000000000001","media":{
            "photos":[{"url":"https://img.example.com/a.jpg"}],
            "videos":[{"url":"$wrongUrl"},{"url":"$rightUrl"}],
            "all":[{"type":"photo","url":"https://img.example.com/a.jpg"},
                {"type":"video","url":"$wrongUrl"},{"type":"video","url":"$rightUrl"}]
        }}}""")
        val page = "https://x.com/user/status/1850000000000000001/video/3"
        assertEquals(rightUrl, direct(XTwitterExtractor.parseFxTwitterPayload(payload, page)))
        payload.getJSONObject("tweet").getJSONObject("media").remove("all")
        assertNull(XTwitterExtractor.parseFxTwitterPayload(payload, page))
    }

    @Test
    fun xianyuDetailRejectsMismatchedOrMissingItemIdAndAcceptsMatchingIdField() {
        val initialUrl = "https://h5.m.goofish.com/item?id=111111111"
        val mismatchedDetailJson = JSONObject(
            """{
              "data": { "itemDO": { "itemId": "999999999", "title": "Spoofed",
                "videoPlayInfo": { "playUrl": "https://cdn.example.invalid/spoof.mp4" } } }
            }"""
        )
        assertNull(XianyuExtractor.parseDetailPayload(mismatchedDetailJson, initialUrl).result)
        assertNull(SniffHelper.parseXianyuDetailForTarget(mismatchedDetailJson, initialUrl))

        val missingIdJson = JSONObject(
            """{
              "data": { "itemDO": { "itemId": null, "title": "No ID",
                "videoPlayInfo": { "playUrl": "https://cdn.example.invalid/noid.mp4" } } }
            }"""
        )
        assertNull(XianyuExtractor.parseDetailPayload(missingIdJson, initialUrl).result)
        assertNull(SniffHelper.parseXianyuDetailForTarget(missingIdJson, initialUrl))

        val matchingIdAliasJson = JSONObject(
            """{
              "data": { "itemDo": { "id": "111111111", "title": "Requested Listing",
                "videoPlayInfo": { "playUrl": "$rightUrl" } } }
            }"""
        )
        assertEquals(rightUrl, direct(XianyuExtractor.parseDetailPayload(matchingIdAliasJson, initialUrl).result))
        assertEquals(rightUrl, direct(SniffHelper.parseXianyuDetailForTarget(matchingIdAliasJson, initialUrl)))
        assertTrue(SniffHelper.requiresStructuredTarget(initialUrl))
    }

    @Test
    fun webViewBridgeIsScopedToMainFrameTrustedOriginsWithoutJavascriptInterface() {
        val bridgeClass = runCatching { Class.forName("com.videoextractor.app.engine.SnifferJsBridge") }.getOrNull()
        assertNull("SnifferJsBridge should not be present", bridgeClass)
        assertFalse(
            WebViewSniffer::class.java.declaredMethods.any {
                it.isAnnotationPresent(JavascriptInterface::class.java)
            }
        )

        assertTrue(SniffHelper.HOOK_JS.contains("if (window !== window.top) return;"))
        assertFalse(SniffHelper.HOOK_JS.contains("VEBridge"))
        assertTrue(SniffHelper.HOOK_JS.contains(SniffHelper.BRIDGE_CHANNEL_NAME))

        val xianyuUrl = "https://h5.m.goofish.com/item?id=111111111"
        val xianyuOrigins = SniffHelper.allowedBridgeOrigins(xianyuUrl)
        assertTrue(xianyuOrigins.isNotEmpty())
        assertFalse("*" in xianyuOrigins)
        assertTrue(SniffHelper.isTrustedBridgeOrigin(xianyuUrl, "https://h5.m.goofish.com"))
        assertTrue(SniffHelper.isTrustedBridgeOrigin(xianyuUrl, "https://www.goofish.com/item?id=111111111"))
        assertFalse(SniffHelper.isTrustedBridgeOrigin(xianyuUrl, "https://passport.goofish.com"))
        assertFalse(SniffHelper.isTrustedBridgeOrigin(xianyuUrl, "https://evil.example.com"))
        assertFalse(SniffHelper.isTrustedBridgeOrigin(xianyuUrl, "https://goofish.com.evil.example"))
        assertFalse(SniffHelper.isTrustedBridgeOrigin(xianyuUrl, "https://h5.m.goofish.com@evil.example"))
        assertFalse(SniffHelper.isTrustedBridgeOrigin(xianyuUrl, "http://h5.m.goofish.com"))
        assertFalse(SniffHelper.isTrustedBridgeOrigin(xianyuUrl, "https://h5.m.goofish.com:8443"))

        val genericUrl = "https://media.example.com/watch/1"
        assertEquals(setOf("https://media.example.com"), SniffHelper.allowedBridgeOrigins(genericUrl))
        assertTrue(SniffHelper.isTrustedBridgeOrigin(genericUrl, "https://media.example.com/watch/1"))
        assertFalse(SniffHelper.isTrustedBridgeOrigin(genericUrl, "https://other.example.com"))
        assertTrue(SniffHelper.allowedBridgeOrigins("http://media.example.com/watch/1").isEmpty())

        assertEquals(
            "mtop" to """{"ok":true}""",
            SniffHelper.parseBridgeMessage("""{"type":"mtop","value":"{\"ok\":true}"}"""),
        )
        assertNull(SniffHelper.parseBridgeMessage("""{"type":"unknown","value":"x"}"""))
        assertNull(SniffHelper.parseBridgeMessage("""{"type":"video","value":""}"""))

        val drained = SniffHelper.parseDrainedBridgeMessages(
            JSONObject.quote("""[{"type":"video","value":"$rightUrl"},{"type":"bad","value":"x"}]"""),
        )
        assertEquals(listOf("video" to rightUrl), drained)
    }

    @Test
    fun pageStatusPrefersLoginWallOverUnavailableAndMatchesLegacyHelpers() {
        val okHtml = "<html><title>Public Clip</title><body><h1>Hello</h1></body></html>"
        assertEquals(PageStatus.OK, TargetItemSelector.pageStatus(okHtml))
        assertFalse(TargetItemSelector.hasLoginWall(okHtml))
        assertFalse(TargetItemSelector.hasUnavailablePage(okHtml))

        val unavailableHtml = "<html><title>404 Not Found</title><body><h2>Sorry, this page isn't available.</h2></body></html>"
        assertEquals(PageStatus.UNAVAILABLE, TargetItemSelector.pageStatus(unavailableHtml))
        assertFalse(TargetItemSelector.hasLoginWall(unavailableHtml))
        assertTrue(TargetItemSelector.hasUnavailablePage(unavailableHtml))

        val bothHeadingAndJson = """
            <html><title>Log in | Example</title>
            <script>{"status_code":404,"error_type":"content_unavailable"}</script></html>
        """.trimIndent()
        assertEquals(PageStatus.LOGIN_WALL, TargetItemSelector.pageStatus(bothHeadingAndJson))
        assertTrue(TargetItemSelector.hasLoginWall(bothHeadingAndJson))
        assertTrue(TargetItemSelector.hasUnavailablePage(bothHeadingAndJson))

        val bothFormAnd404Heading = """
            <html><title>404 Not Found</title>
            <form action="/accounts/login/"></form>
            <meta property="og:image" content="https://cdn.example.com/cover.jpg"></html>
        """.trimIndent()
        assertEquals(PageStatus.LOGIN_WALL, TargetItemSelector.pageStatus(bothFormAnd404Heading))
        assertTrue(InstagramExtractor.parseHtml(bothFormAnd404Heading, "https://www.instagram.com/reel/TargetCode123/") is ExtractResult.NeedsAuth)
        assertTrue(FacebookExtractor.parseHtml(bothFormAnd404Heading, "https://www.facebook.com/reel/111111111/") is ExtractResult.NeedsAuth)
        assertTrue(ImageExtractor.candidates(bothFormAnd404Heading, "https://example.org/post/1".toHttpUrl()).isEmpty())
    }

    @Test
    fun scriptObjectsSequenceShortCircuitsBeforeParsingTrailingScripts() {
        val deepPoison = "{\"a\":".repeat(20_000) + "1" + "}".repeat(20_000)
        val html = """
            <script>window.__DATA__ = {"first":true};</script>
            <script>$deepPoison</script>
        """.trimIndent()

        val first = TargetItemSelector.scriptObjectsSequence(html).first()
        assertTrue(first.optBoolean("first"))

        val igHtml = """
            <script>{"shortcode":"TargetCode123","video_url":"$rightUrl"}</script>
            <script>$deepPoison</script>
        """.trimIndent()
        assertEquals(rightUrl, direct(InstagramExtractor.parseHtml(igHtml, "https://www.instagram.com/reel/TargetCode123/")))

        val fbHtml = """
            <script>{"id":"111111111","browser_native_hd_url":"$rightUrl"}</script>
            <script>$deepPoison</script>
        """.trimIndent()
        assertEquals(rightUrl, direct(FacebookExtractor.parseHtml(fbHtml, "https://www.facebook.com/reel/111111111/")))

        val tweetUrl = "https://x.com/example/status/$requested"
        val tweetJson = """{"data":{"threaded_conversation_with_injections_v2":{"instructions":[{"entries":[{"content":{"itemContent":{"tweet_results":{"result":{
            "__typename":"Tweet","rest_id":"$requested","legacy":{
                "id_str":"$requested","full_text":"lazy tweet","extended_entities":{"media":[{
                    "type":"video","video_info":{"variants":[{"content_type":"video/mp4","bitrate":200,"url":"https://video.twimg.com/ext_tw_video/100/pu/vid/a.mp4"}]}
                }]}
            }
        }}}}}]}]}}}"""
        val xHtml = """
            <script type="application/json">$tweetJson</script>
            <script>$deepPoison</script>
        """.trimIndent()
        assertEquals(
            "https://video.twimg.com/ext_tw_video/100/pu/vid/a.mp4",
            XWebCapture.parseHtml(xHtml, tweetUrl)?.video?.directUrl,
        )
    }

    @Test
    fun explicitFallbackRequiresSingleCandidateUnlessExactMatchExists() {
        val igPage = "https://www.instagram.com/reel/TargetCode123/"
        val fbPage = "https://www.facebook.com/reel/111111111/"

        // Single explicit candidate without ID succeeds.
        val igSingle = """<script>{"data":{"xdt_shortcode_media":{"video_url":"$rightUrl"}}}</script>"""
        assertEquals(rightUrl, direct(InstagramExtractor.parseHtml(igSingle, igPage)))
        val fbSingle = """<script>{"video":{"browser_native_hd_url":"$rightUrl"}}</script>"""
        assertEquals(rightUrl, direct(FacebookExtractor.parseHtml(fbSingle, fbPage)))

        // Two explicit candidates in the same script -> null (preserves singleOrNull).
        val igTwoSameScript = """
            <script>{"graphql":{"shortcode_media":{"video_url":"$wrongUrl"}},"data":{"xdt_shortcode_media":{"video_url":"$rightUrl"}}}</script>
        """.trimIndent()
        assertNull(InstagramExtractor.parseHtml(igTwoSameScript, igPage))

        val fbTwoSameScript = """
            <script>{"video":{"browser_native_hd_url":"$wrongUrl"},"data":{"video":{"browser_native_hd_url":"$rightUrl"}}}</script>
        """.trimIndent()
        assertNull(FacebookExtractor.parseHtml(fbTwoSameScript, fbPage))

        // Two explicit candidates across separate scripts -> null (preserves singleOrNull).
        val igTwoScripts = """
            <script>{"graphql":{"shortcode_media":{"video_url":"$wrongUrl"}}}</script>
            <script>{"data":{"xdt_shortcode_media":{"video_url":"$rightUrl"}}}</script>
        """.trimIndent()
        assertNull(InstagramExtractor.parseHtml(igTwoScripts, igPage))

        val fbTwoScripts = """
            <script>{"video":{"browser_native_hd_url":"$wrongUrl"}}</script>
            <script>{"data":{"video":{"browser_native_hd_url":"$rightUrl"}}}</script>
        """.trimIndent()
        assertNull(FacebookExtractor.parseHtml(fbTwoScripts, fbPage))

        // Exact matching object in a later script still wins even after multiple explicit candidates.
        val igExactLater = igTwoScripts + """<script>{"shortcode":"TargetCode123","video_url":"$rightUrl"}</script>"""
        assertEquals(rightUrl, direct(InstagramExtractor.parseHtml(igExactLater, igPage)))

        val fbExactLater = fbTwoScripts + """<script>{"id":"111111111","browser_native_hd_url":"$rightUrl"}</script>"""
        assertEquals(rightUrl, direct(FacebookExtractor.parseHtml(fbExactLater, fbPage)))
    }
}
