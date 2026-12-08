"""Tier 3 E2E suite: multi-device serial isolation, MULTIPLE_DEVICE checks, and multi-target deploy."""

from __future__ import annotations

import os
from pathlib import Path
import re
import select
import socket
import threading
import time
from typing import Dict, Iterable, List, Optional, Set

from tools.e2e.harness import (
    AdbDevice,
    ArtifactCollector,
    CliResult,
    CliRunConfigurationHelper,
    DeviceManager,
    E2eTestCase,
    IsolatedWorker,
    JuggClient,
    ProjectWorkspace,
    get_runtime_context,
)
from tools.e2e.suites.tier2_device_core._helpers import (
    APP_PACKAGE,
    assert_incremental_deploy_ok,
    launch_probe_and_read_snapshot,
)

JAVA_PROBE_REL = "app/src/main/java/com/sickworm/jugg/demo/testcase/e2e/E2eJavaProbe.java"
APP_LOGIC_TEST_REL = (
    "app/src/androidTest/java/com/example/myapplication/AppLogicInstrumentedTest.kt"
)
APP_TEST_LOG_TAG = "AppLogicInstrumentedTest"
APP_TEST_METHOD = "targetContextUsesAppPackage"
APP_TEST_MARKER = "[targetContextUsesAppPackage] in"
NONEXISTENT_SERIAL = "nonexistent-e2e-serial-000"

_TRANSPORT_ID_RE = re.compile(r"\btransport_id:(\d+)\b")
_DEVICE_RUNNING_TESTS_RE = re.compile(r"\[Device: [^\]]+\] Running tests\.\.\.")
_DEVICE_PASS_SUMMARY_RE = re.compile(
    r"\[Device: [^\]]+\] Tests summary: 1 passed, 0 failed, 0 ignored"
)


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


