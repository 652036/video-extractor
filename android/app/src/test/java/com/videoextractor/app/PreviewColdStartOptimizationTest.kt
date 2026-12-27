package com.videoextractor.app

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.core.PlaybackCookieInterceptor
import com.videoextractor.app.core.PolicyRedirectInterceptor
import com.videoextractor.app.engine.AudioSource
import com.videoextractor.app.model.ExtractedVideo
import com.videoextractor.app.ui.AUDIO_PREVIEW_ERROR_STATUS
import com.videoextractor.app.ui.AudioPreviewController
import com.videoextractor.app.ui.AudioPreviewPlayer
import com.videoextractor.app.ui.PREVIEW_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS
import com.videoextractor.app.ui.PREVIEW_BUFFER_FOR_PLAYBACK_MS
import com.videoextractor.app.ui.PREVIEW_MAX_BUFFER_MS
import com.videoextractor.app.ui.PREVIEW_MIN_BUFFER_MS
import com.videoextractor.app.ui.PREVIEW_TRACE_SECTION
import com.videoextractor.app.ui.PreviewStartupTrace
import com.videoextractor.app.ui.buildPreviewLoadControl
import com.videoextractor.app.ui.toPreviewPlaybackKey
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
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
import java.net.Proxy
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
        assertEquals(Proxy.NO_PROXY, playback.proxy)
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
    fun playbackCallFactoryDefersConstructionUntilNewCallAndSharesWarmPool() {
        val mediaUrl = "https://media.example.com/private/start"
        val creations = AtomicInteger(0)
        var resolvedClient: OkHttpClient? = null

        val callFactory = HttpClients.playbackCallFactory(mediaUrl) { url ->
            creations.incrementAndGet()
            HttpClients.playback(url).also { resolvedClient = it }
        }
        // Constructing OkHttpDataSource.Factory must not eagerly construct OkHttpClient.
        OkHttpDataSource.Factory(callFactory)
        assertEquals(0, creations.get())
        assertNull(resolvedClient)

        val req = Request.Builder().url(mediaUrl).build()
        val firstCall = callFactory.newCall(req)
        assertEquals(1, creations.get())
        val client = requireNotNull(resolvedClient)
        assertSame(HttpClients.default.connectionPool, client.connectionPool)
        assertSame(HttpClients.default.dispatcher, client.dispatcher)
        assertEquals(30_000, client.readTimeoutMillis)
        assertEquals(mediaUrl, firstCall.request().url.toString())

        // Subsequent newCall() invocations reuse the lazily resolved client.
        callFactory.newCall(req)
        assertEquals(1, creations.get())

        // Default 1-arg playbackCallFactory also produces valid calls without throwing.
        val defaultFactory = HttpClients.playbackCallFactory(mediaUrl)
        OkHttpDataSource.Factory(defaultFactory)
        assertEquals(mediaUrl, defaultFactory.newCall(req).request().url.toString())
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
    fun previewStartupTraceBalancesFinishAndAbortExactlyOnce() {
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
        assertEquals(listOf(began[0]), ended)
        abortedTrace.abort()
        abortedTrace.finish()
        assertEquals(listOf(began[0]), ended)
    }

    @Test
    fun audioPreviewControllerUsesFastStartLoadControlAndReusesPlayerAcrossPauseResume() {
        val source = sampleAudioSource("https://cdn.example.com/audio/sample.m4a")
        val createdPlayers = mutableListOf<FakeAudioPreviewPlayer>()
        val capturedLoadControls = mutableListOf<LoadControl>()
        var isPlaying = false
        val errors = mutableListOf<String>()

        val controller = AudioPreviewController(
            onPlayingChanged = { isPlaying = it },
            onError = { errors += it },
            playerFactory = { _, loadControl ->
                capturedLoadControls += loadControl
                FakeAudioPreviewPlayer().also { createdPlayers += it }
            },
        )

        // First toggle creates one player with buildPreviewLoadControl() thresholds.
        controller.toggle(source)
        assertTrue(isPlaying)
        assertTrue(errors.isEmpty())
        assertEquals(1, createdPlayers.size)
        assertEquals(1, capturedLoadControls.size)

        val loadControl = capturedLoadControls.single() as DefaultLoadControl
        assertEquals(PREVIEW_MIN_BUFFER_MS * 1_000L, readField<Long>(loadControl, "minBufferUs"))
        assertEquals(PREVIEW_MAX_BUFFER_MS * 1_000L, readField<Long>(loadControl, "maxBufferUs"))
        assertEquals(PREVIEW_BUFFER_FOR_PLAYBACK_MS * 1_000L, readField<Long>(loadControl, "bufferForPlaybackUs"))
        assertEquals(
            PREVIEW_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS * 1_000L,
            readField<Long>(loadControl, "bufferForPlaybackAfterRebufferUs"),
        )
        assertTrue(readField<Boolean>(loadControl, "prioritizeTimeOverSizeThresholds"))

        val player = createdPlayers.single()
        assertEquals(listOf(source.url), player.mediaUrls)
        assertEquals(1, player.prepareCount)
        assertTrue(player.playWhenReady)
        assertEquals(0, player.releaseCount)

        // Second toggle pauses instead of releasing.
        controller.toggle(source)
        assertFalse(isPlaying)
        assertEquals(1, player.pauseCount)
        assertEquals(0, player.releaseCount)
        assertFalse(player.playWhenReady)

        // Third toggle resumes the same prepared player without seeking to 0.
        controller.toggle(source)
        assertTrue(isPlaying)
        assertEquals(1, createdPlayers.size)
        assertEquals(1, player.prepareCount)
        assertEquals(0, player.releaseCount)
        assertTrue(player.seekPositions.isEmpty())
        assertTrue(player.playWhenReady)
    }

    @Test
    fun audioPreviewReplacesPlayerIfRequestHeadersChangeForTheSameUrl() {
        val source = sampleAudioSource("https://cdn.example.com/audio/sample.m4a")
        val players = mutableListOf<FakeAudioPreviewPlayer>()
        val controller = AudioPreviewController(
            onPlayingChanged = {},
            onError = { error(it) },
            playerFactory = { _, _ -> FakeAudioPreviewPlayer().also { players += it } },
        )
        controller.toggle(source)
        controller.toggle(source)
        controller.toggle(source.copy(headers = mapOf("Referer" to "https://other.example.com/")))
        assertEquals(2, players.size)
        assertEquals(1, players.first().releaseCount)
        assertTrue(players.last().playWhenReady)
        controller.release()
    }

    @Test
    fun audioPreviewControllerSeeksToZeroAndReusesPlayerAfterStateEnded() {
        val source = sampleAudioSource("https://cdn.example.com/audio/ended.m4a")
        val createdPlayers = mutableListOf<FakeAudioPreviewPlayer>()
        var isPlaying = false

        val controller = AudioPreviewController(
            onPlayingChanged = { isPlaying = it },
            onError = { error("Unexpected error: $it") },
            playerFactory = { _, _ -> FakeAudioPreviewPlayer().also { createdPlayers += it } },
        )

        controller.toggle(source)
        val player = createdPlayers.single()
        assertTrue(isPlaying)

        // Reaching STATE_ENDED sets playing = false while keeping the player alive.
        player.emitPlaybackState(Player.STATE_ENDED)
        assertFalse(isPlaying)
        assertEquals(0, player.releaseCount)

        // Replaying seeks to 0L before resuming the same player instance.
        controller.toggle(source)
        assertTrue(isPlaying)
        assertEquals(1, createdPlayers.size)
        assertEquals(listOf(0L), player.seekPositions)
        assertTrue(player.playWhenReady)
        assertEquals(0, player.releaseCount)
        assertEquals(listOf("seekTo(0)", "playWhenReady=true"), player.events.takeLast(2))
    }

    @Test
    fun audioPreviewControllerReleasesOnErrorAndRebuildsOnNextPlay() {
        val source = sampleAudioSource("https://cdn.example.com/audio/error.m4a")
        val createdPlayers = mutableListOf<FakeAudioPreviewPlayer>()
        var isPlaying = false
        val errors = mutableListOf<String>()

        val controller = AudioPreviewController(
            onPlayingChanged = { isPlaying = it },
            onError = { errors += it },
            playerFactory = { _, _ -> FakeAudioPreviewPlayer().also { createdPlayers += it } },
        )

        controller.toggle(source)
        val firstPlayer = createdPlayers.single()
        assertTrue(isPlaying)

        // Mid-stream error releases and clears the player and reports error status.
        firstPlayer.emitError(
            PlaybackException("stream failed", null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED),
        )
        assertFalse(isPlaying)
        assertEquals(1, firstPlayer.releaseCount)
        assertEquals(listOf(AUDIO_PREVIEW_ERROR_STATUS), errors)

        // Next play tap allocates a fresh player cleanly.
        controller.toggle(source)
        assertTrue(isPlaying)
        assertEquals(2, createdPlayers.size)
        val secondPlayer = createdPlayers[1]
        assertNotSame(firstPlayer, secondPlayer)
        assertEquals(1, secondPlayer.prepareCount)
        assertTrue(secondPlayer.playWhenReady)

        // Stale callbacks from the released first player do not affect the active second player.
        firstPlayer.emitPlaybackState(Player.STATE_ENDED)
        firstPlayer.emitError(
            PlaybackException("stale error", null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED),
        )
        assertTrue(isPlaying)
        assertEquals(0, secondPlayer.releaseCount)
        assertEquals(1, errors.size)
    }

    @Test
    fun audioPreviewControllerReleasesAndResetsPlayingOnDispose() {
        val source = sampleAudioSource("https://cdn.example.com/audio/dispose.m4a")
        val createdPlayers = mutableListOf<FakeAudioPreviewPlayer>()
        var isPlaying = false

        val controller = AudioPreviewController(
            onPlayingChanged = { isPlaying = it },
            onError = { error("Unexpected error: $it") },
            playerFactory = { _, _ -> FakeAudioPreviewPlayer().also { createdPlayers += it } },
        )

        controller.toggle(source)
        val firstPlayer = createdPlayers.single()
        assertTrue(isPlaying)

        // Simulates DisposableEffect(input) onDispose when input changes or dialog closes.
        controller.release()
        assertFalse(isPlaying)
        assertEquals(1, firstPlayer.releaseCount)

        // Calling toggle after disposal builds a new player.
        controller.toggle(source)
        assertTrue(isPlaying)
        assertEquals(2, createdPlayers.size)
    }

    @Test
    fun audioPreviewControllerReportsErrorAndResetsStateWhenPlayerCreationFails() {
        val source = sampleAudioSource("https://cdn.example.com/audio/fail.m4a")
        var isPlaying = false
        val errors = mutableListOf<String>()

        val controller = AudioPreviewController(
            onPlayingChanged = { isPlaying = it },
            onError = { errors += it },
            playerFactory = { _, _ -> throw IllegalStateException("decoder init failed") },
        )

        controller.toggle(source)
        assertFalse(isPlaying)
        assertEquals(listOf(AUDIO_PREVIEW_ERROR_STATUS), errors)
    }

    private fun sampleAudioSource(url: String) = AudioSource(
        title = "Sample Audio",
        url = url,
        pageUrl = "https://example.com/post/audio",
        platform = "Test",
        engine = "test",
        extension = "m4a",
        mime = "audio/mp4",
        isAudioOnly = true,
    )

    private class FakeAudioPreviewPlayer : AudioPreviewPlayer {
        private val listeners = mutableListOf<Player.Listener>()
        val mediaUrls = mutableListOf<String>()
        val seekPositions = mutableListOf<Long>()
        val events = mutableListOf<String>()
        var prepareCount = 0
        var pauseCount = 0
        var releaseCount = 0

        override var playbackState: Int = Player.STATE_READY
        override var playWhenReady: Boolean = false
            set(value) {
                field = value
                events += "playWhenReady=$value"
            }

        override fun setMediaUrl(url: String) {
            mediaUrls += url
            events += "setMediaUrl($url)"
        }

        override fun prepare() {
            prepareCount += 1
            events += "prepare"
        }

        override fun pause() {
            pauseCount += 1
            playWhenReady = false
            events += "pause"
        }

        override fun seekTo(positionMs: Long) {
            seekPositions += positionMs
            events += "seekTo($positionMs)"
        }

        override fun release() {
            releaseCount += 1
            events += "release"
        }

        override fun addListener(listener: Player.Listener) {
            listeners += listener
        }

        fun emitPlaybackState(state: Int) {
            playbackState = state
            listeners.toList().forEach { it.onPlaybackStateChanged(state) }
        }

        fun emitError(error: PlaybackException) {
            listeners.toList().forEach { it.onPlayerError(error) }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> readField(target: Any, name: String): T {
        val field = DefaultLoadControl::class.java.getDeclaredField(name)
        field.isAccessible = true
        return field.get(target) as T
    }
}
