@file:Suppress("DEPRECATION")

package com.videoextractor.app

import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import coil.Coil
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.memory.MemoryCache
import coil.request.ErrorResult
import coil.request.ImageRequest
import coil.request.ImageResult
import com.videoextractor.app.core.BlockedUrlException
import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.model.ExtractResult
import com.videoextractor.app.model.ExtractedVideo
import com.videoextractor.app.ui.ExtractorUiState
import com.videoextractor.app.ui.MainScreenContent
import com.videoextractor.app.ui.VideoExtractorTheme
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowConnectivityManager
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h915dp")
class SharedCoilImageLoaderTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var app: VideoExtractorApp
    private lateinit var connectivityManager: ConnectivityManager
    private lateinit var shadowConnectivity: ShadowConnectivityManager
    private var originalNetworkInfo: NetworkInfo? = null
    private var activeVpnNetwork: Network? = null

    @Before
    fun setUp() {
        Coil.reset()
        app = ApplicationProvider.getApplicationContext()
        connectivityManager = app.getSystemService(ConnectivityManager::class.java)
        shadowConnectivity = Shadow.extract(connectivityManager)
        originalNetworkInfo = connectivityManager.activeNetworkInfo
        activeVpnNetwork = null
        HttpClients.initializeNetworkSelection(app)
    }

    @After
    fun tearDown() {
        deactivateVpnNetwork(activeVpnNetwork)
        clearCachedVpnClients()
        HttpClients.initializeNetworkSelection(app)
        Coil.reset()
    }

    @Test
    fun applicationProvidesSingleSharedImageLoaderInstance() {
        assertTrue(ImageLoaderFactory::class.java.isInstance(app))

        val first = Coil.imageLoader(app)
        val second = Coil.imageLoader(app)

        assertSame(first, second)
    }

    @Test
    fun imageLoaderDefersHttpClientsDefaultEvaluationUntilFetchRuns() {
        val vpn = activateVpnNetwork()
        assertNotSame(vpn, currentBoundVpnNetwork())

        val imageLoader = Coil.imageLoader(app)

        // Creating the shared ImageLoader must not eagerly evaluate HttpClients.default on the main thread.
        assertNotSame(vpn, currentBoundVpnNetwork())

        val disposable = imageLoader.enqueue(
            ImageRequest.Builder(app)
                .data("https://localhost/thumb.jpg")
                .build(),
        )
        val result = awaitImageResult(disposable.job)

        assertTrue("Expected blocked localhost request to fail via PolicyRedirectInterceptor", result is ErrorResult)
        assertTrue(
            "Expected BlockedUrlException from HttpClients.default, got ${(result as ErrorResult).throwable}",
            result.throwable is BlockedUrlException,
        )
        assertSame(vpn, currentBoundVpnNetwork())
    }

    @Test
    fun delegatingCallFactoryFollowsVpnClientSwitches() {
        val imageLoader = Coil.imageLoader(app)
        val callFactory = extractCallFactory(imageLoader)
        val request = Request.Builder().url("https://example.invalid/thumb.jpg").build()

        val directClient = HttpClients.default
        assertSame(directClient, clientForCall(callFactory.newCall(request)))

        val vpn = activateVpnNetwork()
        val vpnClient = HttpClients.default
        assertNotSame(directClient, vpnClient)
        assertSame(vpnClient, clientForCall(callFactory.newCall(request)))
        assertSame(vpn.socketFactory, clientForCall(callFactory.newCall(request)).socketFactory)

        deactivateVpnNetwork(vpn)
        assertSame(directClient, HttpClients.default)
        assertSame(directClient, clientForCall(callFactory.newCall(request)))
    }

    @Test
    fun resultSuccessCardUnmountAndRemountKeepsSharedLoaderWarmWithoutEvaluatingHttpClientsOnMainThread() {
        val vpn = activateVpnNetwork()
        assertNotSame(vpn, currentBoundVpnNetwork())

        val sharedLoader = Coil.imageLoader(app)
        val cacheKey = MemoryCache.Key("test-warm-thumbnail")
        val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        val memoryCache = checkNotNull(sharedLoader.memoryCache)
        memoryCache[cacheKey] = MemoryCache.Value(bitmap)

        var currentResult by mutableStateOf<ExtractResult?>(
            ExtractResult.Success(sampleVideo(thumbnailUrl = null)),
        )

        composeRule.setContent {
            VideoExtractorTheme {
                MainScreenContent(
                    state = ExtractorUiState(result = currentResult),
                )
            }
        }
        composeRule.waitForIdle()

        // Cycle ResultSuccessCard through multiple unmount/remount transitions.
        repeat(3) { index ->
            currentResult = null
            composeRule.waitForIdle()

            assertSame(sharedLoader, Coil.imageLoader(app))
            assertNotNull(
                "MemoryCache entry should survive ResultSuccessCard unmount (cycle $index)",
                memoryCache[cacheKey],
            )
            assertNotSame(vpn, currentBoundVpnNetwork())

            currentResult = ExtractResult.Success(
                sampleVideo(
                    directUrl = "https://cdn.example.invalid/sample-$index.mp4",
                    thumbnailUrl = null,
                ),
            )
            composeRule.waitForIdle()

            assertSame(sharedLoader, Coil.imageLoader(app))
            assertNotNull(
                "MemoryCache entry should survive ResultSuccessCard remount (cycle $index)",
                memoryCache[cacheKey],
            )
            assertNotSame(vpn, currentBoundVpnNetwork())
        }
    }

    private fun activateVpnNetwork(): Network {
        val info = ShadowNetworkInfo.newInstance(
            NetworkInfo.DetailedState.CONNECTED,
            ConnectivityManager.TYPE_VPN,
            0,
            true,
            true,
        )
        shadowConnectivity.setActiveNetworkInfo(info)
        val vpn = checkNotNull(connectivityManager.activeNetwork)
        val caps = ShadowNetworkCapabilities.newInstance()
        Shadow.extract<ShadowNetworkCapabilities>(caps)
            .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowConnectivity.setNetworkCapabilities(vpn, caps)
        // The production selector consumes default-network callbacks. Updating the
        // shadow's active network alone doesn't deliver these events in Robolectric.
        val callbacks = shadowConnectivity.networkCallbacks
        assertTrue("Expected a registered network callback", callbacks.isNotEmpty())
        callbacks.forEach { it.onAvailable(vpn) }
        callbacks.forEach { it.onCapabilitiesChanged(vpn, caps) }
        activeVpnNetwork = vpn
        return vpn
    }

    private fun deactivateVpnNetwork(vpn: Network?) {
        if (vpn != null) {
            shadowConnectivity.networkCallbacks.forEach { it.onLost(vpn) }
        }
        shadowConnectivity.setActiveNetworkInfo(originalNetworkInfo)
        if (activeVpnNetwork == vpn) {
            activeVpnNetwork = null
        }
    }

    private fun clearCachedVpnClients() {
        val field = HttpClients::class.java.getDeclaredField("vpnClients")
        field.isAccessible = true
        field.set(HttpClients, null)
    }
    private fun currentBoundVpnNetwork(): Network? {
        val field = HttpClients::class.java.getDeclaredField("vpnClients")
        field.isAccessible = true
        val pair = field.get(HttpClients) as? Pair<*, *>
        return pair?.first as? Network
    }

    private fun extractCallFactory(imageLoader: ImageLoader): Call.Factory {
        val httpFactory = imageLoader.components.fetcherFactories
            .map { it.first }
            .single { it.javaClass.name == "coil.fetch.HttpUriFetcher\$Factory" }
        val field = httpFactory.javaClass.getDeclaredField("callFactory")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val lazyFactory = field.get(httpFactory) as Lazy<Call.Factory>
        return lazyFactory.value
    }

    private fun clientForCall(call: Call): OkHttpClient {
        val field = call.javaClass.getDeclaredField("client")
        field.isAccessible = true
        return field.get(call) as OkHttpClient
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun awaitImageResult(job: kotlinx.coroutines.Deferred<ImageResult>): ImageResult {
        val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!job.isCompleted && System.nanoTime() < deadlineNanos) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(10)
        }
        ShadowLooper.idleMainLooper()
        assertTrue("Timed out waiting for Coil image request", job.isCompleted)
        return job.getCompleted()
    }

    private fun sampleVideo(
        directUrl: String = "https://cdn.example.invalid/sample.mp4",
        thumbnailUrl: String? = "https://cdn.example.invalid/thumb.jpg",
    ) = ExtractedVideo(
        title = "示例公开视频",
        directUrl = directUrl,
        pageUrl = "https://example.invalid/watch/1",
        platform = "YouTube",
        engine = "direct",
        thumbnailUrl = thumbnailUrl,
        filesizeBytes = 2L * 1024L * 1024L,
    )
}
