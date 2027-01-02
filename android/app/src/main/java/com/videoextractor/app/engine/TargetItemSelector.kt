package com.videoextractor.app.engine

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

internal enum class PageStatus {
    OK,
    LOGIN_WALL,
    UNAVAILABLE,
}

/** Bounded traversal of page data. Recommendations are never a default item. */
internal object TargetItemSelector {
    private val PLAYBACK_KEYS = setOf(
        "video", "playback", "playbackInfo", "playback_info", "videoInfo", "video_info",
        "video_versions", "videoVersions", "videoDeliveryLegacyFields", "videoDeliveryResponseFragment",
    )
    private val LOGIN_TITLE_RE = Regex(
        """^(?:log\s*in|sign\s*in|登录|登入)(?:\s*[|•·–—:-].*)?$""",
        RegexOption.IGNORE_CASE,
    )
    private val LOGIN_FORM_RE = Regex(
        """<form\b[^>]*(?:login_form|/accounts/login/|/login(?:/|\?|\.|["']))""",
        RegexOption.IGNORE_CASE,
    )
    private val LOGIN_JSON_RE = Regex(
        """["'](?:message|error|error_type)["']\s*:\s*["'](?:login_required|authentication_required)["']|["']login_required["']\s*:\s*true""",
        RegexOption.IGNORE_CASE,
    )
    private val UNAVAILABLE_HEADING_RE = Regex(
        """\b404\s+(?:not\s+found|error)\b|page\s+not\s+found|content\s+(?:isn't|is not|isn’t)\s+available|this\s+page\s+(?:isn't|is not|isn’t)\s+available|页面不存在|页面已失效|内容不存在|内容已删除""",
        RegexOption.IGNORE_CASE,
    )
    private val UNAVAILABLE_JSON_RE = Regex(
        """["'](?:error_type|error)["']\s*:\s*["'](?:not_found|notfound|content_unavailable)["']|["']status_code["']\s*:\s*404\b""",
        RegexOption.IGNORE_CASE,
    )
    private val PAGE_HEADING_RE = Regex(
        """<(?:title|h1|h2)\b[^>]*>(.*?)</(?:title|h1|h2)>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val HTML_TAG_RE = Regex("<[^>]+>")
    private val SCRIPT_TAG_RE = Regex(
        """<script\b[^>]*>(.*?)</script>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
    )
    private val WINDOW_ASSIGN_RE = Regex("""^(?:window\.)?[A-Za-z_$][\w.$]*\s*=""")

    fun find(
        root: Any?,
        targetId: String,
        idKeys: List<String>,
        accepts: (JSONObject) -> Boolean = { true },
    ): JSONObject? {
        var visited = 0
        fun walk(node: Any?, depth: Int): JSONObject? {
            if (node == null || depth > 16 || ++visited > 20_000) return null
            when (node) {
                is JSONObject -> {
                    if (idKeys.any { stringId(node, it) == targetId } && accepts(node)) return node
                    val keys = node.keys()
                    while (keys.hasNext()) walk(node.opt(keys.next()), depth + 1)?.let { return it }
                }
                is JSONArray -> {
                    for (i in 0 until minOf(node.length(), 200)) {
                        walk(node.opt(i), depth + 1)?.let { return it }
                    }
                }
            }
            return null
        }
        return walk(root, 0)
    }

    fun matchesOrMissing(node: JSONObject, targetId: String, idKeys: List<String>): Boolean =
        idKeys.mapNotNull { stringId(node, it) }.all { it == targetId }

    private fun stringId(node: JSONObject, key: String): String? =
        if (node.isNull(key)) null else node.optString(key).takeIf { it.isNotBlank() && it != "null" }

    fun mediaUrl(root: JSONObject, fields: List<String>, targetId: String, idKeys: List<String>): String? {
        fun walk(node: Any?, depth: Int, versionRecord: Boolean = false): String? {
            if (node == null || depth > 10) return null
            when (node) {
                is JSONObject -> {
                    if (!matchesOrMissing(node, targetId, idKeys)) return null
                    fields.firstNotNullOfOrNull { DouyinExtractor.normalizeUrl(node.optString(it)) }?.let { return it }
                    if (versionRecord) DouyinExtractor.normalizeUrl(node.optString("url"))?.let { return it }
                    // Only playback structures inherit the selected item's identity.
                    // Arbitrary child objects can contain ads/recommendations without IDs.
                    for (key in PLAYBACK_KEYS) {
                        walk(node.opt(key), depth + 1, key == "video_versions" || key == "videoVersions")?.let { return it }
                    }
                }
                is JSONArray -> for (i in 0 until minOf(node.length(), 100)) walk(node.opt(i), depth + 1, versionRecord)?.let { return it }
            }
            return null
        }
        return walk(root, 0)
    }

    fun pageStatus(html: String): PageStatus {
        val heading = pageHeading(html)
        if (isLoginWall(html, heading)) return PageStatus.LOGIN_WALL
        if (isUnavailablePage(html, heading)) return PageStatus.UNAVAILABLE
        return PageStatus.OK
    }

    fun hasLoginWall(html: String): Boolean = isLoginWall(html, pageHeading(html))

    fun hasUnavailablePage(html: String): Boolean = isUnavailablePage(html, pageHeading(html))

    private fun isLoginWall(html: String, heading: String): Boolean {
        if (LOGIN_TITLE_RE.matches(heading.trim())) return true
        if (LOGIN_FORM_RE.containsMatchIn(html)) return true
        return LOGIN_JSON_RE.containsMatchIn(html)
    }

    private fun isUnavailablePage(html: String, heading: String): Boolean {
        if (UNAVAILABLE_HEADING_RE.containsMatchIn(heading)) return true
        return UNAVAILABLE_JSON_RE.containsMatchIn(html)
    }

    private fun pageHeading(html: String): String = PAGE_HEADING_RE
        .findAll(html).take(8).joinToString(" ") { it.groupValues[1].replace(HTML_TAG_RE, " ") }

    /** Lazily parse actual JSON script blocks, not arbitrary media-looking strings in page HTML. */
    fun scriptObjectsSequence(html: String): Sequence<JSONObject> =
        SCRIPT_TAG_RE.findAll(html).take(200).mapNotNull { match ->
            val body = match.groupValues[1].trim()
            val json = when {
                body.startsWith("{") -> body
                WINDOW_ASSIGN_RE.containsMatchIn(body) -> body.substringAfter('=').trim()
                else -> return@mapNotNull null
            }
            try {
                JSONTokener(json).nextValue() as? JSONObject
            } catch (_: Exception) {
                null
            }
        }

    /** Parse actual JSON script blocks, not arbitrary media-looking strings in page HTML. */
    fun scriptObjects(html: String): List<JSONObject> = scriptObjectsSequence(html).toList()
}
