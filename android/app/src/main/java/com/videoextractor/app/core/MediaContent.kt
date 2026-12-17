package com.videoextractor.app.core

/** A small prefix check, not a claim that a complete video or its audio was verified. */
object MediaContent {
    enum class MediaKind { MP4, WEBM, FLV, OGG, HLS, DASH, UNKNOWN }

    fun classify(prefix: ByteArray, contentType: String? = null): MediaKind {
        val mime = contentType.orEmpty().substringBefore(';').trim().lowercase()
        if (mime.contains("html") || mime.contains("json") || mime.startsWith("audio/")) {
            return MediaKind.UNKNOWN
        }
        val text = prefix.toString(Charsets.UTF_8).trimStart('\uFEFF', ' ', '\r', '\n', '\t')
        if (text.startsWith("#EXTM3U")) return MediaKind.HLS
        if (Regex("""^(?:<\?xml[^>]*>\s*)?<(?:[A-Za-z0-9_]+:)?MPD(?:\s|>)""").containsMatchIn(text)) {
            return MediaKind.DASH
        }
        if (text.startsWith("<") || text.startsWith("{") || text.startsWith("[")) return MediaKind.UNKNOWN
        if (prefix.size >= 12) {
            val box = prefix.copyOfRange(4, 8).toString(Charsets.US_ASCII)
            val size = prefix.take(4).fold(0L) { acc, byte -> (acc shl 8) or (byte.toLong() and 255) }
            if (box == "ftyp" &&
                (size >= 8L || (size == 1L && prefix.size >= 16))
            ) return MediaKind.MP4
        }
        if (prefix.size >= 4 && prefix[0] == 0x1A.toByte() && prefix[1] == 0x45.toByte() &&
            prefix[2] == 0xDF.toByte() && prefix[3] == 0xA3.toByte()
        ) return MediaKind.WEBM
        if (prefix.size >= 4 && prefix.copyOfRange(0, 4).toString(Charsets.US_ASCII) == "OggS") return MediaKind.OGG
        if (prefix.size >= 3 && prefix.copyOfRange(0, 3).toString(Charsets.US_ASCII) == "FLV") return MediaKind.FLV
        return MediaKind.UNKNOWN
    }

    fun isHlsMediaPlaylist(prefix: ByteArray): Boolean {
        val text = prefix.toString(Charsets.UTF_8).trimStart('\uFEFF', ' ', '\r', '\n', '\t')
        if (!text.startsWith("#EXTM3U")) return false
        val hasStreamInf = text.contains("#EXT-X-STREAM-INF:")
        val hasMediaTag = text.contains("#EXTINF:") || text.contains("#EXT-X-TARGETDURATION:")
        return hasMediaTag && !hasStreamInf
    }

    fun isSingleFile(kind: MediaKind): Boolean = kind in setOf(MediaKind.MP4, MediaKind.WEBM, MediaKind.FLV, MediaKind.OGG)
}
