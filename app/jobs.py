"""In-memory parse jobs. Source page URL is kept only in process memory."""

from __future__ import annotations

import os
import threading
import time
import uuid
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

from .config import COOKIE_UPLOAD_DIR, DOWNLOAD_DIR

JOB_TTL_SECONDS = 3600.0
MAX_JOBS = 200


@dataclass
class Job:
    id: str
    page_url: str
    title: str
    ext: str
    filesize: int | None
    thumbnail: str | None
    extractor: str
    platform: str
    direct_url: str | None
    needs_merge: bool = False
    filepath: Path | None = None
    created_at: float = field(default_factory=time.time)
    extra: dict[str, Any] = field(default_factory=dict)
    lock: threading.Lock = field(default_factory=threading.Lock, repr=False, compare=False)

    def __getstate__(self) -> dict[str, Any]:
        state = dict(self.__dict__)
        state.pop("lock", None)
        return state

    def __setstate__(self, state: dict[str, Any]) -> None:
        self.__dict__.update(state)
        self.lock = threading.Lock()


def _cleanup_job_files(job: Job, cookie_upload_dir: Path = COOKIE_UPLOAD_DIR) -> None:
    if job.filepath:
        try:
            Path(job.filepath).unlink(missing_ok=True)
        except OSError:
            pass
    uploaded = (job.extra or {}).get("uploaded_cookiefile")
    if uploaded:
        try:
            p = Path(uploaded).resolve()
            if cookie_upload_dir.resolve() in p.parents:
                p.unlink(missing_ok=True)
        except OSError:
            pass


class JobStore:
    def __init__(
        self,
        ttl: float = JOB_TTL_SECONDS,
        max_jobs: int = MAX_JOBS,
        download_dir: Path = DOWNLOAD_DIR,
        cookie_upload_dir: Path = COOKIE_UPLOAD_DIR,
    ) -> None:
        self._lock = threading.Lock()
        self._jobs: dict[str, Job] = {}
        self._ttl = ttl
        self._max_jobs = max_jobs
        self._download_dir = download_dir
        self._cookie_upload_dir = cookie_upload_dir

    def _evict_locked(self, now: float) -> list[Job]:
        removed: list[Job] = []
        expired_ids = [jid for jid, job in self._jobs.items() if now - job.created_at > self._ttl]
        for jid in expired_ids:
            removed.append(self._jobs.pop(jid))
        if len(self._jobs) > self._max_jobs:
            overflow = len(self._jobs) - self._max_jobs
            oldest = sorted(self._jobs.values(), key=lambda j: j.created_at)[:overflow]
            for job in oldest:
                self._jobs.pop(job.id, None)
                removed.append(job)
        return removed

    def cleanup(self, now: float | None = None) -> int:
        ts = time.time() if now is None else now
        with self._lock:
            removed = self._evict_locked(ts)
        for job in removed:
            _cleanup_job_files(job, self._cookie_upload_dir)
        return len(removed)

    def cleanup_orphans(self, now: float | None = None, max_age: float | None = None) -> int:
        """Remove old files not referenced by a live job, including crash leftovers."""
        ts = time.time() if now is None else now
        age = self._ttl if max_age is None else max_age
        root_str = str(self._download_dir.resolve())
        gitkeep_str = os.path.join(root_str, ".gitkeep")
        with self._lock:
            active: set[str] = set()
            for job in self._jobs.values():
                if job.filepath:
                    active.add(os.path.realpath(job.filepath))
                uploaded = (job.extra or {}).get("uploaded_cookiefile")
                if uploaded:
                    active.add(os.path.realpath(uploaded))
        removed = 0
        if not os.path.isdir(root_str):
            return removed
        stack = [root_str]
        while stack:
            current_dir = stack.pop()
            try:
                with os.scandir(current_dir) as it:
                    for entry in it:
                        try:
                            if entry.is_dir(follow_symlinks=False):
                                stack.append(entry.path)
                                continue
                            if not entry.is_file(follow_symlinks=False):
                                continue
                            path_str = entry.path
                            if path_str == gitkeep_str or path_str in active:
                                continue
                            if ts - entry.stat(follow_symlinks=False).st_mtime <= age:
                                continue
                            os.unlink(path_str)
                            removed += 1
                        except OSError:
                            continue
            except OSError:
                continue
        return removed

    def close(self) -> int:
        """Drop all in-memory jobs and their owned files during shutdown."""
        with self._lock:
            removed = list(self._jobs.values())
            self._jobs.clear()
        for job in removed:
            _cleanup_job_files(job, self._cookie_upload_dir)
        return len(removed)

    def cleanup_jobs(self, jobs: list[Job]) -> None:
        for job in jobs:
            _cleanup_job_files(job, self._cookie_upload_dir)

    def create_with_evicted(self, **kwargs) -> tuple[Job, list[Job]]:
        job_id = uuid.uuid4().hex
        job = Job(id=job_id, **kwargs)
        now = time.time()
        with self._lock:
            self._jobs[job_id] = job
            removed = self._evict_locked(now)
        return job, removed

    def create(self, **kwargs) -> Job:
        job, removed = self.create_with_evicted(**kwargs)
        self.cleanup_jobs(removed)
        return job

    def get_with_expired(self, job_id: str) -> tuple[Job | None, Job | None]:
        now = time.time()
        with self._lock:
            job = self._jobs.get(job_id)
            if job is not None and now - job.created_at > self._ttl:
                self._jobs.pop(job_id, None)
                return None, job
            return job, None

    def get(self, job_id: str) -> Job | None:
        job, expired = self.get_with_expired(job_id)
        if expired is not None:
            self.cleanup_jobs([expired])
        return job

    def set_path(self, job_id: str, path: Path) -> None:
        with self._lock:
            job = self._jobs.get(job_id)
            if job:
                job.filepath = path


STORE = JobStore()
DOWNLOAD_DIR.mkdir(parents=True, exist_ok=True)
