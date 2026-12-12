package com.videoextractor.macrobenchmark

import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import java.io.File
import kotlin.math.ceil

/**
 * Emits a structured JSON + instrumentation status report containing format, Android OS version,
 * device model, build variant, sample count, and p95 latency.
 */
internal object BenchmarkReportWriter {
    private const val TAG = "PreviewBenchmarkReport"

    data class Report(
        val format: String,
        val androidOsVersion: String,
        val androidSdkInt: Int,
        val deviceManufacturer: String,
        val deviceModel: String,
        val buildVariant: String,
        val targetPackage: String,
        val traceSection: String,
        val sampleCount: Int,
        val p50Ms: Double,
        val p95Ms: Double,
        val minMs: Double,
        val maxMs: Double,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("format", format)
            put("android_os_version", androidOsVersion)
            put("android_sdk_int", androidSdkInt)
            put("device_manufacturer", deviceManufacturer)
            put("device_model", deviceModel)
            put("build_variant", buildVariant)
            put("target_package", targetPackage)
            put("trace_section", traceSection)
            put("sample_count", sampleCount)
            put("p50_ms", p50Ms)
            put("p95_ms", p95Ms)
            put("min_ms", minMs)
            put("max_ms", maxMs)
        }
    }

    fun percentile(sortedSamples: List<Double>, pct: Double): Double {
        if (sortedSamples.isEmpty()) return 0.0
        val rank = ceil((pct / 100.0) * sortedSamples.size).toInt().coerceIn(1, sortedSamples.size)
        return sortedSamples[rank - 1]
    }

    fun emit(
        format: String,
        targetPackage: String,
        traceSection: String,
        samplesMs: List<Double>,
        buildVariant: String = "benchmark",
    ): Report {
        val sorted = samplesMs.sorted()
        val report = Report(
            format = format,
            androidOsVersion = Build.VERSION.RELEASE ?: "unknown",
            androidSdkInt = Build.VERSION.SDK_INT,
            deviceManufacturer = Build.MANUFACTURER ?: "unknown",
            deviceModel = Build.MODEL ?: "unknown",
            buildVariant = buildVariant,
            targetPackage = targetPackage,
            traceSection = traceSection,
            sampleCount = sorted.size,
            p50Ms = percentile(sorted, 50.0),
            p95Ms = percentile(sorted, 95.0),
            minMs = sorted.firstOrNull() ?: 0.0,
            maxMs = sorted.lastOrNull() ?: 0.0,
        )

        val jsonText = report.toJson().toString(2)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val outDir = instrumentation.context.externalCacheDir ?: instrumentation.context.cacheDir
        val outFile = File(outDir, "preview_startup_report_${format}.json")
        runCatching { outFile.writeText(jsonText) }

        Log.i(TAG, "Benchmark report ($format) saved to ${outFile.absolutePath}:\n$jsonText")
        instrumentation.sendStatus(
            0,
            Bundle().apply {
                putString("preview_benchmark_format", report.format)
                putString("preview_benchmark_os", "${report.androidOsVersion} (API ${report.androidSdkInt})")
                putString("preview_benchmark_device", "${report.deviceManufacturer} ${report.deviceModel}")
                putString("preview_benchmark_build_variant", report.buildVariant)
                putInt("preview_benchmark_sample_count", report.sampleCount)
                putDouble("preview_benchmark_p95_ms", report.p95Ms)
                putString("preview_benchmark_report_path", outFile.absolutePath)
                putString("preview_benchmark_report_json", report.toJson().toString())
            },
        )
        return report
    }
}
