"""Isolated Android Studio lifecycle manager and IdeE2eServer HTTP client.

Provides strict host isolation for IDE E2E suites:
- Dedicated temporary ``isolated_home`` (``HOME`` + ``-Duser.home`` + ``JAVA_TOOL_OPTIONS``)
  so neither Jugg 4.0.6 ``JuggCliAutoUpdater`` nor legacy 3.6.11 touches host
  ``~/.claude``, ``~/.codex``, ``~/.gemini``, ``~/.jugg``, ``~/.juggdir``, or ``~/.jugg-instances``
- Dedicated temporary ``idea.{config,system,plugins,log}.path`` directories
- Disjoint loopback ports allocated via ``PortRangeAllocator``
- All four required Jugg isolation JVM properties (``-Djugg.ide.e2e.port``,
  ``-Djugg.root.dir``, ``-Djugg.process.lease.dir``, ``-Djugg.mcp.port.range``)
- macOS launcher compliance (``STUDIO_VM_OPTIONS``, ``STUDIO_PROPERTIES``,
  ``arch -arm64`` on Apple Silicon, never ``setsid`` / ``start_new_session=True``)
- Per-client isolated ``--config`` JSON files and guaranteed teardown with zero orphan leases
"""

from __future__ import annotations

from dataclasses import dataclass, field
import http.client
import json
import os
from pathlib import Path
import platform
import re
import select
import shutil
import signal
import socket
import stat
import subprocess
import sys
import tempfile
import threading
import time
from typing import Any, Dict, Iterable, List, Optional, Sequence, Set, Tuple, Union
import urllib.error
import urllib.request
from xml.sax.saxutils import escape as xml_escape
import zipfile

from tools.e2e.harness.context import (
    DEFAULT_JUGG_PORT_MAX,
    DEFAULT_JUGG_PORT_MIN,
    DEFAULT_REPO_ROOT,
    E2eRuntimeContext,
    PortRangeAllocator,
    get_port_allocator,
)
from tools.e2e.harness.jugg_client import JuggClient
from tools.e2e.harness.worker import _AMBIENT_JUGG_ENV_KEYS, _is_pid_alive, _probe_lease_file

DEFAULT_STUDIO_APP = Path("/Applications/Android Studio Rabbit 2.app")
JUGG_RUN_CONFIG_TYPE_ID = "class com.sickworm.intellij.jugg.ide.JuggConfigurationType$Companion"
JUGG_RUN_CONFIG_FACTORY_NAME = "Jugg"
JUGG_ANDROID_TEST_TYPE_ID = "jugg.JuggAndroidTestConfigurationType"
# RunManagerImpl.getFactory() matches XML factoryName strictly against ConfigurationFactory.getId().
JUGG_ANDROID_TEST_FACTORY_NAME = "jugg.JuggAndroidTestConfigurationFactory"

# IntelliJ BaseState XmlSerializer strips the leading "is" from Kotlin boolean properties.
_FORBIDDEN_IS_PREFIXED_RUN_CONFIG_KEYS = {
    "isRemoteCompile": "remoteCompile",
    "isSyncAllProjects": "syncAllProjects",
    "isRemoteSyncExcludePatternsCustomized": "remoteSyncExcludePatternsCustomized",
}

_TRANSPORT_ID_RE = re.compile(r"\btransport_id:(\d+)\b")
_PROTO_FEATURE_NAME = "devicetracker_proto_format"


def _read_varint(buf: bytes, pos: int) -> Tuple[int, int]:
    """Decode an unsigned base-128 protobuf varint starting at ``pos``."""
    result = 0
    shift = 0
    length = len(buf)
    while pos < length:
        byte = buf[pos]
        pos += 1
        result |= (byte & 0x7F) << shift
        if not (byte & 0x80):
            return result, pos
        shift += 7
        if shift >= 64:
            raise ValueError("Protobuf varint overflow")
    raise ValueError("Truncated protobuf varint")


def _skip_proto_field(buf: bytes, pos: int, wire_type: int) -> int:
    """Advance ``pos`` past one protobuf field value of the given ``wire_type``."""
    length = len(buf)
    if wire_type == 0:  # varint
        _, pos = _read_varint(buf, pos)
        return pos
    if wire_type == 1:  # 64-bit fixed
        if pos + 8 > length:
            raise ValueError("Truncated 64-bit protobuf field")
        return pos + 8
    if wire_type == 2:  # length-delimited
        size, pos = _read_varint(buf, pos)
        if pos + size > length:
            raise ValueError("Truncated length-delimited protobuf field")
        return pos + size
    if wire_type == 5:  # 32-bit fixed
        if pos + 4 > length:
            raise ValueError("Truncated 32-bit protobuf field")
        return pos + 4
    raise ValueError(f"Unsupported protobuf wire type: {wire_type}")


def _parse_proto_device_entry(device_bytes: bytes) -> Tuple[Optional[str], Optional[str]]:
    """Extract ``(serial, transport_id)`` from an ADB protobuf ``Device`` message.

    In ADB's ``adb.proto.Device`` schema:
    - field 1 (wire type 2, tag 0x0a): UTF-8 ``serial``
    - field 7 (wire type 0, tag 0x38): enum ``connection_type`` (1=USB, 2=SOCKET)
    - field 10 (wire type 0, tag 0x50): int64 varint ``transport_id``
    """
    serial: Optional[str] = None
    transport_id: Optional[str] = None
    pos = 0
    length = len(device_bytes)
    while pos < length:
        tag, pos = _read_varint(device_bytes, pos)
        field_num = tag >> 3
        wire_type = tag & 0x07
        if field_num == 1 and wire_type == 2:
            size, pos = _read_varint(device_bytes, pos)
            if pos + size > length:
                raise ValueError("Truncated serial in ADB protobuf Device")
            serial = device_bytes[pos:pos + size].decode("utf-8", errors="replace")
            pos += size
        elif field_num == 10 and wire_type == 0:
            tid_val, pos = _read_varint(device_bytes, pos)
            transport_id = str(tid_val)
        else:
            pos = _skip_proto_field(device_bytes, pos, wire_type)
    return serial, transport_id


def _filter_adb_features_payload(raw_payload: bytes) -> bytes:
    """Strip ``devicetracker_proto_format`` from an ADB comma-separated features string."""
    text = raw_payload.decode("utf-8", errors="replace").strip()
    if not text:
        return b""
    kept = [
        feat.strip()
        for feat in text.split(",")
        if feat.strip() and feat.strip() != _PROTO_FEATURE_NAME
    ]
    return ",".join(kept).encode("utf-8")


def _recv_exact(sock: socket.socket, count: int) -> Optional[bytes]:
    """Read exactly ``count`` bytes from ``sock``, returning None on clean EOF."""
    chunks: List[bytes] = []
    remaining = count
    while remaining > 0:
        try:
            chunk = sock.recv(remaining)
        except OSError:
            return None
        if not chunk:
            return None
        chunks.append(chunk)
        remaining -= len(chunk)
    return b"".join(chunks)


def _encode_adb_frame(payload: bytes) -> bytes:
    return f"{len(payload):04x}".encode("ascii") + payload


def _send_adb_fail(sock: socket.socket, reason: str) -> None:
    payload = reason.encode("utf-8", errors="replace")
    try:
        sock.sendall(b"FAIL" + _encode_adb_frame(payload))
    except OSError:
        pass


def _pump_bidirectional(client_sock: socket.socket, upstream_sock: socket.socket) -> None:
    """Relay bytes in both directions until either side closes."""
    def _pipe(src: socket.socket, dst: socket.socket) -> None:
        try:
            while True:
                data = src.recv(65536)
                if not data:
                    break
                dst.sendall(data)
        except OSError:
            pass
        finally:
            try:
                dst.shutdown(socket.SHUT_WR)
            except OSError:
                pass

    t1 = threading.Thread(target=_pipe, args=(client_sock, upstream_sock), daemon=True)
    t2 = threading.Thread(target=_pipe, args=(upstream_sock, client_sock), daemon=True)
    t1.start()
    t2.start()
    t1.join()
    t2.join()


