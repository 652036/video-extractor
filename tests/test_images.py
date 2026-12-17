"""Offline public-image extraction, rate/policy checks and downloads."""

import base64
import json
from urllib.parse import urljoin

import httpx
import pytest
from fastapi.testclient import TestClient

from app import images, main, network


PNG = base64.b64decode(
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
)
POST = "https://post.example/article/42"
DIRECT = "https://cdn.example/full?sig=a%2Fb&n=1"


def use_transport(monkeypatch, handler):
    def client(**kwargs):
        return network.policy_async_client(transport=httpx.MockTransport(handler), **kwargs)

    monkeypatch.setattr(images, "policy_async_client", client)


@pytest.fixture
def api(mock_public_dns):
    with TestClient(main.app) as client:
        yield client


def test_order_quality_and_metadata_fallback():
    html = b"""
      <meta property="og:image" content="/cover">
      <img src="/logo">
      <article><img src="/tiny" data-original="//cdn.example/full?sig=a%2Fb&amp;n=1">
        <img src="/second"><img data-src="/second#other">
        <img src="http://127.0.0.1/x"><img src="https://u:p@host.example/img">
        <img src="data:image/png,test"><img src="https://www.netflix.com/poster">
      </article>
    """
    assert images.post_images(POST, html) == ("article", [DIRECT, "https://post.example/second"])
    assert images.post_images(POST, html.split(b"<article>")[0]) == (
        "metadata", ["https://post.example/cover"]
    )
    assert images.post_images(POST, b'<meta name="twitter:image" content="/share">') == (
        "metadata", ["https://post.example/share"]
    )
    many = "".join(f'<meta property="og:image" content="/{i}">' for i in range(50))
    assert len(images.post_images(POST, many.encode())[1]) == images.MAX_IMAGES


@pytest.mark.parametrize("url,marker,state", [
    ("https://www.xiaohongshu.com/explore/abc", "__INITIAL_STATE__",
     {"notes": [{"noteId": "wrong", "imageList": [{"url": "/other"}]},
                {"noteId": "abc", "imageList": [{"urlDefault": DIRECT}, {"url": "/b"}]}]}),
    ("https://www.iesdouyin.com/share/slides/123", "_ROUTER_DATA",
     {"loaderData": {"item_list": [{"aweme_id": "456", "images": [{"url_list": ["/other"]}]},
                                   {"aweme_id": "123", "images": [{"url_list": [DIRECT, "/backup"]},
                                                                  {"urlList": ["/b"]}]}]}}),
])
def test_match_requested_post_only(url, marker, state):
    html = f'<script>window.{marker} = {json.dumps(state)};</script>'
    assert images.post_images(url, html.encode()) == ("gallery", [DIRECT, urljoin(url, "/b")])
    assert images.post_images(url + "999", html.encode())[1] == []


def test_post_and_download(api, monkeypatch):
    calls = []

    def handler(request):
        assert "cookie" not in request.headers
        calls.append(str(request.url))
        if str(request.url) == POST:
            return httpx.Response(302, headers={"location": "/redirected/", "set-cookie": "a=b"})
        if request.url.path == "/redirected/":
            return httpx.Response(200, html='<article><img src="one"><img src="two"></article>')
        return httpx.Response(200, content=PNG, headers={"Content-Type": "image/png"})

    use_transport(monkeypatch, handler)
    monkeypatch.setenv("VIDEO_EXTRACTOR_COOKIES_FROM_BROWSER", "chrome")
    response = api.post("/api/images", json={"url": "分享 " + POST})
    data = response.json()
    assert data["media_type"] == "image" and data["source"] == "article"
    assert [i["index"] for i in data["images"]] == [1, 2]
    assert POST not in response.text
    assert len(calls) == 2  # don't fetch a whole gallery on parse
    path = data["images"][1]["download_url"]
    result = api.get(path)
    assert result.content == PNG and result.headers["content-type"] == "image/png"
    assert result.headers["content-disposition"] == 'attachment; filename="image-02.png"'
    assert calls[-1] == "https://post.example/redirected/two"
    assert api.get(path.replace("index=2", "index=3")).status_code == 404
    assert api.get(path.replace("images", "download")).status_code == 404
    assert main.DOWNLOAD_TRANSFER_ADMISSION.active == 0
    main._IMAGE_JOBS.close()
    assert api.get(path).status_code == 404


