package com.videoextractor.app

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.core.PlaybackCookieInterceptor
import com.videoextractor.app.core.PolicyRedirectInterceptor
import com.videoextractor.app.model.ExtractedVideo
import com.videoextractor.app.ui.PREVIEW_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS
import com.videoextractor.app.ui.PREVIEW_BUFFER_FOR_PLAYBACK_MS
import com.videoextractor.app.ui.PREVIEW_MAX_BUFFER_MS
import com.videoextractor.app.ui.PREVIEW_MIN_BUFFER_MS
import com.videoextractor.app.ui.PREVIEW_TRACE_SECTION
import com.videoextractor.app.ui.PreviewStartupTrace
import com.videoextractor.app.ui.buildPreviewLoadControl
import com.videoextractor.app.ui.toPreviewPlaybackKey
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

@OptIn(UnstableApi::class)
class PreviewColdStartOptimizationTest {

    @Before
    fun setUp() {
        HttpClients.resetCookieLookupForTest()
    }

    @After
    fun tearDown() {
        HttpClients.resetCookieLookupForTest()
    }

    @Test
    fun previewLoadControlUsesFastStartThresholds() {
        val loadControl = buildPreviewLoadControl()

        fun params(bufferedMs: Long, rebuffering: Boolean) = LoadControl.Parameters(
            PlayerId.UNSET,
            Timeline.EMPTY,
            MediaSource.MediaPeriodId(Any()),
            0L,
            bufferedMs * 1_000L,
            1.0f,
            true,
            rebuffering,
            C.TIME_UNSET,
        )

        // Initial playback starts at 500ms (would fail with default 2500ms)
        assertFalse(loadControl.shouldStartPlayback(params(bufferedMs = 499L, rebuffering = false)))
        assertTrue(loadControl.shouldStartPlayback(params(bufferedMs = 500L, rebuffering = false)))

        // Post-rebuffer playback resumes at 1000ms (would fail with default 5000ms)
        assertFalse(loadControl.shouldStartPlayback(params(bufferedMs = 999L, rebuffering = true)))
        assertTrue(loadControl.shouldStartPlayback(params(bufferedMs = 1_000L, rebuffering = true)))

        // Verify exact configured buffer thresholds and time prioritization
        assertEquals(PREVIEW_MIN_BUFFER_MS * 1_000L, readField<Long>(loadControl, "minBufferUs"))
        assertEquals(PREVIEW_MAX_BUFFER_MS * 1_000L, readField<Long>(loadControl, "maxBufferUs"))
        assertEquals(PREVIEW_BUFFER_FOR_PLAYBACK_MS * 1_000L, readField<Long>(loadControl, "bufferForPlaybackUs"))
        assertEquals(
            PREVIEW_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS * 1_000L,
            readField<Long>(loadControl, "bufferForPlaybackAfterRebufferUs"),
        )
        assertTrue(readField<Boolean>(loadControl, "prioritizeTimeOverSizeThresholds"))
    }

    @Test
    fun playbackClientSharesWarmConnectionPoolAndDispatcherWithDefault() {
        val playback = HttpClients.playback("https://media.example.com/private/start")
        assertSame(HttpClients.default.connectionPool, playback.connectionPool)
        assertSame(HttpClients.default.dispatcher, playback.dispatcher)
        assertEquals(30_000, playback.readTimeoutMillis)
        assertFalse(playback.followRedirects)
        assertFalse(playback.followSslRedirects)

        // PlaybackCookieInterceptor must run before PolicyRedirectInterceptor
        val interceptors = playback.interceptors
        val cookieIdx = interceptors.indexOfFirst { it is PlaybackCookieInterceptor }
        val redirectIdx = interceptors.indexOfFirst { it is PolicyRedirectInterceptor }
        assertTrue("Expected PlaybackCookieInterceptor in HttpClients.playback", cookieIdx >= 0)
        assertTrue("Expected PolicyRedirectInterceptor in HttpClients.playback", redirectIdx >= 0)
        assertTrue("PlaybackCookieInterceptor must run before PolicyRedirectInterceptor", cookieIdx < redirectIdx)

        // downloadH1 must remain isolated for parallel Range downloads
        assertNotSame(HttpClients.default.connectionPool, HttpClients.downloadH1.connectionPool)
    }