class AdbDeviceFilterProxy:
    """Loopback ADB server proxy that exposes ONLY an allowlisted set of target serials.

    Guarantees isolated Android Studio (ddmlib + adblib), Jugg, and child CLI/adb processes
    cannot see or touch unrelated physical devices attached to the host.
    """

    def __init__(
        self,
        allowed_serials: Iterable[str],
        *,
        listen_port: int = 0,
        upstream_host: str = "127.0.0.1",
        upstream_port: Optional[int] = None,
    ) -> None:
        self.allowed_serials: Set[str] = {s.strip() for s in allowed_serials if s and s.strip()}
        if not self.allowed_serials:
            raise ValueError("AdbDeviceFilterProxy requires at least one allowed serial")
        self._requested_port = int(listen_port)
        self.upstream_host = upstream_host
        if upstream_port is None:
            raw_port = os.environ.get("ANDROID_ADB_SERVER_PORT", "").strip()
            self.upstream_port = int(raw_port) if raw_port.isdigit() else 5037
        else:
            self.upstream_port = int(upstream_port)

        self._lock = threading.Lock()
        self._allowed_transport_ids: Set[str] = set()
        self._active_sockets: Set[socket.socket] = set()
        self._handler_threads: Set[threading.Thread] = set()
        self._stop_event = threading.Event()
        self._server_sock: Optional[socket.socket] = None
        self._accept_thread: Optional[threading.Thread] = None
        self.port: int = 0

    def start(self) -> int:
        """Bind loopback port and begin forwarding allowlisted ADB traffic."""
        server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        server.bind(("127.0.0.1", self._requested_port))
        server.listen(64)
        server.settimeout(0.5)
        self._server_sock = server
        self.port = int(server.getsockname()[1])
        self._accept_thread = threading.Thread(
            target=self._accept_loop,
            name=f"ide-adb-filter-proxy-{self.port}",
            daemon=True,
        )
        self._accept_thread.start()
        return self.port

    def close(self) -> None:
        """Stop accepting connections, shut down active sockets, and join handler threads."""
        self._stop_event.set()
        server_sock = self._server_sock
        self._server_sock = None
        if server_sock is not None:
            try:
                server_sock.close()
            except OSError:
                pass
        if self._accept_thread is not None:
            self._accept_thread.join(timeout=3.0)
            self._accept_thread = None
        with self._lock:
            sockets = list(self._active_sockets)
            threads = list(self._handler_threads)
        for sock in sockets:
            try:
                sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            try:
                sock.close()
            except OSError:
                pass
        current = threading.current_thread()
        for thread in threads:
            if thread is not current:
                thread.join(timeout=3.0)

    def _register_socket(self, sock: socket.socket) -> None:
        with self._lock:
            self._active_sockets.add(sock)

    def _unregister_socket(self, sock: socket.socket) -> None:
        with self._lock:
            self._active_sockets.discard(sock)

    def _accept_loop(self) -> None:
        while not self._stop_event.is_set():
            server = self._server_sock
            if server is None:
                break
            try:
                client_sock, _ = server.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            if self._stop_event.is_set():
                try:
                    client_sock.close()
                except OSError:
                    pass
                break
            worker = threading.Thread(
                target=self._handle_client,
                args=(client_sock,),
                daemon=True,
            )
            with self._lock:
                self._handler_threads.add(worker)
            worker.start()

    def _filter_device_list_payload(
        self,
        raw_payload: bytes,
        *,
        is_long: bool = False,
    ) -> bytes:
        text = raw_payload.decode("utf-8", errors="replace")
        kept_lines: List[str] = []
        discovered_ids: Set[str] = set()
        for line in text.splitlines():
            stripped = line.strip()
            if not stripped:
                continue
            serial = stripped.split()[0]
            if serial in self.allowed_serials:
                kept_lines.append(line)
                match = _TRANSPORT_ID_RE.search(line)
                if match is not None:
                    discovered_ids.add(match.group(1))
        if is_long:
            with self._lock:
                self._allowed_transport_ids = set(discovered_ids)
        elif discovered_ids:
            with self._lock:
                self._allowed_transport_ids.update(discovered_ids)
        if not kept_lines:
            return b""
        return ("\n".join(kept_lines) + "\n").encode("utf-8")

    def _filter_proto_devices_payload(self, raw_payload: bytes) -> bytes:
        """Filter an ADB protobuf ``Devices`` message to keep ONLY allowlisted serials."""
        if not raw_payload:
            with self._lock:
                self._allowed_transport_ids = set()
            return b""
        kept_chunks: List[bytes] = []
        discovered_ids: Set[str] = set()
        pos = 0
        length = len(raw_payload)
        try:
            while pos < length:
                field_start = pos
                tag, pos = _read_varint(raw_payload, pos)
                field_num = tag >> 3
                wire_type = tag & 0x07
                if field_num == 1 and wire_type == 2:
                    size, val_start = _read_varint(raw_payload, pos)
                    val_end = val_start + size
                    if val_end > length:
                        raise ValueError("Truncated Device entry in ADB protobuf Devices")
                    serial, tid = _parse_proto_device_entry(raw_payload[val_start:val_end])
                    if serial is not None and serial in self.allowed_serials:
                        kept_chunks.append(raw_payload[field_start:val_end])
                        if tid is not None:
                            discovered_ids.add(tid)
                    pos = val_end
                else:
                    field_end = _skip_proto_field(raw_payload, pos, wire_type)
                    kept_chunks.append(raw_payload[field_start:field_end])
                    pos = field_end
        except ValueError:
            # Fail closed: never forward unfiltered protobuf device entries.
            return b""

        with self._lock:
            self._allowed_transport_ids = set(discovered_ids)
        return b"".join(kept_chunks)

    def _check_command_allowed(self, command: str) -> Optional[str]:
        """Return a rejection reason if ``command`` targets a disallowed device, else None."""
        if command == "host:kill":
            return "__LOCAL_OKAY__"

        # Allow natively filtered binary protobuf device list commands; block unknown proto formats.
        if (
            command.startswith("host:")
            and "devices-proto" in command
            and command not in ("host:devices-proto-binary", "host:track-devices-proto-binary")
        ):
            return f"unsupported protobuf device list command '{command}' blocked by IDE E2E filter"

        for prefix in ("host:transport:", "host:tport:serial:"):
            if command.startswith(prefix):
                serial = command[len(prefix):]
                if serial not in self.allowed_serials:
                    return f"device '{serial}' blocked by IDE E2E filter"
                return None

        if command.startswith("host-serial:"):
            rest = command[len("host-serial:"):]
            serial = rest.split(":", 1)[0]
            if serial not in self.allowed_serials:
                return f"device '{serial}' blocked by IDE E2E filter"
            return None

        for prefix in ("host:transport-id:", "host:tport:id:"):
            if command.startswith(prefix):
                tid = command[len(prefix):]
                with self._lock:
                    allowed = tid in self._allowed_transport_ids
                if not allowed:
                    return f"transport_id '{tid}' blocked by IDE E2E filter"
                return None

        if command.startswith("host-transport-id:"):
            rest = command[len("host-transport-id:"):]
            tid = rest.split(":", 1)[0]
            with self._lock:
                allowed = tid in self._allowed_transport_ids
            if not allowed:
                return f"transport_id '{tid}' blocked by IDE E2E filter"
            return None

        for blocked_prefix in (
            "host-usb:",
            "host-local:",
            "host:wait-for-any-",
            "host:wait-for-usb-",
            "host:wait-for-local-",
        ):
            if command.startswith(blocked_prefix):
                return f"implicit host command '{command}' blocked by IDE E2E filter"

        if command in (
            "host:transport-any",
            "host:tport:any",
            "host:transport-usb",
            "host:tport:usb",
            "host:transport-local",
            "host:tport:local",
        ):
            return f"implicit transport command '{command}' blocked by IDE E2E filter"

        return None

    def _handle_client(self, client_sock: socket.socket) -> None:
        upstream_sock: Optional[socket.socket] = None
        self._register_socket(client_sock)
        try:
            try:
                client_sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            except OSError:
                pass
            header = _recv_exact(client_sock, 4)
            if header is None:
                return
            cmd_len = int(header.decode("ascii"), 16)
            cmd_bytes = _recv_exact(client_sock, cmd_len)
            if cmd_bytes is None:
                return
            command = cmd_bytes.decode("utf-8", errors="replace")

            block_reason = self._check_command_allowed(command)
            if block_reason == "__LOCAL_OKAY__":
                client_sock.sendall(b"OKAY")
                return
            if block_reason is not None:
                _send_adb_fail(client_sock, block_reason)
                return

            upstream_sock = socket.create_connection(
                (self.upstream_host, self.upstream_port),
                timeout=10.0,
            )
            self._register_socket(upstream_sock)
            upstream_sock.settimeout(None)
            try:
                upstream_sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            except OSError:
                pass
            upstream_sock.sendall(header + cmd_bytes)

            if command in ("host:host-features", "host:features"):
                status = _recv_exact(upstream_sock, 4)
                if status is None:
                    return
                client_sock.sendall(status)
                if status != b"OKAY":
                    _pump_bidirectional(client_sock, upstream_sock)
                    return
                len_hdr = _recv_exact(upstream_sock, 4)
                if len_hdr is None:
                    return
                body_len = int(len_hdr.decode("ascii"), 16)
                body = _recv_exact(upstream_sock, body_len) if body_len > 0 else b""
                if body is None:
                    return
                filtered_features = _filter_adb_features_payload(body)
                client_sock.sendall(_encode_adb_frame(filtered_features))
                return

            if command in ("host:devices", "host:devices-l", "host:devices-proto-binary"):
                status = _recv_exact(upstream_sock, 4)
                if status is None:
                    return
                client_sock.sendall(status)
                if status != b"OKAY":
                    _pump_bidirectional(client_sock, upstream_sock)
                    return
                len_hdr = _recv_exact(upstream_sock, 4)
                if len_hdr is None:
                    return
                body_len = int(len_hdr.decode("ascii"), 16)
                body = _recv_exact(upstream_sock, body_len) if body_len > 0 else b""
                if body is None:
                    return
                if command == "host:devices-proto-binary":
                    filtered = self._filter_proto_devices_payload(body)
                else:
                    filtered = self._filter_device_list_payload(
                        body,
                        is_long=(command == "host:devices-l"),
                    )
                client_sock.sendall(_encode_adb_frame(filtered))
                return

            if command in (
                "host:track-devices",
                "host:track-devices-l",
                "host:track-devices-proto-binary",
            ):
                status = _recv_exact(upstream_sock, 4)
                if status is None:
                    return
                client_sock.sendall(status)
                if status != b"OKAY":
                    _pump_bidirectional(client_sock, upstream_sock)
                    return
                is_proto = command == "host:track-devices-proto-binary"
                is_long = command == "host:track-devices-l"
                while not self._stop_event.is_set():
                    try:
                        readable, _, _ = select.select(
                            [client_sock, upstream_sock],
                            [],
                            [],
                            0.5,
                        )
                    except (OSError, ValueError):
                        break
                    if not readable:
                        continue
                    if client_sock in readable:
                        try:
                            probe_byte = client_sock.recv(1)
                        except OSError:
                            break
                        if not probe_byte:
                            break
                    if upstream_sock in readable:
                        upstream_sock.settimeout(2.0)
                        try:
                            len_hdr = _recv_exact(upstream_sock, 4)
                            if len_hdr is None:
                                break
                            body_len = int(len_hdr.decode("ascii"), 16)
                            body = _recv_exact(upstream_sock, body_len) if body_len > 0 else b""
                            if body is None:
                                break
                        finally:
                            upstream_sock.settimeout(None)
                        if is_proto:
                            filtered = self._filter_proto_devices_payload(body)
                        else:
                            filtered = self._filter_device_list_payload(body, is_long=is_long)
                        client_sock.sendall(_encode_adb_frame(filtered))
                return

            _pump_bidirectional(client_sock, upstream_sock)
        except (OSError, ValueError):
            pass
        finally:
            self._unregister_socket(client_sock)
            try:
                client_sock.close()
            except OSError:
                pass
            if upstream_sock is not None:
                self._unregister_socket(upstream_sock)
                try:
                    upstream_sock.close()
                except OSError:
                    pass
            with self._lock:
                self._handler_threads.discard(threading.current_thread())


def _sanitize_name(name: str) -> str:
    cleaned = re.sub(r"[^A-Za-z0-9._-]+", "_", name).strip("_")
    return cleaned or "ide"


def _format_jvm_user_home_option(isolated_home: Path) -> str:
    """Format ``-Duser.home=<path>`` safely for ``JAVA_TOOL_OPTIONS``."""
    raw = str(isolated_home)
    if any(ch.isspace() for ch in raw):
        escaped = raw.replace("\\", "\\\\").replace('"', '\\"')
        return f'"-Duser.home={escaped}"'
    return f"-Duser.home={raw}"


def _append_java_tool_option(existing: Optional[str], option: str) -> str:
    """Append a JVM option to ``JAVA_TOOL_OPTIONS`` without clobbering existing flags."""
    base = (existing or "").strip()
    if not base:
        return option
    if option in base:
        return base
    return f"{base} {option}"


def find_latest_plugin_zip(repo_root: Path = DEFAULT_REPO_ROOT) -> Optional[Path]:
    """Return the newest built Jugg plugin ZIP under ``idea/build/distributions/``."""
    dist_dir = Path(repo_root) / "idea" / "build" / "distributions"
    if not dist_dir.is_dir():
        return None
    candidates = [p for p in dist_dir.glob("jugg-*.zip") if p.is_file()]
    if not candidates:
        return None
    candidates.sort(key=lambda p: p.stat().st_mtime, reverse=True)
    return candidates[0]


def _resolve_android_sdk_dir(repo_root: Path) -> Optional[str]:
    for env_key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        env_val = os.environ.get(env_key, "").strip()
        if env_val and Path(env_val).is_dir():
            return env_val
    demo_local_props = Path(repo_root) / "android_demo_project" / "local.properties"
    if demo_local_props.is_file():
        for raw_line in demo_local_props.read_text(encoding="utf-8", errors="replace").splitlines():
            line = raw_line.strip()
            if line.startswith("sdk.dir="):
                val = line[len("sdk.dir="):].strip()
                if val and Path(val).is_dir():
                    return val
    mac_default = Path.home() / "Library" / "Android" / "sdk"
    if mac_default.is_dir():
        return str(mac_default)
    return None


def _is_jdk17_home(candidate: Path) -> bool:
    """Return True if ``candidate`` is a valid JDK 17 installation directory."""
    exe = "java.exe" if sys.platform == "win32" else "java"
    java_bin = candidate / "bin" / exe
    if not java_bin.is_file():
        return False
    try:
        proc = subprocess.run(
            [str(java_bin), "-version"],
            capture_output=True,
            text=True,
            timeout=10,
            check=False,
        )
        out = (proc.stderr or "") + "\n" + (proc.stdout or "")
        return bool(re.search(r'version\s+"17(?:\.|")', out))
    except (OSError, subprocess.SubprocessError):
        return False


def resolve_jdk17_home() -> Optional[Path]:
    """Locate a host JDK 17 home directory (``JAVA_HOME`` first, then macOS ``java_home -v 17``)."""
    env_java_home = os.environ.get("JAVA_HOME", "").strip()
    if env_java_home:
        candidate = Path(env_java_home).resolve()
        if _is_jdk17_home(candidate):
            return candidate

    if platform.system() == "Darwin":
        try:
            proc = subprocess.run(
                ["/usr/libexec/java_home", "-v", "17"],
                capture_output=True,
                text=True,
                timeout=10,
                check=False,
            )
            if proc.returncode == 0:
                raw = proc.stdout.strip()
                if raw:
                    candidate = Path(raw).resolve()
                    if _is_jdk17_home(candidate):
                        return candidate
        except (OSError, subprocess.SubprocessError):
            pass

        for jvm_root in (
            Path.home() / "Library" / "Java" / "JavaVirtualMachines",
            Path("/Library/Java/JavaVirtualMachines"),
        ):
            if not jvm_root.is_dir():
                continue
            for entry in sorted(jvm_root.iterdir(), reverse=True):
                candidate = entry / "Contents" / "Home"
                if _is_jdk17_home(candidate):
                    return candidate.resolve()

    return None


def pin_workspace_gradle_jdk17(
    workspace: Any,
    jdk17_home: Optional[Path] = None,
) -> Optional[Path]:
    """Pin ``org.gradle.java.home`` in an isolated workspace's ``gradle.properties`` to JDK 17.

    Commits the update when the workspace is Git-initialized so ``restore_sources()`` preserves it
    and Android Studio Rabbit's bundled JBR 25 never hijacks Kotlin 1.9 Gradle builds.
    """
    resolved_jdk = Path(jdk17_home).resolve() if jdk17_home is not None else resolve_jdk17_home()
    if resolved_jdk is None:
        return None
    props_path = Path(workspace.project_dir) / "gradle.properties"
    existing = props_path.read_text(encoding="utf-8") if props_path.is_file() else ""
    escaped_home = _escape_java_properties_value(str(resolved_jdk))
    new_line = f"org.gradle.java.home={escaped_home}"
    lines = [
        line for line in existing.splitlines()
        if not line.strip().startswith("org.gradle.java.home=")
    ]
    lines.append(new_line)
    updated = "\n".join(lines) + "\n"
    if updated == existing:
        return resolved_jdk
    props_path.write_text(updated, encoding="utf-8")
    if getattr(workspace, "has_git", False):
        workspace.commit(
            "e2e fixture: pin org.gradle.java.home to JDK 17",
            paths=("gradle.properties",),
        )
    return resolved_jdk


