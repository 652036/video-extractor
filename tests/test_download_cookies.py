"""Direct-download cookie scope, using only synthetic files and in-memory HTTP."""

from __future__ import annotations

from pathlib import Path

import httpx
import pytest

from app import download
from app.cookies import CookieOpts, MAX_COOKIE_FILE_BYTES, cookie_scope
from app.network import policy_client


pytestmark = pytest.mark.usefixtures("mock_public_dns")


COOKIE_ROWS = (
    ".media.test\tTRUE\t/\tFALSE\t4102444800\tsid\tfake-root\n"
    "media.test\tFALSE\t/private\tFALSE\t4102444800\tsid\tfake-private\n"
    "media.test\tFALSE\t/\tFALSE\t4102444800\thost_only\tfake-host\n"
    ".media.test\tTRUE\t/\tTRUE\t4102444800\tsecure_only\tfake-secure\n"
    ".accounts.test\tTRUE\t/\tFALSE\t4102444800\tsid\tfake-account\n"
    "media.test\tFALSE\t/\tFALSE\t1\texpired\tfake-expired\n"
    "#HttpOnly_media.test\tFALSE\t/\tFALSE\t0\tsession\tfake-session\n"
    "media.test\tFALSE\t/\tFALSE\t\tblank_session\tfake-blank\n"
)
SYNTHETIC_MP4 = b"\x00\x00\x00\x18ftypisom" + b"\x00" * 12
ROOT = {"sid=fake-root", "host_only=fake-host", "session=fake-session", "blank_session=fake-blank"}
SECURE = {"secure_only=fake-secure"}
PRIVATE = {"sid=fake-private"}


@pytest.fixture
def run_download(tmp_path: Path, monkeypatch):
    def run(urls, *, text=None, extra_headers=None, response_headers=None, opts=None):
        if opts is None:
            cookie_file = tmp_path / "synthetic-cookies.txt"
            cookie_file.write_text(
                text if text is not None else "# Netscape HTTP Cookie File\n" + COOKIE_ROWS,
                encoding="utf-8",
            )
            opts = CookieOpts(cookiefile=str(cookie_file))
        seen = []

        def handler(request: httpx.Request) -> httpx.Response:
            index = len(seen)
            seen.append((str(request.url), request.headers.get("cookie", "")))
            headers = dict((response_headers or {}).get(index, {}))
            if index + 1 < len(urls):
                headers["Location"] = urls[index + 1]
                return httpx.Response(302, headers=headers)
            return httpx.Response(200, headers=headers, content=SYNTHETIC_MP4)

        def mock_client(**kwargs):
            return policy_client(transport=httpx.MockTransport(handler), **kwargs)

        monkeypatch.setattr(download, "policy_client", mock_client)
        dest = tmp_path / "synthetic.mp4"
        with cookie_scope(opts):
            result = download._http_download(urls[0], dest, extra_headers=extra_headers)
        assert result == dest
        assert dest.read_bytes() == SYNTHETIC_MP4
        assert not dest.with_suffix(".mp4.part").exists()
        assert [url for url, _ in seen] == urls
        # Preserve duplicate names with different scope instead of parsing into a dict.
        return [set(header.split("; ")) if header else set() for _, header in seen]

    return run


@pytest.mark.parametrize(("url", "expected"), [
    ("https://media.test/private/video.mp4", ROOT | SECURE | PRIVATE),
    ("http://media.test/private/video.mp4", ROOT | PRIVATE),
    ("https://media.test/private", ROOT | SECURE | PRIVATE),
    ("https://media.test/privately/video.mp4", ROOT | SECURE),
    ("https://sub.media.test/private/video.mp4", {"sid=fake-root"} | SECURE),
    ("http://sub.media.test/private/video.mp4", {"sid=fake-root"}),
    ("https://accounts.test/video.mp4", {"sid=fake-account"}),
    ("https://unrelated.test/video.mp4", set()),
    ("https://notmedia.test/video.mp4", set()),
])
def test_direct_download_enforces_cookie_scope(run_download, url, expected):
    assert run_download([url]) == [expected]


