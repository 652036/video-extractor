"""Offline regressions for real platform URL shapes and short-link scheduling."""

from __future__ import annotations

import asyncio
import time

import httpx
import pytest

from app import extract, urls
from app.network import policy_client
from app.util import extract_url, is_public_platform_url, looks_like_login_error


@pytest.mark.parametrize("url", [
    "https://www.tiktok.com/embed/v3/7073839617288572206",
    "https://www.tiktok.com/share/video/7073839617288572206",
    "https://x.com/NASA/status/1938635993649492080/video/1",
    "https://twitter.com/i/web/status/1938635993649492080",
    "https://twitter.com/i/cards/tfw/v1/1938635993649492080",
    "https://www.instagram.com/nasa/reel/DLkJI_ENmBk/",
    "https://www.instagram.com/p/DLkJI_ENmBk/embed/captioned/",
    "https://www.facebook.com/video.php?v=10153231379946729",
    "https://www.facebook.com/NASA/videos/a-video-title/10153231379946729/",
    "https://www.reddit.com/comments/1jkno4j/a_video/",
    "https://www.reddit.com/user/example/comments/1jkno4j/a_video/",
    "https://vimeo.com/showcase/123456/video/1084537",
    "https://vimeo.com/album/123456/video/1084537",
    "https://weibo.com/1642591402/Py1zsABcd",
    "https://weibo.com/tv/show/1034:5142297052905539",
    "https://video.weibo.com/show?fid=1034:5142297052905539",
    "https://www.youtube-nocookie.com/embed/BaW_jenozKc",
    "https://www.bilibili.com/festival/newyear?bvid=BV1xx411c7mD&p=2",
])
def test_supported_content_url_shapes(url):
    assert is_public_platform_url(url)


@pytest.mark.parametrize("url", [
    "https://www.tiktok.com/t/ZT123abc/",
    "https://www.facebook.com/share/v/ABC123/",
    "https://www.instagram.com/share/reel/ABC123/",
    "https://www.reddit.com/r/videos/s/ABC123/",
    "https://fb.watch/ABC123/",
    "https://redd.it/1jkno4j",
    "https://t.co/ABC123",
    "https://x.com.attacker.invalid/NASA/status/1938635993649492080",
    "https://x.com@attacker.invalid/NASA/status/1938635993649492080",
    "https://user:password@x.com/NASA/status/1938635993649492080",
    "https://x.com:8080/NASA/status/1938635993649492080",
    "https://www.facebook.com/plugins/video.php?href=https%3A%2F%2Fexample.invalid%2Fvideo",
])
def test_unresolved_shares_and_lookalikes_do_not_enter_opaque_engines(url):
    assert not is_public_platform_url(url)


@pytest.mark.parametrize(("source", "expected"), [
    (
        "https://player.bilibili.com/player.html?bvid=BV1xx411c7mD&p=2&token=A%2FB%3D/",
        "https://www.bilibili.com/video/BV1xx411c7mD?p=2&token=A%2FB%3D/",
    ),
    (
        "https://www.bilibili.com/festival/newyear?bvid=BV1xx411c7mD&p=3",
        "https://www.bilibili.com/video/BV1xx411c7mD?p=3",
    ),
    (
        "https://www.xiaohongshu.com/user/profile/abc123/def456?xsec_token=A%2FB%3D&xsec_source=pc_user",
        "https://www.xiaohongshu.com/explore/def456?xsec_token=A%2FB%3D&xsec_source=pc_user",
    ),
    ("https://instagr.am/p/ABC_def/", "https://www.instagram.com/p/ABC_def/"),
    ("https://www.tiktok.com/embed/v3/7073839617288572206?lang=en", "https://www.tiktok.com/embed/7073839617288572206?lang=en"),
    (
        "https://www.facebook.com/plugins/video.php?href=https%3A%2F%2Fwww.facebook.com%2Fwatch%2F%3Fv%3D10153231379946729%26token%3DA%252FB",
        "https://www.facebook.com/watch/?v=10153231379946729&token=A%2FB",
    ),
])
def test_aliases_preserve_content_identity_and_query_bytes(source, expected, monkeypatch):
    def unexpected_request(**_kwargs):
        pytest.fail("A recognized content alias must not trigger short-link requests")

    monkeypatch.setattr(urls, "policy_client", unexpected_request)
    assert urls.expand_share_url(source) == expected
    assert is_public_platform_url(expected)


@pytest.mark.parametrize("suffix", ["A%2FB%3D", "opaque/", "opaque.", "opaque!", "opaque#part/"])
def test_signed_query_suffix_is_not_trimmed(suffix):
    url = "https://www.xiaohongshu.com/explore/abc123?xsec_token=" + suffix
    assert extract_url(url) == url


