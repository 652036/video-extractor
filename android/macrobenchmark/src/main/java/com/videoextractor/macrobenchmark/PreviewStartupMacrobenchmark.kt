package com.videoextractor.macrobenchmark

import android.content.Intent
import android.os.SystemClock
import androidx.benchmark.macro.ExperimentalMetricApi
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.TraceSectionMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import org.junit.AfterClass
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalMetricApi::class)
@RunWith(AndroidJUnit4::class)
class PreviewStartupMacrobenchmark {
    @get:Rule
    val benchmarkRule = MacrobenchmarkRule()

    @Test
    fun previewStartupColdMp4720p() {
        runPreviewBenchmark(
            format = "mp4_720p",
            fixturePath = LocalFixtureServer.MP4_PATH,
            fixtureExt = "mp4",
            fixtureTitle = "Benchmark 720p MP4",
        )
    }

    @Test
    fun previewStartupColdHls720p() {
        runPreviewBenchmark(
            format = "hls_720p",
            fixturePath = LocalFixtureServer.HLS_MANIFEST_PATH,
            fixtureExt = "m3u8",
            fixtureTitle = "Benchmark 720p HLS",
        )
    }

    private fun runPreviewBenchmark(
        format: String,
        fixturePath: String,
        fixtureExt: String,
        fixtureTitle: String,
    ) {
        val fixtureUrl = fixtureServer.urlFor(fixturePath)
        val fixtureSize = fixtureServer.sizeOf(fixturePath)
        val samplesMs = mutableListOf<Double>()

        benchmarkRule.measureRepeated(
            packageName = TARGET_PACKAGE,
            metrics = listOf(
                TraceSectionMetric(
                    sectionName = TRACE_SECTION_NAME,
                    mode = TraceSectionMetric.Mode.First,
                ),
            ),
            iterations = ITERATIONS,
            startupMode = StartupMode.COLD,
            setupBlock = {
                pressHome()
                val intent = Intent(Intent.ACTION_MAIN).apply {
                    setClassName(TARGET_PACKAGE, TARGET_ACTIVITY)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    putExtra(EXTRA_FIXTURE_URL, fixtureUrl)
                    putExtra(EXTRA_FIXTURE_TITLE, fixtureTitle)
                    putExtra(EXTRA_FIXTURE_EXT, fixtureExt)
                    if (fixtureSize > 0L) {
                        putExtra(EXTRA_FIXTURE_SIZE_BYTES, fixtureSize)
                    }
                }
                startActivityAndWait(intent)
                val button = findPreviewButtonWithScroll()
                assertNotNull("Expected preview_play_button to be visible for $format", button)
            },
        ) {
            val button = findPreviewButtonWithScroll()
            assertNotNull("preview_play_button disappeared before tap for $format", button)

            val tapStartNs = SystemClock.elapsedRealtimeNanos()
            button!!.click()

            val rendered = device.wait(
                Until.hasObject(By.res(VIDEO_PREVIEW_PLAYER_TAG).desc(PREVIEW_FIRST_FRAME_DESC)),
                FIRST_FRAME_TIMEOUT_MS,
            )
            val elapsedMs = (SystemClock.elapsedRealtimeNanos() - tapStartNs) / 1_000_000.0
            assertTrue("Timed out waiting for first frame on $format after ${elapsedMs}ms", rendered)
            samplesMs.add(elapsedMs)
        }

        val report = BenchmarkReportWriter.emit(
            format = format,
            targetPackage = TARGET_PACKAGE,
            traceSection = TRACE_SECTION_NAME,
            samplesMs = samplesMs,
        )
        assertTrue("Expected at least $ITERATIONS samples, got ${report.sampleCount}", report.sampleCount >= ITERATIONS)
    }

    private fun androidx.benchmark.macro.MacrobenchmarkScope.findPreviewButtonWithScroll() =
        device.wait(Until.findObject(By.res(PREVIEW_PLAY_BUTTON_TAG)), 5_000L) ?: run {
            val w = device.displayWidth
            val h = device.displayHeight
            device.swipe(w / 2, (h * 0.78f).toInt(), w / 2, (h * 0.25f).toInt(), 12)
            device.wait(Until.findObject(By.res(PREVIEW_PLAY_BUTTON_TAG)), 5_000L)
        }

    companion object {
        private const val TARGET_PACKAGE = "com.videoextractor.app"
        private const val TARGET_ACTIVITY = "com.videoextractor.app.MainActivity"
        private const val TRACE_SECTION_NAME = "preview_tap_to_first_frame"
        private const val PREVIEW_PLAY_BUTTON_TAG = "preview_play_button"
        private const val VIDEO_PREVIEW_PLAYER_TAG = "video_preview_player"
        private const val PREVIEW_FIRST_FRAME_DESC = "preview_first_frame_rendered"
        private const val EXTRA_FIXTURE_URL = "com.videoextractor.app.benchmark.FIXTURE_URL"
        private const val EXTRA_FIXTURE_TITLE = "com.videoextractor.app.benchmark.FIXTURE_TITLE"
        private const val EXTRA_FIXTURE_EXT = "com.videoextractor.app.benchmark.FIXTURE_EXT"
        private const val EXTRA_FIXTURE_SIZE_BYTES = "com.videoextractor.app.benchmark.FIXTURE_SIZE_BYTES"
        private const val ITERATIONS = 30
        private const val FIRST_FRAME_TIMEOUT_MS = 15_000L

        private lateinit var fixtureServer: LocalFixtureServer

        @JvmStatic
        @BeforeClass
        fun startFixtureServer() {
            val assets = InstrumentationRegistry.getInstrumentation().context.assets
            fixtureServer = LocalFixtureServer(assets).also { it.start() }
        }

        @JvmStatic
        @AfterClass
        fun stopFixtureServer() {
            if (::fixtureServer.isInitialized) {
                fixtureServer.close()
            }
        }
    }
}
