"""Tests for POST /api/download/prepare and cached GET /api/download."""

from __future__ import annotations

import asyncio
from pathlib import Path

from fastapi.testclient import TestClient
import pytest

import app.main as main_mod
from app.jobs import STORE
from app.resources import CapacityLimiter, ResourceBusy, SlidingWindowRateLimiter


SYNTHETIC_MP4 = b"\x00\x00\x00\x18ftypisom" + b"\x00" * 48


@pytest.fixture(autouse=True)
def _fresh_download_rate(monkeypatch):
    for limiter in ("DOWNLOAD_RATE", "DOWNLOAD_PREPARE_RATE", "DOWNLOAD_MATERIALIZE_RATE"):
        monkeypatch.setattr(main_mod, limiter, SlidingWindowRateLimiter(limit=100, window=60.0))


def _create_job(filepath: Path | None = None):
    return STORE.create(
        page_url="https://www.douyin.com/video/1234567890",
        title="示例视频",
        ext="mp4",
        filesize=len(SYNTHETIC_MP4),
        thumbnail=None,
        extractor="share-page",
        platform="douyin.com",
        direct_url="https://cdn.example.invalid/video.mp4",
        filepath=filepath,
    )


def test_download_prepare_success_and_cached_stream(tmp_path: Path, monkeypatch):
    video_path = tmp_path / "prepared.mp4"
    video_path.write_bytes(SYNTHETIC_MP4)
    job = _create_job()

    calls = 0

    async def fake_run(fn, item, *, timeout, cookie_opts=None):
        nonlocal calls
        calls += 1
        assert item.id == job.id
        return video_path

    monkeypatch.setattr(main_mod.DOWNLOAD_PROCESS_WORK, "run", fake_run)

    with TestClient(main_mod.app) as client:
        resp = client.post("/api/download/prepare", json={"job": job.id})
        assert resp.status_code == 200
        body = resp.json()
        assert body == {
            "ok": True,
            "download_url": f"/api/download?job={job.id}",
            "filename": "示例视频.mp4",
            "filesize": len(SYNTHETIC_MP4),
        }
        assert calls == 1

        # Second prepare call uses already materialized file without invoking ProcessWork again.
        resp2 = client.post(f"/api/download/prepare?job={job.id}")
        assert resp2.status_code == 200
        assert resp2.json()["filesize"] == len(SYNTHETIC_MP4)
        assert calls == 1

        # Follow-up GET /api/download streams immediately from disk with attachment header and range support.
        dl_resp = client.get(body["download_url"])
        assert dl_resp.status_code == 200
        assert dl_resp.content == SYNTHETIC_MP4
        assert "attachment;" in dl_resp.headers["content-disposition"]
        assert dl_resp.headers["accept-ranges"] == "bytes"
        assert calls == 1

        range_resp = client.get(body["download_url"], headers={"Range": "bytes=0-15"})
        assert range_resp.status_code == 206
        assert range_resp.content == SYNTHETIC_MP4[:16]
        assert range_resp.headers["content-range"] == f"bytes 0-15/{len(SYNTHETIC_MP4)}"
        assert calls == 1


def test_download_prepare_expired_job_returns_404():
    with TestClient(main_mod.app) as client:
        resp = client.post("/api/download/prepare", json={"job": "missing_job_id_1234"})
    assert resp.status_code == 404
    assert "重新解析" in resp.json()["detail"]


def test_prepare_does_not_spend_the_attachment_request_budget(tmp_path, monkeypatch):
    path = tmp_path / "ready.mp4"
    path.write_bytes(SYNTHETIC_MP4)
    job = _create_job(filepath=path)
    monkeypatch.setattr(main_mod, "DOWNLOAD_RATE", SlidingWindowRateLimiter(limit=1, window=60.0))

    with TestClient(main_mod.app, base_url="http://localhost") as client:
        prepared = client.post("/api/download/prepare", json={"job": job.id})
        assert prepared.status_code == 200
        attachment = client.get(prepared.json()["download_url"])
        assert attachment.status_code == 200
        assert attachment.content == SYNTHETIC_MP4
        assert client.get(prepared.json()["download_url"]).status_code == 429


