package com.videoextractor.app.engine

import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.core.UrlUtils
import com.videoextractor.app.model.ExtractResult
import com.videoextractor.app.model.ExtractedVideo
import org.json.JSONObject
import java.net.URI

/**
 * Only consider the requested tweet's own, ordered extensions. Resources loaded by other tweets,
 * ads, quotes, and the generic player are not evidence of media ownership.
 */
internal object XWebCapture {
    const val MAX_RESPONSE = 1_500_000
    val origins = setOf("https://x.com", "https://www.x.com", "https://mobile.x.com",
        "https://twitter.com", "https://www.twitter.com", "https://mobile.twitter.com")

    fun isTargetPage(expected: String, observed: String?): Boolean {
        val id = UrlUtils.tweetIdOf(expected) ?: return false
        val uri = runCatching { URI(observed.orEmpty()) }.getOrNull() ?: return false
        return uri.scheme == "https" && uri.userInfo == null && (uri.port == -1 || uri.port == 443) &&
            "https://${uri.host}" in origins && UrlUtils.tweetIdOf(observed.orEmpty()) == id
    }

    fun parseResponse(raw: String, targetUrl: String): ExtractResult.Success? {
        if (raw.length > MAX_RESPONSE) return null
        val root = runCatching { JSONObject(raw).optJSONObject("data") }.getOrNull() ?: return null
        return parseTree(root, targetUrl)
    }

    fun parseHtml(html: String, targetUrl: String): ExtractResult.Success? =
        TargetItemSelector.scriptObjectsSequence(html.take(1_000_000)).firstNotNullOfOrNull { parseTree(it, targetUrl) }

    private fun parseTree(root: JSONObject, targetUrl: String): ExtractResult.Success? {
        val id = UrlUtils.tweetIdOf(targetUrl) ?: return null
        val desiredIndex = UrlUtils.tweetMediaIndexOf(targetUrl)
        val path = runCatching { URI(targetUrl).path }.getOrNull().orEmpty()
        // An explicit but invalid or overflowing attachment index must not become the default.
        if ((desiredIndex == null || desiredIndex !in 1..16) &&
            Regex("/status(?:es)?/$id/video(?:/|$)").containsMatchIn(path)
        ) return null
        val matching = TargetItemSelector.find(root, id, listOf("rest_id")) { node ->
            val legacy = node.optJSONObject("legacy")
            node.optString("__typename") == "Tweet" && legacy != null &&
                TargetItemSelector.matchesOrMissing(legacy, id, listOf("id_str", "id")) &&
                legacy.optJSONObject("extended_entities")?.optJSONArray("media") != null
        } ?: return null
        val legacy = matching.getJSONObject("legacy")
        val items = legacy.getJSONObject("extended_entities").getJSONArray("media")
        fun JSONObject.isVideo() = optString("type") in setOf("video", "animated_gif")
        val media = if (desiredIndex != null) items.optJSONObject(desiredIndex - 1)?.takeIf { it.isVideo() }
            else (0 until minOf(items.length(), 16)).firstNotNullOfOrNull { items.optJSONObject(it)?.takeIf { m -> m.isVideo() } }
        val variants = media?.optJSONObject("video_info")?.optJSONArray("variants") ?: return null
        val direct = (0 until minOf(variants.length(), 32)).mapNotNull { i ->
            val variant = variants.optJSONObject(i) ?: return@mapNotNull null
            if (variant.optString("content_type") != "video/mp4") return@mapNotNull null
            val url = variant.optString("url")
            val uri = runCatching { URI(url) }.getOrNull() ?: return@mapNotNull null
            if (uri.scheme != "https" || uri.host != "video.twimg.com" || uri.userInfo != null ||
                (uri.port != -1 && uri.port != 443) || !uri.path.orEmpty().endsWith(".mp4")
            ) return@mapNotNull null
            url to variant.optLong("bitrate", 0)
        }.maxByOrNull { it.second }?.first ?: return null
        return ExtractResult.Success(ExtractedVideo(
            title = legacy.optString("full_text").lineSequence().firstOrNull().orEmpty().trim().take(120).ifBlank { "X 视频" },
            directUrl = direct,
            pageUrl = targetUrl,
            platform = "X",
            engine = "webview-x",
            headers = mapOf("User-Agent" to HttpClients.MOBILE_UA, "Referer" to "https://x.com/"),
        ))
    }

    /**
     * Observe only successful, first-party tweet data already delivered to this frame.
     * No new requests, credentials, DOM-wide sniffing, or JavaScript-interface calls.
     */
    const val OBSERVE_JS = """
        (function() {
          if (window !== window.top || window.__veXDrain) return;
          var queue = [], accepted = 0, reading = 0;
          window.__veXDrain = function() { return queue.shift() || ''; };
          function eligible(raw) {
            try {
              var u = new URL(raw, window.location.href);
              return u.protocol === 'https:' && !u.username && !u.password && !u.port &&
                /^(?:(?:www|mobile|api)\.)?(?:x\.com|twitter\.com)$/.test(u.hostname) &&
                /^\/(?:i\/api\/)?graphql\/[A-Za-z0-9_-]+\/(?:TweetDetail|TweetResultByRestId)\/?$/.test(u.pathname);
            } catch (e) { return false; }
          }
          function store(raw) {
            if (accepted < 6 && typeof raw === 'string' && raw.length > 0 && raw.length <= 1500000) {
              accepted++;
              queue.push(raw);
            }
          }
          var fetch0 = window.fetch;
          if (fetch0) window.fetch = function() {
            return fetch0.apply(this, arguments).then(function(resp) {
              try {
                if (accepted < 6 && reading < 2 && resp.ok && eligible(resp.url)) {
                  var reader = resp.clone().body.getReader(), dec = new TextDecoder(), parts = [], total = 0;
                  reading++;
                  function next() {
                    return reader.read().then(function(p) {
                      if (p.done) { parts.push(dec.decode()); store(parts.join('')); return; }
                      total += p.value.byteLength;
                      if (total > 1500000 || accepted >= 6) { reader.cancel().catch(function() {}); return; }
                      parts.push(dec.decode(p.value, {stream: true}));
                      return next();
                    });
                  }
                  next().catch(function() {}).then(function() { reading--; });
                }
              } catch (e) {}
              return resp;
            });
          };
          var send0 = XMLHttpRequest.prototype.send;
          XMLHttpRequest.prototype.send = function() {
            this.addEventListener('load', function() {
              try {
                if (accepted >= 6 || this.status < 200 || this.status >= 300 || !eligible(this.responseURL)) return;
                if (!this.responseType || this.responseType === 'text') store(this.responseText);
                else if (this.responseType === 'json') store(JSON.stringify(this.response));
              } catch (e) {}
            }, {once: true});
            return send0.apply(this, arguments);
          };
        })();
    """
}
