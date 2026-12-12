import pytest


@pytest.fixture(autouse=True)
def allow_testclient_host(monkeypatch):
    """Limit Starlette's default test host to the test process."""
    monkeypatch.setenv("VIDEO_EXTRACTOR_ALLOWED_HOSTS", "testserver")


@pytest.fixture(autouse=True)
def isolate_request_budgets(monkeypatch):
    """A test should not inherit other tests' traffic for the same client IP."""
    from app import main
    from app.resources import SlidingWindowRateLimiter, PARSE_REQUESTS_PER_MINUTE, DOWNLOAD_REQUESTS_PER_MINUTE

    monkeypatch.setattr(main, "PARSE_RATE", SlidingWindowRateLimiter(PARSE_REQUESTS_PER_MINUTE))
    monkeypatch.setattr(main, "DOWNLOAD_RATE", SlidingWindowRateLimiter(DOWNLOAD_REQUESTS_PER_MINUTE))
    monkeypatch.setattr(main, "DOWNLOAD_PREPARE_RATE", SlidingWindowRateLimiter(DOWNLOAD_REQUESTS_PER_MINUTE))
    monkeypatch.setattr(main, "DOWNLOAD_MATERIALIZE_RATE", SlidingWindowRateLimiter(DOWNLOAD_REQUESTS_PER_MINUTE))
