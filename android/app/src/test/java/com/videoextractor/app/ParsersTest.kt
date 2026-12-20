package com.videoextractor.app

import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.engine.BilibiliExtractor
import com.videoextractor.app.engine.DouyinExtractor
import com.videoextractor.app.engine.FacebookExtractor
import com.videoextractor.app.engine.GenericHtmlExtractor
import com.videoextractor.app.engine.InstagramExtractor
import com.videoextractor.app.engine.KuaishouExtractor
import com.videoextractor.app.engine.RedditExtractor
import com.videoextractor.app.engine.SniffHelper
import com.videoextractor.app.engine.TikTokExtractor
import com.videoextractor.app.engine.VimeoExtractor
import com.videoextractor.app.engine.XTwitterExtractor
import com.videoextractor.app.engine.XianyuExtractor
import com.videoextractor.app.engine.XiaohongshuExtractor
import com.videoextractor.app.engine.YouTubeExtractor
import com.videoextractor.app.model.ExtractResult
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.GzipSink
import okio.GzipSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class ParsersTest {

    @Test
    fun douyinShareHtmlParsesAndRemovesPlaywm() {
        val html = """
            <html><script>window._ROUTER_DATA = {
              "loaderData": {
                "video_(id)/page": {
                  "videoInfoRes": {
                    "item_list": [{
                      "aweme_id": "7321000000000000001",
                      "desc": "测试抖音标题",
                      "video": {
                        "play_addr": {"url_list": ["https://aweme.snssdk.com/aweme/v1/playwm/?video_id=v0200&ratio=720p"]},
                        "cover": {"url_list": ["https://p3.douyinpic.com/cover.jpeg"]}
                      }
                    }]
                  }
                }
              }
            }</script></html>
        """.trimIndent()
        val res = DouyinExtractor.parseShareHtml(html, "https://www.douyin.com/video/7321000000000000001")
        assertTrue(res is ExtractResult.Success)
        val vid = (res as ExtractResult.Success).video
        assertEquals("测试抖音标题", vid.title)
        assertEquals("https://aweme.snssdk.com/aweme/v1/play/?video_id=v0200&ratio=720p", vid.directUrl)
    }

    @Test
    fun kuaishouShareHtmlRanksCleanMp4First() {
        val html = """
            <script>window.INIT_STATE = {
              "photo": {
                "caption": "快手测试",
                "photoUrl": "https://txmov2.a.kwaicdn.com/upic/2026/video_clean.mp4",
                "previewUrl": "https://cdn.example.com/preview_video.mp4"
              }
            };</script>
        """.trimIndent()
        val res = KuaishouExtractor.parseShareHtml(html, "https://www.kuaishou.com/short-video/3xabc123")
        assertTrue(res is ExtractResult.Success)
        val vid = (res as ExtractResult.Success).video
        assertEquals("https://txmov2.a.kwaicdn.com/upic/2026/video_clean.mp4", vid.directUrl)
    }

    @Test
    fun kuaishouPrefersMuxedFieldsOverSplitAdaptationSets() {
        val pageUrl = "https://www.kuaishou.com/short-video/3xmuxed01"
        val withMainMvUrls = """
            <script>window.__APOLLO_STATE__ = {
              "defaultClient": {
                "VisionVideoDetailPhoto:3xmuxed01": {
                  "id": "3xmuxed01",
                  "caption": "优先主直链",
                  "mainMvUrls": [{"url": "https://cdn.example.com/muxed_main.mp4"}],
                  "photoUrl": "https://txmov2.a.kwaicdn.com/upic/2026/photo_fallback.mp4",
                  "manifest": {
                    "adaptationSet": [
                      {"contentType": "video", "representation": [{"url": "https://txmov2.a.kwaicdn.com/upic/2026/video_only.mp4", "maxBitrate": 5000000}]},
                      {"contentType": "audio", "representation": [{"url": "https://txmov2.a.kwaicdn.com/upic/2026/audio_only.mp4", "maxBitrate": 128000}]}
                    ]
                  }
                }
              }
            };</script>
        """.trimIndent()
        val resMain = KuaishouExtractor.parseShareHtml(withMainMvUrls, pageUrl)
        assertTrue(resMain is ExtractResult.Success)
        assertEquals("https://cdn.example.com/muxed_main.mp4", (resMain as ExtractResult.Success).video.directUrl)

        val withPhotoUrl = """
            <script>window.__APOLLO_STATE__ = {
              "defaultClient": {
                "VisionVideoDetailPhoto:3xmuxed01": {
                  "id": "3xmuxed01",
                  "photoUrl": "https://cdn.example.com/muxed_photo.mp4",
                  "manifest": {
                    "adaptationSet": [
                      {"contentType": "video", "representation": [{"url": "https://txmov2.a.kwaicdn.com/upic/2026/video_only.mp4", "maxBitrate": 5000000}]},
                      {"contentType": "audio", "representation": [{"url": "https://txmov2.a.kwaicdn.com/upic/2026/audio_only.mp4", "maxBitrate": 128000}]}
                    ]
                  }
                }
              }
            };</script>
        """.trimIndent()
        val resPhoto = KuaishouExtractor.parseShareHtml(withPhotoUrl, pageUrl)
        assertTrue(resPhoto is ExtractResult.Success)
        assertEquals("https://cdn.example.com/muxed_photo.mp4", (resPhoto as ExtractResult.Success).video.directUrl)
    }

    @Test
    fun kuaishouPrefersLaterMuxedStateEvenWhenFirstManifestHasMetadata() {
        val pageUrl = "https://www.kuaishou.com/short-video/3xmuxed01"
        val manifest = """
            <script>window.INIT_STATE = {"photo":{
                "photoId":"3xmuxed01", "caption":"首段标题", "coverUrl":"https://example.com/cover.jpg",
                "manifest":{"adaptationSet":[{"representation":[{"url":"https://v2.kwaicdn.com/video.mp4"}]}]}
            }};</script>
        """.trimIndent()
        val muxed = """
            <script>window.__INITIAL_STATE__ = {"photo":{
                "photoId":"3xmuxed01", "photoUrl":"https://v2.kwaicdn.com/muxed.mp4"
            }};</script>
        """.trimIndent()

        for (html in listOf(manifest + muxed, muxed + manifest)) {
            val video = (KuaishouExtractor.parseShareHtml(html, pageUrl) as ExtractResult.Success).video
            assertEquals("https://v2.kwaicdn.com/muxed.mp4", video.directUrl)
            assertEquals("首段标题", video.title)
            assertEquals("https://example.com/cover.jpg", video.thumbnailUrl)
        }
    }

    @Test
    fun kuaishouSingleAdaptationSetSelectsHighestBitrateAndNormalizesUrl() {
        val pageUrl = "https://www.kuaishou.com/short-video/3xsingle1"
        val html = """
            <script>window.__APOLLO_STATE__ = {
              "defaultClient": {
                "VisionVideoDetailPhoto:3xsingle1": {
                  "id": "3xsingle1",
                  "caption": "单轨选最高码率",
                  "manifest": {
                    "adaptationSet": [
                      {
                        "representation": [
                          {"url": "http:\/\/v2.kwaicdn.com\/upic\/low.mp4?a=1\u0026b=2", "avgBitrate": 800000},
                          {"url": "http:\/\/v2.kwaicdn.com\/upic\/high.mp4?a=1\u0026b=2", "maxBitrate": 2400000},
                          {"url": "https://v2.kwaicdn.com/upic/mid.mp4", "maxBitrate": 1200000}
                        ]
                      }
                    ]
                  }
                }
              }
            };</script>
        """.trimIndent()
        val res = KuaishouExtractor.parseShareHtml(html, pageUrl)
        assertTrue(res is ExtractResult.Success)
        val vid = (res as ExtractResult.Success).video
        assertEquals("https://v2.kwaicdn.com/upic/high.mp4?a=1&b=2", vid.directUrl)
    }

    @Test
    fun kuaishouRejectsSplitAdaptationSetsInBothOrdersAndVideoResource() {
        val pageUrl = "https://www.kuaishou.com/short-video/3xsplit01"

        val videoThenAudio = """
            <script>window.__APOLLO_STATE__ = {
              "defaultClient": {
                "VisionVideoDetailPhoto:3xsplit01": {
                  "id": "3xsplit01",
                  "manifest": {
                    "adaptationSet": [
                      {"contentType": "video", "representation": [{"url": "https://txmov2.a.kwaicdn.com/upic/video_only.mp4", "maxBitrate": 3000000}]},
                      {"contentType": "audio", "representation": [{"url": "https://txmov2.a.kwaicdn.com/upic/audio_only.mp4", "maxBitrate": 128000}]}
                    ]
                  }
                }
              }
            };</script>
        """.trimIndent()
        assertNull(KuaishouExtractor.parseShareHtml(videoThenAudio, pageUrl))

        val audioThenVideo = """
            <script>window.__APOLLO_STATE__ = {
              "defaultClient": {
                "VisionVideoDetailPhoto:3xsplit01": {
                  "id": "3xsplit01",
                  "manifest": {
                    "adaptationSet": [
                      {"mime_type": "audio/mp4", "representation": [{"url": "https://txmov2.a.kwaicdn.com/upic/audio_only.mp4", "maxBitrate": 128000}]},
                      {"mime_type": "video/mp4", "representation": [{"url": "https://txmov2.a.kwaicdn.com/upic/video_only.mp4", "maxBitrate": 3000000}]}
                    ]
                  }
                }
              }
            };</script>
        """.trimIndent()
        assertNull(KuaishouExtractor.parseShareHtml(audioThenVideo, pageUrl))

        val videoResourceSplit = """
            <script>window.__APOLLO_STATE__ = {
              "defaultClient": {
                "VisionVideoDetailPhoto:3xsplit01": {
                  "id": "3xsplit01",
                  "videoResource": {
                    "json": {
                      "h264": {
                        "adaptationSet": [
                          {"representation": [{"mimeType": "video/mp4", "url": "https://txmov2.a.kwaicdn.com/upic/h264_video.mp4", "maxBitrate": 2500000}]},
                          {"representation": [{"mimeType": "audio/mp4", "url": "https://txmov2.a.kwaicdn.com/upic/h264_audio.mp4", "maxBitrate": 96000}]}
                        ]
                      }
                    }
                  }
                }
              }
            };</script>
        """.trimIndent()
        assertNull(KuaishouExtractor.parseShareHtml(videoResourceSplit, pageUrl))

        // When short-video page only has split DASH, extract falls back to v.m.chenzhongtech.com/fw/photo/{id}
        val muxedShareHtml = """
            <script>window.INIT_STATE = {
              "photo": {
                "photoId": "3xsplit01",
                "caption": "分享页完整流",
                "mainMvUrls": [{"url": "https://txmov2.a.kwaicdn.com/upic/muxed_share.mp4"}]
              }
            };</script>
        """.trimIndent()
        val seenUrls = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val url = req.url.toString()
            seenUrls.add(url)
            val body = if (url.contains("v.m.chenzhongtech.com/fw/photo/3xsplit01")) muxedShareHtml else videoThenAudio
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val extracted = KuaishouExtractor.extract(pageUrl, client)
        assertTrue(extracted is ExtractResult.Success)
        assertEquals("https://txmov2.a.kwaicdn.com/upic/muxed_share.mp4", (extracted as ExtractResult.Success).video.directUrl)
        assertEquals(
            listOf(
                "https://www.kuaishou.com/short-video/3xsplit01",
                "https://v.m.chenzhongtech.com/fw/photo/3xsplit01",
            ),
            seenUrls,
        )
    }

    @Test
    fun xianyuParsesPcItemDoH5ItemDoImageOnlyAndRisk() {
        val pcJson = JSONObject(
            """
            {
              "ret": ["SUCCESS::调用成功"],
              "data": {
                "itemDO": {
                  "itemId": "1101224115545",
                  "title": "PC 测试商品",
                  "videoPlayInfo": {
                    "playUrl": "https://cloud.video.taobao.com/play/u/1/p/1/e/6/t/1/sd.mp4",
                    "mtsVid": "55667788"
                  }
                }
              }
            }
            """.trimIndent()
        )
        val pcParsed = XianyuExtractor.parseDetailPayload(pcJson, "https://h5.m.goofish.com/item?id=1101224115545")
        assertTrue(pcParsed.result is ExtractResult.Success)
        assertEquals("55667788", pcParsed.mtsVid)

        val h5Json = JSONObject(
            """
            {
              "ret": ["SUCCESS::调用成功"],
              "data": {
                "itemDo": {
                  "itemId": "1101224115545",
                  "desc": "H5 游客商品",
                  "videoPlayInfo": {
                    "sd480pUrl": "//cloud.video.taobao.com/play/h5_480p.mp4"
                  }
                }
              }
            }
            """.trimIndent()
        )
        val h5Parsed = XianyuExtractor.parseDetailPayload(h5Json, "https://h5.m.goofish.com/item?id=1101224115545")
        assertTrue(h5Parsed.result is ExtractResult.Success)
        assertEquals(
            "https://cloud.video.taobao.com/play/h5_480p.mp4",
            (h5Parsed.result as ExtractResult.Success).video.directUrl,
        )

        val vqJson = JSONObject(
            """{"data":{"cdnVideo":{"resources":[{"video_url":"https://cloud.video.taobao.com/play/ud_hd.mp4"}]}}}"""
        )
        assertEquals("https://cloud.video.taobao.com/play/ud_hd.mp4", XianyuExtractor.parseVideoQuery(vqJson))

        val imageOnly = JSONObject(
            """{"ret":["SUCCESS::调用成功"],"data":{"itemDO":{"itemId":"123","title":"仅图片","imageInfos":[{"url":"https://img.alicdn.com/a.jpg"}]}}}"""
        )
        assertTrue(XianyuExtractor.parseDetailPayload(imageOnly, "https://h5.m.goofish.com/item?id=123").result is ExtractResult.NoVideo)

        val risk = JSONObject(
            """{"ret":["RGV587_ERROR::SM::被挤爆啦"],"data":{"url":"https://passport.goofish.com/mini_login.htm"}}"""
        )
        assertTrue(XianyuExtractor.parseDetailPayload(risk, "https://h5.m.goofish.com/item?id=123").result is ExtractResult.NeedsAuth)
    }

    @Test
    fun xhsParsesInitialStateWithUndefinedAndOriginVideoKey() {
        val html = """
            <html><script>window.__INITIAL_STATE__ = {"note":{"title":"小红书测试","extra":undefined,"video":{"consumer":{"originVideoKey":"spectrum/abc123.mp4"}}}}</script></html>
        """.trimIndent()
        val res = XiaohongshuExtractor.parseHtml(html, "https://www.xiaohongshu.com/explore/66a1b2c3000000001e01abcd")
        assertTrue(res is ExtractResult.Success)
        val vid = (res as ExtractResult.Success).video
        assertEquals("https://sns-video-bd.xhscdn.com/spectrum/abc123.mp4", vid.directUrl)
    }

    @Test
    fun bilibiliParsesViewAndProgressivePlayUrl() {
        val view = JSONObject("""{"code":0,"data":{"bvid":"BV1xx411c7mD","cid":123456,"title":"B站测试","pic":"http://i0.hdslb.com/cover.jpg"}}""")
        val info = BilibiliExtractor.parseViewPayload(view)
        assertEquals("BV1xx411c7mD", info?.bvid)
        assertEquals(123456L, info?.cid)

        val play = JSONObject("""{"code":0,"data":{"durl":[{"url":"https://upos-sz-mirror.bilivideo.com/test.mp4","size":9876543}]}}""")
        val (url, size) = BilibiliExtractor.parsePlayUrlPayload(play)!!
        assertEquals("https://upos-sz-mirror.bilivideo.com/test.mp4", url)
        assertEquals(9876543L, size)
    }

    @Test
    fun genericHtmlAndSniffHelper() {
        val html = """<html><head><meta property="og:title" content="测试网页"/><meta property="og:video" content="https://cdn.example.com/demo.mp4"/></head></html>"""
        val res = GenericHtmlExtractor.parseHtml(html, "https://example.com/post/1")
        assertTrue(res is ExtractResult.Success)
        assertEquals("https://cdn.example.com/demo.mp4", (res as ExtractResult.Success).video.directUrl)

        assertTrue(SniffHelper.looksLikeMediaUrl("https://cloud.video.taobao.com/play/u/1/test.mp4"))
        assertTrue(SniffHelper.looksLikeMediaUrl("https://video.twimg.com/ext_tw_video/1/pu/vid/720x1280/a.mp4"))
        assertTrue(SniffHelper.looksLikeMediaUrl("https://v9-colds.douyinvod.com/abc/video/tos/cn/tos-cn-ve-15/xyz"))
        assertTrue(SniffHelper.looksLikeMediaUrl("https://v5-dy-ov-experiment.zjcdn.com/abc/video/tos/cn/xyz"))
        assertFalse(SniffHelper.looksLikeMediaUrl("https://bixi.alicdn.com/punish/captcha.mp4"))
        assertFalse(SniffHelper.looksLikeMediaUrl("https://cdn.example.com/static/app.js"))
    }

    @Test
    fun youtubeParsesProgressiveMp4AndLoginWall() {
        val okJson = JSONObject(
            """
            {
              "playabilityStatus": {"status": "OK"},
              "videoDetails": {"title": "Demo YT Video", "thumbnail": {"thumbnails": [{"url": "https://i.ytimg.com/vi/abc/hq.jpg"}]}},
              "streamingData": {
                "formats": [
                  {"mimeType": "video/mp4; codecs=\"avc1\"", "height": 360, "url": "https://rr1.googlevideo.com/videoplayback?itag=18"},
                  {"mimeType": "video/mp4; codecs=\"avc1\"", "height": 720, "contentLength": "12345678", "url": "https://rr1.googlevideo.com/videoplayback?itag=22"}
                ]
              }
            }
            """.trimIndent()
        )
        val okRes = YouTubeExtractor.parsePlayerResponse(okJson, "https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        assertTrue(okRes is ExtractResult.Success)
        val vid = (okRes as ExtractResult.Success).video
        assertEquals("https://rr1.googlevideo.com/videoplayback?itag=22", vid.directUrl)
        assertEquals(12345678L, vid.filesizeBytes)

        val loginJson = JSONObject("""{"playabilityStatus": {"status": "LOGIN_REQUIRED", "reason": "Sign in to confirm you're not a bot"}}""")
        assertTrue(YouTubeExtractor.parsePlayerResponse(loginJson, "https://www.youtube.com/watch?v=dQw4w9WgXcQ") is ExtractResult.NeedsAuth)
    }

    @Test
    fun tiktokParsesUniversalRehydrationData() {
        val html = """
            <html><script id="__UNIVERSAL_DATA_FOR_REHYDRATION__" type="application/json">
            {"__DEFAULT_SCOPE__":{"webapp.video-detail":{"itemInfo":{"itemStruct":{"desc":"TikTok Demo","video":{"playAddr":"https://v16.tiktokcdn.com/video/tos/clean.mp4","cover":"https://p16.tiktokcdn.com/cover.jpg"}}}}}}
            </script></html>
        """.trimIndent()
        val res = TikTokExtractor.parseHtml(html, "https://www.tiktok.com/@demo/video/7321000000000000001")
        assertTrue(res is ExtractResult.Success)
        assertEquals("https://v16.tiktokcdn.com/video/tos/clean.mp4", (res as ExtractResult.Success).video.directUrl)
    }

    @Test
    fun xTwitterSelectsHighestBitrateMp4() {
        val syn = JSONObject(
            """
            {
              "text": "Hello X video",
              "mediaDetails": [{
                "media_url_https": "https://pbs.twimg.com/thumb.jpg",
                "video_info": {
                  "variants": [
                    {"content_type": "application/x-mpegURL", "url": "https://video.twimg.com/a.m3u8"},
                    {"content_type": "video/mp4", "bitrate": 832000, "url": "https://video.twimg.com/sd.mp4"},
                    {"content_type": "video/mp4", "bitrate": 2176000, "url": "https://video.twimg.com/hd.mp4"}
                  ]
                }
              }]
            }
            """.trimIndent()
        )
        val res = XTwitterExtractor.parseSyndicationPayload(syn, "https://x.com/i/status/1850000000000000001")
        assertTrue(res is ExtractResult.Success)
        assertEquals("https://video.twimg.com/hd.mp4", (res as ExtractResult.Success).video.directUrl)
    }

    @Test
    fun instagramFacebookRedditAndVimeoParsers() {
        val igHtml = """<html><meta property="og:title" content="IG Reel"/><script>{"shortcode":"C9AbCdEf123","video_url":"https:\/\/scontent.cdninstagram.com\/v\/reel.mp4"}</script></html>"""
        val igRes = InstagramExtractor.parseHtml(igHtml, "https://www.instagram.com/reel/C9AbCdEf123/")
        assertTrue(igRes is ExtractResult.Success)
        assertEquals("https://scontent.cdninstagram.com/v/reel.mp4", (igRes as ExtractResult.Success).video.directUrl)

        val fbHtml = """<html><meta property="og:title" content="FB Clip"/><script>{"id":"123","browser_native_hd_url":"https:\/\/video.fbcdn.net\/hd.mp4","browser_native_sd_url":"https:\/\/video.fbcdn.net\/sd.mp4"}</script></html>"""
        val fbRes = FacebookExtractor.parseHtml(fbHtml, "https://www.facebook.com/watch/?v=123")
        assertTrue(fbRes is ExtractResult.Success)
        assertEquals("https://video.fbcdn.net/hd.mp4", (fbRes as ExtractResult.Success).video.directUrl)

        val redditJson = """[{"data":{"children":[{"data":{"title":"Reddit Clip","secure_media":{"reddit_video":{"fallback_url":"https://v.redd.it/abc/DASH_720.mp4"}}}}]}}]"""
        val redditRes = RedditExtractor.parseListingJson(redditJson, "https://www.reddit.com/r/videos/comments/abc/demo/")
        assertTrue(redditRes is ExtractResult.Success)
        assertEquals("https://v.redd.it/abc/DASH_720.mp4", (redditRes as ExtractResult.Success).video.directUrl)

        val vimeoCfg = JSONObject("""{"video":{"title":"Vimeo Film","thumbs":{"1280":"https://i.vimeocdn.com/t.jpg"}},"request":{"files":{"progressive":[{"height":360,"url":"https://vod.vimeocdn.com/360.mp4"},{"height":1080,"url":"https://vod.vimeocdn.com/1080.mp4"}]}}}""")
        val vimeoRes = VimeoExtractor.parsePlayerConfig(vimeoCfg, "https://vimeo.com/76979871")
        assertTrue(vimeoRes is ExtractResult.Success)
        assertEquals("https://vod.vimeocdn.com/1080.mp4", (vimeoRes as ExtractResult.Success).video.directUrl)
    }

    @Test
    fun downloaderRangeChunkingAndProbeParsing() {
        assertEquals(1, com.videoextractor.app.download.MediaDownloader.chooseThreadCount(300_000L))
        assertEquals(4, com.videoextractor.app.download.MediaDownloader.chooseThreadCount(1_000_000L))
        assertEquals(6, com.videoextractor.app.download.MediaDownloader.chooseThreadCount(6_000_000L))
        assertEquals(8, com.videoextractor.app.download.MediaDownloader.chooseThreadCount(20_000_000L))

        val total = 10L * 1024 * 1024
        val segments = com.videoextractor.app.download.MediaDownloader.computeSegments(total, 6)
        assertTrue(segments.size >= 6)
        assertEquals(0L, segments.first().first)
        assertEquals(total - 1, segments.last().last)
        for (i in 1 until segments.size) {
            assertEquals(segments[i - 1].last + 1, segments[i].first)
        }

        assertEquals(
            28083412L,
            com.videoextractor.app.download.MediaDownloader.parseTotalFromContentRange("bytes 0-1/28083412"),
        )

        val downloader = com.videoextractor.app.download.MediaDownloader
        val maxBytes = downloader.MAX_DOWNLOAD_BYTES
        assertEquals(Triple(0L, 1L, maxBytes), downloader.parseContentRange("bytes 0-1/$maxBytes"))
        assertNull(downloader.parseContentRange("bytes 0-1/${Long.MAX_VALUE}"))
        assertNull(downloader.parseContentRange("bytes 0-1/${100L * 1024L * 1024L * 1024L * 1024L}"))
        assertNull(downloader.parseContentRange("bytes 0-0/0"))
        assertNull(downloader.parseContentRange("bytes 0-1/1"))
        assertNull(downloader.parseContentRange("prefix bytes 0-1/28083412"))
        assertNull(downloader.parseContentRange(null))

        assertTrue(downloader.contentRangeMatches("bytes 524288-1048575/28083412", 524288L, 1048575L, 28083412L))
        assertFalse(downloader.contentRangeMatches("bytes 524288-1048574/28083412", 524288L, 1048575L, 28083412L))
        assertFalse(downloader.contentRangeMatches("bytes 524288-1048575/28083413", 524288L, 1048575L, 28083412L))
        assertFalse(downloader.contentRangeMatches(null, 524288L, 1048575L, 28083412L))

        assertThrows(IllegalArgumentException::class.java) {
            downloader.computeSegments(Long.MAX_VALUE, 8)
        }
        val reserveBytes = 20L * 1024L * 1024L
        assertTrue(downloader.hasStorageCapacity(maxBytes * 2L + reserveBytes, maxBytes, 2, reserveBytes))
        assertFalse(downloader.hasStorageCapacity(Long.MAX_VALUE, Long.MAX_VALUE, 2, reserveBytes))
    }

    @Test
    fun auditRegressionParsersAndSniffHelper() {
        // \u0026 and \u003D unescaping in Douyin normalizeUrl
        assertEquals(
            "https://v9.douyinvod.com/v?a=1&b=2",
            DouyinExtractor.normalizeUrl("""https:\/\/v9.douyinvod.com\/v?a\u003D1\u0026b\u003D2"""),
        )

        // Douyin image-only slides -> NoVideo
        val douyinImagesHtml = """
            <html><script>window._ROUTER_DATA = {
              "loaderData": {
                "note_(id)/page": {
                  "videoInfoRes": {
                    "item_list": [{
                      "aweme_id": "7321000000000000002",
                      "desc": "图文笔记",
                      "images": [{"url_list": ["https://p3.douyinpic.com/img1.jpeg"]}]
                    }]
                  }
                }
              }
            };</script></html>
        """.trimIndent()
        assertTrue(DouyinExtractor.parseShareHtml(douyinImagesHtml, "https://www.douyin.com/note/7321000000000000002") is ExtractResult.NoVideo)

        // Xiaohongshu image-only -> NoVideo & string containing "undefined" preserved
        val xhsImgHtml = """
            <html><script>window.__INITIAL_STATE__ = {"note":{"title":"undefined不是错误","type":"normal","extra":undefined,"imageList":[{"urlDefault":"https://ci.xiaohongshu.com/a.jpg"}]}};</script></html>
        """.trimIndent()
        assertTrue(XiaohongshuExtractor.parseHtml(xhsImgHtml, "https://www.xiaohongshu.com/explore/66a1b2c3000000001e01abcd") is ExtractResult.NoVideo)

        // Bilibili multi-part ?p=2 selects page 2 cid
        val biliView = JSONObject(
            """{"code":0,"data":{"bvid":"BV1xx411c7mD","cid":111,"title":"合集","pages":[{"page":1,"cid":111,"part":"P1"},{"page":2,"cid":222,"part":"第二集"}]}}"""
        )
        val biliP2 = BilibiliExtractor.parseViewPayload(biliView, pageIndex = 2)
        assertEquals(222L, biliP2?.cid)
        assertTrue(biliP2?.title?.contains("第二集") == true)

        // SniffHelper accepts download_video.mp4 (not false-rejected by "ad_"), rejects DASH segments & audio-only
        assertTrue(SniffHelper.looksLikeMediaUrl("https://cdn.example.com/download_video.mp4"))
        assertFalse(SniffHelper.looksLikeMediaUrl("http://cdn.example.com/download_video.mp4"))
        assertFalse(SniffHelper.looksLikeMediaUrl("https://cdn.example.com/seg_01.m4s"))
        assertFalse(SniffHelper.looksLikeMediaUrl("https://rr1.googlevideo.com/videoplayback?mime=audio/mp4&itag=140"))
        assertFalse(SniffHelper.looksLikeMediaUrl("https://cdn.example.com/chunk.mp4?bytestart=0&byteend=999"))
        assertTrue(SniffHelper.looksLikeMediaUrl("https://rr1.googlevideo.com/videoplayback?itag=22&mime=video/mp4"))
    }

    @Test
    fun douyinExtractBootstrapsGuestTtwidAndFallsBackToShareSetCookie() {
        val awemeId = "7715717300212616458"
        val stubHtml = """<html><script>window._ROUTER_DATA = {"loaderData":{"video_(id)/page":{"itemId":"$awemeId","serverToken":""}}};</script></html>"""
        val fullHtml = """
            <html><script>window._ROUTER_DATA = {"loaderData":{"video_(id)/page":{"videoInfoRes":{"item_list":[{
              "aweme_id":"$awemeId",
              "desc":"谁杀了人？",
              "video":{"play_addr":{"uri":"v0d00fg10000dc9rnl7og65r5abav8tg","url_list":["https://aweme.snssdk.com/aweme/v1/playwm/?video_id=v0d00fg10000dc9rnl7og65r5abav8tg&ratio=720p&line=0"]}}
            }]}}}};console.log("ok");</script></html>
        """.trimIndent()

        // Case A: guest ttwid registered via ttwid.bytedance.com succeeds on first share request.
        val seenA = mutableListOf<Pair<String, String?>>()
        val clientA = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val url = req.url.toString()
            val cookie = req.header("Cookie")
            seenA.add(url to cookie)
            when (url) {
                DouyinExtractor.TTWID_REGISTER_URL -> {
                    assertNull(cookie)
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .header("Set-Cookie", "ttwid=guest-token-1; Path=/; Secure; HttpOnly")
                        .body("""{"status_code":0}""".toResponseBody()).build()
                }
                "https://www.iesdouyin.com/share/video/$awemeId/" -> {
                    val body = if (cookie == "ttwid=guest-token-1") fullHtml else stubHtml
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(body.toResponseBody()).build()
                }
                else -> error("Unexpected request: $url")
            }
        }.build()

        val resA = DouyinExtractor.extract("https://www.douyin.com/video/$awemeId", clientA)
        assertTrue(resA is ExtractResult.Success)
        val vidA = (resA as ExtractResult.Success).video
        assertEquals("谁杀了人？", vidA.title)
        assertEquals(
            "https://aweme.snssdk.com/aweme/v1/play/?video_id=v0d00fg10000dc9rnl7og65r5abav8tg&ratio=720p&line=0",
            vidA.directUrl,
        )
        assertEquals(
            listOf(
                DouyinExtractor.TTWID_REGISTER_URL to null,
                "https://www.iesdouyin.com/share/video/$awemeId/" to "ttwid=guest-token-1",
            ),
            seenA,
        )

        // Case B: if ttwid register fails, Set-Cookie: ttwid from first share response triggers immediate retry.
        val shareCookiesB = mutableListOf<String?>()
        val clientB = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val url = req.url.toString()
            when (url) {
                DouyinExtractor.TTWID_REGISTER_URL -> {
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(503).message("Unavailable")
                        .body("".toResponseBody()).build()
                }
                "https://www.iesdouyin.com/share/video/$awemeId/" -> {
                    val cookie = req.header("Cookie")
                    shareCookiesB.add(cookie)
                    if (cookie == "ttwid=share-token-2") {
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .body(fullHtml.toResponseBody()).build()
                    } else {
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .header("Set-Cookie", "ttwid=share-token-2; Domain=.iesdouyin.com; Path=/")
                            .body(stubHtml.toResponseBody()).build()
                    }
                }
                else -> error("Unexpected request: $url")
            }
        }.build()

        val resB = DouyinExtractor.extract("https://www.douyin.com/video/$awemeId", clientB)
        assertTrue(resB is ExtractResult.Success)
        assertEquals(listOf(null, "ttwid=share-token-2"), shareCookiesB)
    }

    @Test
    fun douyinDewatermarkRewritesMDouyinHostAndFallsBackToPlayAddrUri() {
        assertEquals(
            "https://aweme.snssdk.com/aweme/v1/play/?video_id=v0d00&ratio=720p&line=0",
            DouyinExtractor.dewatermark("https://m.douyin.com/aweme/v1/playwm/?video_id=v0d00&ratio=720p&line=0"),
        )
        assertEquals(
            "https://aweme.snssdk.com/aweme/v1/play/?video_id=v0d00&ratio=720p&line=0",
            DouyinExtractor.dewatermark("https://aweme.snssdk.com/aweme/v1/play_wm/?video_id=v0d00&ratio=720p&line=0"),
        )
        val uriOnlyJson = """{
            "loaderData": {"video_(id)/page": {"videoInfoRes": {"item_list": [{
                "aweme_id": "7715717300212616458",
                "desc": "仅 URI 回退",
                "video": {"play_addr": {"uri": "v0d00fg10000dc9rnl7og65r5abav8tg", "url_list": []}}
            }]}}}
        }"""
        val res = DouyinExtractor.parseRouterDataJson(uriOnlyJson, "https://www.douyin.com/video/7715717300212616458")
        assertTrue(res is ExtractResult.Success)
        assertEquals(
            "https://aweme.snssdk.com/aweme/v1/play/?video_id=v0d00fg10000dc9rnl7og65r5abav8tg&ratio=1080p&line=0",
            (res as ExtractResult.Success).video.directUrl,
        )
    }

    @Test
    fun genericHtmlExtractorBoundsOversizedResponseStream() {
        val totalBytes = 2L * 1024L * 1024L
        val prefix = (
            """<html><head><meta property="og:title" content="Bounded Video"/>""" +
                """<meta property="og:video" content="https://cdn.example.com/bounded.mp4"/></head><body>"""
            ).toByteArray(Charsets.UTF_8)
        val bytesRead = AtomicLong(0L)

        val countingSource = object : Source {
            private var emitted = 0L
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (emitted >= totalBytes) return -1L
                val toEmit = minOf(byteCount, totalBytes - emitted).toInt()
                val chunk = ByteArray(toEmit) { idx ->
                    val pos = emitted + idx
                    if (pos < prefix.size) prefix[pos.toInt()] else 'a'.code.toByte()
                }
                sink.write(chunk)
                emitted += toEmit
                bytesRead.addAndGet(toEmit.toLong())
                return toEmit.toLong()
            }

            override fun timeout(): Timeout = Timeout.NONE
            override fun close() = Unit
        }

        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Type", "text/html; charset=utf-8")
                .body(countingSource.buffer().asResponseBody("text/html; charset=utf-8".toMediaType(), totalBytes))
                .build()
        }.build()

        val res = GenericHtmlExtractor.extract("https://example.com/oversized.html", client)
        assertTrue(res is ExtractResult.Success)
        val video = (res as ExtractResult.Success).video
        assertEquals("https://cdn.example.com/bounded.mp4", video.directUrl)
        assertEquals("Bounded Video", video.title)
        assertTrue(
            "Expected bounded read <= ${256_000L + 65_536L}, got ${bytesRead.get()}",
            bytesRead.get() in 256_000L..(256_000L + 65_536L),
        )
    }

    @Test
    fun readBoundedStringHonorsCharsetAndBomWithinByteLimit() {
        fun decode(bytes: ByteArray, limit: Long): String = Response.Builder()
            .request(Request.Builder().url("https://example.com/charset").build())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(bytes.toResponseBody("text/html; charset=iso-8859-1".toMediaType()))
            .build().use { HttpClients.readBoundedString(it, limit) }

        assertEquals("café", decode("cafétail".toByteArray(Charsets.ISO_8859_1), 4L))
        // A BOM overrides the declared charset and consumes three bytes of the budget.
        assertEquals("中", decode("\uFEFF中tail".toByteArray(Charsets.UTF_8), 6L))
    }

    @Test
    fun readBoundedStringHandlesSplitMultibyteUtf8AndGzipStreams() {
        val dummyReq = Request.Builder().url("https://example.com/utf8").build()

        // "AB" (2 bytes) + "中" (3 bytes) + "🎬" (4 bytes) + "tail"
        val multiByteBytes = "AB中🎬tail".toByteArray(Charsets.UTF_8)
        Response.Builder()
            .request(dummyReq)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(multiByteBytes.toResponseBody("text/html; charset=utf-8".toMediaType()))
            .build().use { resp ->
                // Cut in the middle of 3-byte '中' (bytes 2..4)
                val decoded = HttpClients.readBoundedString(resp, 4L)
                assertTrue(decoded.startsWith("AB"))
                assertTrue(decoded.contains('\uFFFD'))
            }

        Response.Builder()
            .request(dummyReq)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(multiByteBytes.toResponseBody("text/html; charset=utf-8".toMediaType()))
            .build().use { resp ->
                assertEquals("", HttpClients.readBoundedString(resp, 0L))
            }

        // Gzip-compressed 128 KiB stream capped at 4,096 decompressed bytes
        val uncompressedSize = 128 * 1024
        val compressedBuffer = Buffer()
        GzipSink(compressedBuffer).buffer().use { gzipOut ->
            gzipOut.writeUtf8("x".repeat(uncompressedSize))
        }
        val decompressedBytesRead = AtomicLong(0L)
        val gzipSource = GzipSource(compressedBuffer)
        val countingDecompressed = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
                val n = gzipSource.read(sink, byteCount)
                if (n > 0L) decompressedBytesRead.addAndGet(n)
                return n
            }

            override fun timeout(): Timeout = gzipSource.timeout()
            override fun close() = gzipSource.close()
        }
        Response.Builder()
            .request(dummyReq)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(countingDecompressed.buffer().asResponseBody("text/html; charset=utf-8".toMediaType(), -1L))
            .build().use { resp ->
                val text = HttpClients.readBoundedString(resp, 4_096L)
                assertEquals(4_096, text.length)
                assertTrue(
                    "Expected bounded decompressed read <= ${4_096L + 8_192L}, got ${decompressedBytesRead.get()}",
                    decompressedBytesRead.get() <= 4_096L + 8_192L,
                )
            }
    }

    @Test
    fun platformExtractorsBoundOversizedResponseStreams() {
        val totalBytes = 6L * 1024L * 1024L
        val htmlCap = 2L * 1024L * 1024L
        val jsonCap = 1L * 1024L * 1024L
        val bufferSlack = 65_536L

        fun countingBody(contentType: String, counter: AtomicLong): okhttp3.ResponseBody {
            val countingSource = object : Source {
                private var emitted = 0L
                override fun read(sink: Buffer, byteCount: Long): Long {
                    if (emitted >= totalBytes) return -1L
                    val toEmit = minOf(byteCount, totalBytes - emitted).toInt()
                    val chunk = ByteArray(toEmit) { 'a'.code.toByte() }
                    sink.write(chunk)
                    emitted += toEmit
                    counter.addAndGet(toEmit.toLong())
                    return toEmit.toLong()
                }

                override fun timeout(): Timeout = Timeout.NONE
                override fun close() = Unit
            }
            return countingSource.buffer().asResponseBody(contentType.toMediaType(), totalBytes)
        }

        data class ExtractorCase(
            val name: String,
            val contentType: String,
            val capBytes: Long,
            val minReadResponses: Int = 1,
            val run: (OkHttpClient) -> ExtractResult?,
        )

        val cases = listOf(
            ExtractorCase("DouyinExtractor", "text/html; charset=utf-8", htmlCap) { client ->
                DouyinExtractor.extract("https://www.douyin.com/video/7321000000000000001", client)
            },
            ExtractorCase("KuaishouExtractor", "text/html; charset=utf-8", htmlCap) { client ->
                KuaishouExtractor.extract("https://www.kuaishou.com/short-video/3xabc123def", client)
            },
            ExtractorCase("XiaohongshuExtractor", "text/html; charset=utf-8", htmlCap) { client ->
                XiaohongshuExtractor.extract("https://www.xiaohongshu.com/explore/65a1b2c3000000001e023456", client)
            },
            ExtractorCase("TikTokExtractor", "text/html; charset=utf-8", htmlCap) { client ->
                TikTokExtractor.extract("https://www.tiktok.com/@user/video/7321000000000000001", client)
            },
            ExtractorCase("InstagramExtractor", "text/html; charset=utf-8", htmlCap) { client ->
                InstagramExtractor.extract("https://www.instagram.com/reel/C1234567890/", client)
            },
            ExtractorCase("FacebookExtractor", "text/html; charset=utf-8", htmlCap) { client ->
                FacebookExtractor.extract("https://www.facebook.com/reel/123456789012345", client)
            },
            ExtractorCase("XianyuExtractor", "application/json; charset=utf-8", jsonCap) { client ->
                XianyuExtractor.extract("https://www.goofish.com/item?id=123456789012", client)
            },
            ExtractorCase("BilibiliExtractor(view)", "application/json; charset=utf-8", jsonCap) { client ->
                BilibiliExtractor.extract("https://www.bilibili.com/video/BV1xx411c7mD", client)
            },
            ExtractorCase("YouTubeExtractor", "application/json; charset=utf-8", jsonCap) { client ->
                YouTubeExtractor.extract("https://www.youtube.com/watch?v=dQw4w9WgXcQ", client)
            },
            ExtractorCase("XTwitterExtractor", "application/json; charset=utf-8", jsonCap, minReadResponses = 2) { client ->
                XTwitterExtractor.extract("https://x.com/user/status/1732100000000000001", client)
            },
            ExtractorCase("RedditExtractor", "application/json; charset=utf-8", jsonCap) { client ->
                RedditExtractor.extract("https://www.reddit.com/r/videos/comments/abc123/test_post/", client)
            },
            ExtractorCase("VimeoExtractor", "application/json; charset=utf-8", jsonCap) { client ->
                VimeoExtractor.extract("https://vimeo.com/123456789", client)
            },
        )

        for (testCase in cases) {
            val perResponseBytes = mutableListOf<AtomicLong>()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val counter = AtomicLong(0L)
                perResponseBytes.add(counter)
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", testCase.contentType)
                    .body(countingBody(testCase.contentType, counter))
                    .build()
            }.build()

            testCase.run(client)

            val readCounts = perResponseBytes.map { it.get() }.filter { it > 0L }
            assertTrue(
                "${testCase.name}: expected at least ${testCase.minReadResponses} bounded response read(s), got $readCounts",
                readCounts.size >= testCase.minReadResponses,
            )
            for (read in readCounts) {
                assertTrue(
                    "${testCase.name}: expected bounded read in ${testCase.capBytes}..${testCase.capBytes + bufferSlack}, got $read",
                    read in testCase.capBytes..(testCase.capBytes + bufferSlack),
                )
            }
        }

        // Also verify BilibiliExtractor's second HTTP call site (playurl endpoint).
        val playUrlBytes = AtomicLong(0L)
        val bilibiliPlayClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            if (req.url.encodedPath.contains("/x/web-interface/view")) {
                val viewJson = """{"code":0,"data":{"bvid":"BV1xx411c7mD","cid":12345,"title":"Bounded Bilibili"}}"""
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "application/json; charset=utf-8")
                    .body(viewJson.toResponseBody("application/json; charset=utf-8".toMediaType()))
                    .build()
            } else {
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "application/json; charset=utf-8")
                    .body(countingBody("application/json; charset=utf-8", playUrlBytes))
                    .build()
            }
        }.build()

        BilibiliExtractor.extract("https://www.bilibili.com/video/BV1xx411c7mD", bilibiliPlayClient)
        assertTrue(
            "BilibiliExtractor(playurl): expected bounded read in $jsonCap..${jsonCap + bufferSlack}, got ${playUrlBytes.get()}",
            playUrlBytes.get() in jsonCap..(jsonCap + bufferSlack),
        )
    }
}
