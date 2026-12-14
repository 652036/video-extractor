package com.videoextractor.app

import com.videoextractor.app.core.GitHubAppUpdates
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GitHubAppUpdatesTest {
    private fun release(tag: String, label: String = "", assetState: String = "uploaded") =
        JSONObject().put("tag_name", tag).put(
            "assets",
            JSONArray().put(
                JSONObject()
                    .put("name", "video-extractor-android.apk")
                    .put("state", assetState)
                    .put("label", label)
                    .put("browser_download_url", "https://example.invalid/replacement.apk"),
            ),
        )

    @Test
    fun sameTagIsAnUpdateWhenThePublishedVersionCodeIncreases() {
        val update = GitHubAppUpdates.parseLatestRelease(
            release("v1.3.1", "video-extractor-android.apk (build 11)"),
            "1.3.1",
            10,
        )
        assertEquals("1.3.1", update?.versionName)
        assertEquals(11, update?.versionCode)
        assertEquals(
            "https://github.com/652036/video-extractor/releases/download/v1.3.1/video-extractor-android.apk",
            update?.downloadUrl,
        )
        assertNull(
            GitHubAppUpdates.parseLatestRelease(
                release("v1.4.0", "video-extractor-android.apk (build 9)"),
                "1.3.1",
                10,
            )
        )
    }

    @Test
    fun versionTagsAreComparedNumericallyForLegacyReleases() {
        assertEquals(
            "1.10.0",
            GitHubAppUpdates.parseLatestRelease(release("v1.10.0"), "1.9.0", 10)?.versionName,
        )
        assertNull(GitHubAppUpdates.parseLatestRelease(release("v1.3.1"), "1.3.1", 10))
        assertNull(GitHubAppUpdates.parseLatestRelease(release("v1.3.1"), "1.3.2", 11))
    }

    @Test(expected = IOException::class)
    fun releaseWithoutAnUploadedApkIsNotReportedAsUpToDate() {
        GitHubAppUpdates.parseLatestRelease(release("v1.3.2", assetState = "starter"), "1.3.1", 10)
    }

    @Test(expected = IOException::class)
    fun prereleaseIsNotOfferedForInstallation() {
        GitHubAppUpdates.parseLatestRelease(release("v1.3.2").put("prerelease", true), "1.3.1", 10)
    }
}
