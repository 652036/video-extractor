"""Lightweight local validating HTTP/CONNECT egress proxy backed by app/network.py."""

from __future__ import annotations

import atexit
import base64
import hmac
import os
import secrets
import selectors
import socket
import threading
import time
from typing import Mapping
from urllib.parse import urlsplit

from .network import BlockedUrlError, validate_and_resolve_url

_MAX_HEADER_BYTES = 64 * 1024
_RELAY_CHUNK_BYTES = 64 * 1024
_DEFAULT_CONNECT_TIMEOUT = 15.0
_DEFAULT_IDLE_TIMEOUT = 60.0
_DEFAULT_MAX_CLIENT_THREADS = 64
_DEFAULT_DRAIN_TIMEOUT = 0.1

_STRIPPED_PROXY_ENV_KEYS = frozenset(
    {
        "HTTP_PROXY",
        "HTTPS_PROXY",
        "ALL_PROXY",
        "NO_PROXY",
        "FTP_PROXY",
        "SOCKS_PROXY",
    }
)
_PROXY_SINGLETON_LOCK = threading.Lock()
_PROXY_SINGLETON: ValidatingEgressProxy | None = None


def proxy_subprocess_env(
    proxy_url: str,
    base_env: Mapping[str, str] | None = None,
) -> dict[str, str]:
    """Return a subprocess environment forcing all HTTP(S) traffic through *proxy_url*."""
    env = dict(os.environ if base_env is None else base_env)
    for key in list(env):
        if key.upper() in _STRIPPED_PROXY_ENV_KEYS:
            env.pop(key, None)
    env["HTTP_PROXY"] = proxy_url
    env["http_proxy"] = proxy_url
    env["HTTPS_PROXY"] = proxy_url
    env["https_proxy"] = proxy_url
    env["ALL_PROXY"] = proxy_url
    env["all_proxy"] = proxy_url
    env["NO_PROXY"] = ""
    env["no_proxy"] = ""
    return env


def _is_ascii_digits(value: str) -> bool:
    return bool(value) and value.isascii() and value.isdigit()


def _send_http_error(sock: socket.socket, status: int, reason: str, body: str = "", extra_headers: str = "") -> None:
    payload = body.encode("utf-8", errors="replace")
    raw = (
        f"HTTP/1.1 {status} {reason}\r\n"
        f"{extra_headers}"
        f"Content-Type: text/plain; charset=utf-8\r\n"
        f"Content-Length: {len(payload)}\r\n"
        f"Connection: close\r\n"
        f"\r\n"
    ).encode("ascii") + payload
    try:
        sock.sendall(raw)
    except OSError:
        pass


def _parse_connect_authority(target: str) -> tuple[str, int] | None:
    """Parse ``host:port`` or ``[ipv6]:port`` from a CONNECT request target."""
    if not target or any(ch.isspace() for ch in target) or "/" in target or "@" in target:
        return None
    if target.startswith("["):
        end = target.find("]")
        if end < 0 or end + 1 >= len(target) or target[end + 1] != ":":
            return None
        host = target[: end + 1]
        port_raw = target[end + 2 :]
    else:
        if target.count(":") != 1:
            return None
        host, port_raw = target.rsplit(":", 1)
    if not host or not _is_ascii_digits(port_raw):
        return None
    port = int(port_raw)
    if port < 1 or port > 65535:
        return None
    return host, port


def _connect_pinned_ip(ips: list[str], port: int, timeout: float) -> socket.socket:
    """Connect directly to one of the already-validated public IP literals."""
    last_exc: OSError | None = None
    for ip in ips:
        try:
            return socket.create_connection((ip, port), timeout=timeout)
        except OSError as exc:
            last_exc = exc
    if last_exc is not None:
        raise last_exc
    raise OSError("No validated IP addresses available")


