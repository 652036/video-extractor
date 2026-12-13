package com.videoextractor.app.a11y

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.videoextractor.app.DebugA11yFixtureIntent
import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.model.DownloadState
import com.videoextractor.app.model.ExtractResult
import com.videoextractor.app.ui.ExtractorViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DebugA11yFixtureIntentTest {

    private fun createViewModel(): ExtractorViewModel {
        val app = ApplicationProvider.getApplicationContext<Application>()
        return ExtractorViewModel(app)
    }

    @Test
    fun rejectsNonLoopbackFixtureUrls() {
        val vm = createViewModel()
        val badIntent = Intent(DebugA11yFixtureIntent.ACTION_A11Y_FIXTURE).apply {
            putExtra(DebugA11yFixtureIntent.EXTRA_STATE, DebugA11yFixtureIntent.STATE_FLOW2_PREVIEW)
            putExtra(DebugA11yFixtureIntent.EXTRA_FIXTURE_URL, "https://example.com/fixtures/sample_720p.mp4")
        }
        assertFalse(DebugA11yFixtureIntent.apply(badIntent, vm))
    }

    @Test
    fun appliesAllFixtureStatesOffline() {
        val vm = createViewModel()

        // Flow 1 error
        val errIntent = Intent(DebugA11yFixtureIntent.ACTION_A11Y_FIXTURE).apply {
            putExtra(DebugA11yFixtureIntent.EXTRA_STATE, DebugA11yFixtureIntent.STATE_FLOW1_ERROR)
        }
        assertTrue(DebugA11yFixtureIntent.apply(errIntent, vm))
        assertTrue(vm.state.value.result is ExtractResult.Failure)

        // Flow 2 preview with validated loopback URL
        val loopbackUrl = "http://127.0.0.1:18080${HttpClients.BENCHMARK_MP4_PATH}"
        val previewIntent = Intent(DebugA11yFixtureIntent.ACTION_A11Y_FIXTURE).apply {
            putExtra(DebugA11yFixtureIntent.EXTRA_STATE, DebugA11yFixtureIntent.STATE_FLOW2_PREVIEW)
            putExtra(DebugA11yFixtureIntent.EXTRA_FIXTURE_URL, loopbackUrl)
            putExtra(DebugA11yFixtureIntent.EXTRA_PREVIEW_ENABLED, true)
        }
        assertTrue(DebugA11yFixtureIntent.apply(previewIntent, vm))
        val previewResult = vm.state.value.result as ExtractResult.Success
        assertEquals(loopbackUrl, previewResult.video.directUrl)
        assertEquals("local-fixture", previewResult.video.engine)
        assertTrue(vm.state.value.previewEnabled)

        // Flow 3 downloading
        val dlIntent = Intent(DebugA11yFixtureIntent.ACTION_A11Y_FIXTURE).apply {
            putExtra(DebugA11yFixtureIntent.EXTRA_STATE, DebugA11yFixtureIntent.STATE_FLOW3_DOWNLOADING)
        }
        assertTrue(DebugA11yFixtureIntent.apply(dlIntent, vm))
        assertTrue(vm.state.value.downloadState is DownloadState.Downloading)

        // Flow 3 cancelled
        val cancelIntent = Intent(DebugA11yFixtureIntent.ACTION_A11Y_FIXTURE).apply {
            putExtra(DebugA11yFixtureIntent.EXTRA_STATE, DebugA11yFixtureIntent.STATE_FLOW3_CANCELLED)
        }
        assertTrue(DebugA11yFixtureIntent.apply(cancelIntent, vm))
        assertTrue(vm.state.value.downloadState is DownloadState.Cancelled)
    }
}