    @Test
    fun cookieCacheScopesByExactPathAndExpiresByTtl() {
        var nowMs = 1_000L
        val calls = AtomicInteger(0)
        HttpClients.clockMs = { nowMs }
        HttpClients.cookieProviderOverride = { url ->
            calls.incrementAndGet()
            when {
                url.startsWith("https://cdn.example.com/hls/live/index.m3u8") -> "token=hls-v1"
                url.startsWith("https://cdn.example.com/private/") -> "sid=secret"
                else -> null
            }
        }

        val manifest = "https://cdn.example.com/hls/live/index.m3u8"
        val segment = "https://cdn.example.com/hls/live/seg001.ts"

        // WebView can return a cookie restricted to the manifest path.
        assertEquals("token=hls-v1", HttpClients.webViewCookiesFor(manifest))
        assertEquals("token=hls-v1", HttpClients.webViewCookiesFor("$manifest?exp=1"))
        assertNull(HttpClients.webViewCookiesFor(segment))
        assertNull(HttpClients.webViewCookiesFor("$segment?exp=2"))
        assertEquals(2, calls.get())

        assertEquals("sid=secret", HttpClients.webViewCookiesFor("https://cdn.example.com/private/start"))
        assertNull(HttpClients.webViewCookiesFor("https://cdn.example.com:8443/hls/live/index.m3u8"))
        assertNull(HttpClients.webViewCookiesFor("https://other.example.com/hls/live/index.m3u8"))
        assertEquals(5, calls.get())

        nowMs += HttpClients.COOKIE_CACHE_TTL_MS
        assertEquals("token=hls-v1", HttpClients.webViewCookiesFor(manifest))
        assertEquals(6, calls.get())

        HttpClients.invalidateCookieCache()
        assertEquals("token=hls-v1", HttpClients.webViewCookiesFor(manifest))
        assertEquals(7, calls.get())
    }

    @Test
    fun warmUpCookieManagerIgnoresUnavailableWebViewInJvmTests() {
        HttpClients.warmUpCookieManager()
    }

    @Test
    fun playbackClientResolvesCookiesOncePerHopAndIsolatesRedirectScopes() {
        val lookupCounts = mutableMapOf<String, Int>()
        HttpClients.clockMs = { 10_000L }
        HttpClients.cookieProviderOverride = { url ->
            lookupCounts[url] = (lookupCounts[url] ?: 0) + 1
            when {
                url.contains("/private/") -> "sid=private-token"
                url.contains("/public/") -> null
                else -> null
            }
        }

        val observedCookies = mutableListOf<Pair<String, String?>>()
        val testClient = HttpClients.playback("https://media.example.com/private/start").newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                observedCookies += req.url.toString() to req.header("Cookie")
                if (req.url.encodedPath == "/private/start") {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(302)
                        .message("Found")
                        .header("Location", "https://media.example.com/public/video.mp4")
                        .body(ByteArray(0).toResponseBody("text/plain".toMediaType()))
                        .build()
                } else {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("ok".toResponseBody("video/mp4".toMediaType()))
                        .build()
                }
            }
            .build()

        val initial = Request.Builder()
            .url("https://media.example.com/private/start")
            .header("Cookie", "stale=should-be-stripped")
            .build()

        testClient.newCall(initial).execute().use { response ->
            assertEquals(200, response.code)
        }

        // Initial hop received /private/ cookie; redirect hop did NOT carry private cookie to /public/
        assertEquals(
            listOf(
                "https://media.example.com/private/start" to "sid=private-token",
                "https://media.example.com/public/video.mp4" to null,
            ),
            observedCookies,
        )
        // Exactly one lookup per uncached hop (no duplicate lookup from a trailing interceptor)
        assertEquals(1, lookupCounts["https://media.example.com/private/start"])
        assertEquals(1, lookupCounts["https://media.example.com/public/video.mp4"])