def test_prepare_and_direct_download_share_the_materialization_budget(tmp_path, monkeypatch):
    path = tmp_path / "ready.mp4"
    path.write_bytes(SYNTHETIC_MP4)
    first = _create_job()
    second = _create_job()
    monkeypatch.setattr(main_mod, "DOWNLOAD_MATERIALIZE_RATE", SlidingWindowRateLimiter(limit=1))

    async def fake_run(_fn, item, **_kwargs):
        assert item.id == first.id
        return path

    monkeypatch.setattr(main_mod.DOWNLOAD_PROCESS_WORK, "run", fake_run)
    with TestClient(main_mod.app, base_url="http://localhost") as client:
        prepared = client.post("/api/download/prepare", json={"job": first.id})
        assert prepared.status_code == 200
        assert client.get(f"/api/download?job={second.id}").status_code == 429
        assert client.get(prepared.json()["download_url"]).status_code == 200


@pytest.mark.parametrize("chunked", [False, True])
def test_prepare_rejects_an_oversized_body(chunked):
    body = b'{"job":"job_12345678","unused":"' + b"x" * 8192 + b'"}'
    with TestClient(main_mod.app, base_url="http://localhost") as client:
        result = client.post(
            "/api/download/prepare",
            content=iter((body[:3000], body[3000:])) if chunked else body,
            headers={"Content-Type": "application/json"},
        )
    assert result.status_code == 413


def test_download_prepare_rate_limit_and_busy_return_429(monkeypatch):
    with TestClient(main_mod.app) as client:
        job = _create_job()

        # 1. Rate limiter exceeded
        exhausted_rate = SlidingWindowRateLimiter(limit=0, window=60.0)
        monkeypatch.setattr(main_mod, "DOWNLOAD_PREPARE_RATE", exhausted_rate)
        resp = client.post("/api/download/prepare", json={"job": job.id})
        assert resp.status_code == 429

        # 2. Transfer admission saturated
        monkeypatch.setattr(main_mod, "DOWNLOAD_PREPARE_RATE", SlidingWindowRateLimiter(limit=100, window=60.0))
        busy_transfer = CapacityLimiter(1)
        held = busy_transfer.try_acquire()
        assert held is not None
        monkeypatch.setattr(main_mod, "DOWNLOAD_TRANSFER_ADMISSION", busy_transfer)
        try:
            resp = client.post("/api/download/prepare", json={"job": job.id})
            assert resp.status_code == 429
        finally:
            held.release()

        # 3. Materialize raises ResourceBusy
        async def raise_busy(*_args, **_kwargs):
            raise ResourceBusy("已有下载正在进行，请稍后重试")

        monkeypatch.setattr(main_mod.DOWNLOAD_PROCESS_WORK, "run", raise_busy)
        resp = client.post("/api/download/prepare", json={"job": job.id})
        assert resp.status_code == 429
        assert "已有下载正在进行" in resp.json()["detail"]


def test_download_prepare_upstream_failure_returns_502_and_cleans_up(monkeypatch):
    job = _create_job()
    cleaned = []

    async def raise_runtime(*_args, **_kwargs):
        raise RuntimeError("upstream reset")

    monkeypatch.setattr(main_mod.DOWNLOAD_PROCESS_WORK, "run", raise_runtime)
    monkeypatch.setattr(main_mod, "cleanup_job_artifacts", lambda item: cleaned.append(item.id))

    with TestClient(main_mod.app) as client:
        resp = client.post("/api/download/prepare", json={"job": job.id})
    assert resp.status_code == 502
    assert resp.json()["detail"] == "下载失败"
    assert "upstream reset" not in resp.text
    assert cleaned == [job.id]


def test_download_prepare_timeout_returns_504_and_cleans_up(monkeypatch):
    job = _create_job()
    cleaned = []

    async def raise_timeout(*_args, **_kwargs):
        raise asyncio.TimeoutError()

    monkeypatch.setattr(main_mod.DOWNLOAD_PROCESS_WORK, "run", raise_timeout)
    monkeypatch.setattr(main_mod, "cleanup_job_artifacts", lambda item: cleaned.append(item.id))

    with TestClient(main_mod.app) as client:
        resp = client.post("/api/download/prepare", json={"job": job.id})
    assert resp.status_code == 504
    assert "超时" in resp.json()["detail"]
    assert cleaned == [job.id]


def test_download_prepare_rejects_cross_origin():
    with TestClient(main_mod.app) as client:
        resp = client.post(
            "/api/download/prepare",
            headers={"Origin": "https://attacker.example"},
            json={"job": "job_12345678"},
        )
    assert resp.status_code == 403
