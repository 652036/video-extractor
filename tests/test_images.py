"""Offline public-image extraction, rate/policy checks and downloads."""

import base64
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import threading
from urllib.parse import urljoin

import anyio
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


def test_connection_reuse_across_gallery_downloads(monkeypatch):
    accepted = 0
    lock = threading.Lock()

    class KeepAliveHandler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def do_GET(self):
            self.send_response(200)
            self.send_header("Content-Type", "image/png")
            self.send_header("Content-Length", str(len(PNG)))
            self.send_header("Connection", "keep-alive")
            self.end_headers()
            self.wfile.write(PNG)

        def log_message(self, format, *args):
            pass

    class CountingHTTPServer(ThreadingHTTPServer):
        def get_request(self):
            nonlocal accepted
            conn, addr = super().get_request()
            with lock:
                accepted += 1
            return conn, addr

    server = CountingHTTPServer(("127.0.0.1", 0), KeepAliveHandler)
    port = server.server_address[1]
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()

    monkeypatch.setattr(network, "resolve_allowed_ips", lambda host, p, **kw: ["127.0.0.1"])
    try:
        with TestClient(main.app) as client:
            urls = [f"http://images.example:{port}/img/{i}.png" for i in range(5)]
            job = main._IMAGE_JOBS.create(
                page_url=f"http://images.example:{port}/post",
                title="image",
                ext="",
                thumbnail=None,
                direct_url=None,
                extractor="gallery",
                platform="images.example",
                filesize=None,
                extra={"urls": urls},
            )
            for idx in range(1, len(urls) + 1):
                res = client.get(f"/api/images?job={job.id}&index={idx}")
                assert res.status_code == 200
                assert res.content == PNG
                assert res.headers["content-length"] == str(len(PNG))
            assert images._CLIENT is not None and not images._CLIENT.is_closed
            assert accepted == 1
            assert main.DOWNLOAD_TRANSFER_ADMISSION.active == 0
        assert images._CLIENT is None
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=2)


def test_cookie_non_persistence_across_redirects_and_requests(api, monkeypatch):
    seen_cookie_headers = []

    def handler(request):
        seen_cookie_headers.append(request.headers.get("cookie"))
        if request.url.path == "/start":
            return httpx.Response(
                302,
                headers={"location": "/final.png", "set-cookie": "session=secret; Path=/"},
            )
        return httpx.Response(
            200,
            content=PNG,
            headers={"Content-Type": "image/png", "set-cookie": "track=123; Path=/"},
        )

    use_transport(monkeypatch, handler)
    job = main._IMAGE_JOBS.create(
        page_url=POST,
        title="image",
        ext="",
        thumbnail=None,
        direct_url=None,
        extractor="gallery",
        platform="post.example",
        filesize=None,
        extra={"urls": ["https://cdn.example/start", "https://cdn.example/final.png"]},
    )
    first = api.get(f"/api/images?job={job.id}&index=1")
    second = api.get(f"/api/images?job={job.id}&index=2")
    assert first.status_code == 200 and first.content == PNG
    assert second.status_code == 200 and second.content == PNG
    assert seen_cookie_headers == [None, None, None]
    assert images._CLIENT is not None
    assert len(images._CLIENT.cookies.jar) == 0


def test_spooled_cleanup_on_disconnect(mock_public_dns, monkeypatch):
    large_jpeg = b"\xff\xd8\xff\xe0" + (b"\x01" * (images.SPOOL_MAX_MEMORY + 128 * 1024)) + b"\xff\xd9"
    use_transport(
        monkeypatch,
        lambda req: httpx.Response(200, content=large_jpeg, headers={"Content-Type": "image/jpeg"}),
    )

    captured: list[images.SpooledImage] = []
    rolled_before_close: list[bool] = []
    real_fetch_spooled = images.fetch_spooled

    async def spy_fetch_spooled(url: str) -> images.SpooledImage:
        spooled = await real_fetch_spooled(url)
        captured.append(spooled)
        rolled_before_close.append(spooled.is_rolled)
        return spooled

    monkeypatch.setattr(images, "fetch_spooled", spy_fetch_spooled)

    job = main._IMAGE_JOBS.create(
        page_url=POST,
        title="image",
        ext="",
        thumbnail=None,
        direct_url=None,
        extractor="direct",
        platform="cdn.example",
        filesize=None,
        extra={"urls": [DIRECT]},
    )

    async def run_disconnect():
        sent_body_chunks = 0
        disconnect = anyio.Event()
        scope = {
            "type": "http",
            "asgi": {"version": "3.0"},
            "http_version": "1.1",
            "method": "GET",
            "scheme": "http",
            "path": "/api/images",
            "raw_path": b"/api/images",
            "query_string": f"job={job.id}&index=1".encode("ascii"),
            "headers": [(b"host", b"testserver")],
            "client": ("127.0.0.1", 12345),
            "server": ("testserver", 80),
        }

        async def receive():
            await disconnect.wait()
            return {"type": "http.disconnect"}

        async def send(message):
            nonlocal sent_body_chunks
            if message["type"] == "http.response.body" and message.get("body"):
                sent_body_chunks += 1
                if sent_body_chunks == 1:
                    disconnect.set()
                    await anyio.sleep(0)

        try:
            await main.app(scope, receive, send)
        finally:
            await images.close_client()
            main._IMAGE_JOBS.close()
        return sent_body_chunks

    sent_chunks = anyio.run(run_disconnect)
    assert 1 <= sent_chunks < len(large_jpeg) // images.STREAM_CHUNK_BYTES
    assert len(captured) == 1
    assert rolled_before_close == [True]
    assert captured[0].closed is True
    assert main.DOWNLOAD_TRANSFER_ADMISSION.active == 0


def test_jpeg_trailing_whitespace_zero_copy_and_streaming():
    payload = bytearray(b"\xff\xd8\xff\xe0payload\xff\xd9 \t\r\n\x0b\x0c")
    images._check_image("image/jpeg", bytes(payload), probe=False)
    images._check_image("image/jpeg", payload, probe=False)
    images._check_image("image/jpeg", memoryview(payload), probe=False)
    # Verify no lingering memoryview export prevents resizing the bytearray.
    payload.extend(b" ")

    for bad in (
        b"",
        b"\xff\xd8\xff   ",
        b"\xff\xd8\xff\xe0payload\xff\xd9   x",
        b"\xff\xd8\xff\xe0payload\xff \xd9  ",
    ):
        with pytest.raises(ValueError):
            images._check_image("image/jpeg", bad, probe=False)

    # Streaming validator with split marker and multi-chunk trailing whitespace.
    validator = images._ImageValidator("image/jpeg", probe=False)
    for chunk in (b"\xff\xd8", b"\xff\xe0body\xff", b"\xd9 \t", b"\r\n  "):
        validator.feed(chunk)
    validator.finish()

    # Streaming validator rejects whitespace between \xff and \xd9 across chunks.
    bad_validator = images._ImageValidator("image/jpeg", probe=False)
    for chunk in (b"\xff\xd8\xff\xe0\xff ", b"\xd9  "):
        bad_validator.feed(chunk)
    with pytest.raises(ValueError):
        bad_validator.finish()

    # Streaming validator handles split PNG trailer and rejects truncation.
    png_validator = images._ImageValidator("image/png", probe=False)
    png_validator.feed(PNG[:-3])
    png_validator.feed(PNG[-3:])
    png_validator.finish()

    trunc_png = images._ImageValidator("image/png", probe=False)
    trunc_png.feed(PNG[:-4])
    with pytest.raises(ValueError):
        trunc_png.finish()