@pytest.mark.usefixtures("mock_public_dns")
def test_known_content_page_is_not_followed_to_login(monkeypatch):
    short = "https://v.douyin.com/ABC123/"
    detail = "https://www.iesdouyin.com/share/video/7300000000000000001/"
    seen = []

    def respond(request):
        seen.append(str(request.url))
        assert str(request.url) == short
        return httpx.Response(302, headers={"Location": detail})

    monkeypatch.setattr(urls, "policy_client", lambda **kwargs: policy_client(transport=httpx.MockTransport(respond), **kwargs))
    assert urls.expand_share_url(short) == detail
    assert seen == [short]
    assert urls.expand_share_url(detail) == detail
    assert seen == [short]


@pytest.mark.usefixtures("mock_public_dns")
def test_short_timeout_gets_one_bounded_alternate_user_agent_attempt(monkeypatch):
    short = "https://www.tiktok.com/t/ZT123abc/"
    detail = "https://www.tiktok.com/@example/video/7073839617288572206"
    requests = []

    def respond(request):
        requests.append(request)
        if len(requests) == 1:
            raise httpx.ReadTimeout("temporary timeout", request=request)
        return httpx.Response(302, headers={"Location": detail})

    monkeypatch.setattr(urls, "policy_client", lambda **kwargs: policy_client(transport=httpx.MockTransport(respond), **kwargs))
    assert urls.expand_share_url(short) == detail
    assert len(requests) == 2
    assert requests[0].headers["User-Agent"] != requests[1].headers["User-Agent"]
    assert all(0 < request.extensions["timeout"]["read"] <= 5 for request in requests)


@pytest.mark.parametrize("target", [
    "https://www.netflix.com/title/80057281",
    "https://arbitrary-redirector.invalid/next",
    "https://douyin.com.attacker.invalid/video/7300000000000000001",
])
@pytest.mark.usefixtures("mock_public_dns")
def test_short_resolution_does_not_contact_blocked_or_unknown_redirect_targets(target, monkeypatch):
    seen = []

    def respond(request):
        seen.append(str(request.url))
        return httpx.Response(302, headers={"Location": target})

    monkeypatch.setattr(urls, "policy_client", lambda **kwargs: policy_client(transport=httpx.MockTransport(respond), **kwargs))
    assert urls.expand_share_url("https://t.co/ABC123") == target
    assert seen == ["https://t.co/ABC123"]


@pytest.mark.parametrize(("source", "expected"), [
    ("https://vimeo.com/1084537", "https://player.vimeo.com/video/1084537"),
    ("https://www.vimeo.com/1084537?h=abc123def0&token=A%2FB%3D#t=2s", "https://player.vimeo.com/video/1084537?h=abc123def0&token=A%2FB%3D#t=2s"),
    ("https://vimeo.com/1084537/abc123def0?token=A%2FB%3D", "https://player.vimeo.com/video/1084537?token=A%2FB%3D&h=abc123def0"),
    ("https://vimeo.com/1084537/abc123def0?h=abc123def0", "https://player.vimeo.com/video/1084537?h=abc123def0"),
    ("https://vimeo.com/1084537/abc123def0?h=def123abc0", "https://vimeo.com/1084537/abc123def0?h=def123abc0"),
    ("https://vimeo.com/showcase/123456/video/1084537", "https://vimeo.com/showcase/123456/video/1084537"),
    ("https://vimeo.com/channels/staffpicks/1084537", "https://vimeo.com/channels/staffpicks/1084537"),
    ("https://vimeo.com/user/review/1084537/abc123def0", "https://vimeo.com/user/review/1084537/abc123def0"),
])
def test_vimeo_player_entry_preserves_hashes_and_context(source, expected):
    assert urls.ytdlp_url(source) == expected


class _FakeEngine:
    def __init__(self, name, result, stage=20):
        self.name, self.result, self.stage = name, result, stage

    def available(self):
        return True

    def matches(self, url):
        return urls.is_douyin(url) if self.name == "share-page" else is_public_platform_url(url)

    def extract(self, _url):
        return dict(self.result)


def _inline_extractors(monkeypatch, engines, calls):
    async def expand(url):
        return url

    async def run(engine, url, _timeout):
        calls.append((engine.name, url))
        return engine.extract(url)

    monkeypatch.setattr(extract, "get_engines", lambda: engines)
    monkeypatch.setattr(extract, "_expand_share", expand)
    monkeypatch.setattr(extract, "_run_engine", run)


