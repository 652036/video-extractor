import asyncio
import socket

import pytest


@pytest.fixture(autouse=True)
def allow_testclient_host(monkeypatch):
    """Limit Starlette's default test host to the test process."""
    monkeypatch.setenv("VIDEO_EXTRACTOR_ALLOWED_HOSTS", "testserver")


@pytest.fixture(autouse=True)
def isolate_media_validation_client():
    """Ensure tests do not inherit a stale pooled client or mock transport."""
    from app import media_validation
    from app.engines import webparser

    media_validation._CLIENT = None
    media_validation._CLIENT_LOOP = None
    media_validation.close_probe_client()
    webparser._CLIENT = None
    webparser._CLIENT_LOOP = None
    yield
    if media_validation._CLIENT is not None and not media_validation._CLIENT.is_closed:
        asyncio.run(media_validation.close_client())
    else:
        media_validation._CLIENT = None
        media_validation._CLIENT_LOOP = None
    media_validation.close_probe_client()
    if webparser._CLIENT is not None and not webparser._CLIENT.is_closed:
        asyncio.run(webparser.close_client())
    else:
        webparser._CLIENT = None
        webparser._CLIENT_LOOP = None


@pytest.fixture(autouse=True)
def isolate_request_budgets(monkeypatch):
    """A test should not inherit other tests' traffic for the same client IP."""
    from app import main
    from app.resources import SlidingWindowRateLimiter, PARSE_REQUESTS_PER_MINUTE, DOWNLOAD_REQUESTS_PER_MINUTE

    monkeypatch.setattr(main, "PARSE_RATE", SlidingWindowRateLimiter(PARSE_REQUESTS_PER_MINUTE))
    monkeypatch.setattr(main, "DOWNLOAD_RATE", SlidingWindowRateLimiter(DOWNLOAD_REQUESTS_PER_MINUTE))
    monkeypatch.setattr(main, "DOWNLOAD_PREPARE_RATE", SlidingWindowRateLimiter(DOWNLOAD_REQUESTS_PER_MINUTE))
    monkeypatch.setattr(main, "DOWNLOAD_MATERIALIZE_RATE", SlidingWindowRateLimiter(DOWNLOAD_REQUESTS_PER_MINUTE))


@pytest.fixture
def mock_public_dns(monkeypatch):
    """Supply a public DNS answer for tests that simulate outbound HTTP."""
    def getaddrinfo(host, port, *, type):
        return [(socket.AF_INET, type, socket.IPPROTO_TCP, "", ("93.184.216.34", port))]

    monkeypatch.setattr(socket, "getaddrinfo", getaddrinfo)