def test_redirects_recompute_domain_path_and_secure_cookies(run_download):
    urls = [
        "https://media.test/private/start",
        "https://sub.media.test/private/next",
        "https://unrelated.test/redirect",
        "http://media.test/private/plain",
        "https://media.test/public/video.mp4",
    ]
    assert run_download(urls) == [
        ROOT | SECURE | PRIVATE,
        {"sid=fake-root"} | SECURE,
        set(),
        ROOT | PRIVATE,
        ROOT | SECURE,
    ]


def test_redirect_response_cookies_keep_host_only_and_secure_scope(run_download):
    urls = [
        "https://media.test/start",
        "https://sub.media.test/next",
        "https://media.test/secure",
        "http://media.test/video.mp4",
    ]
    assert run_download(
        urls,
        text="# Netscape HTTP Cookie File\n",
        response_headers={0: {"Set-Cookie": "fresh=fake-response; Path=/; Secure"}},
    ) == [set(), set(), {"fresh=fake-response"}, set()]


def test_extra_headers_cannot_override_cookie_scope(run_download):
    assert run_download(
        ["https://media.test/private/start", "https://unrelated.test/video.mp4"],
        extra_headers={"cOoKiE": "unscoped=fake-header"},
    ) == [ROOT | PRIVATE | SECURE, set()]


@pytest.mark.parametrize("prefix", ["", "\ufeff", "\ufeff# Netscape HTTP Cookie File\n"])
def test_previously_accepted_headerless_and_bom_files_still_work(run_download, prefix):
    assert run_download(
        ["https://media.test/video.mp4"],
        text=prefix + "media.test\tFALSE\t/\tFALSE\t0\tsession\tfake-session\n",
    ) == [{"session=fake-session"}]


def test_malformed_scopes_are_skipped_without_logging_values(run_download, capsys, caplog):
    rows = (
        "media.test\tFALSE\t/\tFALSE\t0\tok\tfake-valid\n"
        "\tFALSE\t/\tFALSE\t0\tbad\tfake-empty-domain\n"
        "media.test\tINVALID\t/\tFALSE\t0\tbad\tfake-domain-flag\n"
        "media.test\tFALSE\t/\tINVALID\t0\tbad\tfake-secure-flag\n"
        "media.test\tFALSE\tinvalid\tFALSE\t0\tbad\tfake-path\n"
        "media.test\tFALSE\t/\tFALSE\tnot-a-time\tbad\tfake-expiry\n"
    )
    assert run_download(["https://media.test/video.mp4"], text=rows) == [{"ok=fake-valid"}]
    captured = capsys.readouterr()
    assert "fake-" not in captured.out + captured.err + caplog.text


@pytest.mark.parametrize("missing_file", [False, True])
def test_direct_download_without_a_cookie_file(run_download, tmp_path, missing_file):
    opts = CookieOpts(cookiefile=str(tmp_path / "missing.txt") if missing_file else None)
    assert run_download(["https://media.test/video.mp4"], opts=opts) == [set()]


def test_oversized_cookie_file_fails_before_any_request(tmp_path: Path, monkeypatch):
    cookie_file = tmp_path / "oversized-synthetic-cookies.txt"
    cookie_file.write_bytes(b"# Netscape HTTP Cookie File\n" + b"#" * MAX_COOKIE_FILE_BYTES)
    attempted = []

    def unexpected_client(**kwargs):
        attempted.append(kwargs)
        raise AssertionError("An oversized cookie file must be rejected before HTTP")

    monkeypatch.setattr(download, "policy_client", unexpected_client)
    dest = tmp_path / "synthetic.mp4"
    with cookie_scope(CookieOpts(cookiefile=str(cookie_file))):
        assert download._http_download("https://media.test/video.mp4", dest) is None
    assert attempted == []
    assert not dest.exists()
    assert not dest.with_suffix(".mp4.part").exists()
