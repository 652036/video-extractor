package com.videoextractor.macrobenchmark

import android.content.Intent
import androidx.benchmark.macro.ExperimentalMetricApi
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.TraceMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.benchmark.perfetto.ExperimentalPerfettoTraceProcessorApi
import androidx.benchmark.perfetto.PerfettoTraceProcessor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.regex.Pattern

@OptIn(ExperimentalMetricApi::class, ExperimentalPerfettoTraceProcessorApi::class)
internal class PreviewStartupTraceMetric(
    private val sectionName: String,
    private val onSampleCaptured: (Double) -> Unit,
) : TraceMetric() {
    override fun getMeasurements(
        captureInfo: CaptureInfo,
        traceSession: PerfettoTraceProcessor.Session,
    ): List<Measurement> {
        // A retry can also close a cancelled trace; do not report an ambiguous sample.
        val slice = traceSession
            .querySlices(sectionName, packageName = captureInfo.targetPackageName)
            .singleOrNull()?.takeIf { it.dur >= 0L }
            ?: return emptyList()
        val durationMs = slice.dur / 1_000_000.0
        onSampleCaptured(durationMs)
        return listOf(Measurement("${sectionName}Ms", durationMs))
    }
}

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
        )
    }

    @Test
    fun previewStartupColdHls720p() {
        runPreviewBenchmark(
            format = "hls_720p",
            fixturePath = LocalFixtureServer.HLS_MANIFEST_PATH,
        )
    }

    private fun runPreviewBenchmark(
        format: String,
        fixturePath: String,
    ) {
        val fixtureUrl = fixtureServer.urlFor(fixturePath)
        val samplesMs = mutableListOf<Double>()
        val traceMetric = PreviewStartupTraceMetric(
            sectionName = TRACE_SECTION_NAME,
            onSampleCaptured = { durationMs -> samplesMs.add(durationMs) },
        )

        benchmarkRule.measureRepeated(
            packageName = TARGET_PACKAGE,
            metrics = listOf(traceMetric),
            iterations = ITERATIONS,
            startupMode = StartupMode.COLD,
            setupBlock = {
                pressHome()
                val intent = Intent(ACTION_FIXTURE).apply {
                    setClassName(TARGET_PACKAGE, TARGET_ACTIVITY)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    putExtra(EXTRA_FIXTURE_URL, fixtureUrl)
                }
                startActivityAndWait(intent)
                val button = findPreviewButtonWithScroll()
                assertNotNull("Expected preview_play_button to be visible for $format", button)
            },
        ) {
            val button = findPreviewButtonWithScroll()
            assertNotNull("preview_play_button disappeared before tap for $format", button)

            button!!.click()

            // Wait strictly as a synchronization barrier for either first-frame rendering or a player error.
            val playerNode = device.wait(
                Until.findObject(By.res(VIDEO_PREVIEW_PLAYER_TAG).desc(PREVIEW_TERMINAL_STATE_PATTERN)),
                FIRST_FRAME_TIMEOUT_MS,
            )
            assertNotNull(
                "Timed out waiting for first frame on $format after ${FIRST_FRAME_TIMEOUT_MS}ms",
                playerNode,
            )
            val description = playerNode!!.contentDescription.orEmpty()
            if (description.startsWith(PREVIEW_PLAYBACK_ERROR_DESC)) {
                fail("Playback error during $format benchmark: $description")
            }
            assertEquals(
                "Expected first frame rendered on $format, got '$description'",
                PREVIEW_FIRST_FRAME_DESC,
                description,
            )
        }

        val report = BenchmarkReportWriter.emit(
            format = format,
            targetPackage = TARGET_PACKAGE,
            traceSection = TRACE_SECTION_NAME,
            samplesMs = samplesMs,
        )
        assertTrue(
            "Expected at least $ITERATIONS Perfetto samples for $format, got ${report.sampleCount}",
            report.sampleCount >= ITERATIONS,
        )
        assertTrue(
            "Expected $format p95 <= ${P95_TARGET_MS}ms, got ${report.p95Ms}ms",
            report.p95Ms <= P95_TARGET_MS,
        )
    }

    private fun androidx.benchmark.macro.MacrobenchmarkScope.findPreviewButtonWithScroll() =
        device.wait(Until.findObject(By.res(PREVIEW_PLAY_BUTTON_TAG)), 5_000L) ?: run {
            val w = device.displayWidth
            val h = device.displayHeight
            device.swipe(w / 2, (h * 0.78f).toInt(), w / 2, (h * 0.25f).toInt(), 12)
            device.wait(Until.findObject(By.res(PREVIEW_PLAY_BUTTON_TAG)), 5_000L)
        }

    companion object {
        private const val TARGET_PACKAGE = "com.videoextractor.app.benchmark"
        private const val TARGET_ACTIVITY = "com.videoextractor.app.MainActivity"
        private const val TRACE_SECTION_NAME = "preview_tap_to_first_frame"
        private const val PREVIEW_PLAY_BUTTON_TAG = "preview_play_button"
        private const val VIDEO_PREVIEW_PLAYER_TAG = "video_preview_player"
        private const val PREVIEW_FIRST_FRAME_DESC = "preview_first_frame_rendered"
        private const val PREVIEW_PLAYBACK_ERROR_DESC = "preview_playback_error"
        private val PREVIEW_TERMINAL_STATE_PATTERN: Pattern = Pattern.compile(
            "^(${Pattern.quote(PREVIEW_FIRST_FRAME_DESC)}|${Pattern.quote(PREVIEW_PLAYBACK_ERROR_DESC)}.*)$",
            Pattern.DOTALL,
        )
        private const val ACTION_FIXTURE = "com.videoextractor.app.benchmark.PREVIEW_FIXTURE"
        private const val EXTRA_FIXTURE_URL = "com.videoextractor.app.benchmark.FIXTURE_URL"
        private const val ITERATIONS = 30
        private const val FIRST_FRAME_TIMEOUT_MS = 15_000L
        private const val P95_TARGET_MS = 2500.0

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