def _is_apple_silicon_host() -> bool:
    if platform.system() != "Darwin":
        return False
    if platform.machine().lower() == "arm64":
        return True
    try:
        proc = subprocess.run(
            ["sysctl", "-n", "sysctl.proc_translated"],
            capture_output=True,
            text=True,
            timeout=5,
            check=False,
        )
        return proc.returncode == 0 and proc.stdout.strip() == "1"
    except (OSError, subprocess.SubprocessError):
        return False


def _studio_binary_and_dirs(studio_app: Path) -> Tuple[Path, Path, Optional[Path]]:
    """Return ``(studio_executable, bin_dir, bundled_jbr_java)`` for a Studio installation."""
    app_path = Path(studio_app)
    if platform.system() == "Darwin":
        if app_path.suffix == ".app" and app_path.is_dir():
            studio_bin = app_path / "Contents" / "MacOS" / "studio"
            bin_dir = app_path / "Contents" / "bin"
            jbr_java = app_path / "Contents" / "jbr" / "Contents" / "Home" / "bin" / "java"
            return studio_bin, bin_dir, (jbr_java if jbr_java.is_file() else None)
    if app_path.is_file():
        bin_dir = app_path.parent
        jbr_java = bin_dir.parent / "jbr" / "bin" / ("java.exe" if sys.platform == "win32" else "java")
        return app_path, bin_dir, (jbr_java if jbr_java.is_file() else None)
    bin_dir = app_path / "bin"
    exe_name = "studio64.exe" if sys.platform == "win32" else "studio.sh"
    studio_bin = bin_dir / exe_name
    jbr_java = app_path / "jbr" / "bin" / ("java.exe" if sys.platform == "win32" else "java")
    return studio_bin, bin_dir, (jbr_java if jbr_java.is_file() else None)


def _extract_zip_preserve_exec(zip_path: Path, dest_dir: Path) -> None:
    """Extract a ZIP archive into ``dest_dir`` while preserving POSIX executable bits."""
    dest_dir.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(str(zip_path), "r") as zf:
        zf.extractall(str(dest_dir))
        if sys.platform != "win32":
            for info in zf.infolist():
                unix_mode = info.external_attr >> 16
                if unix_mode & 0o111:
                    target = dest_dir / info.filename
                    if target.is_file():
                        target.chmod(target.stat().st_mode | (unix_mode & 0o777))


def _escape_java_properties_value(value: str) -> str:
    return value.replace("\\", "\\\\")


def _seed_isolated_android_credentials(isolated_home: Path, real_home: Path) -> None:
    """Seed isolated ``~/.android/`` with read-only keys and non-opt-in ``analytics.settings``.

    Writing a valid ``analytics.settings`` (synthetic zero UUID, ``hasOptedIn=false``,
    ``debugDisablePublishing=true``) alongside ``-Ddisable.android.analytics.consent.dialog=true``
    prevents Android Studio Rabbit's ``ConsentDialog.showConsentDialogIfNeeded`` from blocking EDT.
    """
    real_android_dir = real_home / ".android"
    iso_android_dir = isolated_home / ".android"
    iso_android_dir.mkdir(parents=True, exist_ok=True)
    for fname in ("debug.keystore", "adbkey", "adbkey.pub"):
        src = real_android_dir / fname
        dst = iso_android_dir / fname
        if src.is_file() and not dst.exists():
            try:
                shutil.copy2(str(src), str(dst))
            except OSError:
                pass

    analytics_file = iso_android_dir / "analytics.settings"
    if not analytics_file.exists():
        analytics_payload = {
            "userId": "00000000-0000-0000-0000-000000000000",
            "hasOptedIn": False,
            "debugDisablePublishing": True,
            "saltValue": 0,
            "saltSkew": 0,
            "lastOptinPromptVersion": "2026.2",
        }
        analytics_file.write_text(
            json.dumps(analytics_payload, indent=2) + "\n",
            encoding="utf-8",
        )


@dataclass
class IdeE2eConfig:
    """Global configuration shared across IDE E2E suites and runner."""

    repo_root: Path = DEFAULT_REPO_ROOT
    studio_app: Path = field(
        default_factory=lambda: Path(
            os.environ.get("JUGG_IDE_E2E_STUDIO_APP", str(DEFAULT_STUDIO_APP))
        )
    )
    plugin_zip: Optional[Path] = field(
        default_factory=lambda: (
            Path(os.environ["JUGG_IDE_E2E_PLUGIN_ZIP"])
            if os.environ.get("JUGG_IDE_E2E_PLUGIN_ZIP", "").strip()
            else find_latest_plugin_zip(DEFAULT_REPO_ROOT)
        )
    )
    prev_plugin_zip: Optional[Path] = field(
        default_factory=lambda: (
            Path(os.environ["JUGG_IDE_E2E_PREV_PLUGIN_ZIP"])
            if os.environ.get("JUGG_IDE_E2E_PREV_PLUGIN_ZIP", "").strip()
            else None
        )
    )
    serial: Optional[str] = field(
        default_factory=lambda: os.environ.get("JUGG_IDE_E2E_SERIAL", "").strip() or None
    )
    artifacts_dir: Path = field(
        default_factory=lambda: Path(tempfile.gettempdir()) / "jugg-ide-e2e-artifacts"
    )
    keep_artifacts: bool = False
    verbose: bool = False

    def __post_init__(self) -> None:
        self.repo_root = Path(self.repo_root).resolve()
        self.studio_app = Path(self.studio_app)
        if self.plugin_zip is not None:
            self.plugin_zip = Path(self.plugin_zip).resolve()
        if self.prev_plugin_zip is not None:
            self.prev_plugin_zip = Path(self.prev_plugin_zip).resolve()
        self.artifacts_dir = Path(self.artifacts_dir)

    def require_studio_app(self) -> Path:
        studio_bin, _, _ = _studio_binary_and_dirs(self.studio_app)
        if not studio_bin.is_file():
            raise FileNotFoundError(
                f"Android Studio executable not found at {studio_bin} "
                f"(studio_app={self.studio_app}). Pass --studio-app or set JUGG_IDE_E2E_STUDIO_APP."
            )
        return self.studio_app

    def require_plugin_zip(self) -> Path:
        candidate = self.plugin_zip or find_latest_plugin_zip(self.repo_root)
        if candidate is None or not candidate.is_file():
            raise FileNotFoundError(
                "Jugg plugin ZIP not found. Build it with `./gradlew :idea:buildPlugin` "
                "or pass --plugin-zip / set JUGG_IDE_E2E_PLUGIN_ZIP."
            )
        return candidate


_ide_e2e_config: Optional[IdeE2eConfig] = None
_ide_config_lock = threading.Lock()


def get_ide_e2e_config() -> IdeE2eConfig:
    """Return the active IdeE2eConfig, initializing defaults lazily."""
    global _ide_e2e_config
    with _ide_config_lock:
        if _ide_e2e_config is None:
            _ide_e2e_config = IdeE2eConfig()
        return _ide_e2e_config


def set_ide_e2e_config(config: Optional[IdeE2eConfig]) -> None:
    """Set or reset (when None) the global IdeE2eConfig."""
    global _ide_e2e_config
    with _ide_config_lock:
        _ide_e2e_config = config


@dataclass
class IdeInvokeResult:
    """Structured response from one ``POST http://127.0.0.1:<port>/invoke`` call."""

    status_code: int
    ok: bool
    result: Any
    error: Optional[str] = None
    stack: Optional[str] = None
    raw_body: str = ""

    def raise_for_error(self, context: str = "") -> Any:
        """Return ``self.result`` if ``ok`` else raise AssertionError with stack diagnostics."""
        if not self.ok:
            prefix = f"{context}: " if context else ""
            stack_info = f"\nStack:\n{self.stack}" if self.stack else ""
            raise AssertionError(
                f"{prefix}IdeE2eServer /invoke failed (HTTP {self.status_code}): "
                f"{self.error or self.raw_body}{stack_info}"
            )
        return self.result


