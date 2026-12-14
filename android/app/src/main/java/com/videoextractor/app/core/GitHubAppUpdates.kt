package com.videoextractor.app.core

import com.videoextractor.app.BuildConfig
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject

internal data class AppUpdate(val versionName: String, val downloadUrl: String, val versionCode: Int? = null)

internal object GitHubAppUpdates {
    private const val REPOSITORY = "652036/video-extractor"
    const val RELEASES_URL = "https://github.com/$REPOSITORY/releases"
    private const val APK_NAME = "video-extractor-android.apk"
    private const val BUILD_LABEL_PREFIX = "$APK_NAME (build "
    private const val MAX_RELEASE_BYTES = 256L * 1024
    private val versionPattern = Regex("""v?(\d{1,9})\.(\d{1,9})\.(\d{1,9})""")

    suspend fun check(): AppUpdate? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("https://api.github.com/repos/$REPOSITORY/releases/latest")
            .header("Accept", "application/vnd.github+json")
            .header(HttpClients.NO_POLICY_REDIRECT_HEADER, "1")
            .build()
        val call = HttpClients.default.newCall(request)
        call.timeout().timeout(15, TimeUnit.SECONDS)
        call.execute().use { response ->
            if (!response.isSuccessful) throw IOException("Release lookup failed: ${response.code}")
            val body = response.peekBody(MAX_RELEASE_BYTES + 1)
            if (body.contentLength() > MAX_RELEASE_BYTES) throw IOException("Release response too large")
            parseLatestRelease(JSONObject(body.string()), BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
        }
    }

    internal fun parseLatestRelease(release: JSONObject, installedName: String, installedCode: Int): AppUpdate? {
        val tag = release.optString("tag_name")
        val candidate = versionPattern.matchEntire(tag) ?: throw IOException("Unexpected release tag")
        val installed = versionPattern.matchEntire(installedName) ?: throw IOException("Unexpected installed version")
        if (release.optBoolean("draft") || release.optBoolean("prerelease")) {
            throw IOException("The release is not stable")
        }

        val assets = release.optJSONArray("assets") ?: throw IOException("Release has no APK")
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            if (asset.optString("name") != APK_NAME || asset.optString("state") != "uploaded") continue

            // The release workflow labels the APK with its Android build number. Older releases
            // lack that label, so compare their version tags instead.
            val label = asset.optString("label")
            val code = if (label.startsWith(BUILD_LABEL_PREFIX)) {
                label.removePrefix(BUILD_LABEL_PREFIX).removeSuffix(")")
                    .takeIf { label.endsWith(")") }?.toIntOrNull()?.takeIf { it > 0 }
                    ?: throw IOException("Invalid APK version code")
            } else {
                null
            }
            val newer = if (code != null) {
                code > installedCode
            } else {
                (1..3).asSequence()
                    .map { part -> candidate.groupValues[part].toInt().compareTo(installed.groupValues[part].toInt()) }
                    .firstOrNull { it != 0 }?.let { it > 0 } ?: false
            }

            return if (newer) {
                AppUpdate(tag.removePrefix("v"), "$RELEASES_URL/download/$tag/$APK_NAME", code)
            } else {
                null
            }
        }
        throw IOException("Release has no uploaded APK")
    }
}