def test_direct_and_revalidate_at_download(api, monkeypatch):
    replies = iter([PNG, PNG, b"<html>forbidden</html>", PNG[:-4]])
    def handler(request):
        assert str(request.url) == DIRECT
        return httpx.Response(200, content=next(replies), headers={"Content-Type": "image/png"})
    use_transport(monkeypatch, handler)
    data = api.post("/api/images", json={"url": DIRECT}).json()
    assert data["source"] == "direct"
    path = data["images"][0]["download_url"]
    assert api.get(path).content == PNG
    assert api.get(path).status_code == 502
    assert api.get(path).status_code == 502
    assert main.DOWNLOAD_TRANSFER_ADMISSION.active == 0


@pytest.mark.parametrize("mime,body", [
    ("image/svg+xml", b"<svg/>"), ("image/jpeg", b"<html>"), ("video/mp4", b"movie"),
    ("text/html", b"<img src='/logo'>"), ("image/png", b"not an image"),
])
def test_unsupported_content(api, monkeypatch, mime, body):
    use_transport(monkeypatch, lambda req: httpx.Response(200, content=body, headers={"Content-Type": mime}))
    assert not api.post("/api/images", json={"url": DIRECT}).json()["ok"]


def test_guards_and_limits(api, monkeypatch):
    calls = []
    def handler(request):
        calls.append(str(request.url))
        if str(request.url) == POST:
            return httpx.Response(302, headers={"Location": "http://127.0.0.1/private"})
        return httpx.Response(200, content=PNG, headers={"Content-Type": "image/png"})
    use_transport(monkeypatch, handler)
    assert api.post("/api/images", json={"url": POST}, headers={"origin": "https://other.example"}).status_code == 403
    assert api.get("/api/images", headers={"Sec-Fetch-Site": "cross-site"}).status_code == 403
    assert api.post("/api/images", json={"url": "x" * 70000}).status_code == 413
    for target in (POST, "https://localhost/a", "https://www.netflix.com/a"):
        assert not api.post("/api/images", json={"url": target}).json()["ok"]
    assert calls == [POST]
    monkeypatch.setattr(images, "MAX_IMAGE_BYTES", 50)
    assert not api.post("/api/images", json={"url": DIRECT}).json()["ok"]
    assert main.PARSE_ADMISSION.active == 0


def test_blocked_download_redirect_and_origin(api, monkeypatch):
    calls = []

    def handler(request):
        calls.append(str(request.url))
        if len(calls) == 1:
            return httpx.Response(200, html='<article><img src="one"></article>')
        return httpx.Response(302, headers={"location": "https://www.netflix.com/cover"})

    use_transport(monkeypatch, handler)
    data = api.post("/api/images", json={"url": POST + "/"}).json()
    result = api.get(data["images"][0]["download_url"])
    assert result.status_code == 502
    assert calls == [POST + "/", POST + "/one"]
    assert main.DOWNLOAD_TRANSFER_ADMISSION.active == 0


def test_changed_dns_answer_rechecked_at_download(api, monkeypatch):
    calls = []

    def handler(request):
        calls.append(str(request.url))
        return httpx.Response(200, content=PNG, headers={"Content-Type": "image/png"})

    use_transport(monkeypatch, handler)
    data = api.post("/api/images", json={"url": DIRECT}).json()
    monkeypatch.setattr(network.socket, "getaddrinfo", lambda *a, **kw: [(2, 1, 6, "", ("127.0.0.1", 443))])
    assert api.get(data["images"][0]["download_url"]).status_code == 502
    assert calls == [DIRECT]


@pytest.mark.parametrize("mime,valid", [
    ("image/png", PNG),
    ("image/jpeg", b"\xff\xd8\xff\xe0jpeg\xff\xd9"),
    ("image/gif", b"GIF89a...;"),
    ("image/webp", b"RIFF\x08\x00\x00\x00WEBPVP8L"),
])
def test_signature_and_end_marker_only(mime, valid):
    images._check_image(mime, valid, probe=False)
    with pytest.raises(ValueError):
        images._check_image(mime, valid[:-1], probe=False)
