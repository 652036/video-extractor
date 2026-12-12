package com.videoextractor.app.engine

import com.videoextractor.app.core.UrlUtils
import com.videoextractor.app.model.ExtractResult

/** Applies the same URL policy to every URL an extractor returns to later UI or download sinks. */
internal object ExtractionUrlPolicy {
    fun enforce(result: ExtractResult): ExtractResult {
        val urls = when (result) {
            is ExtractResult.Success -> listOf(
                result.video.pageUrl,
                result.video.directUrl,
                result.video.thumbnailUrl,
            )
            is ExtractResult.NeedsAuth -> listOf(result.pageUrl)
            is ExtractResult.Failure -> listOf(result.pageUrl)
            else -> emptyList()
        }
        for (url in urls) {
            if (url.isNullOrBlank()) continue
            if (UrlUtils.isNonPublicUrl(url)) return ExtractResult.Blocked(UrlUtils.NON_PUBLIC_HOST_ERROR)
            if (!UrlUtils.isHttpsUrl(url)) return ExtractResult.Blocked("仅支持无用户凭据的 HTTPS 链接")
            UrlUtils.checkBlocked(url)?.let { return ExtractResult.Blocked(it) }
        }
        return result
    }
}
