package com.videoextractor.app

import com.videoextractor.app.engine.AudioExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class AudioExtractorTest {

    @Test
    fun directAudioExtensionRecognizesSupportedExtensions() {
        assertEquals("mp3", AudioExtractor.directAudioExtension("https://cdn.example.com/song.mp3?token=1#t=5"))
        assertEquals("m4a", AudioExtractor.directAudioExtension("https://cdn.example.com/AUDIO.M4A"))
        assertEquals("opus", AudioExtractor.directAudioExtension("https://cdn.example.com/voice.opus"))
        assertEquals("flac", AudioExtractor.directAudioExtension("https://cdn.example.com/track.flac"))
        assertEquals("wav", AudioExtractor.directAudioExtension("https://cdn.example.com/sound.wav"))
        assertNull(AudioExtractor.directAudioExtension("https://cdn.example.com/video.mp4"))
        assertNull(AudioExtractor.directAudioExtension("https://cdn.example.com/page.html"))
    }

    @Test
    fun mimeForExtensionMapsAudioTypes() {
        assertEquals("audio/mpeg", AudioExtractor.mimeForExtension("mp3"))
        assertEquals("audio/mp4", AudioExtractor.mimeForExtension(".m4a"))
        assertEquals("audio/ogg", AudioExtractor.mimeForExtension("opus"))
        assertEquals("audio/flac", AudioExtractor.mimeForExtension("flac"))
        assertEquals("audio/wav", AudioExtractor.mimeForExtension("wav"))
    }

    @Test
    fun classifyAudioPrefixAcceptsValidFormatsAndRejectsNonAudio() {
        val id3 = "ID3\u0004\u0000\u0000\u0000\u0000\u0000\u0000".toByteArray(Charsets.ISO_8859_1) + ByteArray(32)
        assertEquals("mp3" to "audio/mpeg", AudioExtractor.classifyAudioPrefix(id3, "audio/mpeg"))

        val mp3Frame = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x64.toByte()) + ByteArray(16)
        assertEquals("mp3" to "audio/mpeg", AudioExtractor.classifyAudioPrefix(mp3Frame, null))

        val flac = "fLaC".toByteArray(Charsets.US_ASCII) + ByteArray(16)
        assertEquals("flac" to "audio/flac", AudioExtractor.classifyAudioPrefix(flac, "audio/flac"))

        val ogg = "OggS".toByteArray(Charsets.US_ASCII) + ByteArray(16)
        assertEquals("ogg" to "audio/ogg", AudioExtractor.classifyAudioPrefix(ogg, "audio/ogg"))

        val wav = "RIFF\u0024\u0000\u0000\u0000WAVE".toByteArray(Charsets.ISO_8859_1) + ByteArray(16)
        assertEquals("wav" to "audio/wav", AudioExtractor.classifyAudioPrefix(wav, "audio/wav"))

        val m4a = byteArrayOf(0, 0, 0, 0x18) + "ftypM4A ".toByteArray(Charsets.US_ASCII) + ByteArray(16)
        assertEquals("m4a" to "audio/mp4", AudioExtractor.classifyAudioPrefix(m4a, null))

        val videoMp4 = byteArrayOf(0, 0, 0, 0x18) + "ftypisom".toByteArray(Charsets.US_ASCII) + ByteArray(16)
        assertEquals("m4a" to "audio/mp4", AudioExtractor.classifyAudioPrefix(videoMp4, "audio/mp4"))
        assertNull(AudioExtractor.classifyAudioPrefix(videoMp4, "video/mp4"))

        val weba = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + ByteArray(16)
        assertEquals("weba" to "audio/webm", AudioExtractor.classifyAudioPrefix(weba, "audio/webm"))
        assertNull(AudioExtractor.classifyAudioPrefix(weba, "video/webm"))

        val aac = byteArrayOf(0xFF.toByte(), 0xF1.toByte(), 0x50, 0x80.toByte()) + ByteArray(16)
        assertNotNull(AudioExtractor.classifyAudioPrefix(aac, "audio/aac"))

        assertNull(AudioExtractor.classifyAudioPrefix("<!doctype html>".toByteArray(), "text/html"))
        assertNull(AudioExtractor.classifyAudioPrefix("{\"ok\":false}".toByteArray(), "application/json"))
        assertNull(AudioExtractor.classifyAudioPrefix("#EXTM3U\n".toByteArray(), null))
        assertNull(AudioExtractor.classifyAudioPrefix(id3, "text/html"))
        assertNull(AudioExtractor.classifyAudioPrefix(id3, "image/png"))
    }
}