class _AdbDeviceFilterProxy:
    """Loopback ADB server proxy that exposes only an allowlisted set of emulator serials.

    This guarantees multi-device commands without ``--serial`` (such as ``deploy`` and
    ``restart``) can never discover or mutate unrelated physical phones attached to the host.
    """

    def __init__(
        self,
        allowed_serials: Iterable[str],
        upstream_host: str = "127.0.0.1",
        upstream_port: Optional[int] = None,
    ) -> None:
        self.allowed_serials: Set[str] = {s.strip() for s in allowed_serials if s and s.strip()}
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
        """Bind a free loopback port and begin forwarding allowed ADB traffic."""
        server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        server.bind(("127.0.0.1", 0))
        server.listen(64)
        server.settimeout(0.5)
        self._server_sock = server
        self.port = int(server.getsockname()[1])
        self._accept_thread = threading.Thread(
            target=self._accept_loop,
            name=f"adb-filter-proxy-{self.port}",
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

    def _check_command_allowed(self, command: str) -> Optional[str]:
        """Return a rejection reason if ``command`` targets a disallowed device, else None."""
        if command == "host:kill":
            return "__LOCAL_OKAY__"

        if command.startswith("host:") and "devices-proto" in command:
            return f"protobuf device list command '{command}' blocked by E2E filter"

        for prefix in ("host:transport:", "host:tport:serial:"):
            if command.startswith(prefix):
                serial = command[len(prefix):]
                if serial not in self.allowed_serials:
                    return f"device '{serial}' blocked by E2E filter"
                return None

        if command.startswith("host-serial:"):
            rest = command[len("host-serial:"):]
            serial = rest.split(":", 1)[0]
            if serial not in self.allowed_serials:
                return f"device '{serial}' blocked by E2E filter"
            return None

        for prefix in ("host:transport-id:", "host:tport:id:"):
            if command.startswith(prefix):
                tid = command[len(prefix):]
                with self._lock:
                    allowed = tid in self._allowed_transport_ids
                if not allowed:
                    return f"transport_id '{tid}' blocked by E2E filter"
                return None

        if command.startswith("host-transport-id:"):
            rest = command[len("host-transport-id:"):]
            tid = rest.split(":", 1)[0]
            with self._lock:
                allowed = tid in self._allowed_transport_ids
            if not allowed:
                return f"transport_id '{tid}' blocked by E2E filter"
            return None

        for blocked_prefix in (
            "host-usb:",
            "host-local:",
            "host:wait-for-any-",
            "host:wait-for-usb-",
            "host:wait-for-local-",
        ):
            if command.startswith(blocked_prefix):
                return f"implicit host command '{command}' blocked by E2E filter"

        if command in (
            "host:transport-any",
            "host:tport:any",
            "host:transport-usb",
            "host:tport:usb",
            "host:transport-local",
            "host:tport:local",
        ):
            return f"implicit transport command '{command}' blocked by E2E filter"

        return None

    def _handle_client(self, client_sock: socket.socket) -> None:
        upstream_sock: Optional[socket.socket] = None
        self._register_socket(client_sock)
        try:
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
            upstream_sock.sendall(header + cmd_bytes)

            if command in ("host:devices", "host:devices-l"):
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
                filtered = self._filter_device_list_payload(
                    body,
                    is_long=(command == "host:devices-l"),
                )
                client_sock.sendall(_encode_adb_frame(filtered))
                return

            if command in ("host:track-devices", "host:track-devices-l"):
                status = _recv_exact(upstream_sock, 4)
                if status is None:
                    return
                client_sock.sendall(status)
                if status != b"OKAY":
                    _pump_bidirectional(client_sock, upstream_sock)
                    return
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


class TestMultiDeviceE2e(E2eTestCase):
    """Verify multi-emulator discovery, --serial scoping, MULTIPLE_DEVICE errors, and fan-out deploy."""

    device_manager: Optional[DeviceManager]
    device_a: AdbDevice
    device_b: AdbDevice
    adb_proxy: Optional[_AdbDeviceFilterProxy]
    workspace: Optional[ProjectWorkspace]
    worker: Optional[IsolatedWorker]
    client: JuggClient
    _both_devices_baselined: bool = False

    @classmethod
    def setUpClass(cls) -> None:
        super().setUpClass()
        ctx = get_runtime_context()
        cls.device_manager = None
        cls.adb_proxy = None
        cls.workspace = None
        cls.worker = None
        cls._both_devices_baselined = False
        try:
            cls.device_manager = DeviceManager()
            devices = cls.device_manager.ensure_multiple_devices(
                count=2,
                preferred_serials=ctx.serials or None,
                allow_physical=False,
            )
            cls.device_a, cls.device_b = devices[0], devices[1]
            cls.device_a.wake_and_unlock()
            cls.device_b.wake_and_unlock()

            cls.adb_proxy = _AdbDeviceFilterProxy(
                allowed_serials=(cls.device_a.serial, cls.device_b.serial),
            )
            proxy_port = cls.adb_proxy.start()

            cls.workspace = ProjectWorkspace.from_demo_project(
                repo_root=ctx.repo_root,
                keep_dir=ctx.keep_artifacts,
            )
            cls.worker = IsolatedWorker(
                ctx=ctx,
                name="tier3_multi_device",
                extra_env={
                    "ANDROID_ADB_SERVER_PORT": str(proxy_port),
                    "ANDROID_SERIAL": None,
                },
            )
            cls.client = JuggClient(
                cls.worker,
                project_dir=cls.workspace.project_dir,
                default_serial=None,
            )
        except BaseException:
            try:
                ArtifactCollector(ctx.artifacts_dir).collect(
                    f"{cls.__module__}.{cls.__name__}.setUpClass",
                    worker=cls.worker,
                    project_dir=cls.workspace.project_dir if cls.workspace is not None else None,
                )
            except Exception:
                pass
            cls._cleanup_class_resources()
            raise

    @classmethod
    def _cleanup_class_resources(cls) -> None:
        if cls.worker is not None:
            try:
                cls.worker.close()
            except Exception:
                pass
            cls.worker = None
        if cls.workspace is not None:
            try:
                cls.workspace.close()
            except Exception:
                pass
            cls.workspace = None
        if cls.adb_proxy is not None:
            try:
                cls.adb_proxy.close()
            except Exception:
                pass
            cls.adb_proxy = None
        if cls.device_manager is not None:
            try:
                cls.device_manager.stop_started_emulators()
            except Exception:
                pass
            cls.device_manager = None

    @classmethod
    def tearDownClass(cls) -> None:
        try:
            cls._cleanup_class_resources()
        finally:
            super().tearDownClass()

    def setUp(self) -> None:
        super().setUp()
        if self.worker is not None:
            self._e2e_workers.append(self.worker)
        if self.workspace is not None:
            self._e2e_workspaces.append(self.workspace)

    @classmethod
    def _ensure_both_devices_baselined(cls) -> None:
        """Idempotently establish the demo baseline APK on both emulators for filtered test runs."""
        if cls._both_devices_baselined:
            return
        baseline = cls.client.gradle_build(timeout=600)
        if (
            not baseline.ok
            or baseline.is_compile_success is not True
            or baseline.is_deploy_success is not True
        ):
            raise RuntimeError(
                "Failed to establish multi-device baseline via gradle-build: "
                f"rc={baseline.returncode}, message={baseline.message!r}\n"
                f"STDOUT:\n{baseline.stdout}\nSTDERR:\n{baseline.stderr}"
            )
        if not cls.device_a.is_installed(APP_PACKAGE) or not cls.device_b.is_installed(APP_PACKAGE):
            raise RuntimeError(
                f"Expected {APP_PACKAGE} installed on both emulators after gradle-build: "
                f"a_installed={cls.device_a.is_installed(APP_PACKAGE)}, "
                f"b_installed={cls.device_b.is_installed(APP_PACKAGE)}"
            )
        cls._both_devices_baselined = True

    def _set_java_probe_value(self, value: str) -> None:
        assert self.workspace is not None
        current = self.workspace.read_text(JAVA_PROBE_REL)
        updated, count = re.subn(
            r'return "[^"]+";',
            f'return "{value}";',
            current,
            count=1,
        )
        self.assertEqual(count, 1, f"Failed to update E2eJavaProbe return literal in:\n{current}")
        self.workspace.write_text(JAVA_PROBE_REL, updated)

    def _wait_for_app_pid_change(
        self,
        device: AdbDevice,
        old_pid: int,
        timeout_s: float = 20.0,
    ) -> Dict[str, str]:
        """Launch probe activity and verify the process PID differs from ``old_pid``."""
        deadline = time.monotonic() + timeout_s
        last_snap: Dict[str, str] = {}
        while time.monotonic() < deadline:
            last_snap = launch_probe_and_read_snapshot(device)
            raw_pid = last_snap.get("pid", "")
            if raw_pid.isdigit() and int(raw_pid) != old_pid:
                return last_snap
            time.sleep(0.5)
        return last_snap

    def test_01_devices_lists_both_emulators_online(self) -> None:
        """Verify ``jugg devices`` without ``--serial`` lists both online emulators."""
        res = self.client.devices(timeout=60)
        self.assert_cli_ok(res, "jugg devices")

        devices = res.data.get("devices")
        self.assertIsInstance(devices, list, f"Unexpected devices payload: {res.json_data}")
        assert isinstance(devices, list)

        online_by_serial = {
            entry.get("serial"): entry
            for entry in devices
            if isinstance(entry, dict) and entry.get("serial")
        }
        self.assertIn(
            self.device_a.serial,
            online_by_serial,
            f"Missing device A ({self.device_a.serial}) in {devices}",
        )
        self.assertIn(
            self.device_b.serial,
            online_by_serial,
            f"Missing device B ({self.device_b.serial}) in {devices}",
        )
        self.assertIs(online_by_serial[self.device_a.serial].get("isOnline"), True)
        self.assertIs(online_by_serial[self.device_b.serial].get("isOnline"), True)

    def test_02_serial_targets_single_device_without_sticking_to_next_call(self) -> None:
        """Verify ``--serial`` scopes install/deploy to one device without sticking to later calls."""
        type(self)._both_devices_baselined = False
        self.device_a.uninstall(APP_PACKAGE)
        self.device_b.uninstall(APP_PACKAGE)
        self.assertFalse(self.device_a.is_installed(APP_PACKAGE))
        self.assertFalse(self.device_b.is_installed(APP_PACKAGE))

        # Baseline build targeting only device A.
        build_a = self.client.gradle_build(serial=self.device_a.serial, timeout=600)
        self.assert_cli_ok(build_a, "gradle-build --serial A")
        self.assertIs(build_a.is_compile_success, True, f"build_a={build_a.json_data}")
        self.assertIs(build_a.is_deploy_success, True, f"build_a={build_a.json_data}")
        self.assertTrue(
            self.device_a.is_installed(APP_PACKAGE),
            f"Expected app installed on device A ({self.device_a.serial})",
        )
        self.assertFalse(
            self.device_b.is_installed(APP_PACKAGE),
            f"Expected app NOT installed on device B ({self.device_b.serial})",
        )

        # Baseline build targeting only device B.
        build_b = self.client.gradle_build(serial=self.device_b.serial, timeout=600)
        self.assert_cli_ok(build_b, "gradle-build --serial B")
        self.assertIs(build_b.is_compile_success, True, f"build_b={build_b.json_data}")
        self.assertIs(build_b.is_deploy_success, True, f"build_b={build_b.json_data}")
        self.assertTrue(self.device_b.is_installed(APP_PACKAGE))
        type(self)._both_devices_baselined = True

        snap_a_base = launch_probe_and_read_snapshot(self.device_a)
        snap_b_base = launch_probe_and_read_snapshot(self.device_b)
        self.assertEqual(snap_a_base.get("java"), "java_v1")
        self.assertEqual(snap_b_base.get("java"), "java_v1")

        # Incremental deploy targeting only device A.
        self._set_java_probe_value("java_only_a")
        deploy_a = self.client.deploy(serial=self.device_a.serial, timeout=240)
        assert_incremental_deploy_ok(
            self,
            deploy_a,
            expected_filenames=("E2eJavaProbe.java",),
            context="deploy --serial A",
        )

        snap_a_after = launch_probe_and_read_snapshot(self.device_a)
        snap_b_after = launch_probe_and_read_snapshot(self.device_b)
        self.assertEqual(snap_a_after.get("java"), "java_only_a", f"snap_a={snap_a_after}")
        self.assertEqual(snap_b_after.get("java"), "java_v1", f"snap_b={snap_b_after}")

        # Verify previous --serial A did not stick to a subsequent call without --serial.
        stack_no_serial = self.client.activity_stack(timeout=60)
        self.assertFalse(
            stack_no_serial.ok,
            f"Expected activity-stack without --serial to reject multiple devices: {stack_no_serial.json_data}",
        )
        self.assertEqual(
            stack_no_serial.error_code,
            "MULTIPLE_DEVICE",
            f"Expected MULTIPLE_DEVICE, got {stack_no_serial.json_data}",
        )

    def test_03_single_device_ui_and_log_commands_reject_multiple_devices_without_serial(self) -> None:
        """Verify single-device UI/log commands return MULTIPLE_DEVICE without --serial and succeed with it."""
        self._ensure_both_devices_baselined()
        launch_probe_and_read_snapshot(self.device_a)
        launch_probe_and_read_snapshot(self.device_b)

        for label, result in (
            ("activity-stack", self.client.activity_stack(timeout=60)),
            ("layout-dump", self.client.layout_dump(timeout=60)),
            (
                "wait-logs",
                self.client.wait_logs(
                    "PROBE_SNAPSHOT",
                    tags="JUGG_E2E_PROBE",
                    timeout_ms=3000,
                    timeout=60,
                ),
            ),
        ):
            self.assertFalse(
                result.ok,
                f"{label} without --serial unexpectedly succeeded: {result.json_data}",
            )
            self.assertIsNotNone(
                result.json_data,
                f"{label} returned non-JSON response (possible HTTP 500): "
                f"stdout={result.stdout!r}, stderr={result.stderr!r}",
            )
            self.assertEqual(
                result.error_code,
                "MULTIPLE_DEVICE",
                f"{label} expected MULTIPLE_DEVICE, got {result.json_data}",
            )

        stack_a = self.client.activity_stack(serial=self.device_a.serial, timeout=60)
        self.assert_cli_ok(stack_a, "activity-stack --serial A")

        dump_a = self.client.layout_dump(serial=self.device_a.serial, timeout=60)
        self.assert_cli_ok(dump_a, "layout-dump --serial A")

    def test_04_multi_target_deploy_and_restart_without_serial(self) -> None:
        """Verify deploy and restart without --serial fan out to both online emulators."""
        self._ensure_both_devices_baselined()
        self._set_java_probe_value("java_both_devices")
        deploy_both = self.client.deploy(timeout=300)
        assert_incremental_deploy_ok(
            self,
            deploy_both,
            expected_filenames=("E2eJavaProbe.java",),
            context="multi-target deploy without --serial",
        )

        snap_a1 = launch_probe_and_read_snapshot(self.device_a)
        snap_b1 = launch_probe_and_read_snapshot(self.device_b)
        self.assertEqual(snap_a1.get("java"), "java_both_devices", f"snap_a1={snap_a1}")
        self.assertEqual(snap_b1.get("java"), "java_both_devices", f"snap_b1={snap_b1}")

        pid_a1 = int(snap_a1["pid"])
        pid_b1 = int(snap_b1["pid"])
        self.assertGreater(pid_a1, 0)
        self.assertGreater(pid_b1, 0)

        restart_both = self.client.restart(timeout=120)
        self.assert_cli_ok(restart_both, "multi-target restart without --serial")

        snap_a2 = self._wait_for_app_pid_change(self.device_a, pid_a1)
        snap_b2 = self._wait_for_app_pid_change(self.device_b, pid_b1)
        self.assertNotEqual(
            int(snap_a2["pid"]),
            pid_a1,
            f"Expected device A PID to change after restart (before={pid_a1}, after={snap_a2})",
        )
        self.assertNotEqual(
            int(snap_b2["pid"]),
            pid_b1,
            f"Expected device B PID to change after restart (before={pid_b1}, after={snap_b2})",
        )
        self.assertEqual(snap_a2.get("java"), "java_both_devices", f"snap_a2={snap_a2}")
        self.assertEqual(snap_b2.get("java"), "java_both_devices", f"snap_b2={snap_b2}")

    def test_05_nonexistent_serial_fails_without_touching_online_devices(self) -> None:
        """Verify targeting a nonexistent serial fails cleanly without modifying online emulators."""
        self._ensure_both_devices_baselined()
        assert self.workspace is not None
        snap_a_before = launch_probe_and_read_snapshot(self.device_a)
        snap_b_before = launch_probe_and_read_snapshot(self.device_b)

        original_java_probe = self.workspace.read_text(JAVA_PROBE_REL)
        try:
            self._set_java_probe_value("java_nonexistent_serial")
            bad_res = self.client.deploy(serial=NONEXISTENT_SERIAL, timeout=180)
            self.assertFalse(
                bad_res.ok,
                f"Expected deploy with nonexistent serial to fail: {bad_res.json_data}",
            )
            self.assertIsNot(
                bad_res.is_deploy_success,
                True,
                f"Expected isDeploySuccess != True for nonexistent serial: {bad_res.json_data}",
            )
            diagnostic_text = f"{bad_res.message}\n{bad_res.data.get('detail') or ''}"
            diag_lower = diagnostic_text.lower()
            self.assertIn(
                NONEXISTENT_SERIAL,
                diagnostic_text,
                f"Expected nonexistent serial {NONEXISTENT_SERIAL!r} in deploy diagnostics, "
                f"got: {diagnostic_text!r} (json={bad_res.json_data})",
            )
            self.assertTrue(
                "not connected" in diag_lower
                or "not found" in diag_lower
                or "not online" in diag_lower,
                f"Expected device-not-connected/not-found diagnostic in deploy output, "
                f"got: {diagnostic_text!r} (json={bad_res.json_data})",
            )

            snap_a_after = launch_probe_and_read_snapshot(self.device_a)
            snap_b_after = launch_probe_and_read_snapshot(self.device_b)
            self.assertEqual(
                snap_a_after.get("java"),
                snap_a_before.get("java"),
                f"Device A changed unexpectedly: before={snap_a_before}, after={snap_a_after}",
            )
            self.assertEqual(
                snap_b_after.get("java"),
                snap_b_before.get("java"),
                f"Device B changed unexpectedly: before={snap_b_before}, after={snap_b_after}",
            )
        finally:
            try:
                self.workspace.write_text(JAVA_PROBE_REL, original_java_probe)
            except Exception:
                pass

    def _assert_instrument_incremental_ok(self, result: CliResult, context: str) -> None:
        """Assert that a standalone ``jugg instrument`` call passed incrementally."""
        self.assert_cli_ok(result, context)
        self.assertIs(
            result.is_compile_success,
            True,
            f"{context}: expected isCompileSuccess=True, got {result.json_data}",
        )
        self.assertIs(
            result.is_deploy_success,
            True,
            f"{context}: expected isDeploySuccess=True, got {result.json_data}",
        )
        self.assertNotIn(
            "Gradle build completed",
            result.message,
            f"{context}: unexpected full Gradle fallback: {result.json_data}",
        )
        run_result = result.data.get("runResult")
        self.assertIsInstance(
            run_result,
            dict,
            f"{context}: expected dict runResult in instrument response: {result.json_data}",
        )
        assert isinstance(run_result, dict)
        self.assertIs(
            run_result.get("isGradleCompile"),
            False,
            f"{context}: expected incremental instrument (isGradleCompile=False): {result.json_data}",
        )

    @staticmethod
    def _log_file_size(log_path_raw: str) -> int:
        """Return current byte size of ``log_path_raw`` (or 0 if absent)."""
        if not log_path_raw:
            return 0
        log_path = Path(log_path_raw)
        try:
            return log_path.stat().st_size if log_path.is_file() else 0
        except OSError:
            return 0

    @staticmethod
    def _collect_instrument_output(
        result: CliResult,
        *,
        log_path_before: str = "",
        log_offset_before: int = 0,
    ) -> str:
        """Return a single non-duplicated output stream scoped to this invocation.

        Prefers a full log artifact or inline ``data.detail`` when present; for fast
        synchronous runs that omit ``data.detail``, reads only the bytes appended to
        ``data.logPath`` after ``log_offset_before``.
        """
        if isinstance(result.json_data, dict):
            artifacts = result.json_data.get("artifacts")
            if isinstance(artifacts, list):
                for artifact in artifacts:
                    if isinstance(artifact, dict) and artifact.get("type") == "log":
                        artifact_path = Path(str(artifact.get("path") or ""))
                        if artifact_path.is_file():
                            try:
                                content = artifact_path.read_text(encoding="utf-8", errors="replace")
                                if content.strip():
                                    return content
                            except OSError:
                                pass
        detail = str(result.data.get("detail") or "")
        if detail.strip():
            return detail
        log_path_raw = str(result.data.get("logPath") or log_path_before or "").strip()
        if log_path_raw:
            log_path = Path(log_path_raw)
            if log_path.is_file():
                try:
                    raw = log_path.read_bytes()
                    same_file = (
                        bool(log_path_before)
                        and Path(log_path_before).resolve() == log_path.resolve()
                    )
                    start_offset = log_offset_before if same_file and log_offset_before <= len(raw) else 0
                    appended = raw[start_offset:].decode("utf-8", errors="replace")
                    if appended.strip():
                        return appended
                except OSError:
                    pass
        return result.message

    def test_06_multi_device_and_single_device_instrument_routing(self) -> None:
        """TEST-05: Verify ``jugg instrument`` single-serial, multi-device fan-out, and ghost-serial rejection."""
        assert self.workspace is not None
        run_config = CliRunConfigurationHelper(self.workspace.project_dir)
        original_config = run_config.load_current()
        try:
            # Ensure ANDROID_TEST baseline is built and installed on both online emulators.
            run_config.switch_to_android_test(
                module_name="app",
                variant="debug",
                compile_command="./gradlew :app:assembleDebug :app:assembleDebugAndroidTest",
                output_apk_name="build/app/outputs/apk/debug/*.apk",
            )
            baseline = self.client.gradle_build(timeout=600)
            self.assert_cli_ok(baseline, "TEST-05 ANDROID_TEST multi-device baseline gradle-build")
            self.assertIs(
                baseline.is_compile_success,
                True,
                f"Expected isCompileSuccess=True for ANDROID_TEST baseline: {baseline.json_data}",
            )
            self.assertIs(
                baseline.is_deploy_success,
                True,
                f"Expected isDeploySuccess=True for ANDROID_TEST baseline: {baseline.json_data}",
            )
            self.assertTrue(
                self.device_a.is_installed(f"{APP_PACKAGE}.test"),
                f"Expected {APP_PACKAGE}.test installed on device A ({self.device_a.serial})",
            )
            self.assertTrue(
                self.device_b.is_installed(f"{APP_PACKAGE}.test"),
                f"Expected {APP_PACKAGE}.test installed on device B ({self.device_b.serial})",
            )
            status_res = self.client.status(timeout=60)
            self.assert_cli_ok(status_res, "TEST-05 post-baseline status")
            self.assertIs(
                status_res.data.get("enabledAndroidTest"),
                True,
                f"Expected enabledAndroidTest=True after ANDROID_TEST baseline: {status_res.json_data}",
            )

            known_log_path = str(baseline.data.get("logPath") or "").strip()
            if not known_log_path:
                known_log_path = str(
                    self.workspace.project_dir / "build" / "jugg" / "log" / "compile_latest.log"
                )

            # Positive 1: --serial <s1> runs instrumentation ONLY on device A and does not touch device B.
            self.device_a.logcat_clear()
            self.device_b.logcat_clear()
            single_log_offset = self._log_file_size(known_log_path)
            single_res = self.client.instrument(
                APP_LOGIC_TEST_REL,
                method=APP_TEST_METHOD,
                serial=self.device_a.serial,
                timeout=300,
            )
            self._assert_instrument_incremental_ok(
                single_res,
                "TEST-05 single-device instrument --serial A",
            )
            logs_a_single = self.device_a.logcat_dump(tag=APP_TEST_LOG_TAG, lines=200)
            logs_b_single = self.device_b.logcat_dump(tag=APP_TEST_LOG_TAG, lines=200)
            self.assertIn(
                APP_TEST_MARKER,
                logs_a_single,
                f"Expected test execution log on device A ({self.device_a.serial}):\n{logs_a_single}",
            )
            self.assertNotIn(
                APP_TEST_MARKER,
                logs_b_single,
                f"Device B ({self.device_b.serial}) must NOT execute when --serial A is specified:\n{logs_b_single}",
            )
            single_output = self._collect_instrument_output(
                single_res,
                log_path_before=known_log_path,
                log_offset_before=single_log_offset,
            )
            if str(single_res.data.get("logPath") or "").strip():
                known_log_path = str(single_res.data.get("logPath") or "").strip()
            self.assertEqual(
                len(_DEVICE_RUNNING_TESTS_RE.findall(single_output)),
                1,
                f"Expected exactly 1 device run banner for --serial A:\n{single_output[:2000]}",
            )
            self.assertEqual(
                len(_DEVICE_PASS_SUMMARY_RE.findall(single_output)),
                1,
                f"Expected exactly 1 prefixed device pass summary for --serial A:\n{single_output[:2000]}",
            )
            self.assertNotIn(
                "Android Test Results Matrix",
                single_output,
                f"Single-device instrument should not print multi-device matrix:\n{single_output[:2000]}",
            )

            # Positive 2: without --serial, instrument executes on BOTH devices and aggregates results.
            self.device_a.logcat_clear()
            self.device_b.logcat_clear()
            multi_log_offset = self._log_file_size(known_log_path)
            multi_res = self.client.instrument(
                APP_LOGIC_TEST_REL,
                method=APP_TEST_METHOD,
                timeout=360,
            )
            self._assert_instrument_incremental_ok(
                multi_res,
                "TEST-05 multi-device instrument without --serial",
            )
            logs_a_multi = self.device_a.logcat_dump(tag=APP_TEST_LOG_TAG, lines=200)
            logs_b_multi = self.device_b.logcat_dump(tag=APP_TEST_LOG_TAG, lines=200)
            self.assertIn(
                APP_TEST_MARKER,
                logs_a_multi,
                f"Expected test execution log on device A ({self.device_a.serial}):\n{logs_a_multi}",
            )
            self.assertIn(
                APP_TEST_MARKER,
                logs_b_multi,
                f"Expected test execution log on device B ({self.device_b.serial}):\n{logs_b_multi}",
            )
            multi_output = self._collect_instrument_output(
                multi_res,
                log_path_before=known_log_path,
                log_offset_before=multi_log_offset,
            )
            self.assertIn(
                "Android Test Results Matrix",
                multi_output,
                f"Expected aggregated multi-device test matrix in instrument output:\n{multi_output[:3000]}",
            )
            # StandaloneDeployEnvironment instantiates one TestLauncher per device sharing a
            # single AndroidTestResultModel (keyed by displayName in AndroidTestResultModel.kt:13,
            # so identical model+API emulators can report '1 devices', and TestLauncher's local
            # globalPassed counts only the last launcher's pass count). Exact two-device execution
            # is locked down by prefixed per-device banners/summaries (== 2) plus both device logcats.
            self.assertRegex(
                multi_output,
                r"All devices:\s*[12]\s+devices,\s*[12]\s+passed,\s*0\s+failed,\s*0\s+ignored\.",
                f"Expected aggregated multi-device summary line with 0 failed/ignored:\n{multi_output[:3000]}",
            )
            self.assertEqual(
                len(_DEVICE_RUNNING_TESTS_RE.findall(multi_output)),
                2,
                f"Expected exactly 2 per-device TestLauncher runs in single-run output:\n{multi_output[:3000]}",
            )
            self.assertEqual(
                len(_DEVICE_PASS_SUMMARY_RE.findall(multi_output)),
                2,
                f"Expected exactly 2 prefixed per-device pass summaries in single-run output:\n{multi_output[:3000]}",
            )

            # Negative: nonexistent --serial fails with explicit device error without running on online devices.
            self.device_a.logcat_clear()
            self.device_b.logcat_clear()
            ghost_serial = "ghost-serial"
            bad_res = self.client.instrument(
                APP_LOGIC_TEST_REL,
                method=APP_TEST_METHOD,
                serial=ghost_serial,
                timeout=180,
            )
            self.assertFalse(
                bad_res.ok,
                f"Expected instrument with ghost serial to fail: {bad_res.json_data}",
            )
            self.assertIsNot(
                bad_res.is_deploy_success,
                True,
                f"Expected isDeploySuccess != True for ghost serial: {bad_res.json_data}",
            )
            bad_diag = f"{bad_res.message}\n{bad_res.data.get('detail') or ''}"
            bad_lower = bad_diag.lower()
            self.assertIn(
                ghost_serial,
                bad_diag,
                f"Expected ghost serial {ghost_serial!r} in instrument diagnostics: {bad_diag!r}",
            )
            self.assertTrue(
                "not connected" in bad_lower
                or "not found" in bad_lower
                or "not online" in bad_lower,
                f"Expected device-not-connected/not-found diagnostic, got: {bad_diag!r}",
            )
            self.assertNotIn(
                APP_TEST_MARKER,
                self.device_a.logcat_dump(tag=APP_TEST_LOG_TAG, lines=200),
                "Ghost serial instrument must not run tests on device A",
            )
            self.assertNotIn(
                APP_TEST_MARKER,
                self.device_b.logcat_dump(tag=APP_TEST_LOG_TAG, lines=200),
                "Ghost serial instrument must not run tests on device B",
            )

            # Both online emulators remain healthy and discoverable after ghost-serial rejection.
            devices_after = self.client.devices(timeout=60)
            self.assert_cli_ok(devices_after, "TEST-05 devices health check after ghost serial")
            online_serials = {
                entry.get("serial")
                for entry in (devices_after.data.get("devices") or [])
                if isinstance(entry, dict) and entry.get("isOnline") is True
            }
            self.assertIn(self.device_a.serial, online_serials)
            self.assertIn(self.device_b.serial, online_serials)
        finally:
            try:
                if original_config is not None:
                    run_config.save_and_select(original_config)
                else:
                    run_config.save_and_select(
                        CliRunConfigurationHelper.default_config(
                            output_apk_name="build/app/outputs/apk/debug/*.apk",
                        )
                    )
            except Exception:
                pass
            type(self)._both_devices_baselined = False
            try:
                self.workspace.restore_sources()
            except Exception:
                pass