def _relay_bidirectional(
    client_sock: socket.socket,
    upstream_sock: socket.socket,
    idle_timeout: float,
    wakeup_sock: socket.socket | None = None,
) -> None:
    """Relay bytes between client and upstream sockets until both sides finish."""
    sel = selectors.DefaultSelector()
    try:
        client_sock.setblocking(False)
        upstream_sock.setblocking(False)
        sel.register(client_sock, selectors.EVENT_READ, upstream_sock)
        sel.register(upstream_sock, selectors.EVENT_READ, client_sock)
        if wakeup_sock is not None:
            try:
                wakeup_sock.setblocking(False)
                sel.register(wakeup_sock, selectors.EVENT_READ, None)
            except (OSError, ValueError):
                return
        while any(key.data is not None for key in sel.get_map().values()):
            events = sel.select(timeout=idle_timeout)
            if not events:
                break
            for key, _ in events:
                if key.data is None:
                    return
                src: socket.socket = key.fileobj  # type: ignore[assignment]
                dst: socket.socket = key.data
                try:
                    data = src.recv(_RELAY_CHUNK_BYTES)
                except BlockingIOError:
                    continue
                except OSError:
                    data = b""
                if not data:
                    if src is client_sock:
                        try:
                            upstream_sock.close()
                        except OSError:
                            pass
                        return
                    try:
                        sel.unregister(src)
                    except (KeyError, ValueError):
                        pass
                    try:
                        dst.shutdown(socket.SHUT_WR)
                    except OSError:
                        pass
                    continue
                try:
                    dst.setblocking(True)
                    dst.settimeout(idle_timeout)
                    dst.sendall(data)
                    dst.setblocking(False)
                except OSError:
                    return
    finally:
        sel.close()