@pytest.mark.usefixtures("mock_public_dns")
def test_failed_share_resolution_activates_core_and_fallback_once(monkeypatch):
    short = "https://v.douyin.com/ABC123/"
    detail = "https://www.douyin.com/video/7300000000000000001"
    calls = []
    engines = [
        _FakeEngine("share-page", {"ok": False, "error": "No playable media", "resolved_url": detail}, stage=10),
        _FakeEngine("yt-dlp", {"ok": True, "extractor": "yt-dlp", "direct_url": "https://cdn.invalid/video.mp4"}),
        _FakeEngine("webparser", {"ok": False, "error": "Parser unavailable"}, stage=30),
    ]
    _inline_extractors(monkeypatch, engines, calls)
    assert asyncio.run(extract.extract_media(short))["ok"] is True
    assert calls == [("share-page", short), ("webparser", detail), ("yt-dlp", detail)]


@pytest.mark.parametrize("candidate", [
    "https://redirector.invalid/next",
    "https://www.kuaishou.com/short-video/abc123",
    "https://douyin.com.attacker.invalid/video/7300000000000000001",
    "https://user:password@www.douyin.com/video/7300000000000000001",
])
def test_failed_share_cannot_admit_unrelated_targets(candidate, monkeypatch):
    calls = []
    engines = [
        _FakeEngine("share-page", {"ok": False, "error": "Unavailable", "resolved_url": candidate}, stage=10),
        _FakeEngine("yt-dlp", {"ok": True}),
    ]
    _inline_extractors(monkeypatch, engines, calls)
    assert asyncio.run(extract.extract_media("https://v.douyin.com/ABC123/"))["ok"] is False
    assert [name for name, _url in calls] == ["share-page"]


def test_discovered_resolution_does_not_replace_a_known_item_id():
    original = "https://www.douyin.com/video/7300000000000000001"
    assert extract._usable_resolution(original, original, "https://www.iesdouyin.com/share/video/7300000000000000001")
    assert not extract._usable_resolution(original, original, "https://www.douyin.com/video/7300000000000000002")


def test_blocked_validation_failure_terminates_race_and_cancels_peer(monkeypatch):
    cancelled = []
    blocked = {"ok": False, "blocked": True, "error": "Blocked media redirect"}

    async def run(engine, _url, _timeout):
        if engine.name == "guard":
            await asyncio.sleep(0)
            return blocked
        try:
            await asyncio.Event().wait()
        finally:
            cancelled.append(engine.name)

    monkeypatch.setattr(extract, "_run_engine", run)
    engines = [_FakeEngine("guard", {}), _FakeEngine("peer", {})]
    winner, _errors, _cookie = asyncio.run(extract._race(engines, "https://vimeo.com/1084537", time.monotonic() + 5, 5))
    assert winner == blocked
    assert cancelled == ["peer"]


def test_cookie_failure_keeps_original_extractor_detail(monkeypatch):
    error = "This video is only available for registered users. Use --cookies to authenticate."
    engine = _FakeEngine("yt-dlp", {"ok": False, "needs_cookie": True, "error": error})
    _inline_extractors(monkeypatch, [engine], [])
    result = asyncio.run(extract.extract_media("https://vimeo.com/1084537"))
    assert result["needs_cookie"] is True
    assert error in result["error"]
    assert not looks_like_login_error("Failed to fetch macos OAuth token: HTTP Error 401: Unauthorized")
    assert looks_like_login_error("Video is only available to logged-in users")


def test_worker_validates_media_before_returning_success(monkeypatch):
    checked = []

    def validate(result):
        checked.append(result)
        return {"ok": False, "error": "Candidate returned HTTP 403"}

    monkeypatch.setattr("app.media_validation.validate_result", validate)
    engine = _FakeEngine("yt-dlp", {"ok": True, "direct_url": "https://cdn.invalid/video.mp4"})
    assert extract._extract_in_worker(engine, "https://vimeo.com/1084537")["ok"] is False
    assert checked == [engine.result]


@pytest.mark.usefixtures("mock_public_dns")
def test_stage_one_timeout_without_webparser_falls_back_to_core(monkeypatch):
    recorded_timeouts = []

    class _MatchAllFakeEngine(_FakeEngine):
        def matches(self, _url):
            return True

    async def expand(url):
        return url

    async def run(engine, _url, timeout):
        recorded_timeouts.append((engine.name, timeout))
        if engine.name == "share-page":
            await asyncio.wait_for(asyncio.Event().wait(), timeout=timeout)
        return engine.extract(_url)

    monkeypatch.setattr(extract, "SHARE_TIMEOUT", 0.08)
    monkeypatch.setattr(extract, "OVERALL_TIMEOUT", 0.4)
    monkeypatch.setattr(extract, "ENGINE_TIMEOUT", 0.3)
    monkeypatch.setattr(extract, "_expand_share", expand)
    monkeypatch.setattr(extract, "_run_engine", run)
    monkeypatch.setattr(
        extract,
        "get_engines",
        lambda: [
            _MatchAllFakeEngine("share-page", {"ok": False}, stage=10),
            _MatchAllFakeEngine(
                "yt-dlp",
                {"ok": True, "extractor": "yt-dlp", "direct_url": "https://cdn.invalid/v.mp4"},
                stage=20,
            ),
        ],
    )

    result = asyncio.run(extract.extract_media("https://vimeo.com/1084537"))
    assert result["ok"] is True
    assert result["extractor"] == "yt-dlp"
    assert recorded_timeouts[0][0] == "share-page"
    assert recorded_timeouts[0][1] == pytest.approx(0.08, abs=0.01)