class IdeE2eClient:
    """Typed HTTP client for ``IdeE2eServer`` (``POST /invoke``) and direct ``/jugg-mcp``."""

    # Window lookup paths ordered from background-safe IntelliJ WindowManagerEx to AWT/ComponentUtil.
    _WINDOW_LOOKUP_PATHS: Tuple[Tuple[str, str], ...] = (
        ("com.intellij.openapi.wm.ex.WindowManagerEx", "getInstanceEx.mostRecentFocusedWindow"),
        ("java.awt.KeyboardFocusManager", "getCurrentKeyboardFocusManager.activeWindow"),
        ("com.intellij.ui.ComponentUtil", "getActiveWindow"),
    )

    def __init__(
        self,
        e2e_port: int,
        *,
        default_project_dir: Optional[Union[Path, str]] = None,
        mcp_port_range: Optional[Tuple[int, int]] = None,
        studio_pid: Optional[int] = None,
        allowed_serials: Optional[Sequence[str]] = None,
    ) -> None:
        self.e2e_port = int(e2e_port)
        self.default_project_dir: Optional[str] = (
            str(Path(default_project_dir).resolve()) if default_project_dir is not None else None
        )
        self.mcp_port_range = mcp_port_range
        self.studio_pid: Optional[int] = studio_pid
        self.active_mcp_port: Optional[int] = None
        self.allowed_serials: Tuple[str, ...] = tuple(
            s.strip() for s in (allowed_serials or ()) if s and s.strip()
        )
        self.url = f"http://127.0.0.1:{self.e2e_port}/invoke"

    def invoke(
        self,
        target: str,
        method: str,
        args: Optional[Sequence[Any]] = None,
        *,
        project_dir: Optional[Union[Path, str]] = None,
        include_project_dir: bool = True,
        edt: bool = True,
        dialog_result: Optional[str] = None,
        timeout: float = 60.0,
    ) -> IdeInvokeResult:
        """Invoke a target/method via ``POST /invoke`` and parse the JSON envelope."""
        payload: Dict[str, Any] = {
            "target": target,
            "method": method,
            "args": list(args) if args is not None else [],
            "edt": bool(edt),
        }
        effective_project_dir = (
            str(Path(project_dir).resolve())
            if project_dir is not None
            else (self.default_project_dir if include_project_dir else None)
        )
        if effective_project_dir is not None:
            payload["projectDir"] = effective_project_dir
        if dialog_result is not None:
            payload["dialogResult"] = dialog_result

        body_bytes = json.dumps(payload).encode("utf-8")
        req = urllib.request.Request(
            self.url,
            data=body_bytes,
            method="POST",
            headers={
                "Content-Type": "application/json; charset=utf-8",
                "Host": f"127.0.0.1:{self.e2e_port}",
            },
        )
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                status = resp.status
                raw = resp.read().decode("utf-8", errors="replace")
        except urllib.error.HTTPError as err:
            status = err.code
            raw = err.read().decode("utf-8", errors="replace")

        try:
            parsed = json.loads(raw)
        except ValueError:
            return IdeInvokeResult(
                status_code=status,
                ok=False,
                result=None,
                error=f"Non-JSON response: {raw[:300]}",
                raw_body=raw,
            )

        return IdeInvokeResult(
            status_code=status,
            ok=bool(parsed.get("ok") is True and status == 200),
            result=parsed.get("result"),
            error=parsed.get("error"),
            stack=parsed.get("stack"),
            raw_body=raw,
        )

    def invoke_raw(
        self,
        *,
        http_method: str = "POST",
        headers: Optional[Dict[str, str]] = None,
        body: Optional[Union[str, bytes]] = None,
        timeout: float = 10.0,
    ) -> Tuple[int, Optional[Dict[str, Any]], str]:
        """Send a raw HTTP request to ``/invoke`` for negative security/protocol assertions."""
        conn = http.client.HTTPConnection("127.0.0.1", self.e2e_port, timeout=timeout)
        try:
            body_bytes = (
                body.encode("utf-8")
                if isinstance(body, str)
                else (body if body is not None else b"")
            )
            req_headers: Dict[str, str] = {}
            if headers:
                req_headers.update(headers)
            conn.putrequest(
                http_method,
                "/invoke",
                skip_host=("Host" in req_headers or "host" in req_headers),
                skip_accept_encoding=True,
            )
            for k, v in req_headers.items():
                conn.putheader(k, v)
            if body is not None:
                conn.putheader("Content-Length", str(len(body_bytes)))
            conn.endheaders()
            if body_bytes:
                conn.send(body_bytes)
            resp = conn.getresponse()
            status = resp.status
            raw = resp.read().decode("utf-8", errors="replace")
            parsed: Optional[Dict[str, Any]] = None
            try:
                val = json.loads(raw)
                if isinstance(val, dict):
                    parsed = val
            except ValueError:
                parsed = None
            return status, parsed, raw
        finally:
            conn.close()

    # ---- High-level verified IdeE2eServer helpers ----

    def panel_snapshot(self, project_dir: Optional[Union[Path, str]] = None) -> Dict[str, Any]:
        """Return ``JuggControlPanelController.model.snapshot()`` as a dictionary."""
        res = self.invoke("panel", "model.snapshot", [], project_dir=project_dir, edt=True)
        data = res.raise_for_error("panel.model.snapshot")
        if not isinstance(data, dict):
            raise AssertionError(f"Expected dict snapshot, got {type(data).__name__}: {data!r}")
        return data

    def panel_refresh(self, project_dir: Optional[Union[Path, str]] = None) -> None:
        self.invoke("panel", "refresh", [], project_dir=project_dir, edt=True).raise_for_error(
            "panel.refresh"
        )

    def panel_refresh_settings(self, project_dir: Optional[Union[Path, str]] = None) -> None:
        self.invoke(
            "panel", "refreshSettings", [], project_dir=project_dir, edt=True
        ).raise_for_error("panel.refreshSettings")

    def panel_update_setting(
        self,
        setting_enum_name: str,
        enabled: bool,
        *,
        project_dir: Optional[Union[Path, str]] = None,
    ) -> None:
        """Toggle a ``JuggControlPanelController.Setting`` enum value via Control Panel."""
        self.invoke(
            "panel",
            "updateSetting",
            [setting_enum_name, bool(enabled)],
            project_dir=project_dir,
            edt=True,
        ).raise_for_error(f"panel.updateSetting({setting_enum_name}, {enabled})")

    def refresh_file_changes(self, project_dir: Optional[Union[Path, str]] = None) -> bool:
        """Synchronize external disk mutations into ``deployFileManager`` via ``manager.refreshFileChanges``."""
        res = self.invoke(
            "manager",
            "refreshFileChanges",
            [],
            project_dir=project_dir,
            edt=False,
            timeout=60.0,
        )
        return bool(res.raise_for_error("manager.refreshFileChanges"))

    def sync_vfs(self) -> None:
        """Schedule a thread-safe asynchronous VFS & external-file refresh."""
        self.invoke(
            "com.intellij.openapi.vfs.VirtualFileManager",
            "getInstance.asyncRefresh",
            [],
            include_project_dir=False,
            edt=False,
            timeout=30.0,
        ).raise_for_error("VirtualFileManager.getInstance.asyncRefresh")
        self.invoke(
            "com.intellij.ide.SaveAndSyncHandler",
            "getInstance.scheduleRefresh",
            [],
            include_project_dir=False,
            edt=False,
            timeout=30.0,
        )

    def list_mcp_devices(
        self,
        project_dir: Optional[Union[Path, str]] = None,
        *,
        timeout: float = 15.0,
    ) -> List[Dict[str, Any]]:
        """Query IDEA's ``deployTargetManager`` connected & selected devices via ``/jugg-mcp``."""
        mcp_port = self.active_mcp_port
        if mcp_port is None:
            found = self.find_idea_mcp_port(self.mcp_port_range)
            if found is not None:
                mcp_port = found[0]
                self.active_mcp_port = mcp_port
        if mcp_port is None:
            raise AssertionError(
                f"Cannot verify target device isolation: IDEA /jugg-mcp port not found in {self.mcp_port_range}"
            )
        effective_project = (
            str(Path(project_dir).resolve()) if project_dir is not None else self.default_project_dir
        )
        if not effective_project:
            raise AssertionError("list_mcp_devices requires project_dir")
        resp = self.mcp_jsonrpc(
            mcp_port,
            "tools/call",
            {"name": "devices", "arguments": {"projectDir": effective_project}},
            timeout=timeout,
        )
        result = resp.get("result")
        structured: Optional[Dict[str, Any]] = None
        if isinstance(result, dict):
            sc = result.get("structuredContent")
            if isinstance(sc, dict):
                structured = sc
            else:
                content = result.get("content") or []
                if content and isinstance(content[0], dict) and isinstance(content[0].get("text"), str):
                    try:
                        parsed = json.loads(content[0]["text"])
                        if isinstance(parsed, dict):
                            structured = parsed
                    except ValueError:
                        structured = None
        if not isinstance(structured, dict):
            raise AssertionError(f"Unexpected /jugg-mcp devices response: {resp!r}")
        raw_devices = (structured.get("data") or {}).get("devices")
        if not isinstance(raw_devices, list):
            return []
        return [d for d in raw_devices if isinstance(d, dict)]

    def assert_only_allowed_devices_visible(
        self,
        *,
        serial: Optional[str] = None,
        project_dir: Optional[Union[Path, str]] = None,
        require_online: bool = True,
    ) -> List[Dict[str, Any]]:
        """Fail-fast gate verifying IDEA sees/selects ONLY the allowlisted target serial(s).

        Refuses execution with ``AssertionError`` if any non-target serial (e.g. a connected
        physical phone) is visible or selected in IDEA's ``deployTargetManager``.
        """
        expected: Set[str] = set()
        if serial:
            expected.add(serial.strip())
        elif self.allowed_serials:
            expected.update(self.allowed_serials)
        if not expected:
            return []

        devices = self.list_mcp_devices(project_dir=project_dir)
        connected_serials = {
            str(d.get("serial") or "").strip()
            for d in devices
            if str(d.get("serial") or "").strip()
        }
        unexpected = connected_serials - expected
        if unexpected:
            raise AssertionError(
                f"DEVICE ISOLATION BREACH: IDE sees non-target device(s) {sorted(unexpected)} "
                f"(allowed={sorted(expected)}, all={devices}); refusing to execute run!"
            )
        selected_serials = {
            str(d.get("serial") or "").strip()
            for d in devices
            if d.get("isSelected") and str(d.get("serial") or "").strip()
        }
        unexpected_selected = selected_serials - expected
        if unexpected_selected:
            raise AssertionError(
                f"DEVICE ISOLATION BREACH: IDE selected non-target device(s) {sorted(unexpected_selected)} "
                f"(allowed={sorted(expected)}, all={devices}); refusing to execute run!"
            )
        if require_online:
            online_expected = {
                str(d.get("serial") or "").strip()
                for d in devices
                if d.get("isOnline") and str(d.get("serial") or "").strip() in expected
            }
            if not online_expected:
                raise AssertionError(
                    f"Target device(s) {sorted(expected)} not online in IDE deployTargetManager "
                    f"(visible={devices})"
                )
        return devices

    def wait_for_device_ready(
        self,
        *,
        serial: Optional[str] = None,
        project_dir: Optional[Union[Path, str]] = None,
        timeout: float = 90.0,
        poll_interval: float = 1.0,
    ) -> List[str]:
        """Poll until IDE sees the target device online and passes strict device-isolation checks."""
        deadline = time.monotonic() + float(timeout)
        last_devices: List[str] = []
        last_mcp_err = ""
        expected_serial = serial or (self.allowed_serials[0] if len(self.allowed_serials) == 1 else None)
        while time.monotonic() < deadline:
            self.panel_refresh(project_dir=project_dir)
            time.sleep(min(0.6, poll_interval))
            snap = self.panel_snapshot(project_dir=project_dir)
            devices = snap.get("context", {}).get("devices") or []
            if isinstance(devices, list):
                last_devices = [str(d) for d in devices if str(d).strip()]
            if last_devices:
                if expected_serial is None and not self.allowed_serials:
                    return last_devices
                try:
                    self.assert_only_allowed_devices_visible(
                        serial=expected_serial,
                        project_dir=project_dir,
                        require_online=True,
                    )
                    return last_devices
                except AssertionError as exc:
                    if "DEVICE ISOLATION BREACH" in str(exc):
                        raise
                    last_mcp_err = str(exc)
            time.sleep(poll_interval)
        raise TimeoutError(
            f"Timed out after {timeout:.0f}s waiting for IDE device discovery "
            f"(serial={expected_serial!r}, last_devices={last_devices!r}, mcp={last_mcp_err!r})"
        )

    def run_configuration(
        self,
        method: str = "run",
        config_name: Optional[str] = None,
        *,
        project_dir: Optional[Union[Path, str]] = None,
        dialog_result: Optional[str] = None,
    ) -> str:
        """Execute ``ProgramRunnerUtil.executeConfiguration`` via ``target='run'`` after device guard."""
        if self.allowed_serials:
            self.assert_only_allowed_devices_visible(
                project_dir=project_dir,
                require_online=True,
            )
        args = [config_name] if config_name else []
        res = self.invoke(
            "run",
            method,
            args,
            project_dir=project_dir,
            edt=True,
            dialog_result=dialog_result,
        )
        name = res.raise_for_error(f"run.{method}({config_name or '<selected>'})")
        return str(name)

    def trigger_action(
        self,
        action_id: str,
        *,
        project_dir: Optional[Union[Path, str]] = None,
        dialog_result: Optional[str] = None,
    ) -> None:
        self.invoke(
            "action",
            action_id,
            [],
            project_dir=project_dir,
            edt=True,
            dialog_result=dialog_result,
        ).raise_for_error(f"action.{action_id}")

    def sync_event(
        self,
        event_name: str,
        *,
        project_dir: Optional[Union[Path, str]] = None,
        edt: bool = False,
    ) -> None:
        """Emit ``JuggManager.onSyncEvent(SyncEvent.<event_name>)``."""
        self.invoke(
            "manager",
            "onSyncEvent",
            [event_name],
            project_dir=project_dir,
            edt=edt,
        ).raise_for_error(f"manager.onSyncEvent({event_name})")

    def full_gradle_build(
        self,
        *,
        dialog_result: str = "POSITIVE",
        project_dir: Optional[Union[Path, str]] = None,
    ) -> None:
        """Invoke ``JuggControlPanelController.fullGradleBuild()`` with ``dialogResult``."""
        self.invoke(
            "panel",
            "fullGradleBuild",
            [],
            project_dir=project_dir,
            edt=True,
            dialog_result=dialog_result,
        ).raise_for_error(f"panel.fullGradleBuild(dialogResult={dialog_result})")

    def _is_in_modal_context(self) -> bool:
        res = self.invoke(
            "com.intellij.openapi.application.impl.LaterInvocator",
            "isInModalContext",
            [],
            include_project_dir=False,
            edt=True,
            timeout=10.0,
        )
        return bool(res.ok and res.result is True)

    def _activate_isolated_studio_on_macos(self) -> None:
        """Best-effort activation of ONLY this isolated Studio instance when a background modal appears."""
        try:
            # In-process AWT foreground request does not require macOS System Events Automation permission.
            self.invoke(
                "java.awt.Desktop",
                "getDesktop.requestForeground",
                [True],
                include_project_dir=False,
                edt=True,
                timeout=5.0,
            )
        except Exception:
            pass
        if platform.system() != "Darwin" or not self.studio_pid:
            return
        try:
            subprocess.run(
                [
                    "osascript",
                    "-e",
                    (
                        'tell application "System Events" to set frontmost of '
                        f"(first process whose unix id is {int(self.studio_pid)}) to true"
                    ),
                ],
                capture_output=True,
                text=True,
                timeout=5,
                check=False,
            )
        except (OSError, subprocess.SubprocessError):
            pass

    def _find_matching_modal_window(
        self,
        expected_title_substr: str,
    ) -> Optional[Tuple[str, str, str]]:
        """Check IntelliJ WindowManagerEx and AWT KeyboardFocusManager for a matching modal window."""
        needle = expected_title_substr.lower()
        for target_fqcn, window_prefix in self._WINDOW_LOOKUP_PATHS:
            res = self.invoke(
                target_fqcn,
                f"{window_prefix}.title",
                [],
                include_project_dir=False,
                edt=True,
                timeout=10.0,
            )
            if res.ok and res.result is not None:
                title = str(res.result)
                if needle in title.lower():
                    return target_fqcn, window_prefix, title
        return None

    def wait_for_modal_dialog(
        self,
        expected_title_substr: str,
        *,
        timeout: float = 120.0,
        poll_interval: float = 0.5,
    ) -> Tuple[str, str, str]:
        """Poll until a modal dialog matching ``expected_title_substr`` is reachable without assuming focus."""
        deadline = time.monotonic() + float(timeout)
        last_activate_at = 0.0
        last_seen_titles: Dict[str, Optional[str]] = {}
        while time.monotonic() < deadline:
            matched = self._find_matching_modal_window(expected_title_substr)
            if matched is not None:
                return matched

            # Record diagnostic titles and check focus-independent LaterInvocator.isInModalContext.
            for target_fqcn, window_prefix in self._WINDOW_LOOKUP_PATHS:
                res = self.invoke(
                    target_fqcn,
                    f"{window_prefix}.title",
                    [],
                    include_project_dir=False,
                    edt=True,
                    timeout=5.0,
                )
                last_seen_titles[window_prefix] = str(res.result) if (res.ok and res.result is not None) else None

            now = time.monotonic()
            if self._is_in_modal_context() and (now - last_activate_at) >= 3.0:
                last_activate_at = now
                self._activate_isolated_studio_on_macos()
                time.sleep(0.35)
                matched = self._find_matching_modal_window(expected_title_substr)
                if matched is not None:
                    return matched

            time.sleep(poll_interval)
        raise TimeoutError(
            f"Timed out after {timeout:.1f}s waiting for modal dialog matching "
            f"{expected_title_substr!r} (in_modal={self._is_in_modal_context()}, "
            f"last_titles={last_seen_titles!r})"
        )

    def click_active_dialog_default_button(
        self,
        *,
        expected_title_substr: str,
        expected_button_text: Optional[str] = None,
        timeout: float = 120.0,
    ) -> str:
        """Wait for a Swing modal dialog, verify its default button text, and click it."""
        target_fqcn, window_prefix, _ = self.wait_for_modal_dialog(
            expected_title_substr, timeout=timeout
        )
        text_res = self.invoke(
            target_fqcn,
            f"{window_prefix}.rootPane.defaultButton.text",
            [],
            include_project_dir=False,
            edt=True,
            timeout=15.0,
        )
        button_text = str(text_res.raise_for_error("read modal defaultButton.text") or "")
        if expected_button_text is not None and expected_button_text.lower() not in button_text.lower():
            raise AssertionError(
                f"Expected modal default button containing {expected_button_text!r}, "
                f"got {button_text!r}"
            )
        self.invoke(
            target_fqcn,
            f"{window_prefix}.rootPane.defaultButton.doClick",
            [],
            include_project_dir=False,
            edt=True,
            timeout=15.0,
        ).raise_for_error("click modal defaultButton")

        # Verify the modal actually closed; if Swing ignored doClick() on an unfocused macOS window,
        # fire the default button's Action directly so the dialog never stays stuck open.
        close_deadline = time.monotonic() + 2.0
        while time.monotonic() < close_deadline:
            if self._find_matching_modal_window(expected_title_substr) is None:
                return button_text
            time.sleep(0.15)

        if self._find_matching_modal_window(expected_title_substr) is not None:
            self.invoke(
                target_fqcn,
                f"{window_prefix}.rootPane.defaultButton.action.actionPerformed",
                [None],
                include_project_dir=False,
                edt=True,
                timeout=15.0,
            )
        return button_text

    def cancel_active_dialog(
        self,
        *,
        expected_title_substr: str,
        timeout: float = 120.0,
    ) -> None:
        """Wait for a Swing modal dialog and cancel it via DialogWrapper.doCancelAction."""
        target_fqcn, window_prefix, _ = self.wait_for_modal_dialog(
            expected_title_substr, timeout=timeout
        )
        res = self.invoke(
            target_fqcn,
            f"{window_prefix}.dialogWrapper.doCancelAction",
            [],
            include_project_dir=False,
            edt=True,
            timeout=15.0,
        )
        if not res.ok:
            self.invoke(
                target_fqcn,
                f"{window_prefix}.dispose",
                [],
                include_project_dir=False,
                edt=True,
                timeout=15.0,
            ).raise_for_error("dispose modal dialog")

    def dismiss_any_active_modal_dialogs(self, max_attempts: int = 3) -> int:
        """Best-effort cleanup dismissing any lingering Swing modal dialog so later tests never cascade-hang."""
        dismissed = 0
        for _ in range(max_attempts):
            try:
                if not self._is_in_modal_context():
                    break
            except Exception:
                break
            self._activate_isolated_studio_on_macos()
            time.sleep(0.3)
            closed_this_round = False
            for target_fqcn, window_prefix in self._WINDOW_LOOKUP_PATHS:
                try:
                    res = self.invoke(
                        target_fqcn,
                        f"{window_prefix}.dialogWrapper.doCancelAction",
                        [],
                        include_project_dir=False,
                        edt=True,
                        timeout=10.0,
                    )
                    if res.ok:
                        dismissed += 1
                        closed_this_round = True
                        break
                except Exception:
                    continue
            if not closed_this_round:
                break
            time.sleep(0.3)
        return dismissed

    def latest_run_id(self, project_dir: Optional[Union[Path, str]] = None) -> Optional[str]:
        """Return the taskId of the most recent completed run in Control Panel, or None."""
        snap = self.panel_snapshot(project_dir=project_dir)
        runs = snap.get("recentRuns") or []
        if runs and isinstance(runs[0], dict):
            return runs[0].get("taskId")
        return None

    def wait_for_run_completion(
        self,
        *,
        prev_task_id: Optional[str] = None,
        project_dir: Optional[Union[Path, str]] = None,
        timeout: float = 360.0,
        poll_interval: float = 0.8,
        on_poll: Optional[Any] = None,
    ) -> Dict[str, Any]:
        """Wait until a new Jugg run completes and return its ``RunSummary`` dict."""
        deadline = time.monotonic() + float(timeout)
        seen_new_task = False
        last_snap: Dict[str, Any] = {}
        while time.monotonic() < deadline:
            if on_poll is not None:
                on_poll()
            last_snap = self.panel_snapshot(project_dir=project_dir)
            current_task = last_snap.get("currentTask")
            runs = last_snap.get("recentRuns") or []
            newest = runs[0] if runs and isinstance(runs[0], dict) else None
            newest_id = newest.get("taskId") if newest else None

            if current_task is not None:
                seen_new_task = True
            elif newest is not None and newest_id != prev_task_id:
                return newest
            elif seen_new_task and newest is not None:
                return newest
            time.sleep(poll_interval)
        raise TimeoutError(
            f"Timed out after {timeout:.1f}s waiting for IDE run completion "
            f"(prev_task_id={prev_task_id!r}, last_currentTask={last_snap.get('currentTask')!r}, "
            f"recentRuns_count={len(last_snap.get('recentRuns') or [])})"
        )

    def wait_for_idle(
        self,
        *,
        project_dir: Optional[Union[Path, str]] = None,
        timeout: float = 180.0,
        poll_interval: float = 0.5,
    ) -> Dict[str, Any]:
        """Wait until ``panel.model.snapshot.currentTask`` is None."""
        deadline = time.monotonic() + float(timeout)
        last_snap: Dict[str, Any] = {}
        while time.monotonic() < deadline:
            last_snap = self.panel_snapshot(project_dir=project_dir)
            if last_snap.get("currentTask") is None:
                return last_snap
            time.sleep(poll_interval)
        raise TimeoutError(
            f"Timed out after {timeout:.1f}s waiting for IDE task idle: "
            f"{last_snap.get('currentTask')!r}"
        )

    # ---- Direct /jugg-mcp JSON-RPC helpers ----

    def mcp_jsonrpc(
        self,
        mcp_port: int,
        method: str,
        params: Optional[Dict[str, Any]] = None,
        *,
        req_id: int = 1,
        timeout: float = 30.0,
    ) -> Dict[str, Any]:
        """Send a JSON-RPC 2.0 request to ``http://127.0.0.1:<mcp_port>/jugg-mcp``."""
        payload: Dict[str, Any] = {
            "jsonrpc": "2.0",
            "id": req_id,
            "method": method,
        }
        if params is not None:
            payload["params"] = params
        req = urllib.request.Request(
            f"http://127.0.0.1:{mcp_port}/jugg-mcp",
            data=json.dumps(payload).encode("utf-8"),
            method="POST",
            headers={
                "Content-Type": "application/json; charset=utf-8",
                "Accept": "application/json",
                "Host": f"127.0.0.1:{mcp_port}",
            },
        )
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return json.loads(resp.read().decode("utf-8", errors="replace"))

    def find_idea_mcp_port(
        self,
        port_range: Optional[Tuple[int, int]] = None,
    ) -> Optional[Tuple[int, Dict[str, Any]]]:
        """Probe ``port_range`` and return ``(port, version_data)`` for the IDEA MCP server."""
        bounds = port_range or self.mcp_port_range
        if bounds is None:
            return None
        start, end = bounds
        for port in range(start, end + 1):
            try:
                resp = self.mcp_jsonrpc(
                    port,
                    "tools/call",
                    {"name": "version", "arguments": {}},
                    timeout=3.0,
                )
            except Exception:
                continue
            result = resp.get("result")
            if not isinstance(result, dict):
                continue
            structured = result.get("structuredContent")
            if not isinstance(structured, dict):
                content = result.get("content") or []
                if content and isinstance(content[0], dict) and isinstance(content[0].get("text"), str):
                    try:
                        structured = json.loads(content[0]["text"])
                    except ValueError:
                        structured = None
            if not isinstance(structured, dict):
                continue
            data = structured.get("data")
            if isinstance(data, dict) and data.get("runtimeType") == "idea":
                return port, data
        return None