class ValidatingEgressProxy:
    """Localhost-only authenticated HTTP/CONNECT proxy enforcing app/network.py policy."""

    def __init__(
        self,
        *,
        connect_timeout: float = _DEFAULT_CONNECT_TIMEOUT,
        idle_timeout: float = _DEFAULT_IDLE_TIMEOUT,
        max_client_threads: int = _DEFAULT_MAX_CLIENT_THREADS,
    ) -> None:
        if max_client_threads < 1:
            raise ValueError("max_client_threads must be positive")
        self._connect_timeout = connect_timeout
        self._idle_timeout = idle_timeout
        self._max_client_threads = max_client_threads
        self.username = "veproxy"
        self.password = secrets.token_urlsafe(24)
        self._expected_auth = base64.b64encode(
            f"{self.username}:{self.password}".encode("utf-8")
        ).decode("ascii")

        self._server_sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self._server_sock.bind(("127.0.0.1", 0))
        self._server_sock.listen(64)
        self.host, self.port = self._server_sock.getsockname()
        self.proxy_url = f"http://{self.username}:{self.password}@{self.host}:{self.port}"

        self._closed = threading.Event()
        self._wakeup_r, self._wakeup_w = socket.socketpair()
        self._wakeup_r.setblocking(False)
        self._state_lock = threading.Lock()
        self._active_handlers: dict[threading.Thread, set[socket.socket]] = {}
        self._exiting_threads: set[threading.Thread] = set()
        self._accept_thread = threading.Thread(
            target=self._accept_loop,
            name=f"egress-proxy-{self.port}",
            daemon=True,
        )
        self._accept_thread.start()

    def __enter__(self) -> ValidatingEgressProxy:
        return self

    def __exit__(self, *args) -> None:
        self.close()

    def _prune_exiting_threads_locked(self) -> None:
        dead = [thread for thread in self._exiting_threads if not thread.is_alive()]
        for thread in dead:
            self._exiting_threads.discard(thread)

    def _register_socket(self, sock: socket.socket) -> bool:
        current = threading.current_thread()
        with self._state_lock:
            if self._closed.is_set():
                return False
            sockets = self._active_handlers.get(current)
            if sockets is not None:
                sockets.add(sock)
            return True

    def _unregister_socket(self, sock: socket.socket) -> None:
        current = threading.current_thread()
        with self._state_lock:
            sockets = self._active_handlers.get(current)
            if sockets is not None:
                sockets.discard(sock)

    def drain_client_threads(self, timeout: float = _DEFAULT_DRAIN_TIMEOUT) -> bool:
        """Wait up to *timeout* seconds for tracked client handler threads to exit.

        Does not force-close active sockets so genuinely leaked connections remain
        detectable by thread audits.
        """
        deadline = time.monotonic() + max(0.0, timeout)
        current = threading.current_thread()
        while True:
            with self._state_lock:
                self._prune_exiting_threads_locked()
                pending = [
                    thread
                    for thread in (*self._active_handlers, *self._exiting_threads)
                    if thread is not current and thread.is_alive()
                ]
            if not pending:
                return True
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                return False
            for thread in pending:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    return False
                if thread.ident is not None:
                    thread.join(timeout=remaining)

    def close(self) -> None:
        if self._closed.is_set():
            return
        self._closed.set()
        try:
            self._server_sock.close()
        except OSError:
            pass
        try:
            self._wakeup_w.close()
        except OSError:
            pass
        if self._accept_thread.is_alive() and threading.current_thread() is not self._accept_thread:
            self._accept_thread.join(timeout=1.0)
        current = threading.current_thread()
        with self._state_lock:
            self._prune_exiting_threads_locked()
            sockets = [sock for sock_set in self._active_handlers.values() for sock in sock_set]
            threads = [
                thread
                for thread in (*self._active_handlers, *self._exiting_threads)
                if thread is not current
            ]
        for sock in sockets:
            try:
                sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            try:
                sock.close()
            except OSError:
                pass
        deadline = time.monotonic() + 1.0
        for thread in threads:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                break
            if thread.ident is not None and thread.is_alive():
                thread.join(timeout=remaining)
        try:
            self._wakeup_r.close()
        except OSError:
            pass
        with self._state_lock:
            self._prune_exiting_threads_locked()

    def _accept_loop(self) -> None:
        while not self._closed.is_set():
            try:
                client_sock, _ = self._server_sock.accept()
            except OSError:
                break
            worker = threading.Thread(
                target=self._handle_client,
                args=(client_sock,),
                daemon=True,
            )
            reject_reason: str | None = None
            with self._state_lock:
                self._prune_exiting_threads_locked()
                if self._closed.is_set():
                    reject_reason = "closed"
                elif len(self._active_handlers) >= self._max_client_threads:
                    reject_reason = "limit"
                else:
                    self._active_handlers[worker] = {client_sock}
                    try:
                        worker.start()
                    except Exception:
                        self._active_handlers.pop(worker, None)
                        reject_reason = "start_failed"
            if reject_reason is not None:
                if reject_reason == "limit":
                    try:
                        client_sock.settimeout(0.5)
                    except OSError:
                        pass
                    _send_http_error(client_sock, 503, "Service Unavailable", "Too many proxy connections")
                try:
                    client_sock.close()
                except OSError:
                    pass
                if reject_reason == "closed":
                    break

    def _check_proxy_auth(self, headers: list[tuple[str, str]]) -> bool:
        for name, value in headers:
            if name.lower() != "proxy-authorization":
                continue
            parts = value.strip().split(None, 1)
            if len(parts) == 2 and parts[0].lower() == "basic":
                if hmac.compare_digest(parts[1].strip(), self._expected_auth):
                    return True
        return False

    def _read_request_head(self, sock: socket.socket) -> tuple[bytes, bytes] | None:
        buf = bytearray()
        while b"\r\n\r\n" not in buf:
            if len(buf) > _MAX_HEADER_BYTES:
                return None
            try:
                chunk = sock.recv(4096)
            except OSError:
                return None
            if not chunk:
                return None
            buf.extend(chunk)
        idx = buf.index(b"\r\n\r\n")
        return bytes(buf[:idx]), bytes(buf[idx + 4 :])

    def _handle_client(self, client_sock: socket.socket) -> None:
        try:
            client_sock.settimeout(self._idle_timeout)
            head_and_rest = self._read_request_head(client_sock)
            if head_and_rest is None:
                _send_http_error(client_sock, 400, "Bad Request")
                return
            head_bytes, leftover = head_and_rest
            try:
                head_text = head_bytes.decode("iso-8859-1")
            except UnicodeDecodeError:
                _send_http_error(client_sock, 400, "Bad Request")
                return

            lines = head_text.split("\r\n")
            if not lines:
                _send_http_error(client_sock, 400, "Bad Request")
                return
            parts = lines[0].split(" ", 2)
            if len(parts) != 3:
                _send_http_error(client_sock, 400, "Bad Request")
                return
            method, target, version = parts
            if not version.upper().startswith("HTTP/"):
                _send_http_error(client_sock, 400, "Bad Request")
                return

            headers: list[tuple[str, str]] = []
            for line in lines[1:]:
                if ":" not in line:
                    _send_http_error(client_sock, 400, "Bad Request")
                    return
                name, value = line.split(":", 1)
                headers.append((name.strip(), value.strip()))

            if not self._check_proxy_auth(headers):
                _send_http_error(
                    client_sock,
                    407,
                    "Proxy Authentication Required",
                    body="Proxy authentication required",
                    extra_headers='Proxy-Authenticate: Basic realm="video-extractor"\r\n',
                )
                return

            if method.upper() == "CONNECT":
                self._handle_connect(client_sock, target, leftover)
            else:
                self._handle_http(client_sock, method, target, version, headers, leftover)
        except Exception:
            _send_http_error(client_sock, 502, "Bad Gateway")
        finally:
            try:
                client_sock.close()
            except OSError:
                pass
            current = threading.current_thread()
            with self._state_lock:
                self._active_handlers.pop(current, None)
                self._exiting_threads.add(current)
                self._prune_exiting_threads_locked()

    def _handle_connect(self, client_sock: socket.socket, target: str, leftover: bytes = b"") -> None:
        parsed = _parse_connect_authority(target)
        if parsed is None:
            _send_http_error(client_sock, 400, "Bad Request", "Invalid CONNECT target")
            return
        host, port = parsed
        try:
            ips = validate_and_resolve_url(f"https://{host}:{port}/", require_resolution=True)
        except BlockedUrlError as exc:
            _send_http_error(client_sock, 403, "Forbidden", str(exc))
            return

        upstream_sock: socket.socket | None = None
        sent_established = False
        try:
            upstream_sock = _connect_pinned_ip(ips, port, timeout=self._connect_timeout)
            if not self._register_socket(upstream_sock):
                return
            sent_established = True
            client_sock.sendall(b"HTTP/1.1 200 Connection Established\r\n\r\n")
            if leftover:
                upstream_sock.settimeout(self._idle_timeout)
                upstream_sock.sendall(leftover)
            _relay_bidirectional(client_sock, upstream_sock, self._idle_timeout, wakeup_sock=self._wakeup_r)
        except OSError as exc:
            if not sent_established:
                _send_http_error(client_sock, 502, "Bad Gateway", str(exc))
        finally:
            if upstream_sock is not None:
                self._unregister_socket(upstream_sock)
                try:
                    upstream_sock.close()
                except OSError:
                    pass

    def _handle_http(
        self,
        client_sock: socket.socket,
        method: str,
        target: str,
        version: str,
        headers: list[tuple[str, str]],
        leftover: bytes,
    ) -> None:
        try:
            split = urlsplit(target)
            port = split.port if split.port is not None else 80
        except ValueError:
            _send_http_error(client_sock, 400, "Bad Request", "Invalid URL")
            return
        if port < 1 or port > 65535:
            _send_http_error(client_sock, 400, "Bad Request", "Invalid port")
            return

        if (split.scheme or "").lower() != "http":
            _send_http_error(client_sock, 403, "Forbidden", "Only HTTP proxy requests or CONNECT are allowed")
            return

        try:
            ips = validate_and_resolve_url(target, require_resolution=True)
        except BlockedUrlError as exc:
            _send_http_error(client_sock, 403, "Forbidden", str(exc))
            return

        origin_path = split.path or "/"
        if split.query:
            origin_path = f"{origin_path}?{split.query}"

        has_host = False
        content_length: int | None = None
        has_transfer_encoding = False
        is_chunked = False
        forwarded_headers: list[tuple[str, str]] = []
        for name, value in headers:
            low = name.lower()
            if low in {"proxy-authorization", "proxy-connection", "connection"}:
                continue
            if low == "host":
                has_host = True
            elif low == "content-length":
                if not _is_ascii_digits(value):
                    _send_http_error(client_sock, 400, "Bad Request", "Invalid Content-Length")
                    return
                parsed_length = int(value)
                if content_length is not None and content_length != parsed_length:
                    _send_http_error(client_sock, 400, "Bad Request", "Conflicting Content-Length headers")
                    return
                content_length = parsed_length
            elif low == "transfer-encoding":
                has_transfer_encoding = True
                if "chunked" in value.lower():
                    is_chunked = True
            forwarded_headers.append((name, value))

        if has_transfer_encoding and content_length is not None:
            _send_http_error(client_sock, 400, "Bad Request", "Conflicting Content-Length and Transfer-Encoding")
            return
        if has_transfer_encoding and not is_chunked:
            _send_http_error(client_sock, 400, "Bad Request", "Unsupported Transfer-Encoding")
            return

        if not has_host:
            host_header = split.netloc
            forwarded_headers.insert(0, ("Host", host_header))
        forwarded_headers.append(("Connection", "close"))

        upstream_sock: socket.socket | None = None
        sent_any = False
        try:
            upstream_sock = _connect_pinned_ip(ips, port, timeout=self._connect_timeout)
            if not self._register_socket(upstream_sock):
                return
            upstream_sock.settimeout(self._idle_timeout)

            req_lines = [f"{method} {origin_path} {version}"]
            req_lines.extend(f"{k}: {v}" for k, v in forwarded_headers)
            req_head = ("\r\n".join(req_lines) + "\r\n\r\n").encode("iso-8859-1")
            upstream_sock.sendall(req_head)

            if is_chunked:
                self._forward_chunked_body(client_sock, upstream_sock, leftover)
            elif content_length is not None and content_length > 0:
                self._forward_fixed_body(client_sock, upstream_sock, leftover, content_length)

            while True:
                chunk = upstream_sock.recv(_RELAY_CHUNK_BYTES)
                if not chunk:
                    break
                sent_any = True
                client_sock.sendall(chunk)
        except OSError as exc:
            if not sent_any:
                _send_http_error(client_sock, 502, "Bad Gateway", str(exc))
        finally:
            if upstream_sock is not None:
                self._unregister_socket(upstream_sock)
                try:
                    upstream_sock.close()
                except OSError:
                    pass

    def _forward_fixed_body(
        self,
        client_sock: socket.socket,
        upstream_sock: socket.socket,
        leftover: bytes,
        content_length: int,
    ) -> None:
        remaining = content_length
        if leftover:
            to_send = leftover[:remaining]
            upstream_sock.sendall(to_send)
            remaining -= len(to_send)
        while remaining > 0:
            chunk = client_sock.recv(min(_RELAY_CHUNK_BYTES, remaining))
            if not chunk:
                break
            upstream_sock.sendall(chunk)
            remaining -= len(chunk)

    def _forward_chunked_body(
        self,
        client_sock: socket.socket,
        upstream_sock: socket.socket,
        leftover: bytes,
    ) -> None:
        buf = bytearray(leftover)

        def read_more() -> bool:
            chunk = client_sock.recv(_RELAY_CHUNK_BYTES)
            if not chunk:
                return False
            buf.extend(chunk)
            return True

        while True:
            while b"\r\n" not in buf:
                if not read_more():
                    return
            line_end = buf.index(b"\r\n")
            size_line = bytes(buf[: line_end + 2])
            del buf[: line_end + 2]
            upstream_sock.sendall(size_line)

            size_token = size_line.split(b";", 1)[0].strip()
            try:
                chunk_size = int(size_token, 16)
            except ValueError:
                return
            if chunk_size == 0:
                while len(buf) < 2:
                    if not read_more():
                        if buf:
                            upstream_sock.sendall(bytes(buf))
                        return
                if buf[:2] == b"\r\n":
                    upstream_sock.sendall(b"\r\n")
                    return
                while b"\r\n\r\n" not in buf:
                    if len(buf) > _MAX_HEADER_BYTES:
                        raise OSError("Chunked trailer section too large")
                    if not read_more():
                        break
                if b"\r\n\r\n" in buf:
                    end = buf.index(b"\r\n\r\n") + 4
                    upstream_sock.sendall(bytes(buf[:end]))
                elif buf:
                    upstream_sock.sendall(bytes(buf))
                return

            needed = chunk_size + 2  # payload + trailing CRLF
            while len(buf) < needed:
                if not read_more():
                    if buf:
                        upstream_sock.sendall(bytes(buf))
                    return
            upstream_sock.sendall(bytes(buf[:needed]))
            del buf[:needed]


