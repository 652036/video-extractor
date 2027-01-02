package com.videoextractor.app

import com.videoextractor.app.core.MediaContent
import com.videoextractor.app.core.MediaContent.MediaKind
import com.videoextractor.app.core.PolicyRedirectInterceptor
import com.videoextractor.app.download.MediaDownloader
import com.videoextractor.app.engine.MediaVerifier
import com.videoextractor.app.engine.SniffHelper
import com.videoextractor.app.model.ExtractResult
import com.videoextractor.app.model.ExtractedVideo
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.MediaType.Companion.toMediaType
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject
import java.net.ProtocolException

class MediaVerificationTest {
    private val mp4 = byteArrayOf(0, 0, 0, 24) + "ftypisom".toByteArray() + ByteArray(12)
    private fun video(page: String = "https://example.com/post/1", engine: String = "test") = ExtractedVideo(
        "test", "https://cdn.example.com/video.mp4", page, "test", engine,
    )
    private fun client(code: Int, body: ByteArray, range: String? = null): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            assertEquals("bytes=0-4095", chain.request().header("Range"))
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(code).message("synthetic").body(body.toResponseBody("video/mp4".toMediaType()))
                .apply { if (range != null) header("Content-Range", range) }.build()
        }.build()

    @Test fun responseLabelDoesNotTurnHtmlOrFragmentIntoVideo() {
        assertEquals(MediaKind.MP4, MediaContent.classify(mp4, "video/mp4"))
        assertEquals(MediaKind.UNKNOWN, MediaContent.classify("<html>Denied</html>".toByteArray(), "video/mp4"))
        assertEquals(MediaKind.UNKNOWN, MediaContent.classify("{\"error\":403}".toByteArray(), "video/mp4"))
        assertEquals(MediaKind.UNKNOWN, MediaContent.classify(byteArrayOf(0, 0, 0, 24) + "stypmsdh".toByteArray() + ByteArray(12), "video/mp4"))
        assertEquals(MediaKind.HLS, MediaContent.classify("#EXTM3U\n".toByteArray(), "application/octet-stream"))
    }

    @Test fun forbiddenOrIncorrectRangeDoesNotBecomeSuccess() {
        assertTrue(MediaVerifier.verify(ExtractResult.Success(video()), client(403, mp4)) is ExtractResult.Failure)
        assertTrue(MediaVerifier.verify(ExtractResult.Success(video()), client(200, "<html>login</html>".toByteArray())) is ExtractResult.Failure)
        assertTrue(MediaVerifier.verify(ExtractResult.Success(video()), client(206, mp4, "bytes 100-123/1000")) is ExtractResult.Failure)
    }

    @Test fun goodMediaAndHiddenHlsHaveDifferentDownloadCapabilities() {
        val good = MediaVerifier.verify(ExtractResult.Success(video()), client(206, mp4, "bytes 0-23/24")) as ExtractResult.Success
        assertTrue(good.video.canDownload)
        val hls = MediaVerifier.verify(ExtractResult.Success(video()), client(200, "#EXTM3U\n#EXT-X-VERSION:3\n".toByteArray())) as ExtractResult.Success
        assertTrue(hls.video.isHls)
        assertFalse(hls.video.canDownload)
    }

    @Test fun dashManifestVerifiesAsPreviewOnly() {
        val mpd = """<?xml version="1.0" encoding="UTF-8"?><MPD type="static"><Period/></MPD>""".toByteArray()
        val verified = MediaVerifier.verify(ExtractResult.Success(video()), client(200, mpd)) as ExtractResult.Success
        assertEquals("mpd", verified.video.ext)
        assertTrue(verified.video.isDash)
        assertFalse(verified.video.canDownload)
    }

    @Test fun snifferRejectsSilentRedditDashMp4AndAcceptsManifests() {
        assertFalse(SniffHelper.looksLikeMediaUrl("https://v.redd.it/example/DASH_720.mp4"))
        assertFalse(SniffHelper.looksLikeMediaUrl("https://v.redd.it/example/DASH_1080.mp4?source=fallback"))
        assertFalse(SniffHelper.looksLikeMediaUrl("https://v.redd.it/example/CMAF_720.mp4"))
        assertFalse(SniffHelper.looksLikeMediaUrl("https://v.redd.it/example/CMAF_1080.mp4?source=fallback"))
        assertFalse(SniffHelper.looksLikeMediaUrl("https://v.redd.it/example/cmaf_480.MP4#t=1"))
        assertTrue(SniffHelper.looksLikeMediaUrl("https://v.redd.it/example/HLSPlaylist.m3u8"))
        assertTrue(SniffHelper.looksLikeMediaUrl("https://v.redd.it/example/HLSPlaylist.m3u8?a=1#frag"))
        assertTrue(SniffHelper.looksLikeMediaUrl("https://v.redd.it/example/DASHPlaylist.mpd"))
        assertTrue(SniffHelper.looksLikeMediaUrl("https://cdn.example.com/videos/CMAF_1080.mp4"))
        assertFalse(SniffHelper.looksLikeMediaUrl("https://v.redd.it/example/HLS_720.m3u8"))
        assertFalse(SniffHelper.looksLikeMediaUrl("https://v.redd.it/example/HLS_720.m3u8?a=1"))
        assertFalse(SniffHelper.looksLikeMediaUrl("https://v.redd.it/example/HLS_720.m3u8#t=1"))
        assertFalse(SniffHelper.looksLikeMediaUrl("https://v.redd.it/example/HLS_AUDIO_160_K.m3u8"))
        assertTrue(SniffHelper.looksLikeMediaUrl("https://cdn.example.com/master.m3u8?hls_audio=stereo"))
        assertFalse(SniffHelper.looksLikeMediaUrl("https://v.redd.it/example/CMAF_720.m3u8"))
        assertFalse(SniffHelper.looksLikeMediaUrl("https://v.redd.it/example/DASH_720.m3u8"))
        assertTrue(SniffHelper.looksLikeMediaUrl("https://cdn.example.com/videos/HLS_720.m3u8"))
    }

    @Test fun redditHlsSubPlaylistsAreRejectedWhileMasterAndGenericStreamsPass() {
        val masterPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-STREAM-INF:BANDWIDTH=1200000,RESOLUTION=1280x720
            HLS_720.m3u8
        """.trimIndent().toByteArray()
        val mediaPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:4
            #EXTINF:4.0,
            HLS_720_0.ts
        """.trimIndent().toByteArray()
        val targetDurationOnly = "#EXTM3U\n#EXT-X-TARGETDURATION:6\n".toByteArray()
        val extinfOnly = "#EXTM3U\n#EXTINF:4.0,\nseg0.ts\n".toByteArray()

        assertFalse(MediaContent.isHlsMediaPlaylist(masterPlaylist))
        assertTrue(MediaContent.isHlsMediaPlaylist(mediaPlaylist))
        assertTrue(MediaContent.isHlsMediaPlaylist(targetDurationOnly))
        assertTrue(MediaContent.isHlsMediaPlaylist(extinfOnly))

        val redditPage = "https://www.reddit.com/r/test/comments/abc/demo/"
        val variantUrlVideo = ExtractedVideo(
            "demo", "https://v.redd.it/example/HLS_720.m3u8?a=1", redditPage, "Reddit", "webview-sniff",
        )
        val audioVariantUrlVideo = ExtractedVideo(
            "demo", "https://v.redd.it/example/HLS_AUDIO_160_K.m3u8", redditPage, "Reddit", "webview-sniff",
        )
        val cmafVariantUrlVideo = ExtractedVideo(
            "demo", "https://v.redd.it/example/CMAF_720.m3u8", redditPage, "Reddit", "webview-sniff",
        )
        val masterUrlVideo = ExtractedVideo(
            "demo", "https://v.redd.it/example/HLSPlaylist.m3u8", redditPage, "Reddit", "webview-sniff",
        )
        val genericHlsVideo = ExtractedVideo(
            "generic", "https://cdn.example.com/stream.m3u8", "https://example.com/post/1", "通用", "webview-sniff",
        )

        assertTrue(MediaVerifier.verify(ExtractResult.Success(variantUrlVideo), client(200, masterPlaylist)) is ExtractResult.Failure)
        assertTrue(MediaVerifier.verify(ExtractResult.Success(audioVariantUrlVideo), client(200, masterPlaylist)) is ExtractResult.Failure)
        assertTrue(MediaVerifier.verify(ExtractResult.Success(cmafVariantUrlVideo), client(200, masterPlaylist)) is ExtractResult.Failure)
        assertTrue(MediaVerifier.verify(ExtractResult.Success(masterUrlVideo), client(200, mediaPlaylist)) is ExtractResult.Failure)

        val verifiedMaster = MediaVerifier.verify(ExtractResult.Success(masterUrlVideo), client(200, masterPlaylist)) as ExtractResult.Success
        assertEquals("m3u8", verifiedMaster.video.ext)
        assertTrue(verifiedMaster.video.isHls)

        val verifiedGeneric = MediaVerifier.verify(ExtractResult.Success(genericHlsVideo), client(200, mediaPlaylist)) as ExtractResult.Success
        assertEquals("m3u8", verifiedGeneric.video.ext)
        assertTrue(verifiedGeneric.video.isHls)
    }

    @Test fun sniffedRedditAndBilibiliTracksCannotBypassPlatformCompletenessChecks() {
        for (page in listOf("https://www.reddit.com/comments/abc123", "https://www.bilibili.com/video/BV1xx411c7mD/")) {
            val checked = MediaVerifier.verify(ExtractResult.Success(video(page, "webview-sniff")), client(200, mp4)) as ExtractResult.Success
            assertFalse(checked.video.canDownload)
        }
        val api = MediaVerifier.verify(ExtractResult.Success(video("https://www.bilibili.com/video/BV1xx411c7mD/", "bilibili-api")), client(200, mp4)) as ExtractResult.Success
        assertTrue(api.video.canDownload)
    }

    @Test fun sniffedKuaishouTracksAreRestrictedWhileKuaishouShareRemainsDownloadable() {
        val kuaishouPage = "https://www.kuaishou.com/short-video/3xabc123"
        val sniffed = MediaVerifier.verify(ExtractResult.Success(video(kuaishouPage, "webview-sniff")), client(200, mp4)) as ExtractResult.Success
        assertFalse(sniffed.video.canDownload)

        val share = MediaVerifier.verify(ExtractResult.Success(video(kuaishouPage, "kuaishou-share")), client(200, mp4)) as ExtractResult.Success
        assertTrue(share.video.canDownload)
    }

    @Test fun redirectDoesNotCarryPrivateCookieToAnotherPathOrDowngradeHttps() {
        val original = Request.Builder().url("https://media.example.com/private/start")
            .header("Cookie", "sid=fake-private").build()
        fun response(location: String) = Response.Builder().request(original).protocol(Protocol.HTTP_1_1)
            .code(302).message("redirect").header("Location", location).build()
        val interceptor = PolicyRedirectInterceptor()
        assertNull(interceptor.redirectRequest(response("https://media.example.com/public/video.mp4"))!!.header("Cookie"))
        assertThrows(ProtocolException::class.java) { interceptor.redirectRequest(response("http://media.example.com/video.mp4")) }
    }

    @Test fun automaticWebViewRequiresTargetEvidenceForRecommendationPlatforms() {
        assertTrue(SniffHelper.requiresStructuredTarget("https://www.kuaishou.com/short-video/3xright12"))
        assertTrue(SniffHelper.requiresStructuredTarget("https://www.instagram.com/reel/C9AbCdEf123/"))
        assertTrue(SniffHelper.requiresStructuredTarget("https://x.com/user/status/1850000000000000001/video/2"))
        assertTrue(SniffHelper.requiresStructuredTarget("https://t.co/unresolved"))
        assertFalse(SniffHelper.requiresStructuredTarget("https://example.com/video.mp4"))
        val requested = "https://www.douyin.com/video/7321000000000000001"
        assertEquals(requested, SniffHelper.structuredPageUrl(requested, "https://www.douyin.com/video/7321000000000000002"))
        assertEquals(requested, SniffHelper.structuredPageUrl("https://v.douyin.com/example/", requested))
    }

    @Test fun automaticMtopRequiresTheRequestedXianyuItem() {
        val payload = JSONObject("""{"data":{"itemDO":{"itemId":"123456789","title":"target","videoPlayInfo":{"playUrl":"https://cloud.video.taobao.com/video.mp4"}}}}""")
        assertTrue(SniffHelper.parseXianyuDetailForTarget(payload, "https://www.goofish.com/item?id=123456789") is ExtractResult.Success)
        assertNull(SniffHelper.parseXianyuDetailForTarget(payload, "https://www.goofish.com/item?id=987654321"))
        assertNull(SniffHelper.parseXianyuDetailForTarget(payload, "https://www.facebook.com/reel/123456789"))
    }

    @Test fun douyinRouterUsesTheTrustedRedirectWhenNativeShortLinkExpansionFails() {
        val short = "https://v.douyin.com/example/"
        val videoPage = "https://www.iesdouyin.com/share/video/7716638520147823882/"
        val payload = """
            {"loaderData":{"video_(id)/page":{"videoInfoRes":{"item_list":[{
              "aweme_id":"7716638520147823882",
              "desc":"目标视频",
              "video":{"play_addr":{"url_list":["https://www.iesdouyin.com/aweme/v1/play/?video_id=sample"]}}
            }]}}}}
        """.trimIndent()
        val parsed = SniffHelper.parseDouyinRouter(payload, short, videoPage) as ExtractResult.Success
        assertEquals("目标视频", parsed.video.title)
        assertEquals(videoPage, parsed.video.pageUrl)
        assertNull(SniffHelper.parseDouyinRouter(payload, short, short))
        assertNull(SniffHelper.parseDouyinRouter(payload, short, videoPage.replace("iesdouyin.com", "example.org")))
        assertNull(SniffHelper.parseDouyinRouter(payload, videoPage.replace("7716638520147823882", "7716638520147823883"), videoPage))
    }

    @Test fun verifyPopulatesVerifiedProbeMetadataAndFilesizeOn206AndRedirect() {
        val originUrl = "https://origin.example.com/play?id=1"
        val resolvedUrl = "https://cdn.example.com/signed/video.mp4?token=abc"
        val totalBytes = 1_600_000L
        val prefix = mp4 + ByteArray(MediaDownloader.MEDIA_PREFIX_BYTES - mp4.size)
        val redirectClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(PolicyRedirectInterceptor())
            .addInterceptor { chain ->
                val req = chain.request()
                if (req.url.toString() == originUrl) {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(302)
                        .message("Found")
                        .header("Location", resolvedUrl)
                        .body(ByteArray(0).toResponseBody("text/plain".toMediaType()))
                        .build()
                } else {
                    assertEquals(resolvedUrl, req.url.toString())
                    assertEquals("bytes=0-4095", req.header("Range"))
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(206)
                        .message("Partial Content")
                        .header("Content-Range", "bytes 0-4095/$totalBytes")
                        .body(prefix.toResponseBody("video/mp4".toMediaType()))
                        .build()
                }
            }
            .build()

        val input = ExtractedVideo("redirect-test", originUrl, "https://example.com/post/1", "test", "test")
        val verified = MediaVerifier.verify(
            result = ExtractResult.Success(input),
            client = redirectClient,
            nowNanos = { 42_000L },
        ) as ExtractResult.Success

        assertEquals(totalBytes, verified.video.filesizeBytes)
        val meta = requireNotNull(verified.video.verifiedProbe)
        assertEquals(originUrl, meta.originUrl)
        assertEquals(resolvedUrl, meta.resolvedUrl)
        assertEquals(totalBytes, meta.totalBytes)
        assertTrue(meta.supportsRange)
        assertTrue(meta.contentType.orEmpty().startsWith("video/mp4"))
        assertEquals(42_000L, meta.verifiedAtNanos)

        // Small exact 206 response (total < MEDIA_PREFIX_BYTES) also sets supportsRange = true
        val small = MediaVerifier.verify(
            result = ExtractResult.Success(video()),
            client = client(206, mp4, "bytes 0-23/24"),
            nowNanos = { 99_000L },
        ) as ExtractResult.Success
        val smallMeta = requireNotNull(small.video.verifiedProbe)
        assertEquals(24L, small.video.filesizeBytes)
        assertEquals(24L, smallMeta.totalBytes)
        assertTrue(smallMeta.supportsRange)
        assertEquals(99_000L, smallMeta.verifiedAtNanos)
    }

    @Test fun verifyMarksSupportsRangeFalseOn200AndInvalidOrOversized206Ranges() {
        val ok200Client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Length", mp4.size.toString())
                .body(mp4.toResponseBody("video/mp4".toMediaType()))
                .build()
        }.build()

        val ok200 = MediaVerifier.verify(
            result = ExtractResult.Success(video()),
            client = ok200Client,
            nowNanos = { 123_000L },
        ) as ExtractResult.Success
        val meta200 = requireNotNull(ok200.video.verifiedProbe)
        assertFalse(meta200.supportsRange)
        assertEquals(mp4.size.toLong(), meta200.totalBytes)
        assertEquals(mp4.size.toLong(), ok200.video.filesizeBytes)
        assertEquals(123_000L, meta200.verifiedAtNanos)

        // 206 with non-exact end bound (bytes 0-23/1600000 instead of bytes 0-4095/1600000)
        val shortEnd = MediaVerifier.verify(
            result = ExtractResult.Success(video()),
            client = client(206, mp4, "bytes 0-23/1600000"),
        ) as ExtractResult.Success
        val shortEndMeta = requireNotNull(shortEnd.video.verifiedProbe)
        assertFalse(shortEndMeta.supportsRange)
        assertEquals(-1L, shortEndMeta.totalBytes)
        assertNull(shortEnd.video.filesizeBytes)

        // 206 with total > MAX_DOWNLOAD_BYTES
        val oversized = MediaVerifier.verify(
            result = ExtractResult.Success(video()),
            client = client(206, mp4, "bytes 0-4095/${MediaDownloader.MAX_DOWNLOAD_BYTES + 1L}"),
        ) as ExtractResult.Success
        val oversizedMeta = requireNotNull(oversized.video.verifiedProbe)
        assertFalse(oversizedMeta.supportsRange)
        assertEquals(-1L, oversizedMeta.totalBytes)
        assertNull(oversized.video.filesizeBytes)
    }
}
