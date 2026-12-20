package com.videoextractor.app

import com.videoextractor.app.engine.RedditExtractor
import com.videoextractor.app.engine.SniffHelper
import com.videoextractor.app.model.ExtractResult
import com.videoextractor.app.model.ExtractedVideo
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RedditAudioTest {
    private val fallback = "https://v.redd.it/example/DASH_720.mp4"
    private val hls = "https://v.redd.it/example/HLSPlaylist.m3u8"
    private val dash = "https://v.redd.it/example/DASHPlaylist.mpd"

    private fun video(media: String): ExtractedVideo {
        val parsed = JSONObject(media)
        val json = """[{"data":{"children":[{"data":{"title":"Original title","secure_media":{"reddit_video":$parsed}}}]}}]"""
        val result = RedditExtractor.parseListingJson(json, "https://www.reddit.com/r/test/comments/abc/demo/")
        assertTrue(result is ExtractResult.Success)
        return (result as ExtractResult.Success).video
    }

    @Test
    fun audioVideoPostPrefersHlsPreviewOverSilentFallback() {
        val result = video("""{"has_audio":true,"fallback_url":"$fallback","hls_url":"$hls"}""")
        assertEquals(hls, result.directUrl)
        assertEquals("Original title", result.title)
        assertTrue(result.isHls)
        assertFalse(result.canDownload)
        assertNotNull(result.downloadUnavailableReason)
    }

    @Test
    fun missingAudioFlagNeverAssumesOriginalWasSilent() {
        val result = video("""{"fallback_url":"$fallback"}""")
        assertEquals(fallback, result.directUrl)
        assertFalse(result.canDownload)
        assertTrue(result.downloadUnavailableReason.orEmpty().contains("音轨"))
        val withHls = video("""{"fallback_url":"$fallback","hls_url":"$hls"}""")
        assertEquals(hls, withHls.directUrl)
        assertFalse(withHls.canDownload)
    }

    @Test
    fun knownMissingAudioIsPreviewOnlyEvenWhenUrlIsMp4() {
        val result = video("""{"has_audio":true,"fallback_url":"$fallback"}""")
        assertFalse(result.isHls)
        assertFalse(result.canDownload)
        assertTrue(result.downloadUnavailableReason.orEmpty().contains("缺少原帖音频"))
    }

    @Test
    fun explicitlySilentSourceCanSaveItsCompleteVideoTrack() {
        for (flags in listOf("\"has_audio\":false", "\"is_gif\":true")) {
            val result = video("""{$flags,"fallback_url":"$fallback","hls_url":"$hls"}""")
            assertEquals(fallback, result.directUrl)
            assertTrue(result.canDownload)
        }
    }

    @Test
    fun conflictingAudioFlagDoesNotAllowASilentSave() {
        val result = video("""{"has_audio":true,"is_gif":true,"fallback_url":"$fallback","hls_url":"$hls"}""")
        assertEquals(hls, result.directUrl)
        assertFalse(result.canDownload)
    }

    @Test
    fun extensionlessHlsIsStillPreviewOnly() {
        val result = video("""{"has_audio":true,"hls_url":"https://v.redd.it/example/manifest?token=demo"}""")
        assertEquals("m3u8", result.ext)
        assertTrue(result.isHls)
        assertFalse(result.canDownload)
    }

    @Test
    fun crosspostPrefersParentSecureMediaOverOuterVideoPreview() {
        val previewFallback = "https://v.redd.it/preview/DASH_480.mp4"
        val json = """
            [{
              "data": {
                "children": [{
                  "data": {
                    "title": "Crosspost title",
                    "preview": {
                      "reddit_video_preview": {
                        "has_audio": false,
                        "is_gif": true,
                        "fallback_url": "$previewFallback"
                      }
                    },
                    "crosspost_parent_list": [{
                      "secure_media": {
                        "reddit_video": {
                          "has_audio": true,
                          "fallback_url": "$fallback",
                          "hls_url": "$hls",
                          "dash_url": "$dash"
                        }
                      }
                    }]
                  }
                }]
              }
            }]
        """.trimIndent()
        val parsed = RedditExtractor.parseListingJson(json, "https://www.reddit.com/r/test/comments/xyz/crosspost/")
        assertTrue(parsed is ExtractResult.Success)
        val result = (parsed as ExtractResult.Success).video
        assertEquals(hls, result.directUrl)
        assertEquals("m3u8", result.ext)
        assertTrue(result.isHls)
        assertFalse(result.canDownload)
    }

    @Test
    fun nonSilentPostFallsBackToDashBeforeSilentFallbackMp4() {
        val result = video("""{"has_audio":true,"fallback_url":"$fallback","dash_url":"$dash"}""")
        assertEquals(dash, result.directUrl)
        assertEquals("mpd", result.ext)
        assertTrue(result.isDash)
        assertFalse(result.canDownload)
        assertNotNull(result.downloadUnavailableReason)
    }

    @Test
    fun explicitlySilentPostWithDashStillSelectsDownloadableFallback() {
        for (flags in listOf("\"has_audio\":false", "\"is_gif\":true")) {
            val result = video("""{$flags,"fallback_url":"$fallback","dash_url":"$dash"}""")
            assertEquals(fallback, result.directUrl)
            assertEquals("mp4", result.ext)
            assertFalse(result.isDash)
            assertTrue(result.canDownload)
        }
    }

    @Test
    fun interactiveCapturePreservesRedditManifestsOverLaterMp4Hits() {
        val redditPage = "https://www.reddit.com/r/test/comments/abc/demo/"
        val hlsCapture = ExtractedVideo("demo", hls, redditPage, "Reddit", "browser-sniff")
        val dashCapture = ExtractedVideo("demo", dash, redditPage, "Reddit", "browser-sniff")
        val mp4Capture = ExtractedVideo("demo", "https://v.redd.it/example/CMAF_1080.mp4", redditPage, "Reddit", "browser-dom")

        assertTrue(SniffHelper.shouldReplaceCapturedVideo(null, hlsCapture))
        assertFalse(SniffHelper.shouldReplaceCapturedVideo(hlsCapture, mp4Capture))
        assertFalse(SniffHelper.shouldReplaceCapturedVideo(dashCapture, mp4Capture))
        assertTrue(SniffHelper.shouldReplaceCapturedVideo(mp4Capture, hlsCapture))
        assertTrue(SniffHelper.shouldReplaceCapturedVideo(mp4Capture, dashCapture))
        assertTrue(SniffHelper.shouldReplaceCapturedVideo(dashCapture, hlsCapture))

        val variantVideoHls = ExtractedVideo("demo", "https://v.redd.it/example/HLS_720.m3u8", redditPage, "Reddit", "browser-sniff")
        val variantAudioHls = ExtractedVideo("demo", "https://v.redd.it/example/HLS_AUDIO_160_K.m3u8", redditPage, "Reddit", "browser-sniff")
        val variantCmafHls = ExtractedVideo("demo", "https://v.redd.it/example/CMAF_720.m3u8?a=1", redditPage, "Reddit", "browser-sniff")

        assertFalse(SniffHelper.shouldReplaceCapturedVideo(hlsCapture, variantVideoHls))
        assertFalse(SniffHelper.shouldReplaceCapturedVideo(hlsCapture, variantAudioHls))
        assertFalse(SniffHelper.shouldReplaceCapturedVideo(hlsCapture, variantCmafHls))
        assertFalse(SniffHelper.shouldReplaceCapturedVideo(dashCapture, variantVideoHls))
        assertFalse(SniffHelper.shouldReplaceCapturedVideo(dashCapture, variantAudioHls))
        assertFalse(SniffHelper.shouldReplaceCapturedVideo(dashCapture, variantCmafHls))
    }

    @Test
    fun capturePrecedencePreservesStructuredCapturesAndNonRedditBehavior() {
        val douyinPage = "https://www.douyin.com/video/7321000000000000001"
        val routerCapture = ExtractedVideo("douyin", "https://cdn.example.com/a.mp4", douyinPage, "抖音", "browser-router")
        val mtopCapture = ExtractedVideo("xianyu", "https://cdn.example.com/b.mp4", "https://www.goofish.com/item?id=123", "闲鱼", "browser-mtop")
        val genericSniff = ExtractedVideo("sniff", "https://cdn.example.com/c.mp4", douyinPage, "抖音", "browser-sniff")

        assertFalse(SniffHelper.shouldReplaceCapturedVideo(routerCapture, genericSniff))
        assertFalse(SniffHelper.shouldReplaceCapturedVideo(mtopCapture, genericSniff))
        assertTrue(SniffHelper.shouldReplaceCapturedVideo(genericSniff, routerCapture))
        assertTrue(SniffHelper.shouldReplaceCapturedVideo(routerCapture, mtopCapture))

        val otherHls = ExtractedVideo("other", "https://cdn.example.com/stream.m3u8", "https://example.com/post/1", "通用", "browser-sniff")
        val otherMp4 = ExtractedVideo("other", "https://cdn.example.com/video.mp4", "https://example.com/post/1", "通用", "browser-dom")
        assertTrue(SniffHelper.shouldReplaceCapturedVideo(otherHls, otherMp4))
    }

    @Test
    fun interactiveCapturePreservesNonRedditHlsMasterOverMediaSubPlaylists() {
        val vimeoPage = "https://vimeo.com/123456789"
        val masterHls = ExtractedVideo(
            "vimeo",
            "https://skyfire.vimeocdn.com/video/master.m3u8",
            vimeoPage,
            "Vimeo",
            "browser-sniff",
        )
        val renditionSniff = ExtractedVideo(
            "vimeo",
            "https://skyfire.vimeocdn.com/video/1080p/video.m3u8",
            vimeoPage,
            "Vimeo",
            "browser-sniff",
        )
        val renditionDom = renditionSniff.copy(engine = "browser-dom")
        val nextMasterHls = ExtractedVideo(
            "vimeo",
            "https://skyfire.vimeocdn.com/video/other_master.m3u8",
            vimeoPage,
            "Vimeo",
            "browser-sniff",
        )
        val progressiveMp4 = ExtractedVideo(
            "vimeo",
            "https://vod-progressive.akamaized.net/video_1080p.mp4",
            vimeoPage,
            "Vimeo",
            "browser-dom",
        )

        // Standalone muxed HLS media playlist is still captured when nothing has been captured yet.
        assertTrue(
            SniffHelper.shouldReplaceCapturedVideo(
                current = null,
                candidate = renditionSniff,
                candidateIsHlsMediaPlaylist = true,
            ),
        )

        // Once an HLS playlist is captured, later HLS media sub-playlists do not overwrite it.
        assertFalse(
            SniffHelper.shouldReplaceCapturedVideo(
                current = masterHls,
                candidate = renditionSniff,
                candidateIsHlsMediaPlaylist = true,
            ),
        )
        assertFalse(
            SniffHelper.shouldReplaceCapturedVideo(
                current = masterHls,
                candidate = renditionDom,
                candidateIsHlsMediaPlaylist = true,
            ),
        )

        // Non-media HLS playlists and progressive MP4s still replace non-Reddit HLS captures.
        assertTrue(
            SniffHelper.shouldReplaceCapturedVideo(
                current = masterHls,
                candidate = nextMasterHls,
                candidateIsHlsMediaPlaylist = false,
            ),
        )
        assertTrue(
            SniffHelper.shouldReplaceCapturedVideo(
                current = masterHls,
                candidate = progressiveMp4,
                candidateIsHlsMediaPlaylist = false,
            ),
        )
    }
}
