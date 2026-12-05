package com.videoextractor.app

import com.videoextractor.app.download.MediaDownloader
import com.videoextractor.app.model.ExtractedVideo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaDownloadContractTest {
    private fun video(url: String = "https://media.example.invalid/full.mp4", ext: String = "mp4") =
        ExtractedVideo("Example", url, "https://example.invalid/post/1", "Example", "test", ext = ext)

    private fun mp4Prefix(): ByteArray = byteArrayOf(
        0, 0, 0, 24, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
        'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
        0, 0, 0, 0, 'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(), 0, 0, 0, 0,
    )

    @Test
    fun previewOnlyResultsNeverBecomeDownloadableByChangingExtension() {
        val restricted = video().copy(downloadRestriction = "Only video track, audio unavailable")
        assertFalse(restricted.canDownload)
        assertFalse(restricted.copy(ext = "mp4").canDownload)
        assertFalse(video("https://media.example.invalid/master.m3u8", "mp4").canDownload)
        assertFalse(video("https://media.example.invalid/play?token=demo", "m3u8").canDownload)
        assertFalse(video("https://media.example.invalid/manifest.mpd?token=demo").canDownload)
        assertTrue(video().canDownload)
    }

    @Test
    fun onlyCompleteSingleResponsesAreEligibleForSaving() {
        assertTrue(MediaDownloader.isCompleteSingleResponse(200, null, -1L))
        assertTrue(MediaDownloader.isCompleteSingleResponse(206, "bytes 0-999/1000", 1000L))
        assertTrue(MediaDownloader.isCompleteSingleResponse(206, "bytes 0-999/1000", -1L))
        assertFalse(MediaDownloader.isCompleteSingleResponse(206, "bytes 100-999/1000", 900L))
        assertFalse(MediaDownloader.isCompleteSingleResponse(206, "bytes 0-99/1000", 100L))
        assertFalse(MediaDownloader.isCompleteSingleResponse(206, "bytes 0-999/1000", 900L))
        assertFalse(MediaDownloader.isCompleteSingleResponse(206, null, 1000L))
        assertFalse(MediaDownloader.isCompleteSingleResponse(204, null, 0L))
    }

    @Test
    fun fakeMp4AndManifestResponsesAreRejectedByBytes() {
        assertNull(MediaDownloader.mediaPrefixError(mp4Prefix(), "application/octet-stream"))
        assertNotNull(MediaDownloader.mediaPrefixError("<html>Sign in</html>".toByteArray(), "video/mp4"))
        assertNotNull(MediaDownloader.mediaPrefixError("{\"error\":\"expired\"}".toByteArray(), "video/mp4"))
        assertNotNull(MediaDownloader.mediaPrefixError("#EXTM3U\n#EXTINF:5\nsegment.ts".toByteArray(), "application/octet-stream"))
        assertNotNull(MediaDownloader.mediaPrefixError("<MPD type=\"static\"></MPD>".toByteArray(), null))
        assertNotNull(MediaDownloader.mediaPrefixError(byteArrayOf(), "video/mp4"))
        for (fragmentBox in listOf("styp", "mdat", "moof")) {
            val fragment = mp4Prefix().also { fragmentBox.toByteArray(Charsets.US_ASCII).copyInto(it, 4) }
            assertNotNull(MediaDownloader.mediaPrefixError(fragment, "video/mp4"))
        }
    }

    @Test
    fun unscopedExtractionCookieCannotOverrideCookiesForRequestedUrl() {
        val req = MediaDownloader.baseRequestBuilder(
            "https://cdn.example.invalid/video.mp4", mapOf("Cookie" to "origin_session=must_not_leak"), "cdn_session=allowed",
        ).build()
        assertEquals("cdn_session=allowed", req.header("Cookie"))
        val noMatch = MediaDownloader.baseRequestBuilder(
            "https://other.example.invalid/video.mp4", mapOf("cOoKiE" to "origin_session=must_not_leak"), null,
        ).build()
        assertNull(noMatch.header("Cookie"))
    }
}
