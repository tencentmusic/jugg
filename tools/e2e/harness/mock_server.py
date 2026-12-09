"""Local HTTP mock server for Jugg backend and diagnostics report upload tests."""

from __future__ import annotations

from dataclasses import dataclass, field
from email import policy as email_policy
from email.parser import BytesParser
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import io
import json
import threading
from typing import Any, Optional, Sequence
from urllib.parse import urlsplit
import zipfile


@dataclass
class RecordedRequest:
    """Captured HTTP request received by MockJuggServer."""

    method: str
    path: str
    raw_path: str
    headers: dict[str, str]
    body: bytes
    sha256: str
    body_sha256: str
    file_sha256: Optional[str] = None
    file_name: Optional[str] = None
    file_bytes: Optional[bytes] = None
    form_fields: dict[str, str] = field(default_factory=dict)
    zip_entries: list[str] = field(default_factory=list)
    zip_contents: dict[str, bytes] = field(default_factory=dict)
    response_status: int = 200
    assigned_report_id: Optional[str] = None


def _sha256_hex(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _parse_multipart_form(
    content_type: str,
    body: bytes,
) -> tuple[dict[str, str], Optional[str], Optional[bytes]]:
    """Parse multipart/form-data payload using stdlib email.parser (Python 3.7+ safe)."""
    header_block = (
        f"Content-Type: {content_type}\r\nMIME-Version: 1.0\r\n\r\n".encode("latin-1")
    )
    msg = BytesParser(policy=email_policy.default).parsebytes(header_block + body)
    if not msg.is_multipart():
        return {}, None, None

    form_fields: dict[str, str] = {}
    file_name: Optional[str] = None
    file_bytes: Optional[bytes] = None

    for part in msg.iter_parts():
        field_name = part.get_param("name", header="content-disposition")
        filename = part.get_filename()
        payload = part.get_payload(decode=True)
        if payload is None:
            raw_payload = part.get_payload()
            payload = raw_payload.encode("utf-8") if isinstance(raw_payload, str) else b""

        if filename is not None or field_name == "file":
            file_name = filename
            file_bytes = payload
        elif field_name:
            form_fields[str(field_name)] = payload.decode("utf-8", errors="replace")

    return form_fields, file_name, file_bytes


def _extract_zip_info(raw_bytes: Optional[bytes]) -> tuple[list[str], dict[str, bytes]]:
    """Extract sorted ZIP entry names and contents when ``raw_bytes`` is a valid ZIP archive."""
    if not raw_bytes:
        return [], {}
    buf = io.BytesIO(raw_bytes)
    if not zipfile.is_zipfile(buf):
        return [], {}
    buf.seek(0)
    entries: list[str] = []
    contents: dict[str, bytes] = {}
    try:
        with zipfile.ZipFile(buf, "r") as zf:
            for name in zf.namelist():
                entries.append(name)
                contents[name] = zf.read(name)
    except zipfile.BadZipFile:
        return [], {}
    return entries, contents


class MockJuggServer:
    """Thread-safe loopback HTTP mock server matching Jugg's backend and upload protocol.

    Implements ``POST /report_issue`` matching ``IssueReportUploader.kt`` (multipart
    ``file`` ZIP upload + optional auto-upload metadata returning JSON
    ``{"reportId": "<id>"}``), along with benign 200 stubs for ``POST /report_event``,
    ``GET /check_update``, and ``GET /check_hot_update``.
    """

    def __init__(
        self,
        *,
        host: str = "127.0.0.1",
        port: int = 0,
        report_id_prefix: str = "mock-report-",
        fail_status: Optional[int] = None,
        fail_body: str = '{"error":"simulated server error"}',
    ) -> None:
        self.host = host
        self._requested_port = port
        self._report_id_prefix = report_id_prefix
        self._fail_status: Optional[int] = fail_status
        self._fail_body: str = fail_body
        self._fail_paths: Optional[set[str]] = None

        self._lock = threading.Lock()
        self._requests: list[RecordedRequest] = []
        self._report_seq = 0
        self._server: Optional[ThreadingHTTPServer] = None
        self._thread: Optional[threading.Thread] = None

    @property
    def port(self) -> int:
        if self._server is None:
            raise RuntimeError("MockJuggServer has not been started")
        return int(self._server.server_address[1])

    @property
    def base_url(self) -> str:
        """Base HTTP URL without trailing slash (suitable for Jugg ``serverUrl``)."""
        return f"http://{self.host}:{self.port}"

    @property
    def upload_url(self) -> str:
        """Exact diagnostics upload URL (``<base_url>/report_issue``)."""
        return f"{self.base_url}/report_issue"

    @property
    def requests(self) -> list[RecordedRequest]:
        """Return a snapshot list of all received requests."""
        with self._lock:
            return list(self._requests)

    @property
    def report_requests(self) -> list[RecordedRequest]:
        """Return a snapshot list of requests sent to ``/report_issue``."""
        with self._lock:
            return [r for r in self._requests if r.path == "/report_issue"]

    def clear_requests(self) -> None:
        """Clear all recorded requests."""
        with self._lock:
            self._requests.clear()

    def set_failure(
        self,
        status_code: int = 500,
        body: str = '{"error":"simulated server error"}',
        paths: Optional[Sequence[str]] = None,
    ) -> None:
        """Force the server to respond with ``status_code`` for all or specified paths."""
        with self._lock:
            self._fail_status = int(status_code)
            self._fail_body = body
            self._fail_paths = set(paths) if paths is not None else None

    def clear_failure(self) -> None:
        """Disable simulated failure responses."""
        with self._lock:
            self._fail_status = None
            self._fail_paths = None

    def _next_report_id(self) -> str:
        self._report_seq += 1
        return f"{self._report_id_prefix}{self._report_seq:04d}"

    def _handle_request(
        self,
        method: str,
        raw_path: str,
        headers: dict[str, str],
        body: bytes,
    ) -> tuple[int, str, bytes]:
        parsed = urlsplit(raw_path)
        path = parsed.path or "/"
        content_type = headers.get("content-type", "")

        form_fields: dict[str, str] = {}
        file_name: Optional[str] = None
        file_bytes: Optional[bytes] = None
        if "multipart/form-data" in content_type.lower():
            form_fields, file_name, file_bytes = _parse_multipart_form(content_type, body)

        zip_source = file_bytes if file_bytes is not None else body
        zip_entries, zip_contents = _extract_zip_info(zip_source)

        body_sha256 = _sha256_hex(body)
        file_sha256 = _sha256_hex(file_bytes) if file_bytes is not None else None
        primary_sha256 = file_sha256 if file_sha256 is not None else body_sha256

        with self._lock:
            should_fail = self._fail_status is not None and (
                self._fail_paths is None or path in self._fail_paths
            )
            if should_fail:
                status = int(self._fail_status or 500)
                resp_body = self._fail_body.encode("utf-8")
                assigned_id: Optional[str] = None
                resp_ct = "application/json; charset=utf-8"
            elif method == "POST" and path == "/report_issue":
                status = 200
                assigned_id = self._next_report_id()
                resp_body = json.dumps({"reportId": assigned_id}).encode("utf-8")
                resp_ct = "application/json; charset=utf-8"
            elif method == "POST" and path == "/report_event":
                status = 200
                assigned_id = None
                resp_body = b'{"status":"ok"}'
                resp_ct = "application/json; charset=utf-8"
            elif method == "GET" and path in ("/check_update", "/check_hot_update"):
                status = 200
                assigned_id = None
                resp_body = b"{}"
                resp_ct = "application/json; charset=utf-8"
            else:
                status = 404
                assigned_id = None
                resp_body = json.dumps({"error": f"unhandled endpoint: {method} {path}"}).encode("utf-8")
                resp_ct = "application/json; charset=utf-8"

            record = RecordedRequest(
                method=method,
                path=path,
                raw_path=raw_path,
                headers=headers,
                body=body,
                sha256=primary_sha256,
                body_sha256=body_sha256,
                file_sha256=file_sha256,
                file_name=file_name,
                file_bytes=file_bytes,
                form_fields=form_fields,
                zip_entries=zip_entries,
                zip_contents=zip_contents,
                response_status=status,
                assigned_report_id=assigned_id,
            )
            self._requests.append(record)

        return status, resp_ct, resp_body

    def start(self) -> MockJuggServer:
        """Start the HTTP server in a background daemon thread."""
        if self._server is not None:
            return self

        parent = self

        class _Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
                # Silence noisy stderr access logs during unittest runs.
                return

            def _read_body(self) -> bytes:
                transfer_encoding = self.headers.get("Transfer-Encoding", "").lower()
                if "chunked" in transfer_encoding:
                    return self._read_chunked_body()
                length_header = self.headers.get("Content-Length")
                if not length_header:
                    return b""
                try:
                    length = int(length_header)
                except ValueError:
                    return b""
                return self.rfile.read(length) if length > 0 else b""

            def _read_chunked_body(self) -> bytes:
                chunks: list[bytes] = []
                while True:
                    line = self.rfile.readline().strip()
                    if not line:
                        break
                    size_token = line.split(b";", 1)[0]
                    size = int(size_token, 16)
                    if size == 0:
                        # Consume trailing headers and final CRLF.
                        while True:
                            trailer = self.rfile.readline()
                            if not trailer or trailer in (b"\r\n", b"\n"):
                                break
                        break
                    chunks.append(self.rfile.read(size))
                    # Consume trailing CRLF after chunk payload.
                    self.rfile.read(2)
                return b"".join(chunks)

            def _dispatch(self, method: str) -> None:
                body = self._read_body() if method in ("POST", "PUT", "PATCH") else b""
                headers = {k.lower(): v for k, v in self.headers.items()}
                status, content_type, resp_body = parent._handle_request(
                    method, self.path, headers, body
                )
                self.send_response(status)
                self.send_header("Content-Type", content_type)
                self.send_header("Content-Length", str(len(resp_body)))
                self.send_header("Connection", "close")
                self.end_headers()
                self.wfile.write(resp_body)

            def do_GET(self) -> None:
                self._dispatch("GET")

            def do_POST(self) -> None:
                self._dispatch("POST")

            def do_PUT(self) -> None:
                self._dispatch("PUT")

            def do_DELETE(self) -> None:
                self._dispatch("DELETE")

        server = ThreadingHTTPServer((self.host, self._requested_port), _Handler)
        server.daemon_threads = True
        thread = threading.Thread(
            target=server.serve_forever,
            kwargs={"poll_interval": 0.1},
            name=f"mock-jugg-server-{server.server_address[1]}",
            daemon=True,
        )
        thread.start()
        self._server = server
        self._thread = thread
        return self

    def stop(self) -> None:
        """Stop the HTTP server and join its background thread."""
        server = self._server
        thread = self._thread
        self._server = None
        self._thread = None
        if server is not None:
            try:
                server.shutdown()
            finally:
                server.server_close()
        if thread is not None and thread.is_alive():
            thread.join(timeout=5.0)

    def __enter__(self) -> MockJuggServer:
        return self.start()

    def __exit__(self, exc_type, exc_val, exc_tb) -> None:
        self.stop()