def assert_e2e_server_security_contract(client: IdeE2eClient) -> None:
    """Assert negative HTTP security contracts enforced by ``IdeE2eServer``."""
    valid_body = json.dumps({"target": "panel", "method": "model.snapshot", "args": []})
    base_host = f"127.0.0.1:{client.e2e_port}"

    # 1. Any Origin header must be rejected with HTTP 403.
    for origin in ("https://evil.example", "http://localhost:3000", "null"):
        status, parsed, raw = client.invoke_raw(
            http_method="POST",
            headers={
                "Host": base_host,
                "Origin": origin,
                "Content-Type": "application/json",
            },
            body=valid_body,
        )
        if status != 403 or not isinstance(parsed, dict) or parsed.get("ok") is not False:
            raise AssertionError(
                f"Expected HTTP 403 with ok=false for Origin={origin!r}, "
                f"got HTTP {status}: {raw!r}"
            )
        if "origin" not in str(parsed.get("error", "")).lower():
            raise AssertionError(
                f"Expected 'Origin' in error message for Origin={origin!r}, got {parsed!r}"
            )

    # 2. Non-loopback Host header must be rejected with HTTP 403.
    status, parsed, raw = client.invoke_raw(
        http_method="POST",
        headers={
            "Host": f"evil.example:{client.e2e_port}",
            "Content-Type": "application/json",
        },
        body=valid_body,
    )
    if status != 403 or not isinstance(parsed, dict) or parsed.get("ok") is not False:
        raise AssertionError(
            f"Expected HTTP 403 for non-loopback Host, got HTTP {status}: {raw!r}"
        )

    # 3. Non-JSON Content-Type must be rejected with HTTP 415.
    status, parsed, raw = client.invoke_raw(
        http_method="POST",
        headers={
            "Host": base_host,
            "Content-Type": "text/plain",
        },
        body=valid_body,
    )
    if status != 415 or not isinstance(parsed, dict) or parsed.get("ok") is not False:
        raise AssertionError(
            f"Expected HTTP 415 for Content-Type=text/plain, got HTTP {status}: {raw!r}"
        )

    # 4. Non-POST HTTP method must be rejected with HTTP 405.
    status, parsed, raw = client.invoke_raw(
        http_method="GET",
        headers={"Host": base_host},
        body=None,
    )
    if status != 405 or not isinstance(parsed, dict) or parsed.get("ok") is not False:
        raise AssertionError(f"Expected HTTP 405 for GET /invoke, got HTTP {status}: {raw!r}")

    # 5. Invalid dialogResult enum must be rejected with HTTP 400.
    bad_dialog = client.invoke("panel", "model.snapshot", [], dialog_result="NOT_A_VALID_ENUM")
    if bad_dialog.status_code != 400 or bad_dialog.ok:
        raise AssertionError(
            f"Expected HTTP 400 for invalid dialogResult, got HTTP {bad_dialog.status_code}: "
            f"{bad_dialog.raw_body!r}"
        )


class _CliWorkerAdapter:
    """Minimal ``IsolatedWorker``-compatible adapter so ``JuggClient`` works against an IDE root."""

    def __init__(
        self,
        *,
        ctx: E2eRuntimeContext,
        config_path: Path,
        jugg_root_dir: Path,
        cache_dir: Path,
        process_lease_dir: Path,
        port_range: Tuple[int, int],
        extra_env: Optional[Dict[str, Optional[str]]] = None,
    ) -> None:
        self.ctx = ctx
        self.config_path = config_path
        self.jugg_root_dir = jugg_root_dir
        self.cache_dir = cache_dir
        self.process_lease_dir = process_lease_dir
        self.port_range = port_range
        self._extra_env: Dict[str, Optional[str]] = dict(extra_env) if extra_env else {}

    @property
    def settings_file(self) -> Path:
        return self.jugg_root_dir / "settings.json"

    @property
    def port_range_str(self) -> str:
        return f"{self.port_range[0]}-{self.port_range[1]}"

    def build_isolated_env(
        self,
        env_overrides: Optional[Dict[str, Optional[str]]] = None,
        *,
        include_worker_vars: bool = False,
    ) -> Dict[str, str]:
        env = os.environ.copy()
        for key in _AMBIENT_JUGG_ENV_KEYS:
            env.pop(key, None)
        if include_worker_vars:
            env["JUGG_ROOT_DIR"] = str(self.jugg_root_dir)
            env["JUGG_PROCESS_LEASE_DIR"] = str(self.process_lease_dir)
            env["JUGG_MCP_PORT_RANGE"] = self.port_range_str
        for key, value in self._extra_env.items():
            if value is None:
                env.pop(key, None)
            else:
                env[key] = value
        if env_overrides:
            for key, value in env_overrides.items():
                if value is None:
                    env.pop(key, None)
                else:
                    env[key] = value
        return env