def test_stage_one_keeps_floor_for_webparser_and_douyin_browser(monkeypatch):
    recorded = []

    class _MatchAllFakeEngine(_FakeEngine):
        def matches(self, _url):
            return True

    async def expand(url):
        return url

    async def run(engine, _url, timeout):
        recorded.append((engine.name, timeout))
        return engine.extract(_url)

    monkeypatch.setattr(extract, "SHARE_TIMEOUT", 5.0)
    monkeypatch.setattr(extract, "WEBPARSER_MIN_S", 15.0)
    monkeypatch.setattr(extract, "BROWSER_MIN_S", 25.0)
    monkeypatch.setattr(extract, "CN_OVERALL_TIMEOUT", 95.0)
    monkeypatch.setattr(extract, "_expand_share", expand)
    monkeypatch.setattr(extract, "_run_engine", run)

    # With webparser present in stage one (CN URL), budget keeps WEBPARSER_MIN_S + 1.0
    monkeypatch.setattr(
        extract,
        "get_engines",
        lambda: [
            _MatchAllFakeEngine("share-page", {"ok": False, "error": "nope"}, stage=10),
            _MatchAllFakeEngine("webparser", {"ok": True, "extractor": "webparser"}, stage=30),
        ],
    )
    res_wp = asyncio.run(extract.extract_media("https://www.douyin.com/video/7300000000000000001"))
    assert res_wp["ok"] is True
    assert all(timeout == pytest.approx(16.0, abs=0.01) for _name, timeout in recorded)

    # With douyin-browser present in stage one (CN URL), budget keeps BROWSER_MIN_S
    recorded.clear()
    monkeypatch.setattr(
        extract,
        "get_engines",
        lambda: [
            _MatchAllFakeEngine("share-page", {"ok": False, "error": "nope"}, stage=10),
            _MatchAllFakeEngine("douyin-browser", {"ok": True, "extractor": "douyin-browser"}, stage=15),
        ],
    )
    res_br = asyncio.run(extract.extract_media("https://www.douyin.com/video/7300000000000000001"))
    assert res_br["ok"] is True
    assert all(timeout == pytest.approx(25.0, abs=0.01) for _name, timeout in recorded)


def test_custom_fallback_stage_engine_waits_for_core_and_joins_cn_first(monkeypatch):
    # Non-CN URL: custom stage-30 engine must not race core when core succeeds
    calls = []
    engines = [
        _FakeEngine("yt-dlp", {"ok": True, "extractor": "yt-dlp"}, stage=20),
        _FakeEngine("custom-fallback", {"ok": True, "extractor": "custom-fallback"}, stage=30),
    ]
    _inline_extractors(monkeypatch, engines, calls)
    res = asyncio.run(extract.extract_media("https://vimeo.com/1084537"))
    assert res["ok"] is True
    assert res["extractor"] == "yt-dlp"
    assert [name for name, _url in calls] == ["yt-dlp"]

    # Non-CN URL: custom stage-30 engine runs after core fails
    calls = []
    engines = [
        _FakeEngine("yt-dlp", {"ok": False, "error": "core failed"}, stage=20),
        _FakeEngine("custom-fallback", {"ok": True, "extractor": "custom-fallback"}, stage=30),
    ]
    _inline_extractors(monkeypatch, engines, calls)
    res = asyncio.run(extract.extract_media("https://vimeo.com/1084537"))
    assert res["ok"] is True
    assert res["extractor"] == "custom-fallback"
    assert [name for name, _url in calls] == ["yt-dlp", "custom-fallback"]

    # CN URL: custom stage-30 engine joins stage one ahead of core
    calls = []
    engines = [
        _FakeEngine("share-page", {"ok": False, "error": "share failed"}, stage=10),
        _FakeEngine("custom-fallback", {"ok": True, "extractor": "custom-fallback"}, stage=30),
        _FakeEngine("yt-dlp", {"ok": True, "extractor": "yt-dlp"}, stage=20),
    ]
    _inline_extractors(monkeypatch, engines, calls)
    res = asyncio.run(extract.extract_media("https://www.douyin.com/video/7300000000000000001"))
    assert res["ok"] is True
    assert res["extractor"] == "custom-fallback"
    assert "yt-dlp" not in [name for name, _url in calls]

