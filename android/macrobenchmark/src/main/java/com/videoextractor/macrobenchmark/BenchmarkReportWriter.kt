package com.videoextractor.macrobenchmark

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.core.content.pm.PackageInfoCompat
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import java.io.File
import kotlin.math.ceil

/**
 * Emits a structured JSON + instrumentation status report containing format, Android OS version,
 * device model, APK version metadata, build fingerprint, build variant, sample count, and
 * Perfetto-derived latency percentiles.
 */
internal object BenchmarkReportWriter {
    private const val TAG = "PreviewBenchmarkReport"
    const val MEASUREMENT_SOURCE_PERFETTO = "perfetto_trace_section"

    data class Report(
        val format: String,
        val androidOsVersion: String,
        val androidSdkInt: Int,
        val deviceManufacturer: String,
        val deviceModel: String,
        val apkVersionName: String,
        val apkVersionCode: Long,
        val buildFingerprint: String,
        val buildVariant: String,
        val targetPackage: String,
        val traceSection: String,
        val measurementSource: String,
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
            put("apk_version_name", apkVersionName)
            put("apk_version_code", apkVersionCode)
            put("build_fingerprint", buildFingerprint)
            put("build_variant", buildVariant)
            put("target_package", targetPackage)
            put("trace_section", traceSection)
            put("measurement_source", measurementSource)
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

    private fun queryTargetPackageInfo(packageManager: PackageManager, targetPackage: String): PackageInfo? =
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(targetPackage, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(targetPackage, 0)
            }
        }.getOrNull()

    private fun resolveBuildVariant(targetPackage: String, packageInfo: PackageInfo?): String = when {
        targetPackage.endsWith(".benchmark") -> "benchmark"
        ((packageInfo?.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_DEBUGGABLE) != 0 -> "debug"
        else -> "release"
    }

    fun emit(
        format: String,
        targetPackage: String,
        traceSection: String,
        samplesMs: List<Double>,
        buildVariant: String? = null,
        measurementSource: String = MEASUREMENT_SOURCE_PERFETTO,
    ): Report {
        val sorted = samplesMs.sorted()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val packageInfo = queryTargetPackageInfo(instrumentation.context.packageManager, targetPackage)
        val resolvedVariant = buildVariant ?: resolveBuildVariant(targetPackage, packageInfo)
        val report = Report(
            format = format,
            androidOsVersion = Build.VERSION.RELEASE ?: "unknown",
            androidSdkInt = Build.VERSION.SDK_INT,
            deviceManufacturer = Build.MANUFACTURER ?: "unknown",
            deviceModel = Build.MODEL ?: "unknown",
            apkVersionName = packageInfo?.versionName ?: "unknown",
            apkVersionCode = packageInfo?.let(PackageInfoCompat::getLongVersionCode) ?: -1L,
            buildFingerprint = Build.FINGERPRINT ?: "unknown",
            buildVariant = resolvedVariant,
            targetPackage = targetPackage,
            traceSection = traceSection,
            measurementSource = measurementSource,
            sampleCount = sorted.size,
            p50Ms = percentile(sorted, 50.0),
            p95Ms = percentile(sorted, 95.0),
            minMs = sorted.firstOrNull() ?: 0.0,
            maxMs = sorted.lastOrNull() ?: 0.0,
        )

        val jsonText = report.toJson().toString(2)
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
                putString("preview_benchmark_apk_version_name", report.apkVersionName)
                putLong("preview_benchmark_apk_version_code", report.apkVersionCode)
                putString("preview_benchmark_build_fingerprint", report.buildFingerprint)
                putString("preview_benchmark_build_variant", report.buildVariant)
                putString("preview_benchmark_measurement_source", report.measurementSource)
                putInt("preview_benchmark_sample_count", report.sampleCount)
                putDouble("preview_benchmark_p50_ms", report.p50Ms)
                putDouble("preview_benchmark_p95_ms", report.p95Ms)
                putString("preview_benchmark_report_path", outFile.absolutePath)
                putString("preview_benchmark_report_json", report.toJson().toString())
            },
        )
        return report
    }
}