class IsolatedStudioInstance:
    """Context manager managing a fully isolated Android Studio instance for E2E tests.

    Always creates a dedicated temporary ``isolated_home`` (with ``HOME``, ``-Duser.home``,
    and ``JAVA_TOOL_OPTIONS``) so neither Jugg 4.0.6 background updaters nor legacy 3.6.11
    plugins ever touch host ``~/.claude``, ``~/.codex``, ``~/.gemini``, ``~/.jugg``,
    ``~/.juggdir``, ``~/.jugg-instances``, ports ``12320..12329``, or daily IDE settings.
    """

    def __init__(
        self,
        *,
        config: Optional[IdeE2eConfig] = None,
        plugin_zip: Optional[Path] = None,
        name: str = "studio",
        port_allocator: Optional[PortRangeAllocator] = None,
        mcp_port_range: Optional[Tuple[int, int]] = None,
        e2e_port: Optional[int] = None,
        use_explicit_jugg_root: bool = True,
        isolated_home: Optional[Path] = None,
        allowed_serials: Optional[Sequence[str]] = None,
        extra_vmoptions: Optional[Sequence[str]] = None,
        extra_env: Optional[Dict[str, Optional[str]]] = None,
        keep_dir: Optional[bool] = None,
    ) -> None:
        self.config = config if config is not None else get_ide_e2e_config()
        self.real_home = Path.home().resolve()
        self.studio_app = self.config.require_studio_app()
        self.studio_bin, self.studio_bin_dir, self.jbr_java = _studio_binary_and_dirs(
            self.studio_app
        )
        self.jdk17_home: Optional[Path] = resolve_jdk17_home()
        self.plugin_zip = (
            Path(plugin_zip).resolve()
            if plugin_zip is not None
            else self.config.require_plugin_zip()
        )
        self.name = name
        self.use_explicit_jugg_root = use_explicit_jugg_root
        self.keep_dir = self.config.keep_artifacts if keep_dir is None else keep_dir
        self._extra_vmoptions = list(extra_vmoptions or ())
        self._extra_env: Dict[str, Optional[str]] = dict(extra_env or {})
        self._allocator = port_allocator if port_allocator is not None else get_port_allocator()
        self._owns_mcp_range = mcp_port_range is None
        self._owns_e2e_port = e2e_port is None
        self._closed = False
        self._cli_config_seq = 0
        self.process: Optional[subprocess.Popen] = None
        self._stdout_fp: Optional[Any] = None
        self.active_mcp_port: Optional[int] = None
        self.current_project_dir: Optional[Path] = None

        resolved_serials = (
            [s.strip() for s in allowed_serials if s and s.strip()]
            if allowed_serials is not None
            else ([self.config.serial.strip()] if self.config.serial else [])
        )
        self.allowed_serials: Tuple[str, ...] = tuple(resolved_serials)
        self.adb_proxy: Optional[AdbDeviceFilterProxy] = None
        self._adb_proxy_block: Optional[Tuple[int, int]] = None
        self.adb_proxy_port: Optional[int] = None

        if mcp_port_range is None:
            self.mcp_port_range = self._allocator.allocate(width=10)
        else:
            start, end = mcp_port_range
            if start <= DEFAULT_JUGG_PORT_MAX and DEFAULT_JUGG_PORT_MIN <= end:
                raise ValueError(
                    f"Isolated MCP port_range {start}-{end} overlaps default Jugg range "
                    f"{DEFAULT_JUGG_PORT_MIN}-{DEFAULT_JUGG_PORT_MAX}"
                )
            self.mcp_port_range = (start, end)

        if e2e_port is None:
            e2e_block = self._allocator.allocate(width=1)
            self.e2e_port = e2e_block[0]
            self._e2e_block: Optional[Tuple[int, int]] = e2e_block
        else:
            self.e2e_port = int(e2e_port)
            self._e2e_block = None

        try:
            self.base_dir = Path(
                tempfile.mkdtemp(prefix=f"jugg-ide-e2e-{_sanitize_name(name)}-")
            ).resolve()
            self.ide_config_dir = self.base_dir / "ide" / "config"
            self.ide_system_dir = self.base_dir / "ide" / "system"
            self.ide_plugins_dir = self.base_dir / "ide" / "plugins"
            self.ide_log_dir = self.base_dir / "ide" / "log"
            self.vmoptions_path = self.base_dir / "ide" / "studio.vmoptions"
            self.properties_path = self.base_dir / "ide" / "idea.properties"
            self.stdout_log_path = self.base_dir / "ide" / "studio_stdout.log"

            # Always isolate user.home / HOME so background updaters (JuggCliAutoUpdater)
            # and legacy 3.6.11 plugins never touch host ~/.claude, ~/.codex, ~/.gemini, or ~/.jugg.
            self.isolated_home: Path = (
                Path(isolated_home).resolve()
                if isolated_home is not None
                else (self.base_dir / "isolated_home").resolve()
            )
            self.isolated_home.mkdir(parents=True, exist_ok=True)
            _seed_isolated_android_credentials(self.isolated_home, self.real_home)

            if self.use_explicit_jugg_root:
                self.jugg_root_dir = self.base_dir / "jugg_root"
                self.process_lease_dir = self.base_dir / "instances"
            else:
                self.jugg_root_dir = self.isolated_home / ".jugg"
                self.process_lease_dir = self.isolated_home / ".jugg-instances"

            self.cache_dir = self.base_dir / "cache"
            self.cli_config_path = self.base_dir / "cli_config_default.json"

            for d in (
                self.ide_config_dir,
                self.ide_system_dir,
                self.ide_plugins_dir,
                self.ide_log_dir,
                self.process_lease_dir,
                self.cache_dir,
            ):
                d.mkdir(parents=True, exist_ok=True)
            if self.use_explicit_jugg_root:
                self.jugg_root_dir.mkdir(parents=True, exist_ok=True)

            if self.allowed_serials:
                self._adb_proxy_block = self._allocator.allocate(width=1)
                self.adb_proxy = AdbDeviceFilterProxy(
                    self.allowed_serials,
                    listen_port=self._adb_proxy_block[0],
                )
                self.adb_proxy_port = self.adb_proxy.start()

            self.swap_plugin_zip(self.plugin_zip)
            self._write_ide_properties_and_vmoptions()
            self._seed_ide_config_options()
            self.write_cli_config()
            self.client = IdeE2eClient(
                self.e2e_port,
                mcp_port_range=self.mcp_port_range,
                allowed_serials=self.allowed_serials,
            )
        except Exception:
            self.close()
            raise

    @property
    def mcp_port_range_str(self) -> str:
        return f"{self.mcp_port_range[0]}-{self.mcp_port_range[1]}"

    @property
    def installed_standalone_launcher(self) -> Path:
        exe = "jugg-standalone.bat" if sys.platform == "win32" else "jugg-standalone"
        return self.jugg_root_dir / "standalone" / "bin" / exe

    def swap_plugin_zip(self, new_plugin_zip: Path) -> None:
        """Replace the unpacked Jugg plugin under isolated ``ide/plugins/`` (IDE must be stopped)."""
        if self.is_running():
            raise RuntimeError("Cannot swap plugin ZIP while isolated Android Studio is running")
        zip_path = Path(new_plugin_zip).resolve()
        if not zip_path.is_file():
            raise FileNotFoundError(f"Plugin ZIP not found: {zip_path}")
        existing_jugg = self.ide_plugins_dir / "jugg"
        if existing_jugg.exists():
            shutil.rmtree(str(existing_jugg))
        _extract_zip_preserve_exec(zip_path, self.ide_plugins_dir)
        self.plugin_zip = zip_path

    def _write_ide_properties_and_vmoptions(self) -> None:
        vm_lines: List[str] = []
        bundled_vm = self.studio_bin_dir / "studio.vmoptions"
        if bundled_vm.is_file():
            for raw in bundled_vm.read_text(encoding="utf-8", errors="replace").splitlines():
                stripped = raw.strip()
                if stripped and not stripped.startswith("#"):
                    vm_lines.append(stripped)

        vm_lines.extend([
            f"-Didea.config.path={self.ide_config_dir}",
            f"-Didea.system.path={self.ide_system_dir}",
            f"-Didea.plugins.path={self.ide_plugins_dir}",
            f"-Didea.log.path={self.ide_log_dir}",
            f"-Duser.home={self.isolated_home}",
            f"-Djugg.ide.e2e.port={self.e2e_port}",
            f"-Djugg.process.lease.dir={self.process_lease_dir}",
            f"-Djugg.mcp.port.range={self.mcp_port_range_str}",
            "-Ddisable.android.first.run=true",
            "-Ddisable.android.analytics.consent.dialog=true",
            "-Djb.consents.confirmation.enabled=false",
            "-Djb.privacy.policy.text=<!--999.999-->",
            "-Dide.show.tips.on.startup.default.value=false",
            "-Didea.trust.all.projects=true",
            "-Didea.initially.ask.config=never",
            "-Didea.suppress.statistics.report=true",
            "-Dide.mac.message.dialogs.as.sheets=false",
            # Collect JDWP process properties immediately (0ms vs default 500ms) and retry fast (300ms vs 2s)
            # so isolated Studio wins JDWP property collection even when another daily Studio shares host ADB 5037.
            "-Dcom.android.adblib.tools.process.properties.collector.delay.use.short=true",
            "-Dcom.android.adblib.tools.process.properties.collector.delay.default=PT0S",
            "-Dcom.android.adblib.tools.process.properties.retry.duration=PT0.3S",
        ])
        if self.adb_proxy_port is not None:
            vm_lines.append(f"-DANDROID_ADB_SERVER_PORT={self.adb_proxy_port}")
        if self.use_explicit_jugg_root:
            vm_lines.append(f"-Djugg.root.dir={self.jugg_root_dir}")
        vm_lines.extend(self._extra_vmoptions)
        self.vmoptions_path.write_text("\n".join(vm_lines) + "\n", encoding="utf-8")

        prop_lines: List[str] = []
        bundled_props = self.studio_bin_dir / "idea.properties"
        if bundled_props.is_file():
            prop_lines.append(bundled_props.read_text(encoding="utf-8", errors="replace").rstrip())
        prop_lines.extend([
            "",
            "# Jugg isolated IDE E2E overrides",
            f"idea.config.path={_escape_java_properties_value(str(self.ide_config_dir))}",
            f"idea.system.path={_escape_java_properties_value(str(self.ide_system_dir))}",
            f"idea.plugins.path={_escape_java_properties_value(str(self.ide_plugins_dir))}",
            f"idea.log.path={_escape_java_properties_value(str(self.ide_log_dir))}",
            "disable.android.first.run=true",
            "idea.trust.all.projects=true",
        ])
        self.properties_path.write_text("\n".join(prop_lines) + "\n", encoding="utf-8")

    def _seed_ide_config_options(self) -> None:
        """Seed minimal IntelliJ options XML to suppress first-run/trust/exit prompts."""
        options_dir = self.ide_config_dir / "options"
        options_dir.mkdir(parents=True, exist_ok=True)
        temp_root = str(Path(tempfile.gettempdir()).resolve())
        trusted_paths_xml = (
            '<application>\n'
            '  <component name="Trusted.Paths.Settings">\n'
            '    <option name="TRUSTED_PATHS">\n'
            '      <list>\n'
            f'        <option value="{xml_escape(temp_root)}" />\n'
            f'        <option value="{xml_escape(str(self.base_dir))}" />\n'
            '      </list>\n'
            '    </option>\n'
            '  </component>\n'
            '</application>\n'
        )
        (options_dir / "trusted-paths.xml").write_text(trusted_paths_xml, encoding="utf-8")

        ide_general_xml = (
            '<application>\n'
            '  <component name="GeneralSettings">\n'
            '    <option name="confirmExit" value="false" />\n'
            '    <option name="reopenLastProject" value="false" />\n'
            '    <option name="showTipsOnStartup" value="false" />\n'
            '  </component>\n'
            '</application>\n'
        )
        (options_dir / "ide.general.xml").write_text(ide_general_xml, encoding="utf-8")

        sdk_dir = _resolve_android_sdk_dir(self.config.repo_root)
        if sdk_dir:
            jdk_table_xml = (
                '<application>\n'
                '  <component name="AndroidSdkManager">\n'
                f'    <option name="ANDROID_SDK_LOCATION" value="{xml_escape(sdk_dir)}" />\n'
                '  </component>\n'
                '</application>\n'
            )
            (options_dir / "android.sdk.path.xml").write_text(jdk_table_xml, encoding="utf-8")

        if self.jdk17_home is not None:
            # Pre-register JavaSDK "17" so Android Studio's gradleJvm="17" resolves to host JDK 17
            # rather than falling back to Rabbit's bundled JBR 25.
            jdk17_table_xml = (
                '<application>\n'
                '  <component name="ProjectJdkTable">\n'
                '    <jdk version="2">\n'
                '      <name value="17" />\n'
                '      <type value="JavaSDK" />\n'
                '      <version value="17" />\n'
                f'      <homePath value="{xml_escape(str(self.jdk17_home))}" />\n'
                '      <roots>\n'
                '        <classPath><root type="composite" /></classPath>\n'
                '        <sourcePath><root type="composite" /></sourcePath>\n'
                '      </roots>\n'
                '      <additional />\n'
                '    </jdk>\n'
                '  </component>\n'
                '</application>\n'
            )
            (options_dir / "jdk.table.xml").write_text(jdk17_table_xml, encoding="utf-8")

        if self.adb_proxy_port is not None:
            # Configure Android Studio's AdbOptionsService in User-Managed ADB mode pointing to
            # our filtered loopback proxy so Studio (ddmlib + adblib) never sees host physical phones
            # and never attempts to kill/restart the real ADB server.
            props_payload = json.dumps(
                {
                    "keyToString": {
                        "AdbOptionsService.use.user.managed.adb": "true",
                        "AdbOptionsService.user.managed.adb.port": str(self.adb_proxy_port),
                    }
                },
                indent=2,
            )
            other_xml = (
                '<application>\n'
                f'  <component name="PropertyService"><![CDATA[{props_payload}]]></component>\n'
                '</application>\n'
            )
            (options_dir / "other.xml").write_text(other_xml, encoding="utf-8")

    def build_studio_env(self) -> Dict[str, str]:
        """Build a clean environment for the isolated Android Studio process and child JVMs."""
        env = os.environ.copy()
        for key in _AMBIENT_JUGG_ENV_KEYS:
            env.pop(key, None)
        env["STUDIO_VM_OPTIONS"] = str(self.vmoptions_path)
        env["STUDIO_PROPERTIES"] = str(self.properties_path)
        env["HOME"] = str(self.isolated_home)
        env["GRADLE_USER_HOME"] = str(self.real_home / ".gradle")
        env["JAVA_TOOL_OPTIONS"] = _append_java_tool_option(
            env.get("JAVA_TOOL_OPTIONS"),
            _format_jvm_user_home_option(self.isolated_home),
        )
        # Propagate lease dir and MCP range via env so child processes (e.g. StandaloneBundleInstallService)
        # never touch host ~/.jugg-instances or default ports.
        env["JUGG_PROCESS_LEASE_DIR"] = str(self.process_lease_dir)
        env["JUGG_MCP_PORT_RANGE"] = self.mcp_port_range_str
        if self.use_explicit_jugg_root:
            env["JUGG_ROOT_DIR"] = str(self.jugg_root_dir)
        if self.adb_proxy_port is not None:
            env["ANDROID_ADB_SERVER_PORT"] = str(self.adb_proxy_port)
        sdk_dir = _resolve_android_sdk_dir(self.config.repo_root)
        if sdk_dir:
            env.setdefault("ANDROID_HOME", sdk_dir)
            env.setdefault("ANDROID_SDK_ROOT", sdk_dir)
        if self.jdk17_home is not None:
            env["JAVA_HOME"] = str(self.jdk17_home)
        for key, value in self._extra_env.items():
            if value is None:
                env.pop(key, None)
            else:
                env[key] = value
        return env

    def write_cli_config(
        self,
        *,
        jugg_root_dir: Optional[Path] = None,
        runtime: Optional[str] = None,
        launcher: Optional[Path] = None,
        config_path: Optional[Path] = None,
    ) -> Path:
        """Write a matching ``--config`` JSON file for companion ``jugg`` CLI invocations."""
        target_path = config_path or self.cli_config_path
        effective_root = Path(jugg_root_dir).resolve() if jugg_root_dir is not None else self.jugg_root_dir
        payload: Dict[str, Any] = {
            "juggRootDir": str(effective_root),
            "portRange": self.mcp_port_range_str,
            "cacheDir": str(self.cache_dir),
            "processLeaseDir": str(self.process_lease_dir),
        }
        if runtime is not None:
            payload["runtime"] = runtime
        if launcher is not None:
            payload["launcher"] = str(Path(launcher).resolve())
        target_path.write_text(json.dumps(payload, indent=2) + "\n", encoding="utf-8")
        return target_path

    def make_cli_client(
        self,
        *,
        project_dir: Optional[Union[Path, str]] = None,
        default_serial: Optional[str] = None,
        jugg_root_dir: Optional[Path] = None,
        runtime: Optional[str] = None,
        launcher: Optional[Path] = None,
        config_path: Optional[Path] = None,
        extra_env: Optional[Dict[str, Optional[str]]] = None,
    ) -> JuggClient:
        """Build a ``JuggClient`` with its own dedicated ``--config`` JSON and isolated ``user.home``."""
        effective_root = Path(jugg_root_dir).resolve() if jugg_root_dir is not None else self.jugg_root_dir
        if config_path is None:
            self._cli_config_seq += 1
            rt_tag = _sanitize_name(runtime or "auto")
            target_config_path = self.base_dir / f"cli_config_{rt_tag}_{self._cli_config_seq}.json"
        else:
            target_config_path = Path(config_path)

        written_config = self.write_cli_config(
            jugg_root_dir=effective_root,
            runtime=runtime,
            launcher=launcher,
            config_path=target_config_path,
        )
        merged_env: Dict[str, Optional[str]] = {
            "HOME": str(self.isolated_home),
            "GRADLE_USER_HOME": str(self.real_home / ".gradle"),
            "JAVA_TOOL_OPTIONS": _append_java_tool_option(
                os.environ.get("JAVA_TOOL_OPTIONS"),
                _format_jvm_user_home_option(self.isolated_home),
            ),
        }
        if self.adb_proxy_port is not None:
            merged_env["ANDROID_ADB_SERVER_PORT"] = str(self.adb_proxy_port)
        if self.jdk17_home is not None:
            merged_env["JAVA_HOME"] = str(self.jdk17_home)
        if extra_env:
            merged_env.update(extra_env)
        runtime_ctx = E2eRuntimeContext(repo_root=self.config.repo_root)
        adapter = _CliWorkerAdapter(
            ctx=runtime_ctx,
            config_path=written_config,
            jugg_root_dir=effective_root,
            cache_dir=self.cache_dir,
            process_lease_dir=self.process_lease_dir,
            port_range=self.mcp_port_range,
            extra_env=merged_env,
        )
        effective_project = project_dir if project_dir is not None else self.current_project_dir
        effective_serial = default_serial if default_serial is not None else self.config.serial
        return JuggClient(
            adapter,  # type: ignore[arg-type]
            project_dir=effective_project,
            default_serial=effective_serial,
        )

    def is_running(self) -> bool:
        return self.process is not None and self.process.poll() is None

    def read_lease_entries(self) -> List[Dict[str, Any]]:
        if not self.process_lease_dir.is_dir():
            return []
        entries: List[Dict[str, Any]] = []
        for lock_file in sorted(self.process_lease_dir.glob("*.lock")):
            info = _probe_lease_file(lock_file)
            if info is not None:
                entries.append(info)
        return entries

    def active_lease_pids(self, lease_type: Optional[str] = None) -> List[int]:
        pids: set = set()
        for entry in self.read_lease_entries():
            if not (entry.get("locked") and entry.get("alive")):
                continue
            if lease_type is not None and entry.get("type") != lease_type:
                continue
            pid = entry.get("pid")
            if isinstance(pid, int):
                pids.add(pid)
        return sorted(pids)

    def start(
        self,
        project_dir: Union[Path, str],
        *,
        wait_e2e: bool = True,
        wait_mcp: bool = True,
        wait_device: bool = False,
        device_serial: Optional[str] = None,
        timeout: float = 240.0,
    ) -> IdeE2eClient:
        """Start isolated Android Studio on ``project_dir`` and wait for readiness.

        Follows ``06_e2e_testing.md`` section 5 on macOS: uses ``STUDIO_VM_OPTIONS``,
        ``arch -arm64`` on Apple Silicon, and never sets ``start_new_session=True``.
        """
        if self.is_running():
            raise RuntimeError("Isolated Android Studio is already running")
        resolved_project = Path(project_dir).resolve()
        if not resolved_project.is_dir():
            raise FileNotFoundError(f"Project directory does not exist: {resolved_project}")

        self.current_project_dir = resolved_project
        self.client.default_project_dir = str(resolved_project)
        self.active_mcp_port = None
        self._write_ide_properties_and_vmoptions()

        cmd: List[str] = [str(self.studio_bin), str(resolved_project)]
        if _is_apple_silicon_host():
            cmd = ["arch", "-arm64", *cmd]

        env = self.build_studio_env()
        self.stdout_log_path.parent.mkdir(parents=True, exist_ok=True)
        self._stdout_fp = self.stdout_log_path.open("a", encoding="utf-8")
        # IMPORTANT: Do NOT pass start_new_session=True / setsid on macOS; detaching from the
        # Aqua WindowServer session stalls Android Studio startup before JVM initialization.
        self.process = subprocess.Popen(
            cmd,
            env=env,
            stdin=subprocess.DEVNULL,
            stdout=self._stdout_fp,
            stderr=subprocess.STDOUT,
        )
        self.client.studio_pid = self.process.pid

        try:
            self.wait_ready(
                resolved_project,
                wait_e2e=wait_e2e,
                wait_mcp=wait_mcp,
                timeout=timeout,
            )
            if wait_device and wait_e2e:
                self.client.wait_for_device_ready(
                    serial=device_serial or self.config.serial,
                    project_dir=resolved_project,
                    timeout=min(90.0, float(timeout)),
                )
        except BaseException:
            self.stop(timeout=20.0)
            raise
        return self.client

    def wait_ready(
        self,
        project_dir: Union[Path, str],
        *,
        wait_e2e: bool = True,
        wait_mcp: bool = True,
        timeout: float = 240.0,
        poll_interval: float = 1.0,
    ) -> None:
        """Wait until ``IdeE2eServer`` (for ``project_dir``) and/or ``/jugg-mcp`` are ready."""
        resolved = Path(project_dir).resolve()
        deadline = time.monotonic() + float(timeout)
        e2e_ok = not wait_e2e
        mcp_ok = not wait_mcp
        last_err = "starting"

        while time.monotonic() < deadline:
            if self.process is not None:
                rc = self.process.poll()
                if rc is not None:
                    raise RuntimeError(
                        f"Isolated Android Studio exited prematurely with code {rc}.\n"
                        f"{self._diagnostic_tail()}"
                    )

            if not e2e_ok:
                try:
                    res = self.client.invoke(
                        "panel",
                        "model.snapshot",
                        [],
                        project_dir=resolved,
                        edt=True,
                        timeout=5.0,
                    )
                    if res.ok and isinstance(res.result, dict):
                        e2e_ok = True
                    else:
                        last_err = f"e2e HTTP {res.status_code}: {res.error}"
                except Exception as exc:
                    last_err = f"e2e connect: {exc}"

            if not mcp_ok:
                found = self.client.find_idea_mcp_port(self.mcp_port_range)
                if found is not None:
                    mcp_port, version_data = found
                    try:
                        lp_resp = self.client.mcp_jsonrpc(
                            mcp_port,
                            "tools/call",
                            {"name": "list-projects", "arguments": {}},
                            timeout=5.0,
                        )
                        lp_text = json.dumps(lp_resp)
                        if resolved.name in lp_text or str(resolved) in lp_text:
                            self.active_mcp_port = mcp_port
                            self.client.active_mcp_port = mcp_port
                            mcp_ok = True
                        else:
                            last_err = (
                                f"mcp port {mcp_port} alive ({version_data.get('pluginVersion')}), "
                                "project not yet listed"
                            )
                    except Exception as exc:
                        last_err = f"mcp list-projects: {exc}"
                else:
                    last_err = f"waiting for IDEA MCP in {self.mcp_port_range_str}"

            if e2e_ok and mcp_ok:
                return
            time.sleep(poll_interval)

        raise TimeoutError(
            f"Timed out after {timeout:.0f}s waiting for isolated Android Studio readiness "
            f"(e2e_ok={e2e_ok}, mcp_ok={mcp_ok}, last={last_err}).\n{self._diagnostic_tail()}"
        )

    def stop(self, timeout: float = 45.0) -> None:
        """Gracefully stop isolated Android Studio and force-clean any residual ``idea`` leases."""
        proc = self.process
        if proc is not None:
            try:
                if proc.poll() is None:
                    # 1. Ask IntelliJ Application to exit cleanly without confirmation modal.
                    invoked_exit = False
                    try:
                        res = self.client.invoke(
                            "com.intellij.openapi.application.ApplicationManager",
                            "getApplication.exit",
                            [True, True, False],
                            include_project_dir=False,
                            edt=True,
                            timeout=8.0,
                        )
                        invoked_exit = res.ok
                    except Exception:
                        pass

                    # 2. Wait for clean exit (skip long wait if IdeE2eServer wasn't reachable, e.g. 3.6.11).
                    graceful_wait = min(20.0, float(timeout)) if invoked_exit else 1.0
                    graceful_deadline = time.monotonic() + graceful_wait
                    while proc.poll() is None and time.monotonic() < graceful_deadline:
                        time.sleep(0.3)

                    # 3. Escalate to SIGTERM if still alive.
                    if proc.poll() is None:
                        try:
                            proc.terminate()
                        except OSError:
                            pass
                        term_deadline = time.monotonic() + max(5.0, float(timeout) - 20.0)
                        while proc.poll() is None and time.monotonic() < term_deadline:
                            time.sleep(0.3)

                    # 4. Last resort SIGKILL.
                    if proc.poll() is None:
                        try:
                            proc.kill()
                        except OSError:
                            pass
                        try:
                            proc.wait(timeout=10.0)
                        except subprocess.TimeoutExpired:
                            pass
            finally:
                self.process = None
                self.client.studio_pid = None
                self.client.active_mcp_port = None
                self.active_mcp_port = None
                if self._stdout_fp is not None:
                    try:
                        self._stdout_fp.close()
                    except OSError:
                        pass
                    self._stdout_fp = None

        # Wait up to 8s for IDEA process leases to clear gracefully, then force-terminate residual PIDs.
        lease_deadline = time.monotonic() + 8.0
        while self.active_lease_pids("idea") and time.monotonic() < lease_deadline:
            time.sleep(0.2)

        stray_idea_pids = self.active_lease_pids("idea")
        if stray_idea_pids:
            for pid in stray_idea_pids:
                self._terminate_pid(pid, force=False)
            term_deadline = time.monotonic() + 5.0
            while self.active_lease_pids("idea") and time.monotonic() < term_deadline:
                time.sleep(0.2)

            still_alive = self.active_lease_pids("idea")
            if still_alive:
                for pid in still_alive:
                    self._terminate_pid(pid, force=True)
                kill_deadline = time.monotonic() + 3.0
                while self.active_lease_pids("idea") and time.monotonic() < kill_deadline:
                    time.sleep(0.2)

            remaining = self.active_lease_pids("idea")
            if remaining:
                raise RuntimeError(
                    f"Residual IDEA lease PID(s) still active after stop: {remaining}"
                )

    def stop_standalone_daemons(self, *, jugg_root_dir: Optional[Path] = None, timeout: int = 30) -> None:
        """Stop any isolated standalone daemons registered under this instance's lease dir."""
        effective_root = Path(jugg_root_dir).resolve() if jugg_root_dir is not None else self.jugg_root_dir
        launcher = effective_root / "standalone" / "bin" / (
            "jugg-standalone.bat" if sys.platform == "win32" else "jugg-standalone"
        )
        if launcher.is_file():
            try:
                client = self.make_cli_client(
                    jugg_root_dir=effective_root,
                    runtime="standalone",
                    launcher=launcher,
                )
                client.stop(timeout=timeout)
            except Exception:
                pass

        # Force-terminate any remaining standalone leases in our isolated lease directory.
        pids = self.active_lease_pids("standalone")
        for pid in pids:
            self._terminate_pid(pid, force=False)
        deadline = time.monotonic() + 4.0
        while time.monotonic() < deadline and any(_is_pid_alive(p) for p in pids):
            time.sleep(0.15)
        for pid in pids:
            if _is_pid_alive(pid):
                self._terminate_pid(pid, force=True)

    @staticmethod
    def _terminate_pid(pid: int, *, force: bool) -> None:
        if pid <= 0 or pid == os.getpid():
            return
        if sys.platform == "win32":
            args = ["taskkill", "/PID", str(pid), "/T"]
            if force:
                args.append("/F")
            subprocess.run(args, capture_output=True, text=True)
            return
        try:
            os.kill(pid, signal.SIGKILL if force else signal.SIGTERM)
        except OSError:
            pass

    def _diagnostic_tail(self, max_lines: int = 40) -> str:
        sections: List[str] = []
        for label, path in (
            ("studio_stdout.log", self.stdout_log_path),
            ("idea.log", self.ide_log_dir / "idea.log"),
        ):
            if path.is_file():
                lines = path.read_text(encoding="utf-8", errors="replace").splitlines()
                tail = "\n".join(lines[-max_lines:])
                sections.append(f"--- {label} ({path}) ---\n{tail}")
        return "\n".join(sections) if sections else "(no studio logs available)"

    def collect_logs(self, dest_dir: Path) -> None:
        """Copy isolated Studio logs, VM options, CLI configs, and leases into ``dest_dir``."""
        dest_dir.mkdir(parents=True, exist_ok=True)
        sources: List[Path] = [
            self.vmoptions_path,
            self.properties_path,
            self.stdout_log_path,
            self.ide_log_dir / "idea.log",
        ]
        if self.base_dir.is_dir():
            sources.extend(sorted(self.base_dir.glob("cli_config*.json")))
        for src in sources:
            if src.is_file():
                try:
                    shutil.copy2(str(src), str(dest_dir / src.name))
                except OSError:
                    pass
        try:
            (dest_dir / "leases.json").write_text(
                json.dumps(self.read_lease_entries(), indent=2) + "\n",
                encoding="utf-8",
            )
        except OSError:
            pass

    def close(self) -> None:
        """Stop Studio + isolated standalone daemons, release ports, and remove temp dirs."""
        if self._closed:
            return
        self._closed = True
        try:
            try:
                self.stop(timeout=30.0)
            except Exception:
                pass
            try:
                self.stop_standalone_daemons(timeout=20)
            except Exception:
                pass
            for pid in self.active_lease_pids():
                self._terminate_pid(pid, force=True)
        finally:
            if getattr(self, "adb_proxy", None) is not None:
                try:
                    self.adb_proxy.close()  # type: ignore[union-attr]
                except Exception:
                    pass
                self.adb_proxy = None
            if getattr(self, "_adb_proxy_block", None) is not None:
                self._allocator.release(self._adb_proxy_block)  # type: ignore[arg-type]
                self._adb_proxy_block = None
            if self._owns_mcp_range and hasattr(self, "mcp_port_range"):
                self._allocator.release(self.mcp_port_range)
            if self._owns_e2e_port and getattr(self, "_e2e_block", None) is not None:
                self._allocator.release(self._e2e_block)  # type: ignore[arg-type]
            if not self.keep_dir and hasattr(self, "base_dir") and self.base_dir.exists():
                shutil.rmtree(str(self.base_dir), ignore_errors=True)

    def __enter__(self) -> IsolatedStudioInstance:
        return self

    def __exit__(self, exc_type, exc_val, exc_tb) -> None:
        self.close()