        // Each segment path gets its own cookie lookup.
        val segReq = Request.Builder()
            .url("https://media.example.com/public/seg001.ts")
            .build()
        testClient.newCall(segReq).execute().use { response ->
            assertEquals(200, response.code)
        }
        assertEquals(1, lookupCounts["https://media.example.com/public/seg001.ts"])
    }

    @Test
    fun previewPlaybackKeyIgnoresNonPlaybackMetadataAndCookieHeader() {
        val base = ExtractedVideo(
            title = "Initial Title",
            directUrl = "https://cdn.example.com/video.mp4",
            pageUrl = "https://example.com/post/1",
            platform = "Example",
            engine = "test",
            ext = "mp4",
            thumbnailUrl = "https://cdn.example.com/thumb1.jpg",
            headers = mapOf(
                "Referer" to "https://example.com/",
                "Cookie" to "session=abc",
            ),
            filesizeBytes = 1024L,
        )

        val updatedMetadata = base.copy(
            title = "Updated Title",
            filesizeBytes = 2048L,
            thumbnailUrl = "https://cdn.example.com/thumb2.jpg",
            pageUrl = "https://example.com/post/2",
            headers = mapOf(
                "Referer" to "https://example.com/",
                "cookie" to "session=xyz",
            ),
        )

        assertEquals(base.toPreviewPlaybackKey(), updatedMetadata.toPreviewPlaybackKey())
        assertFalse(base.toPreviewPlaybackKey().headers.keys.any { it.equals("Cookie", ignoreCase = true) })

        // Changing directUrl, isHls, or non-Cookie header must change the playback key
        assertNotEquals(base.toPreviewPlaybackKey(), base.copy(directUrl = "https://cdn.example.com/other.mp4").toPreviewPlaybackKey())
        assertNotEquals(base.toPreviewPlaybackKey(), base.copy(ext = "m3u8").toPreviewPlaybackKey())
        assertNotEquals(base.toPreviewPlaybackKey(), base.copy(ext = "mpd").toPreviewPlaybackKey())
        assertNotEquals(
            base.toPreviewPlaybackKey(),
            base.copy(headers = mapOf("Referer" to "https://other.example.com/")).toPreviewPlaybackKey(),
        )
    }

    @Test
    fun benchmarkPlaybackClientIsRemovedFromHttpClients() {
        val methodNames = HttpClients::class.java.declaredMethods.map { it.name }
        val fieldNames = HttpClients::class.java.declaredFields.map { it.name }
        assertFalse(
            "Expected HttpClients.benchmarkPlayback getter to be removed",
            methodNames.any { it.contains("benchmarkPlayback", ignoreCase = true) },
        )
        assertFalse(
            "Expected HttpClients.benchmarkPlayback field to be removed",
            fieldNames.any { it.contains("benchmarkPlayback", ignoreCase = true) },
        )
    }

    @Test
    fun previewStartupTraceFinishClosesOnceAndAbortNeverClosesSection() {
        val began = mutableListOf<Pair<String, Int>>()
        val ended = mutableListOf<Pair<String, Int>>()

        val finishedTrace = PreviewStartupTrace(
            beginSection = { name, cookie -> began += name to cookie },
            endSection = { name, cookie -> ended += name to cookie },
        )
        assertEquals(1, began.size)
        assertEquals(PREVIEW_TRACE_SECTION, began[0].first)
        finishedTrace.finish()
        finishedTrace.finish()
        finishedTrace.abort()
        assertEquals(listOf(began[0]), ended)

        began.clear()
        ended.clear()

        val abortedTrace = PreviewStartupTrace(
            beginSection = { name, cookie -> began += name to cookie },
            endSection = { name, cookie -> ended += name to cookie },
        )
        assertEquals(1, began.size)
        assertEquals(PREVIEW_TRACE_SECTION, began[0].first)
        abortedTrace.abort()
        abortedTrace.finish()
        assertTrue("abort() must not call Trace.endAsyncSection for preview_tap_to_first_frame", ended.isEmpty())
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> readField(target: Any, name: String): T {
        val field = DefaultLoadControl::class.java.getDeclaredField(name)
        field.isAccessible = true
        return field.get(target) as T
    }
}