def get_egress_proxy() -> ValidatingEgressProxy:
    """Return a lazily started process-local ValidatingEgressProxy."""
    global _PROXY_SINGLETON
    with _PROXY_SINGLETON_LOCK:
        if _PROXY_SINGLETON is None or _PROXY_SINGLETON._closed.is_set():
            _PROXY_SINGLETON = ValidatingEgressProxy()
        return _PROXY_SINGLETON


def known_background_threads() -> tuple[threading.Thread, ...]:
    """Return live persistent background threads owned by this module."""
    with _PROXY_SINGLETON_LOCK:
        proxy = _PROXY_SINGLETON
    if proxy is None or proxy._closed.is_set():
        return ()
    accept_thread = proxy._accept_thread
    if not accept_thread.is_alive():
        return ()
    return (accept_thread,)


def drain_egress_proxy_threads(timeout: float = _DEFAULT_DRAIN_TIMEOUT) -> bool:
    """Wait briefly for tracked client handler threads on the singleton proxy to exit."""
    with _PROXY_SINGLETON_LOCK:
        proxy = _PROXY_SINGLETON
    if proxy is None or proxy._closed.is_set():
        return True
    return proxy.drain_client_threads(timeout=timeout)


def _shutdown_egress_proxy() -> None:
    global _PROXY_SINGLETON
    with _PROXY_SINGLETON_LOCK:
        if _PROXY_SINGLETON is not None:
            _PROXY_SINGLETON.close()
            _PROXY_SINGLETON = None


atexit.register(_shutdown_egress_proxy)