# ---- Shared IDEA XML run-configuration & log helpers ----

def write_idea_jugg_run_config(
    project_dir: Union[Path, str],
    *,
    name: str,
    compile_command: str = "./gradlew :app:assembleDebug",
    output_apk_name: str = "build/app/outputs/apk/debug/*.apk",
    options: Optional[Dict[str, Any]] = None,
) -> Path:
    """Write a shared IntelliJ ``JuggRunConfiguration`` under ``.idea/runConfigurations/``.

    Rejects ``is``-prefixed boolean keys that IntelliJ ``BaseState`` ``XmlSerializer`` strips
    (e.g., pass ``remoteCompile`` instead of ``isRemoteCompile``).
    """
    if options:
        for bad_key, expected_key in _FORBIDDEN_IS_PREFIXED_RUN_CONFIG_KEYS.items():
            if bad_key in options:
                raise ValueError(
                    f"Invalid JuggRunConfiguration XML option {bad_key!r}: IntelliJ BaseState "
                    f"XmlSerializer strips the 'is' prefix from boolean properties; "
                    f"use {expected_key!r} instead."
                )

    safe_file = re.sub(r"[^A-Za-z0-9_]+", "_", name).strip("_") or "jugg_config"
    rc_dir = Path(project_dir) / ".idea" / "runConfigurations"
    rc_dir.mkdir(parents=True, exist_ok=True)
    target = rc_dir / f"{safe_file}.xml"

    merged: Dict[str, Any] = {
        "compileCommand": compile_command,
        "outputApkName": output_apk_name,
    }
    if options:
        merged.update(options)

    option_lines: List[str] = []
    for key in sorted(merged.keys()):
        raw_val = merged[key]
        if raw_val is None:
            continue
        str_val = "true" if raw_val is True else ("false" if raw_val is False else str(raw_val))
        option_lines.append(
            f'    <option name="{xml_escape(key)}" value="{xml_escape(str_val)}" />'
        )

    xml_content = (
        '<component name="ProjectRunConfigurationManager">\n'
        f'  <configuration default="false" name="{xml_escape(name)}" '
        f'type="{xml_escape(JUGG_RUN_CONFIG_TYPE_ID)}" '
        f'factoryName="{xml_escape(JUGG_RUN_CONFIG_FACTORY_NAME)}" '
        'activateToolWindowBeforeRun="false">\n'
        + "\n".join(option_lines)
        + "\n"
        '    <method v="2" />\n'
        '  </configuration>\n'
        '</component>\n'
    )
    target.write_text(xml_content, encoding="utf-8")
    return target


