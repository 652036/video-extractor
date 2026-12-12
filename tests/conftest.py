import pytest


@pytest.fixture(autouse=True)
def allow_testclient_host(monkeypatch):
    """Limit Starlette's default test host to the test process."""
    monkeypatch.setenv("VIDEO_EXTRACTOR_ALLOWED_HOSTS", "testserver")