def write_idea_android_test_run_config(
    project_dir: Union[Path, str],
    *,
    name: str,
    source_path: str,
    test_class: str,
    test_method: Optional[str] = None,
    app_run_configuration_name: Optional[str] = None,
    instrumentation_runner: Optional[str] = None,
    extra_args: Optional[str] = None,
) -> Path:
    """Write a shared IntelliJ ``JuggAndroidTestRunConfiguration`` under ``.idea/runConfigurations/``."""
    safe_file = re.sub(r"[^A-Za-z0-9_]+", "_", name).strip("_") or "jugg_android_test"
    rc_dir = Path(project_dir) / ".idea" / "runConfigurations"
    rc_dir.mkdir(parents=True, exist_ok=True)
    target = rc_dir / f"{safe_file}.xml"

    scope_id = "METHOD" if test_method else "CLASS"
    opts: Dict[str, Optional[str]] = {
        "appRunConfigurationName": app_run_configuration_name,
        "extraArgs": extra_args,
        "instrumentationRunner": instrumentation_runner,
        "sourcePath": source_path,
        "testClass": test_class,
        "testMethod": test_method,
        "testScopeId": scope_id,
    }
    option_lines = [
        f'    <option name="{xml_escape(k)}" value="{xml_escape(v)}" />'
        for k, v in sorted(opts.items())
        if v is not None
    ]
    xml_content = (
        '<component name="ProjectRunConfigurationManager">\n'
        f'  <configuration default="false" name="{xml_escape(name)}" '
        f'type="{xml_escape(JUGG_ANDROID_TEST_TYPE_ID)}" '
        f'factoryName="{xml_escape(JUGG_ANDROID_TEST_FACTORY_NAME)}">\n'
        + "\n".join(option_lines)
        + "\n"
        '    <method v="2" />\n'
        '  </configuration>\n'
        '</component>\n'
    )
    target.write_text(xml_content, encoding="utf-8")
    return target


def read_combined_jugg_logs(
    project_dir: Union[Path, str],
    studio: Optional[IsolatedStudioInstance] = None,
) -> str:
    """Return concatenated text from project ``compile_latest.log`` and isolated ``idea.log``."""
    chunks: List[str] = []
    candidates: List[Path] = [
        Path(project_dir) / "build" / "jugg" / "log" / "compile_latest.log",
    ]
    if studio is not None:
        candidates.append(studio.ide_log_dir / "idea.log")
        log_root = studio.jugg_root_dir / "log"
        if log_root.is_dir():
            candidates.extend(sorted(log_root.rglob("compile_latest.log")))
    seen: set = set()
    for path in candidates:
        resolved = path.resolve()
        if resolved in seen or not path.is_file():
            continue
        seen.add(resolved)
        try:
            chunks.append(path.read_text(encoding="utf-8", errors="replace"))
        except OSError:
            continue
    return "\n".join(chunks)


def make_executable(script_path: Path) -> Path:
    """Ensure a shell script file has POSIX executable bits set."""
    if sys.platform != "win32":
        script_path.chmod(
            script_path.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH
        )
    return script_path
