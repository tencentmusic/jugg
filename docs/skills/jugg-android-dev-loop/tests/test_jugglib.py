"""Tests for jugglib — port cache, projectDir resolution, record session, JSON output, and compile polling."""

from __future__ import annotations

import contextlib
import io
import json
import os
import subprocess
import sys
import tempfile
import threading
import time
import types
import urllib.error
import urllib.parse
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

# Ensure jugglib is importable
SCRIPTS_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "scripts")
sys.path.insert(0, SCRIPTS_DIR)
sys.path.insert(0, os.path.join(SCRIPTS_DIR, "py"))
import jugglib


_HOLD_LAUNCH_LOCK_SCRIPT = """
import sys
import time
from pathlib import Path
sys.path.insert(0, sys.argv[1])
import jugglib
with jugglib._standalone_launch_lock(sys.argv[2]):
    Path(sys.argv[3]).touch()
    while not Path(sys.argv[4]).exists():
        time.sleep(0.05)
"""

_ACQUIRE_LAUNCH_LOCK_SCRIPT = """
import sys
from pathlib import Path
sys.path.insert(0, sys.argv[1])
import jugglib
with jugglib._standalone_launch_lock(sys.argv[2]):
    Path(sys.argv[3]).touch()
"""


def _start_lock_process(script, *args):
    return subprocess.Popen([sys.executable, "-c", script, os.path.join(SCRIPTS_DIR, "py"), *args])


class PortCacheTest(unittest.TestCase):

    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        os.environ["JUGG_CACHE_DIR"] = self.tmp
        os.environ["JUGG_PORT_CACHE"] = os.path.join(self.tmp, "port")
        os.environ["JUGG_RECORD_SESSION"] = os.path.join(self.tmp, "record_session")

    def tearDown(self):
        import shutil
        shutil.rmtree(self.tmp, ignore_errors=True)

    def test_read_port_cache_returns_empty_when_no_file(self):
        self.assertEqual(jugglib.read_port_cache(), "")

    def test_write_and_read_port_cache(self):
        jugglib.write_port_cache(12321)
        self.assertEqual(jugglib.read_port_cache(), "12321")

    def test_write_port_cache_overwrites(self):
        jugglib.write_port_cache(12321)
        jugglib.write_port_cache(12323)
        self.assertEqual(jugglib.read_port_cache(), "12323")


class ResolvePortTest(unittest.TestCase):

    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        os.environ["JUGG_CACHE_DIR"] = self.tmp
        os.environ["JUGG_PORT_CACHE"] = os.path.join(self.tmp, "port")
        os.environ["JUGG_RECORD_SESSION"] = os.path.join(self.tmp, "record_session")

    def tearDown(self):
        import shutil
        jugglib.reset_runtime_selection()
        jugglib.set_project_dir_override("")
        jugglib.set_runtime_type_override("")
        shutil.rmtree(self.tmp, ignore_errors=True)

    def test_launch_standalone_hides_the_windows_console(self):
        project_dir = os.path.join(self.tmp, "project")
        fake_root = Path(self.tmp) / ".jugg"
        launcher = Path(self.tmp) / "jugg-standalone.bat"
        launcher.write_text("@echo off\n")
        process = object()

        with patch.object(jugglib, "global_root", return_value=fake_root), \
             patch.object(jugglib, "_standalone_launcher_path", return_value=launcher), \
             patch.object(jugglib.sys, "platform", "win32"), \
             patch.object(jugglib.subprocess, "Popen", return_value=process) as mock_popen:
            launch = jugglib.launch_standalone(project_dir)

        self.assertEqual(
            jugglib._WINDOWS_CREATE_NEW_PROCESS_GROUP | jugglib._WINDOWS_CREATE_NO_WINDOW,
            mock_popen.call_args[1]["creationflags"],
        )
        self.assertIs(process, launch.process)
        self.assertTrue(launch.log_path.is_file())

    def test_launch_standalone_uses_global_log_dir_without_creating_legacy_project_log_dir(self):
        import hashlib
        project_dir = os.path.join(self.tmp, "project")
        os.makedirs(project_dir)
        fake_root = Path(self.tmp) / ".jugg"
        launcher = Path(self.tmp) / "jugg-standalone"
        launcher.write_text("#!/bin/sh\n")
        process = object()
        stdout_modes = []

        def fake_popen(*_args, **kwargs):
            stdout_modes.append(kwargs["stdout"].mode)
            return process

        with patch.object(jugglib, "global_root", return_value=fake_root), \
             patch.object(jugglib, "_standalone_launcher_path", return_value=launcher), \
             patch.object(jugglib.subprocess, "Popen", side_effect=fake_popen):
            launch = jugglib.launch_standalone(project_dir)

        resolved = Path(project_dir).resolve()
        digest = hashlib.sha256(str(resolved).encode("utf-8")).hexdigest()[:8]
        expected_log = fake_root / "log" / f"{resolved.name}_{digest}" / "standlone_cli" / "standalone_startup.0.log"
        self.assertEqual(expected_log, launch.log_path)
        self.assertTrue(expected_log.is_file())
        self.assertEqual(["a"], stdout_modes)
        self.assertFalse((Path(project_dir) / "build" / "jugg" / "log").exists())

    def test_latest_standalone_runtime_log_line_reads_global_log_dir_without_legacy_symlink(self):
        import hashlib
        project_dir = os.path.join(self.tmp, "project")
        os.makedirs(project_dir)
        fake_root = Path(self.tmp) / ".jugg"
        resolved = Path(project_dir).resolve()
        digest = hashlib.sha256(str(resolved).encode("utf-8")).hexdigest()[:8]
        runtime_log = fake_root / "log" / f"{resolved.name}_{digest}" / "standlone_cli" / "compile_latest.log"
        runtime_log.parent.mkdir(parents=True)
        runtime_log.write_text(
            "[2026-08-30 21:53:49.685] [INFO   ] [StandaloneProjectRuntime] Start Init Jugg standalone\n",
            encoding="utf-8",
        )

        with patch.object(jugglib, "global_root", return_value=fake_root):
            latest = jugglib._latest_standalone_runtime_log_line(project_dir)

        self.assertEqual("[StandaloneProjectRuntime] Start Init Jugg standalone", latest)
        self.assertFalse((Path(project_dir) / "build" / "jugg" / "log").exists())

    def test_launch_standalone_preserves_windows_quotes_for_spaced_and_meta_paths(self):
        project_dir = os.path.join(self.tmp, "Users", "John Doe", "My App")
        fake_root = Path(self.tmp) / ".jugg"
        launcher_dir = Path(self.tmp) / "Users" / "John Doe (Work)" / ".jugg" / "standalone" / "bin"
        launcher_dir.mkdir(parents=True)
        launcher = launcher_dir / "jugg-standalone.bat"
        launcher.write_text("@echo off\n")
        process = object()

        with patch.object(jugglib, "global_root", return_value=fake_root), \
             patch.object(jugglib, "_standalone_launcher_path", return_value=launcher), \
             patch.object(jugglib.sys, "platform", "win32"), \
             patch.object(jugglib.subprocess, "Popen", return_value=process) as mock_popen:
            jugglib.launch_standalone(project_dir)

        command = mock_popen.call_args[0][0]
        self.assertIsInstance(command, str)
        self.assertEqual(
            f'cmd /d /s /c ""{launcher}" --project-dir "{project_dir}""',
            command,
        )
        self.assertFalse(mock_popen.call_args[1].get("shell", False))

    def test_launch_standalone_quotes_windows_metacharacters_without_spaces(self):
        project_dir = os.path.join(self.tmp, "work", "R&D", "App(1)") + "\\"
        fake_root = Path(self.tmp) / ".jugg"
        launcher_dir = Path(self.tmp) / "A&B"
        launcher_dir.mkdir(parents=True)
        launcher = launcher_dir / "jugg-standalone.cmd"
        launcher.write_text("@echo off\n")
        process = object()

        with patch.object(jugglib, "global_root", return_value=fake_root), \
             patch.object(jugglib, "_standalone_launcher_path", return_value=launcher), \
             patch.object(jugglib.sys, "platform", "win32"), \
             patch.object(jugglib.subprocess, "Popen", return_value=process) as mock_popen:
            jugglib.launch_standalone(project_dir)

        command = mock_popen.call_args[0][0]
        self.assertIsInstance(command, str)
        self.assertEqual(
            f'cmd /d /s /c ""{launcher}" --project-dir "{project_dir}\\""',
            command,
        )
        self.assertFalse(mock_popen.call_args[1].get("shell", False))

    def test_launch_standalone_keeps_list_command_for_non_batch_windows_launcher(self):
        project_dir = os.path.join(self.tmp, "My App")
        fake_root = Path(self.tmp) / ".jugg"
        launcher = Path(self.tmp) / "jugg-standalone.exe"
        launcher.write_text("binary")
        process = object()

        with patch.object(jugglib, "global_root", return_value=fake_root), \
             patch.object(jugglib, "_standalone_launcher_path", return_value=launcher), \
             patch.object(jugglib.sys, "platform", "win32"), \
             patch.object(jugglib.subprocess, "Popen", return_value=process) as mock_popen:
            jugglib.launch_standalone(project_dir)

        self.assertEqual(
            [str(launcher), "--project-dir", project_dir],
            mock_popen.call_args[0][0],
        )
    def test_hook_does_not_retry_or_launch_for_closed_ports_without_baseline(self):
        refused = urllib.error.URLError(ConnectionRefusedError(61, "Connection refused"))

        with patch.dict(os.environ, {"JUGG_CALLER": "hook"}), \
             patch.object(jugglib.urllib.request, "urlopen", side_effect=refused) as mock_urlopen, \
             patch.object(jugglib, "candidate_project_dir", return_value=self.tmp), \
             patch.object(jugglib.time, "sleep") as mock_sleep, \
             patch.object(jugglib, "launch_standalone") as mock_launch, \
             self.assertRaises(SystemExit) as cm:
            jugglib.resolve_port()

        self.assertEqual(0, cm.exception.code)
        self.assertEqual(mock_urlopen.call_count, 10)
        mock_sleep.assert_not_called()
        mock_launch.assert_not_called()

    def test_resolve_port_retries_after_timeout_and_uses_recovered_port(self):
        class FakeResponse:
            def __enter__(self):
                return self

            def __exit__(self, exc_type, exc, tb):
                return False

            def read(self):
                return b'{"jsonrpc":"2.0","result":{}}'

        timeout = TimeoutError("timed out")
        side_effects = [timeout] * 10 + [FakeResponse()]

        with patch.object(jugglib.urllib.request, "urlopen", side_effect=side_effects) as mock_urlopen, \
             patch.object(jugglib, "_read_runtime_endpoint", return_value=jugglib.RuntimeEndpoint(12320, "unknown", [], projects_known=False)), \
             patch.object(jugglib.time, "sleep") as mock_sleep:
            port = jugglib.resolve_port()

        self.assertEqual(port, 12320)
        self.assertGreaterEqual(mock_urlopen.call_count, 11)
        mock_sleep.assert_called_once()

    def test_scan_ports_waits_only_for_the_slowest_probe(self):
        ports = list(range(12320, 12330))
        barrier = threading.Barrier(len(ports), timeout=0.5)

        def probe(_port):
            barrier.wait()
            return jugglib.PortProbeResult(False, "timed out", True)

        with patch.object(jugglib, "_probe_port", side_effect=probe):
            results = jugglib._scan_ports(ports)

        self.assertEqual(ports, list(results.keys()))
        self.assertTrue(all(result.summary == "timed out" for result in results.values()))

    def test_discover_runtime_endpoints_does_not_retry_connection_refused_ports(self):
        class FakeResponse:
            def __enter__(self):
                return self

            def __exit__(self, exc_type, exc, tb):
                return False

            def read(self):
                return b'{"jsonrpc":"2.0","result":{}}'

        lock = threading.Lock()
        probe_counts = {port: 0 for port in range(12320, 12330)}

        def fake_urlopen(req, timeout=1):
            port = urllib.parse.urlparse(req.full_url).port
            with lock:
                probe_counts[port] += 1
                attempt = probe_counts[port]
            if port == 12320:
                return FakeResponse()
            if port == 12321:
                if attempt == 1:
                    raise TimeoutError("timed out")
                return FakeResponse()
            if port == 12322:
                raise urllib.error.URLError(OSError(111, "Connection refused"))
            raise urllib.error.URLError(ConnectionRefusedError(61, "Connection refused"))

        with patch.object(jugglib.urllib.request, "urlopen", side_effect=fake_urlopen), \
             patch.object(
                 jugglib,
                 "_read_runtime_endpoint",
                 side_effect=lambda port: jugglib.RuntimeEndpoint(port, "standalone", []),
             ), \
             patch.object(jugglib.time, "sleep") as mock_sleep:
            endpoints = jugglib.discover_runtime_endpoints()

        self.assertEqual([12320, 12321], [endpoint.port for endpoint in endpoints])
        self.assertEqual(
            {port: 2 if port == 12321 else 1 for port in range(12320, 12330)},
            probe_counts,
        )
        mock_sleep.assert_called_once_with(0.2)

    def test_discover_runtime_endpoints_retries_retryable_ports_in_parallel(self):
        retryable_ports = {12321, 12323, 12325}
        retry_barrier = threading.Barrier(len(retryable_ports), timeout=0.5)
        lock = threading.Lock()
        probe_counts = {port: 0 for port in range(12320, 12330)}
        retried_ports = []

        def probe(port):
            with lock:
                probe_counts[port] += 1
                attempt = probe_counts[port]
            if attempt == 1:
                if port == 12323:
                    return jugglib.PortProbeResult(False, "http 503", True)
                if port in retryable_ports:
                    return jugglib.PortProbeResult(False, "timed out", True)
                return jugglib.PortProbeResult(False, "connection refused", False)
            with lock:
                retried_ports.append(port)
            if port in retryable_ports:
                retry_barrier.wait()
            if port == 12323:
                return jugglib.PortProbeResult(True, "ok", False)
            return jugglib.PortProbeResult(False, "timed out", True)

        with patch.object(jugglib, "_probe_port", side_effect=probe), \
             patch.object(
                 jugglib,
                 "_read_runtime_endpoint",
                 side_effect=lambda port: jugglib.RuntimeEndpoint(port, "standalone", []),
             ), \
             patch.object(jugglib.time, "sleep") as mock_sleep:
            endpoints = jugglib.discover_runtime_endpoints()

        self.assertEqual([12323], [endpoint.port for endpoint in endpoints])
        self.assertEqual(retryable_ports, set(retried_ports))
        self.assertEqual(len(retryable_ports), len(retried_ports))
        self.assertEqual(
            {port: 2 if port in retryable_ports else 1 for port in range(12320, 12330)},
            probe_counts,
        )
        mock_sleep.assert_called_once_with(0.2)

    def test_resolve_port_keeps_fast_existing_runtime_discovery_silent(self):
        project_dir = os.path.join(self.tmp, "project")
        endpoint = jugglib.RuntimeEndpoint(12320, "idea", [project_dir])
        stderr = io.StringIO()

        with patch.object(jugglib, "candidate_project_dir", return_value=project_dir), \
             patch.object(jugglib, "discover_runtime_endpoints", return_value=[endpoint]), \
             contextlib.redirect_stderr(stderr):
            port = jugglib.resolve_port()

        self.assertEqual(12320, port)
        self.assertEqual("", stderr.getvalue())

    def test_resolve_port_reports_slow_plain_runtime_discovery(self):
        project_dir = os.path.join(self.tmp, "project")
        endpoint = jugglib.RuntimeEndpoint(12320, "idea", [project_dir])
        stderr = io.StringIO()

        def discover_runtime_endpoints():
            time.sleep(0.03)
            return [endpoint]

        with patch.object(jugglib, "candidate_project_dir", return_value=project_dir), \
             patch.object(jugglib, "discover_runtime_endpoints", side_effect=discover_runtime_endpoints), \
             patch.object(jugglib, "_RUNTIME_DISCOVERY_PROGRESS_DELAY_SECONDS", 0.01), \
             contextlib.redirect_stderr(stderr):
            port = jugglib.resolve_port()

        self.assertEqual(12320, port)
        self.assertIn(f"Checking Jugg runtime for {project_dir}", stderr.getvalue())
        self.assertIn("Using idea runtime on port 12320", stderr.getvalue())

    def test_resolve_port_uses_transient_progress_in_an_interactive_terminal(self):
        class TtyBuffer(io.StringIO):
            def isatty(self):
                return True

        project_dir = os.path.join(self.tmp, "project")
        endpoint = jugglib.RuntimeEndpoint(12320, "idea", [project_dir])
        stderr = TtyBuffer()
        original_spinner_enabled = jugglib.spinner_enabled
        jugglib.spinner_enabled = True

        try:
            with patch.object(jugglib, "candidate_project_dir", return_value=project_dir), \
                 patch.object(
                     jugglib,
                     "discover_runtime_endpoints",
                     side_effect=lambda: (time.sleep(0.2), [endpoint])[1],
                 ), \
                 contextlib.redirect_stderr(stderr):
                port = jugglib.resolve_port()
        finally:
            jugglib.spinner_enabled = original_spinner_enabled

        self.assertEqual(12320, port)
        self.assertIn(f"Checking Jugg runtime for {project_dir}", stderr.getvalue())
        self.assertNotIn("Using idea runtime on port 12320", stderr.getvalue())

    def test_resolve_port_launches_standalone_for_unowned_project(self):
        project_dir = os.path.join(self.tmp, "project")
        os.makedirs(project_dir)
        endpoint = jugglib.RuntimeEndpoint(12324, "standalone", [project_dir])

        class RunningProcess:
            def poll(self):
                return None

        launch = jugglib.StandaloneLaunch(RunningProcess(), Path(project_dir) / "startup.log")

        stderr = io.StringIO()

        with patch.object(jugglib, "candidate_project_dir", return_value=project_dir), \
             patch.object(jugglib, "discover_runtime_endpoints", side_effect=[[], [], [endpoint]]), \
             patch.object(jugglib, "launch_standalone", return_value=launch) as mock_launch, \
             contextlib.redirect_stderr(stderr):
            port = jugglib.resolve_port()

        self.assertEqual(12324, port)
        mock_launch.assert_called_once_with(project_dir)
        self.assertIn("Starting Jugg standalone runtime", stderr.getvalue())
        self.assertIn(" with ", stderr.getvalue())
        self.assertIn("Standalone runtime ready on port 12324", stderr.getvalue())

    def test_resolve_port_reuses_standalone_for_an_unregistered_project(self):
        project_dir = os.path.join(self.tmp, "project")
        other_project = os.path.join(self.tmp, "other-project")
        os.makedirs(project_dir)
        endpoint = jugglib.RuntimeEndpoint(12324, "standalone", [other_project])

        stderr = io.StringIO()
        with patch.object(jugglib, "candidate_project_dir", return_value=project_dir), \
             patch.object(jugglib, "discover_runtime_endpoints", return_value=[endpoint]), \
             patch.object(
                 jugglib,
                 "launch_standalone",
                 side_effect=AssertionError("must reuse the running standalone"),
             ) as mock_launch, \
             contextlib.redirect_stderr(stderr):
            port = jugglib.resolve_port()

        self.assertEqual(12324, port)
        self.assertEqual(jugglib.normalize_project_dir(project_dir), jugglib._selected_project_dir)
        self.assertFalse(jugglib._selected_project_registered)
        self.assertIn("Registering project with standalone runtime on port 12324", stderr.getvalue())
        mock_launch.assert_not_called()

    def test_resolve_port_keeps_standalone_registration_progress_out_of_json_mode(self):
        project_dir = os.path.join(self.tmp, "project")
        other_project = os.path.join(self.tmp, "other-project")
        endpoint = jugglib.RuntimeEndpoint(12324, "standalone", [other_project])
        stderr = io.StringIO()
        original_json_mode = jugglib.json_mode
        jugglib.json_mode = True

        try:
            with patch.object(jugglib, "candidate_project_dir", return_value=project_dir), \
                 patch.object(jugglib, "discover_runtime_endpoints", return_value=[endpoint]), \
                 contextlib.redirect_stderr(stderr):
                port = jugglib.resolve_port()
        finally:
            jugglib.json_mode = original_json_mode

        self.assertEqual(12324, port)
        self.assertEqual("", stderr.getvalue())

    def test_resolve_port_waits_for_slow_standalone_and_reports_latest_runtime_log(self):
        project_dir = os.path.join(self.tmp, "project")
        os.makedirs(project_dir)
        runtime_log = Path(project_dir) / "build" / "jugg" / "log" / "standlone_cli" / "compile_latest.log"
        runtime_log.parent.mkdir(parents=True)
        long_details = "x" * 600
        runtime_log.write_text(
            "[2026-08-30 21:53:49.685] [FINE   ] [DeployDataDatabase] "
            f"SQLite run doInsertMethodRef cost 4182ms {long_details}\n"
            "non-structured continuation\n"
        )
        endpoint = jugglib.RuntimeEndpoint(12324, "standalone", [project_dir])

        class RunningProcess:
            def poll(self):
                return None

        class FakeClock:
            now = 0.0

            def monotonic(self):
                return self.now

            def sleep(self, seconds):
                self.now += seconds

        clock = FakeClock()
        launch = jugglib.StandaloneLaunch(RunningProcess(), Path(project_dir) / "startup.log")

        def discover_runtime_endpoints():
            return [endpoint] if clock.now >= 25 else []

        stderr = io.StringIO()
        with patch.object(jugglib, "candidate_project_dir", return_value=project_dir), \
             patch.object(jugglib, "discover_runtime_endpoints", side_effect=discover_runtime_endpoints), \
             patch.object(jugglib, "launch_standalone", return_value=launch), \
             patch.object(jugglib.time, "monotonic", side_effect=clock.monotonic), \
             patch.object(jugglib.time, "sleep", side_effect=clock.sleep), \
             contextlib.redirect_stderr(stderr):
            port = jugglib.resolve_port()

        output = stderr.getvalue()
        self.assertEqual(12324, port)
        self.assertIn("elapsed 10s", output)
        self.assertIn("elapsed 20s", output)
        self.assertIn("[DeployDataDatabase] SQLite run doInsertMethodRef cost 4182ms", output)
        self.assertNotIn(long_details, output)
        self.assertNotIn("non-structured continuation", output)

    def test_resolve_port_still_has_a_bounded_standalone_startup_timeout(self):
        project_dir = os.path.join(self.tmp, "project")
        os.makedirs(project_dir)

        class RunningProcess:
            def poll(self):
                return None

        class FakeClock:
            now = 0.0

            def monotonic(self):
                return self.now

            def sleep(self, seconds):
                self.now += seconds

        clock = FakeClock()
        launch = jugglib.StandaloneLaunch(RunningProcess(), Path(project_dir) / "startup.log")
        refused = {
            port: jugglib.PortProbeResult(False, "connection refused", False)
            for port in range(12320, 12330)
        }

        stderr = io.StringIO()
        with patch.object(jugglib, "candidate_project_dir", return_value=project_dir), \
             patch.object(jugglib, "discover_runtime_endpoints", return_value=[]), \
             patch.object(jugglib, "launch_standalone", return_value=launch), \
             patch.object(jugglib, "_scan_ports", return_value=refused), \
             patch.object(jugglib.time, "monotonic", side_effect=clock.monotonic), \
             patch.object(jugglib.time, "sleep", side_effect=clock.sleep), \
             contextlib.redirect_stderr(stderr), \
             self.assertRaises(SystemExit) as cm:
            jugglib.resolve_port()

        self.assertEqual(1, cm.exception.code)
        self.assertGreaterEqual(clock.now, jugglib._STANDALONE_STARTUP_TIMEOUT_SECONDS)
        self.assertLess(
            clock.now,
            jugglib._STANDALONE_STARTUP_TIMEOUT_SECONDS + jugglib._STANDALONE_STARTUP_POLL_INTERVAL_SECONDS,
        )
        output = stderr.getvalue()
        self.assertIn("elapsed 60s", output)
        self.assertIn("Runtime log is not available yet", output)

    def test_resolve_port_performs_final_discovery_at_startup_deadline(self):
        project_dir = os.path.join(self.tmp, "project")
        os.makedirs(project_dir)
        endpoint = jugglib.RuntimeEndpoint(12320, "standalone", [project_dir])

        class RunningProcess:
            def poll(self):
                return None

        class FakeClock:
            now = 0.0

            def monotonic(self):
                return self.now

            def sleep(self, seconds):
                self.now += seconds

        clock = FakeClock()
        launch = jugglib.StandaloneLaunch(RunningProcess(), Path(project_dir) / "startup.log")
        discovery_count = 0

        def discover_runtime_endpoints():
            nonlocal discovery_count
            discovery_count += 1
            if discovery_count == 3:
                clock.now = jugglib._STANDALONE_STARTUP_TIMEOUT_SECONDS
            return [endpoint] if discovery_count == 4 else []

        with patch.object(jugglib, "candidate_project_dir", return_value=project_dir), \
             patch.object(jugglib, "discover_runtime_endpoints", side_effect=discover_runtime_endpoints), \
             patch.object(jugglib, "launch_standalone", return_value=launch), \
             patch.object(jugglib.time, "monotonic", side_effect=clock.monotonic), \
             patch.object(jugglib.time, "sleep", side_effect=clock.sleep):
            port = jugglib.resolve_port()

        self.assertEqual(12320, port)
        self.assertEqual(4, discovery_count)

    def test_resolve_port_reports_standalone_process_startup_failure(self):
        project_dir = os.path.join(self.tmp, "project")
        os.makedirs(project_dir)
        startup_log = Path(project_dir) / "build" / "jugg" / "log" / "standlone_cli" / "standalone_startup.0.log"
        startup_log.parent.mkdir(parents=True)
        startup_log.write_text("IllegalStateException: standalone protocol mismatch\n")

        class FailedProcess:
            def poll(self):
                return 7

        launch = jugglib.StandaloneLaunch(FailedProcess(), startup_log)
        stderr = io.StringIO()
        with patch.object(jugglib, "candidate_project_dir", return_value=project_dir), \
             patch.object(jugglib, "discover_runtime_endpoints", side_effect=[[], [], []]), \
             patch.object(jugglib, "launch_standalone", return_value=launch), \
             contextlib.redirect_stderr(stderr), \
             self.assertRaises(SystemExit) as cm:
            jugglib.resolve_port()

        self.assertEqual(1, cm.exception.code)
        output = stderr.getvalue()
        self.assertIn("standalone failed to start (exit code 7)", output)
        self.assertIn("standalone protocol mismatch", output)
        self.assertIn(str(startup_log), output)

    def test_resolve_port_rechecks_under_launch_lock_before_starting_daemon(self):
        project_dir = os.path.join(self.tmp, "project")
        os.makedirs(project_dir)
        endpoint = jugglib.RuntimeEndpoint(12324, "standalone", [project_dir])

        with patch.object(jugglib, "candidate_project_dir", return_value=project_dir), \
             patch.object(jugglib, "discover_runtime_endpoints", side_effect=[[], [endpoint]]), \
             patch.object(jugglib, "launch_standalone") as mock_launch:
            port = jugglib.resolve_port()

        self.assertEqual(12324, port)
        mock_launch.assert_not_called()

    def test_standalone_launch_lock_serializes_processes(self):
        project_dir = os.path.join(self.tmp, "project")
        ready_file = os.path.join(self.tmp, "ready")
        release_file = os.path.join(self.tmp, "release")
        acquired_file = os.path.join(self.tmp, "acquired")
        os.makedirs(project_dir)
        first = _start_lock_process(_HOLD_LAUNCH_LOCK_SCRIPT, project_dir, ready_file, release_file)
        second = None
        try:
            for _ in range(50):
                if os.path.exists(ready_file):
                    break
                time.sleep(0.05)
            self.assertTrue(os.path.exists(ready_file))

            second = _start_lock_process(_ACQUIRE_LAUNCH_LOCK_SCRIPT, project_dir, acquired_file)
            time.sleep(0.2)
            self.assertFalse(os.path.exists(acquired_file))

            Path(release_file).touch()
            first.wait(timeout=5)
            second.wait(timeout=5)
            self.assertEqual(0, first.returncode)
            self.assertEqual(0, second.returncode)
            self.assertTrue(os.path.exists(acquired_file))
        finally:
            Path(release_file).touch()
            for process in (first, second):
                if process is not None and process.poll() is None:
                    process.terminate()
                    process.wait(timeout=5)

    def test_standalone_launch_lock_is_shared_by_different_projects(self):
        project_a = os.path.join(self.tmp, "project-a")
        project_b = os.path.join(self.tmp, "project-b")
        lock_file = os.path.join(self.tmp, "standalone.launch.lock")

        with patch.dict(os.environ, {"JUGG_STANDALONE_LAUNCH_LOCK": lock_file}):
            self.assertEqual(
                jugglib._standalone_launch_lock_path(project_a),
                jugglib._standalone_launch_lock_path(project_b),
            )

    def test_hook_without_complete_flag_skips_daemon_start(self):
        project_dir = os.path.join(self.tmp, "project")
        os.makedirs(project_dir)

        with patch.dict(os.environ, {"JUGG_CALLER": "hook"}), \
             patch.object(jugglib, "candidate_project_dir", return_value=project_dir), \
             patch.object(jugglib, "discover_runtime_endpoints", return_value=[]), \
             patch.object(jugglib, "launch_standalone") as mock_launch, \
             self.assertRaises(SystemExit) as cm:
            jugglib.resolve_port()

        self.assertEqual(0, cm.exception.code)
        mock_launch.assert_not_called()

    def test_hook_without_complete_flag_does_not_register_in_an_existing_daemon(self):
        project_dir = os.path.join(self.tmp, "project")
        other_project = os.path.join(self.tmp, "other-project")
        os.makedirs(project_dir)
        endpoint = jugglib.RuntimeEndpoint(12324, "standalone", [other_project])

        with patch.dict(os.environ, {"JUGG_CALLER": "hook"}), \
             patch.object(jugglib, "candidate_project_dir", return_value=project_dir), \
             patch.object(jugglib, "discover_runtime_endpoints", return_value=[endpoint]), \
             patch.object(jugglib, "launch_standalone") as mock_launch, \
             self.assertRaises(SystemExit) as cm:
            jugglib.resolve_port()

        self.assertEqual(0, cm.exception.code)
        mock_launch.assert_not_called()

    def test_hook_with_complete_flag_can_launch_daemon(self):
        project_dir = os.path.join(self.tmp, "project")
        complete_flag = os.path.join(
            project_dir, "build", "jugg", "database", "compile_context.db", "complete_flag"
        )
        os.makedirs(os.path.dirname(complete_flag))
        open(complete_flag, "w").close()
        endpoint = jugglib.RuntimeEndpoint(12325, "standalone", [project_dir])

        with patch.dict(os.environ, {"JUGG_CALLER": "hook"}), \
             patch.object(jugglib, "candidate_project_dir", return_value=project_dir), \
             patch.object(jugglib, "discover_runtime_endpoints", side_effect=[[], [], [endpoint]]), \
             patch.object(jugglib, "launch_standalone") as mock_launch:
            port = jugglib.resolve_port()

        self.assertEqual(12325, port)
        mock_launch.assert_called_once_with(project_dir)

    def test_runtime_selection_matches_project_when_idea_and_standalone_coexist(self):
        project_a = os.path.join(self.tmp, "project-a")
        project_b = os.path.join(self.tmp, "project-b")
        endpoints = [
            jugglib.RuntimeEndpoint(12320, "idea", [project_a]),
            jugglib.RuntimeEndpoint(12321, "standalone", [project_b]),
        ]

        with patch.object(jugglib, "candidate_project_dir", return_value=project_b), \
             patch.object(jugglib, "discover_runtime_endpoints", return_value=endpoints):
            port = jugglib.resolve_port()

        self.assertEqual(12321, port)

    def test_explicit_project_dir_selects_idea_parent_project(self):
        project_dir = os.path.join(self.tmp, "project")
        nested_project_dir = os.path.join(project_dir, "nested-project")
        jugglib.set_project_dir_override(nested_project_dir)

        selected = jugglib._select_runtime(
            [jugglib.RuntimeEndpoint(12320, "idea", [project_dir])],
            nested_project_dir,
        )

        self.assertEqual(12320, selected.port)

    def test_auto_detected_nested_project_starts_its_own_runtime(self):
        parent_project_dir = os.path.join(self.tmp, "project")
        nested_project_dir = os.path.join(parent_project_dir, "nested-project")
        os.makedirs(nested_project_dir)
        parent_endpoint = jugglib.RuntimeEndpoint(12320, "idea", [parent_project_dir])
        nested_endpoint = jugglib.RuntimeEndpoint(12321, "standalone", [nested_project_dir])

        class RunningProcess:
            def poll(self):
                return None

        launch = jugglib.StandaloneLaunch(RunningProcess(), Path(nested_project_dir) / "startup.log")

        with patch.object(jugglib, "candidate_project_dir", return_value=nested_project_dir), \
             patch.object(
                 jugglib,
                 "discover_runtime_endpoints",
                 side_effect=[[parent_endpoint], [parent_endpoint], [parent_endpoint, nested_endpoint]],
             ), \
             patch.object(jugglib, "launch_standalone", return_value=launch) as mock_launch:
            port = jugglib.resolve_port()

        self.assertEqual(12321, port)
        mock_launch.assert_called_once_with(nested_project_dir)

    def test_parent_dir_selects_unique_child_project_owned_by_idea(self):
        parent_dir = os.path.join(self.tmp, "jojo")
        android_dir = os.path.join(parent_dir, "android")
        os.makedirs(android_dir)
        endpoints = [
            jugglib.RuntimeEndpoint(12320, "idea", [android_dir]),
            jugglib.RuntimeEndpoint(12321, "standalone", [os.path.join(self.tmp, "other")]),
        ]

        with patch.object(jugglib, "candidate_project_dir", return_value=parent_dir), \
             patch.object(jugglib, "discover_runtime_endpoints", return_value=endpoints):
            port = jugglib.resolve_port()

        self.assertEqual(12320, port)
        self.assertEqual(jugglib.normalize_project_dir(android_dir), jugglib._selected_project_dir)

    def test_parent_dir_launches_standalone_for_unique_child_gradle_project(self):
        parent_dir = os.path.join(self.tmp, "jojo")
        android_dir = os.path.join(parent_dir, "android")
        os.makedirs(android_dir)
        Path(android_dir, "settings.gradle.kts").write_text("")
        child_endpoint = jugglib.RuntimeEndpoint(12321, "standalone", [android_dir])

        class RunningProcess:
            def poll(self):
                return None

        launch = jugglib.StandaloneLaunch(RunningProcess(), Path(android_dir) / "startup.log")

        with patch.object(jugglib, "candidate_project_dir", return_value=parent_dir), \
             patch.object(
                 jugglib,
                 "discover_runtime_endpoints",
                 side_effect=[[], [], [child_endpoint]],
             ), \
             patch.object(jugglib, "launch_standalone", return_value=launch) as mock_launch:
            port = jugglib.resolve_port()

        self.assertEqual(12321, port)
        mock_launch.assert_called_once_with(android_dir)

    def test_parent_dir_fails_on_ambiguous_child_gradle_projects(self):
        parent_dir = os.path.join(self.tmp, "jojo")
        app_a = os.path.join(parent_dir, "app_a")
        app_b = os.path.join(parent_dir, "app_b")
        os.makedirs(app_a)
        os.makedirs(app_b)
        Path(app_a, "settings.gradle").write_text("")
        Path(app_b, "settings.gradle.kts").write_text("")

        stderr = io.StringIO()
        with patch.object(jugglib, "candidate_project_dir", return_value=parent_dir), \
             patch.object(jugglib, "discover_runtime_endpoints", return_value=[]), \
             contextlib.redirect_stderr(stderr):
            with self.assertRaises(SystemExit) as raised:
                jugglib.resolve_port()

        self.assertNotEqual(0, raised.exception.code)
        self.assertIn("Multiple Android/Gradle projects found", stderr.getvalue())

    def test_global_runtime_selection_matches_unique_child_project_from_parent_dir(self):
        parent_dir = os.path.join(self.tmp, "jojo")
        android_dir = os.path.join(parent_dir, "android")
        os.makedirs(android_dir)
        idea_ep = jugglib.RuntimeEndpoint(12320, "idea", [android_dir], capabilities=("settings",))
        standalone_ep = jugglib.RuntimeEndpoint(12321, "standalone", [], capabilities=("settings",))

        with patch.object(jugglib, "candidate_project_dir", return_value=parent_dir):
            selected = jugglib._select_global_runtime([standalone_ep, idea_ep])

        self.assertEqual(idea_ep, selected)

    def test_resolve_version_port_outside_project_prefers_running_idea_over_standalone(self):
        non_project_dir = os.path.join(self.tmp, "home")
        other_a = os.path.join(self.tmp, "other_a")
        other_b = os.path.join(self.tmp, "other_b")
        os.makedirs(non_project_dir)
        standalone_ep = jugglib.RuntimeEndpoint(12321, "standalone", [other_a])
        idea_ep = jugglib.RuntimeEndpoint(12320, "idea", [other_b])

        with patch.object(jugglib, "candidate_project_dir", return_value=non_project_dir), \
             patch.object(jugglib, "discover_runtime_endpoints", return_value=[standalone_ep, idea_ep]), \
             patch.object(jugglib, "launch_standalone", side_effect=AssertionError("must not launch")):
            self.assertEqual(12320, jugglib.resolve_version_port())

            jugglib.set_runtime_type_override("standalone")
            self.assertEqual(12321, jugglib.resolve_version_port())

    def test_resolve_version_port_outside_project_handles_ambiguous_endpoint_and_disk_children(self):
        parent_dir = os.path.join(self.tmp, "projects")
        app_a = os.path.join(parent_dir, "app_a")
        app_b = os.path.join(parent_dir, "app_b")
        os.makedirs(app_a)
        os.makedirs(app_b)
        Path(app_a, "settings.gradle").write_text("")
        Path(app_b, "settings.gradle.kts").write_text("")
        lock_file = os.path.join(self.tmp, "standalone.launch.lock")

        idea_multi = jugglib.RuntimeEndpoint(12320, "idea", [app_a, app_b])
        with patch.object(jugglib, "candidate_project_dir", return_value=parent_dir), \
             patch.object(jugglib, "discover_runtime_endpoints", return_value=[idea_multi]):
            self.assertEqual(12320, jugglib.resolve_version_port())

        class RunningProcess:
            def poll(self):
                return None

        standalone_ep = jugglib.RuntimeEndpoint(12324, "standalone", [])
        launch = jugglib.StandaloneLaunch(RunningProcess(), Path(self.tmp, "standalone_startup.0.log"))
        with patch.dict(os.environ, {"JUGG_STANDALONE_LAUNCH_LOCK": lock_file}), \
             patch.object(jugglib, "candidate_project_dir", return_value=parent_dir), \
             patch.object(jugglib, "discover_runtime_endpoints", side_effect=[[], [], [standalone_ep]]), \
             patch.object(jugglib, "launch_standalone", return_value=launch) as mock_launch, \
             contextlib.redirect_stderr(io.StringIO()):
            self.assertEqual(12324, jugglib.resolve_version_port())

        mock_launch.assert_called_once_with("")
        self.assertFalse((Path(parent_dir) / "build").exists())

    def test_resolve_version_port_outside_project_fails_when_explicit_idea_runtime_missing(self):
        non_project_dir = os.path.join(self.tmp, "home")
        os.makedirs(non_project_dir)
        jugglib.set_runtime_type_override("idea")
        standalone_ep = jugglib.RuntimeEndpoint(12321, "standalone", [])
        stderr = io.StringIO()

        with patch.object(jugglib, "candidate_project_dir", return_value=non_project_dir), \
             patch.object(jugglib, "discover_runtime_endpoints", return_value=[standalone_ep]), \
             patch.object(jugglib, "launch_standalone") as mock_launch, \
             contextlib.redirect_stderr(stderr), \
             self.assertRaises(SystemExit) as raised:
            jugglib.resolve_version_port()

        self.assertEqual(1, raised.exception.code)
        self.assertIn("No IDEA Runtime is available.", stderr.getvalue())
        mock_launch.assert_not_called()

    def test_resolve_version_port_inside_gradle_project_preserves_project_runtime_fidelity(self):
        my_app = os.path.join(self.tmp, "my_app")
        other_app = os.path.join(self.tmp, "other_app")
        os.makedirs(my_app)
        os.makedirs(other_app)
        Path(my_app, "settings.gradle.kts").write_text("")

        owning_idea = jugglib.RuntimeEndpoint(12320, "idea", [my_app])
        other_idea = jugglib.RuntimeEndpoint(12322, "idea", [other_app])
        standalone_ep = jugglib.RuntimeEndpoint(12321, "standalone", [other_app])

        with patch.object(jugglib, "candidate_project_dir", return_value=my_app), \
             patch.object(jugglib, "discover_runtime_endpoints", return_value=[standalone_ep, owning_idea]):
            self.assertEqual(12320, jugglib.resolve_version_port())

        with patch.object(jugglib, "candidate_project_dir", return_value=my_app), \
             patch.object(jugglib, "discover_runtime_endpoints", return_value=[other_idea, standalone_ep]):
            self.assertEqual(12321, jugglib.resolve_version_port())

        jugglib.set_runtime_type_override("idea")
        stderr = io.StringIO()
        with patch.object(jugglib, "candidate_project_dir", return_value=my_app), \
             patch.object(jugglib, "discover_runtime_endpoints", return_value=[other_idea]), \
             contextlib.redirect_stderr(stderr), \
             self.assertRaises(SystemExit) as raised:
            jugglib.resolve_version_port()

        self.assertEqual(1, raised.exception.code)
        self.assertIn(f"No IDEA Runtime owns project '{my_app}'.", stderr.getvalue())

    def test_resolve_version_port_respects_unique_child_project_and_explicit_project_dir(self):
        parent_dir = os.path.join(self.tmp, "workspace")
        android_dir = os.path.join(parent_dir, "android")
        other_app = os.path.join(self.tmp, "other_app")
        os.makedirs(android_dir)
        os.makedirs(other_app)
        Path(android_dir, "settings.gradle.kts").write_text("")

        owning_idea = jugglib.RuntimeEndpoint(12320, "idea", [android_dir])
        other_idea = jugglib.RuntimeEndpoint(12322, "idea", [other_app])
        standalone_ep = jugglib.RuntimeEndpoint(12321, "standalone", [other_app])

        with patch.object(jugglib, "candidate_project_dir", return_value=parent_dir), \
             patch.object(jugglib, "discover_runtime_endpoints", return_value=[standalone_ep, owning_idea]):
            self.assertEqual(12320, jugglib.resolve_version_port())

        with patch.object(jugglib, "candidate_project_dir", return_value=parent_dir), \
             patch.object(jugglib, "discover_runtime_endpoints", return_value=[other_idea, standalone_ep]):
            self.assertEqual(12321, jugglib.resolve_version_port())

        nested_module = os.path.join(android_dir, "app")
        os.makedirs(nested_module)
        jugglib.set_project_dir_override(nested_module)
        with patch.object(jugglib, "discover_runtime_endpoints", return_value=[standalone_ep, owning_idea]):
            self.assertEqual(12320, jugglib.resolve_version_port())

    def test_same_project_selection_prefers_idea_over_last_standalone_owner(self):
        project_dir = os.path.join(self.tmp, "project")
        os.makedirs(os.path.join(project_dir, "build", "jugg"))
        owner_file = os.path.join(project_dir, "build", "jugg", "runtime.owner.json")
        with open(owner_file, "w") as output:
            json.dump({"runtimeType": "standalone"}, output)
        endpoints = [
            jugglib.RuntimeEndpoint(12320, "idea", [project_dir]),
            jugglib.RuntimeEndpoint(12321, "standalone", [project_dir]),
        ]

        selected = jugglib._select_runtime(endpoints, project_dir)

        self.assertEqual(12320, selected.port)

    def test_same_project_selection_prefers_idea_over_current_standalone_lock_owner(self):
        project_dir = os.path.join(self.tmp, "project")
        jugg_dir = os.path.join(project_dir, "build", "jugg")
        os.makedirs(jugg_dir)
        with open(os.path.join(jugg_dir, "runtime.lock.owner.json"), "w") as output:
            json.dump({"runtimeType": "standalone"}, output)
        endpoints = [
            jugglib.RuntimeEndpoint(12320, "idea", [project_dir]),
            jugglib.RuntimeEndpoint(12321, "standalone", [project_dir]),
        ]

        with patch.object(jugglib, "_is_project_lock_held", return_value=True):
            selected = jugglib._select_runtime(endpoints, project_dir)

        self.assertEqual(12320, selected.port)

    def test_same_project_selection_uses_verified_current_lock_owner(self):
        project_dir = os.path.join(self.tmp, "project")
        jugg_dir = os.path.join(project_dir, "build", "jugg")
        os.makedirs(jugg_dir)
        with open(os.path.join(jugg_dir, "runtime.owner.json"), "w") as output:
            json.dump({"runtimeType": "standalone"}, output)
        with open(os.path.join(jugg_dir, "runtime.lock.owner.json"), "w") as output:
            json.dump({"runtimeType": "idea"}, output)
        endpoints = [
            jugglib.RuntimeEndpoint(12320, "idea", [project_dir]),
            jugglib.RuntimeEndpoint(12321, "standalone", [project_dir]),
        ]

        with patch.object(jugglib, "_is_project_lock_held", return_value=True):
            selected = jugglib._select_runtime(endpoints, project_dir)

        self.assertEqual(12320, selected.port)

    def test_same_project_selection_prefers_idea_when_current_owner_file_is_stale(self):
        project_dir = os.path.join(self.tmp, "project")
        jugg_dir = os.path.join(project_dir, "build", "jugg")
        os.makedirs(jugg_dir)
        with open(os.path.join(jugg_dir, "runtime.owner.json"), "w") as output:
            json.dump({"runtimeType": "standalone"}, output)
        with open(os.path.join(jugg_dir, "runtime.lock.owner.json"), "w") as output:
            json.dump({"runtimeType": "idea"}, output)
        endpoints = [
            jugglib.RuntimeEndpoint(12320, "idea", [project_dir]),
            jugglib.RuntimeEndpoint(12321, "standalone", [project_dir]),
        ]

        with patch.object(jugglib, "_is_project_lock_held", return_value=False):
            selected = jugglib._select_runtime(endpoints, project_dir)

        self.assertEqual(12320, selected.port)

    def test_explicit_runtime_selection_overrides_owner(self):
        project_dir = os.path.join(self.tmp, "project")
        endpoints = [
            jugglib.RuntimeEndpoint(12320, "idea", [project_dir]),
            jugglib.RuntimeEndpoint(12321, "standalone", [project_dir]),
        ]
        jugglib.set_runtime_type_override("idea")

        selected = jugglib._select_runtime(endpoints, project_dir)

        self.assertEqual(12320, selected.port)

    def test_explicit_standalone_runtime_overrides_idea_preference(self):
        project_dir = os.path.join(self.tmp, "project")
        endpoints = [
            jugglib.RuntimeEndpoint(12320, "idea", [project_dir]),
            jugglib.RuntimeEndpoint(12321, "standalone", [project_dir]),
        ]
        jugglib.set_runtime_type_override("standalone")

        selected = jugglib._select_runtime(endpoints, project_dir)

        self.assertEqual(12321, selected.port)

    def test_resolve_port_keeps_selected_standalone_for_current_command(self):
        project_dir = os.path.join(self.tmp, "project")
        standalone = jugglib.RuntimeEndpoint(12321, "standalone", [project_dir])
        idea = jugglib.RuntimeEndpoint(12320, "idea", [project_dir])

        with patch.object(jugglib, "candidate_project_dir", return_value=project_dir), \
             patch.object(
                 jugglib,
                 "discover_runtime_endpoints",
                 side_effect=[[standalone], [idea]],
             ) as discovery, \
             patch.object(jugglib, "ping_port", return_value=True):
            first_port = jugglib.resolve_port()
            second_port = jugglib.resolve_port()

        self.assertEqual(12321, first_port)
        self.assertEqual(12321, second_port)
        self.assertEqual(1, discovery.call_count)

    def test_explicit_idea_runtime_does_not_launch_standalone_when_missing(self):
        project_dir = os.path.join(self.tmp, "project")
        os.makedirs(project_dir)
        jugglib.set_runtime_type_override("idea")

        with patch.object(jugglib, "candidate_project_dir", return_value=project_dir), \
             patch.object(jugglib, "discover_runtime_endpoints", return_value=[]), \
             patch.object(jugglib, "launch_standalone") as mock_launch, \
             contextlib.redirect_stderr(io.StringIO()), \
             self.assertRaises(SystemExit) as cm:
            jugglib.resolve_port()

        self.assertEqual(1, cm.exception.code)
        mock_launch.assert_not_called()

    def test_known_legacy_runtime_for_other_project_does_not_block_standalone(self):
        project_dir = os.path.join(self.tmp, "project")
        other_project = os.path.join(self.tmp, "other")
        endpoint = jugglib.RuntimeEndpoint(12320, "unknown", [other_project])

        selected = jugglib._select_runtime([endpoint], project_dir)

        self.assertIsNone(selected)

    def test_legacy_runtime_with_unknown_projects_remains_backward_compatible(self):
        project_dir = os.path.join(self.tmp, "project")
        endpoint = jugglib.RuntimeEndpoint(12320, "unknown", [], projects_known=False)

        selected = jugglib._select_runtime([endpoint], project_dir)

        self.assertEqual(12320, selected.port)

    def test_list_projects_error_keeps_legacy_projects_unknown(self):
        version_response = {
            "result": {"structuredContent": {"status": "OK", "data": {"runtimeType": "unknown"}}}
        }
        projects_response = {
            "result": {"structuredContent": {"status": "ERROR", "data": {}}}
        }

        with patch.object(jugglib, "_discovery_call", side_effect=[version_response, projects_response]):
            endpoint = jugglib._read_runtime_endpoint(12320)

        self.assertFalse(endpoint.projects_known)
        self.assertIn("list-projects returned status ERROR", endpoint.discovery_errors)

    def test_runtime_discovery_keeps_handshake_exception_details(self):
        version_timeout = TimeoutError("timed out")
        projects_response = {
            "result": {"structuredContent": {"status": "OK", "data": {"projects": []}}}
        }

        with patch.object(jugglib, "_discovery_call", side_effect=[version_timeout, projects_response]):
            endpoint = jugglib._read_runtime_endpoint(12320)

        self.assertEqual("unknown", endpoint.runtime_type)
        self.assertEqual(("version timed out",), endpoint.discovery_errors)

    def test_runtime_discovery_failure_prints_handshake_details(self):
        endpoint = jugglib.RuntimeEndpoint(
            12320,
            "unknown",
            [],
            projects_known=False,
            discovery_errors=("version timed out", "list-projects returned status ERROR"),
        )
        stderr = io.StringIO()

        with contextlib.redirect_stderr(stderr):
            jugglib._print_runtime_discovery_failure([endpoint])

        output = stderr.getvalue()
        self.assertIn("Runtime discovery summary", output)
        self.assertIn(
            "12320: ping ok; version timed out; list-projects returned status ERROR",
            output,
        )


class ProjectDirMatchTest(unittest.TestCase):

    def test_exact_prefix_match(self):
        projects = ["/project/alpha", "/project/beta"]
        result = jugglib.match_project_dir("/project/alpha/src", projects)
        self.assertEqual(result, "/project/alpha")

    def test_longest_prefix_match(self):
        projects = ["/project", "/project/sub"]
        result = jugglib.match_project_dir("/project/sub/src", projects)
        self.assertEqual(result, "/project/sub")

    def test_no_match(self):
        projects = ["/project/alpha", "/project/beta"]
        result = jugglib.match_project_dir("/other/dir", projects)
        self.assertEqual(result, "")

    def test_single_project(self):
        result = jugglib.match_project_dir("/my/project/module/src", ["/my/project"])
        self.assertEqual(result, "/my/project")

    def test_slash_boundary_no_partial_segment(self):
        result = jugglib.match_project_dir("/project_extra/src", ["/project"])
        self.assertEqual(result, "")

    def test_windows_backslash_paths(self):
        projects = ["C:\\Users\\dev\\project"]
        result = jugglib.match_project_dir("C:\\Users\\dev\\project\\src", projects)
        self.assertEqual(result, "C:\\Users\\dev\\project")


class ProjectDirOverrideTest(unittest.TestCase):

    def tearDown(self):
        jugglib.reset_runtime_selection()
        jugglib.set_project_dir_override("")

    def test_resolve_project_dir_uses_explicit_value_without_list_projects(self):
        jugglib.set_project_dir_override("/manual/project")

        with patch.object(jugglib, "resolve_port", return_value=12320) as mock_resolve_port, \
             patch.object(jugglib, "raw_call") as mock_raw_call:
            result = jugglib.resolve_project_dir()

        self.assertEqual(result, "/manual/project")
        mock_resolve_port.assert_called_once()
        mock_raw_call.assert_not_called()

    def test_resolve_project_dir_uses_selected_idea_parent_for_explicit_nested_project(self):
        parent_project_dir = "/manual/project"
        jugglib.set_project_dir_override(f"{parent_project_dir}/nested-project")
        jugglib._selected_project_dir = parent_project_dir

        with patch.object(jugglib, "resolve_port", return_value=12320):
            result = jugglib.resolve_project_dir()

        self.assertEqual(result, parent_project_dir)

    def test_resolve_project_dir_uses_pending_standalone_project_without_listing_it(self):
        project_dir = "/standalone/project"
        jugglib._selected_project_dir = project_dir
        jugglib._selected_project_registered = False

        with patch.object(jugglib, "resolve_port", return_value=12320), \
             patch.object(jugglib, "raw_call") as mock_raw_call:
            result = jugglib.resolve_project_dir()

        self.assertEqual(project_dir, result)
        mock_raw_call.assert_not_called()


class JuggGlobalProjectDirTest(unittest.TestCase):

    def tearDown(self):
        jugglib.set_project_dir_override("")
        jugglib.set_device_serial_override("")
        jugglib.set_runtime_type_override("")

    def test_project_dir_global_flag_sets_override_and_does_not_reach_subcommand(self):
        import jugg

        captured_args = []
        fake_module = types.SimpleNamespace(
            cmd_status=lambda args: captured_args.append(args)
        )

        with patch.object(sys, "argv", ["jugg.py", "--project-dir", "/manual/project", "status"]), \
             patch("importlib.import_module", return_value=fake_module):
            jugg.main()

        self.assertEqual(jugglib.project_dir_override, "/manual/project")
        self.assertEqual(captured_args, [[]])

    def test_project_dir_global_flag_accepts_equals_form(self):
        import jugg

        fake_module = types.SimpleNamespace(cmd_status=lambda args: None)

        with patch.object(sys, "argv", ["jugg.py", "--project-dir=/manual/project", "status"]), \
             patch("importlib.import_module", return_value=fake_module):
            jugg.main()

        self.assertEqual(jugglib.project_dir_override, "/manual/project")

    def test_serial_global_flag_sets_override_and_does_not_reach_subcommand(self):
        import jugg

        captured_args = []
        fake_module = types.SimpleNamespace(cmd_deploy=lambda args: captured_args.append(args))

        with patch.object(sys, "argv", ["jugg.py", "--serial", "emulator-5556", "deploy"]), \
             patch("importlib.import_module", return_value=fake_module):
            jugg.main()

        self.assertEqual(jugglib.device_serial_override, "emulator-5556")
        self.assertEqual(captured_args, [[]])

    def test_serial_global_flag_accepts_equals_form(self):
        import jugg

        fake_module = types.SimpleNamespace(cmd_status=lambda args: None)

        with patch.object(sys, "argv", ["jugg.py", "--serial=R58M123", "status"]), \
             patch("importlib.import_module", return_value=fake_module):
            jugg.main()

        self.assertEqual(jugglib.device_serial_override, "R58M123")

    def test_serial_global_flag_rejects_blank_value(self):
        import jugg

        with patch.object(sys, "argv", ["jugg.py", "--serial=  ", "status"]), \
             contextlib.redirect_stderr(io.StringIO()), \
             self.assertRaises(SystemExit) as cm:
            jugg.main()

        self.assertEqual(1, cm.exception.code)

    def test_runtime_global_flag_sets_explicit_runtime(self):
        import jugg

        fake_module = types.SimpleNamespace(cmd_status=lambda args: None)

        with patch.object(sys, "argv", ["jugg.py", "--runtime=standalone", "status"]), \
             patch("importlib.import_module", return_value=fake_module):
            jugg.main()

        self.assertEqual(jugglib.runtime_type_override, "standalone")

    def test_runtime_global_flag_rejects_unknown_value(self):
        import jugg

        with patch.object(sys, "argv", ["jugg.py", "--runtime=ci", "status"]), \
             contextlib.redirect_stderr(io.StringIO()), \
             self.assertRaises(SystemExit) as cm:
            jugg.main()

        self.assertEqual(1, cm.exception.code)


class JuggHelpTest(unittest.TestCase):

    def _run_main(self, argv):
        import io
        from contextlib import redirect_stderr, redirect_stdout
        import jugg

        stdout = io.StringIO()
        stderr = io.StringIO()
        with patch.object(sys, "argv", argv), \
             redirect_stdout(stdout), \
             redirect_stderr(stderr):
            try:
                jugg.main()
            except SystemExit as exc:
                return exc.code, stdout.getvalue(), stderr.getvalue()
        return 0, stdout.getvalue(), stderr.getvalue()

    def test_top_level_help_exits_zero(self):
        code, _, stderr = self._run_main(["jugg.py", "--help"])

        self.assertEqual(code, 0)
        self.assertIn("Usage: jugg", stderr)
        self.assertIn("jugg help <subcommand>", stderr)
        self.assertIn("--serial SERIAL", stderr)

    def test_help_subcommand_prints_options_without_importing_command(self):
        with patch("importlib.import_module") as mock_import:
            code, _, stderr = self._run_main(["jugg.py", "help", "instrument"])

        self.assertEqual(code, 0)
        mock_import.assert_not_called()
        self.assertIn("Usage: jugg", stderr)
        self.assertIn("instrument --source-path", stderr)
        self.assertIn("--source-path", stderr)
        self.assertIn("MCP: sourcePath", stderr)

    def test_subcommand_help_is_side_effect_free(self):
        with patch("importlib.import_module") as mock_import:
            code, _, stderr = self._run_main(["jugg.py", "compile", "--help"])

        self.assertEqual(code, 0)
        mock_import.assert_not_called()
        self.assertIn("Usage: jugg", stderr)
        self.assertIn("compile", stderr)

    def test_help_registry_covers_all_commands(self):
        import jugg
        from help_registry import COMMAND_HELP

        self.assertEqual(set(COMMAND_HELP.keys()), set(jugg.COMMANDS.keys()))

    def test_command_groups_cover_all_commands_without_duplicates(self):
        import jugg

        grouped_names = [
            name
            for _, names in jugg.COMMAND_GROUPS
            for name in names
        ]
        self.assertEqual(len(grouped_names), len(set(grouped_names)))
        self.assertEqual(set(grouped_names), set(jugg.COMMANDS.keys()))

    def test_top_level_help_lists_grouped_commands_before_global_options(self):
        code, _, stderr = self._run_main(["jugg.py", "--help"])

        self.assertEqual(code, 0)
        self.assertIn("Usage: jugg [global-options] <subcommand> [options]", stderr)
        sections = [
            "Build & Deploy:",
            "UI Inspection & Interaction:",
            "Device & Runtime:",
            "Setup & Utilities:",
            "Global options:",
        ]
        positions = [stderr.index(section) for section in sections]
        self.assertEqual(positions, sorted(positions))
        self.assertLess(stderr.index("  deploy "), stderr.index("  settings "))
        self.assertIn("--console=MODE", stderr)

    def test_init_is_not_a_public_command(self):
        code, _, stderr = self._run_main(["jugg.py", "init"])

        self.assertEqual(code, 1)
        self.assertIn("unknown subcommand 'init'", stderr)

    def test_device_command_help_includes_global_serial(self):
        code, _, stderr = self._run_main(["jugg.py", "help", "view-locate"])

        self.assertEqual(code, 0)
        self.assertIn("--serial <adbSerial>", stderr)


class DeviceSerialInjectionTest(unittest.TestCase):

    def tearDown(self):
        jugglib.set_device_serial_override("")

    def test_raw_call_injects_serial_into_device_tool(self):
        jugglib.set_device_serial_override("emulator-5556")

        with patch.object(jugglib, "http_post", return_value={}) as mock_post:
            jugglib.raw_call(12320, "view-locate", {"projectDir": "/proj"})

        request = json.loads(mock_post.call_args[0][1])
        self.assertEqual("emulator-5556", request["params"]["arguments"]["serial"])

    def test_raw_call_does_not_inject_serial_into_non_device_tool(self):
        jugglib.set_device_serial_override("emulator-5556")

        with patch.object(jugglib, "http_post", return_value={}) as mock_post:
            jugglib.raw_call(12320, "compile", {"projectDir": "/proj"})

        request = json.loads(mock_post.call_args[0][1])
        self.assertNotIn("serial", request["params"]["arguments"])

    def test_raw_call_keeps_explicit_serial(self):
        jugglib.set_device_serial_override("emulator-5556")

        with patch.object(jugglib, "http_post", return_value={}) as mock_post:
            jugglib.raw_call(12320, "deploy", {"projectDir": "/proj", "serial": "device-2"})

        request = json.loads(mock_post.call_args[0][1])
        self.assertEqual("device-2", request["params"]["arguments"]["serial"])

    def test_report_prepare_receives_device_serial_override(self):
        jugglib.set_device_serial_override("device-2")

        with patch.object(jugglib, "http_post", return_value={}) as http_post:
            jugglib.raw_call(12320, "report-prepare", {"projectDir": "/proj"})

        request = json.loads(http_post.call_args[0][1])
        self.assertEqual("device-2", request["params"]["arguments"]["serial"])


class StandaloneProjectRegistrationHeartbeatTest(unittest.TestCase):

    def tearDown(self):
        jugglib.reset_runtime_selection()

    def test_first_project_request_reports_slow_automatic_registration(self):
        project_dir = "/pending/project"
        jugglib._selected_project_dir = project_dir
        jugglib._selected_project_registered = False

        def delayed_post(*_args, **_kwargs):
            time.sleep(0.04)
            return {"result": {"structuredContent": {"status": "OK"}}}

        with patch.object(jugglib, "http_post", side_effect=delayed_post), \
             patch.object(jugglib, "_STANDALONE_STARTUP_HEARTBEAT_SECONDS", 0.01), \
             patch.object(jugglib, "_print_standalone_startup_heartbeat") as heartbeat:
            jugglib.raw_call(12320, "status", {"projectDir": project_dir})

        heartbeat.assert_called()
        self.assertTrue(jugglib._selected_project_registered)

    def test_invalid_first_project_request_remains_pending(self):
        project_dir = "/pending/project"
        jugglib._selected_project_dir = project_dir
        jugglib._selected_project_registered = False
        response = {
            "result": {
                "structuredContent": {
                    "status": "ERROR",
                    "errorCode": "INVALID_PARAMS",
                },
            },
        }

        with patch.object(jugglib, "http_post", return_value=response):
            jugglib.raw_call(12320, "status", {"projectDir": project_dir})

        self.assertFalse(jugglib._selected_project_registered)


class RecordSessionTest(unittest.TestCase):

    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        os.environ["JUGG_CACHE_DIR"] = self.tmp
        os.environ["JUGG_PORT_CACHE"] = os.path.join(self.tmp, "port")
        os.environ["JUGG_RECORD_SESSION"] = os.path.join(self.tmp, "record_session")

    def tearDown(self):
        import shutil
        shutil.rmtree(self.tmp, ignore_errors=True)

    def test_session_not_exists_initially(self):
        self.assertFalse(jugglib.record_session_exists())

    def test_save_and_read_session(self):
        jugglib.record_session_save("sess-abc-123")
        self.assertTrue(jugglib.record_session_exists())
        self.assertEqual(jugglib.record_session_read(), "sess-abc-123")

    def test_clear_session(self):
        jugglib.record_session_save("sess-to-delete")
        jugglib.record_session_clear()
        self.assertFalse(jugglib.record_session_exists())


class PrintKvTest(unittest.TestCase):

    def test_small_layout_is_visible_once_in_plain_and_json_output(self):
        layout = {"mode": "ui", "windows": [{"root": {
            "className": "TextView", "text": "登录🙂 <继续>", "bounds": [0, 0, 40, 20]
        }}]}
        structured = {"status": "OK", "message": "1 node", "data": {
            "file": "/tmp/layout.json", "contentBytes": 150, "layout": layout
        }, "artifacts": [{"type": "json", "path": "/tmp/layout.json"}]}
        for json_mode in (False, True):
            with self.subTest(json_mode=json_mode), \
                 patch.object(jugglib, "resolve_project_dir", return_value="/tmp/project"), \
                 patch.object(jugglib, "resolve_port", return_value=12320), \
                 patch.object(jugglib, "raw_call", return_value={"result": {
                     "content": [{"type": "text", "text": "1 node"}],
                     "structuredContent": structured
                 }}), contextlib.redirect_stdout(io.StringIO()) as output:
                jugglib.simple_call("layout-dump", json_mode=json_mode)
                text = output.getvalue()
                self.assertEqual(1, text.count("登录🙂 <继续>"))
                self.assertIn('"bounds":[0,0,40,20]', text)
                if json_mode:
                    self.assertEqual(layout, json.loads(text)["data"]["layout"])
                else:
                    line = next(line for line in text.splitlines() if line.startswith("layout: "))
                    self.assertEqual(layout, json.loads(line[len("layout: "):]))

    def _capture(self, structured):
        import io
        from contextlib import redirect_stdout
        buf = io.StringIO()
        with redirect_stdout(buf):
            jugglib.print_kv(structured)
        return buf.getvalue()

    def test_status_and_data(self):
        out = self._capture({"status": "OK", "data": {"file": "/tmp/shot.jpg"}})
        self.assertIn("status: OK", out)
        self.assertIn("file: /tmp/shot.jpg", out)

    def test_error_with_message(self):
        out = self._capture({"status": "ERROR", "message": "No device found"})
        self.assertIn("status: ERROR", out)
        self.assertIn("message: No device found", out)

    def test_nested_data_as_json(self):
        out = self._capture({"status": "OK", "data": {"items": [1, 2, 3]}})
        self.assertIn("items: [1, 2, 3]", out)


class NormalizeArgsTest(unittest.TestCase):
    """normalize_args converts kebab-case flags to camelCase; non-flags pass through."""

    def test_single_word_unchanged(self):
        self.assertEqual(jugglib.normalize_args(["--text"]), ["--text"])

    def test_kebab_to_camel(self):
        self.assertEqual(jugglib.normalize_args(["--include-gone"]), ["--includeGone"])
        self.assertEqual(jugglib.normalize_args(["--all-windows"]), ["--allWindows"])
        self.assertEqual(jugglib.normalize_args(["--resource-id"]), ["--resourceId"])
        self.assertEqual(jugglib.normalize_args(["--content-desc"]), ["--contentDesc"])
        self.assertEqual(jugglib.normalize_args(["--class-name"]), ["--className"])
        self.assertEqual(jugglib.normalize_args(["--x-percent"]), ["--xPercent"])
        self.assertEqual(jugglib.normalize_args(["--end-x-percent"]), ["--endXPercent"])
        self.assertEqual(jugglib.normalize_args(["--root-layout"]), ["--rootLayout"])

    def test_camel_unchanged(self):
        self.assertEqual(jugglib.normalize_args(["--includeGone"]), ["--includeGone"])
        self.assertEqual(jugglib.normalize_args(["--resourceId"]), ["--resourceId"])

    def test_non_flag_tokens_unchanged(self):
        self.assertEqual(jugglib.normalize_args(["btn_login", "value"]), ["btn_login", "value"])

    def test_mixed_args(self):
        result = jugglib.normalize_args(["--resource-id", "btn_login", "--include-gone"])
        self.assertEqual(result, ["--resourceId", "btn_login", "--includeGone"])

class NormalizeArgsRoundTripTest(unittest.TestCase):
    """Verify kebab-case input reaches the same MCP params as camelCase input."""

    def setUp(self):
        from cmd.cmd_tap import build_params as tap_build
        from cmd.cmd_layout_dump import build_params as dump_build
        from cmd.cmd_view_locate import build_params as locate_build
        from cmd.cmd_view_inspect import build_params as inspect_build
        from cmd.cmd_remote_command import build_params as remote_command_build
        self.tap = tap_build
        self.dump = dump_build
        self.locate = locate_build
        self.inspect = inspect_build
        self.remote_command = remote_command_build

    def _norm(self, args):
        return jugglib.normalize_args(args)

    def test_tap_kebab_resource_id(self):
        result = self.tap(self._norm(["--resource-id", "btn_ok"]))
        self.assertEqual(result["resourceId"], "btn_ok")

    def test_tap_kebab_content_desc(self):
        result = self.tap(self._norm(["--content-desc", "Close"]))
        self.assertEqual(result["contentDesc"], "Close")

    def test_tap_kebab_class_name(self):
        result = self.tap(self._norm(["--text", "Login", "--class-name", "Button"]))
        self.assertEqual(result["className"], "Button")

    def test_view_locate_kebab_selector_and_budget(self):
        result = self.locate(self._norm([
            "--class-name", "AvatarView",
            "--visible-only", "false",
            "--max-results", "5",
        ]))
        self.assertEqual(result["target"]["className"], "AvatarView")
        self.assertFalse(result["visibleOnly"])
        self.assertEqual(result["maxResults"], 5)

    def test_tap_kebab_x_percent(self):
        result = self.tap(self._norm(["--x-percent", "50", "--y-percent", "80"]))
        self.assertEqual(result["xPercent"], 50.0)
        self.assertEqual(result["yPercent"], 80.0)

    def test_tap_kebab_end_x_percent(self):
        result = self.tap(self._norm([
            "--x-percent", "50", "--y-percent", "50",
            "--end-x-percent", "50", "--end-y-percent", "20",
            "--action", "swipe",
        ]))
        self.assertEqual(result["endXPercent"], 50.0)
        self.assertEqual(result["endYPercent"], 20.0)

    def test_tap_requires_unit_for_absolute_coordinates(self):
        with self.assertRaises(SystemExit):
            self.tap(self._norm(["--x", "100", "--y", "200"]))

    def test_tap_rejects_unit_with_percent_coordinates(self):
        with self.assertRaises(SystemExit):
            self.tap(self._norm(["--x-percent", "50", "--y-percent", "80", "--unit", "dp"]))

    def test_tap_kebab_end_x(self):
        result = self.tap(self._norm([
            "--x", "100", "--y", "200", "--unit", "dp",
            "--end-x", "300", "--end-y", "400",
            "--action", "swipe",
        ]))
        self.assertEqual(result["unit"], "dp")
        self.assertEqual(result["endX"], 300.0)
        self.assertEqual(result["endY"], 400.0)

    def test_remote_command_kebab_timeout_seconds(self):
        result = self.remote_command(self._norm([
            "--command", "pwd",
            "--reason", "inspect remote workspace",
            "--timeout-seconds", "30",
        ]))
        self.assertEqual(result["command"], "pwd")
        self.assertEqual(result["reason"], "inspect remote workspace")
        self.assertEqual(result["timeoutSeconds"], 30)

    def test_dump_kebab_include_gone(self):
        result = self.dump(self._norm(["--include-gone"]))
        self.assertTrue(result["includeGone"])

    def test_dump_kebab_all_windows(self):
        result = self.dump(self._norm(["--all-windows"]))
        self.assertTrue(result["allWindows"])

    def test_dump_kebab_root_layout(self):
        result = self.dump(self._norm(["--root-layout", "content"]))
        self.assertEqual(result["rootLayout"], "content")

    def test_locate_kebab_resource_id(self):
        result = self.locate(self._norm(["--resource-id", "btn_confirm"]))
        self.assertEqual(result["target"]["resourceId"], "btn_confirm")

    def test_locate_kebab_content_desc(self):
        result = self.locate(self._norm(["--content-desc", "Back"]))
        self.assertEqual(result["target"]["contentDesc"], "Back")

    def test_inspect_kebab_resource_id(self):
        result = self.inspect(self._norm(["--resource-id", "btn_play", "getText()"]))
        self.assertEqual(result["target"]["resourceId"], "btn_play")

    def test_inspect_kebab_class_name(self):
        result = self.inspect(self._norm(["--text", "OK", "--class-name", "TextView", "getText()"]))
        self.assertEqual(result["target"]["className"], "TextView")


class CompileCallErrorDetailTest(unittest.TestCase):
    """compile_call should print data.detail when status is ERROR."""

    def setUp(self):
        self._original_if_compiling = jugglib.if_compiling
        jugglib.if_compiling = jugglib.IF_COMPILING_INTERRUPT

    def tearDown(self):
        jugglib.if_compiling = self._original_if_compiling

    def _run_compile_call(self, structured: dict):
        import io
        from contextlib import redirect_stderr
        from unittest.mock import patch, MagicMock

        buf = io.StringIO()
        with patch("jugglib.resolve_project_dir", return_value="/fake/project"), \
             patch("jugglib.resolve_port", return_value=12320), \
             patch("jugglib.raw_call", return_value={"result": {"structuredContent": structured}}), \
             redirect_stderr(buf):
            try:
                jugglib.compile_call("deploy", json_mode=False)
            except SystemExit:
                pass
        return buf.getvalue()

    def test_error_with_data_detail_is_printed(self):
        structured = {
            "status": "ERROR",
            "message": "deploy finished with status=failed.",
            "data": {"detail": "No connected device found (NO_DEVICE)"},
        }
        output = self._run_compile_call(structured)
        self.assertIn("No connected device found (NO_DEVICE)", output)

    def test_error_without_data_detail_still_works(self):
        structured = {
            "status": "ERROR",
            "message": "Unknown error occurred",
        }
        output = self._run_compile_call(structured)
        self.assertIn("Unknown error occurred", output)
        self.assertNotIn("detail:", output)

    def test_error_with_empty_data_detail_not_printed(self):
        structured = {
            "status": "ERROR",
            "message": "Some error",
            "data": {"detail": ""},
        }
        output = self._run_compile_call(structured)
        self.assertNotIn("detail:", output)


def _make_compile_response(data_status: str, data_message: str) -> dict:
    """Build a structuredContent dict simulating compile/get-compile-status response."""
    return {
        "status": "OK",
        "message": "compile executed successfully.",
        "data": {
            "status": data_status,
            "message": data_message,
            "jobId": "job-123",
            "pollIntervalSuggestedMs": 100,
        },
    }


def _make_poll_response(data_status: str, indicator_text: str = "") -> dict:
    """Build a structuredContent dict simulating get-compile-status response."""
    data = {
        "status": data_status,
        "message": "Compile succeeded.",
        "jobId": "job-123",
        "isCompileSuccess": True,
        "isDeploySuccess": False,
    }
    if indicator_text:
        data["indicator"] = {"text": indicator_text}
    return {
        "status": "OK",
        "message": "get-compile-status executed successfully.",
        "data": data,
    }


def _status_response(is_compiling: bool) -> dict:
    return {
        "result": {
            "structuredContent": {
                "status": "OK",
                "data": {"isCompiling": is_compiling},
            }
        }
    }


class TestCompileCallMessageOnSuccess(unittest.TestCase):
    """compile_call should print compile's own message on success, not the poll loop's message."""

    def setUp(self):
        self._original_if_compiling = jugglib.if_compiling
        jugglib.if_compiling = jugglib.IF_COMPILING_INTERRUPT

    def tearDown(self):
        jugglib.if_compiling = self._original_if_compiling

    def _run_compile_call(self, initial: dict, poll_final: dict) -> str:
        """Helper: patch dependencies, run compile_call, return captured stdout."""
        with \
            patch.object(jugglib, "resolve_project_dir", return_value="/proj"), \
            patch.object(jugglib, "resolve_port", return_value=12320), \
            patch.object(jugglib, "raw_call") as mock_raw_call:
            # First call: compile tool; subsequent calls: get-compile-status
            def side_effect(port, tool, params):
                if tool == "compile":
                    return {"result": {"structuredContent": initial}}
                return {"result": {"structuredContent": poll_final}}

            mock_raw_call.side_effect = side_effect

            captured = io.StringIO()
            with \
                patch("sys.stdout", captured), \
                patch("sys.stderr", new_callable=io.StringIO):
                jugglib.compile_call("compile")

        return captured.getvalue()

    def test_plain_mode_prints_start_progress_to_stderr(self):
        """Plain compile-like calls should print a start progress line before blocking work."""
        initial = _make_compile_response("success", "Compile succeeded immediately.")

        with \
            patch.object(jugglib, "resolve_project_dir", return_value="/proj"), \
            patch.object(jugglib, "resolve_port", return_value=12320), \
            patch.object(jugglib, "raw_call", return_value={"result": {"structuredContent": initial}}), \
            patch("sys.stderr", new_callable=io.StringIO) as stderr, \
            patch("sys.stdout", new_callable=io.StringIO):
            jugglib.compile_call("gradle-build", progress_msg="Running Gradle build")

        self.assertIn("Running Gradle build...", stderr.getvalue())
        self.assertNotIn("[Jugg]", stderr.getvalue())

    def test_json_mode_does_not_print_start_progress(self):
        """JSON mode keeps progress out of stderr/stdout result streams."""
        initial = _make_compile_response("success", "Compile succeeded immediately.")
        original_json_mode = jugglib.json_mode
        jugglib.json_mode = True

        try:
            with \
                patch.object(jugglib, "resolve_project_dir", return_value="/proj"), \
                patch.object(jugglib, "resolve_port", return_value=12320), \
                patch.object(jugglib, "raw_call", return_value={"result": {"structuredContent": initial}}), \
                patch("sys.stderr", new_callable=io.StringIO) as stderr, \
                patch("sys.stdout", new_callable=io.StringIO):
                jugglib.compile_call("gradle-build", progress_msg="Running Gradle build")
        finally:
            jugglib.json_mode = original_json_mode

        self.assertEqual("", stderr.getvalue())

    def test_keyboard_interrupt_exits_without_traceback(self):
        """Ctrl-C should be converted to a short message instead of an unhandled traceback."""
        with \
            patch.object(jugglib, "resolve_project_dir", return_value="/proj"), \
            patch.object(jugglib, "resolve_port", return_value=12320), \
            patch.object(jugglib, "raw_call", side_effect=KeyboardInterrupt), \
            patch("sys.stderr", new_callable=io.StringIO) as stderr:
            with self.assertRaises(SystemExit) as cm:
                jugglib.compile_call("gradle-build", progress_msg="Running Gradle build")

        self.assertEqual(130, cm.exception.code)
        output = stderr.getvalue()
        self.assertIn("Interrupted by user.", output)
        self.assertNotIn("Traceback", output)

    def test_success_message_comes_from_compile_not_poll(self):
        """On success, message must be from the compile response, not get-compile-status."""
        initial = _make_compile_response("running", "Compile started.")
        final_poll = _make_poll_response("success")

        output = self._run_compile_call(initial, final_poll)

        # Should NOT contain the poll loop's boilerplate message
        self.assertNotIn("get-compile-status executed successfully", output)

    def test_success_prints_compile_data_message(self):
        """On success, data.message from the final compile status is printed."""
        initial = _make_compile_response("running", "Compile started.")
        final_poll = _make_poll_response("success")

        output = self._run_compile_call(initial, final_poll)

        self.assertIn("Compile succeeded.", output)

    def test_already_final_on_first_response_uses_data_message(self):
        """When compile returns final status immediately (no polling needed), message is correct."""
        initial = _make_compile_response("success", "Compile succeeded immediately.")
        # poll should not be called, but provide a wrong response just in case
        wrong_poll = _make_poll_response("success")
        wrong_poll["message"] = "get-compile-status executed successfully."

        output = self._run_compile_call(initial, wrong_poll)

        self.assertNotIn("get-compile-status executed successfully", output)
        self.assertIn("Compile succeeded immediately.", output)

    def test_compile_success_hides_compile_and_deploy_result(self):
        """Human-readable compile output should not print isCompileSuccess or isDeploySuccess."""
        initial = _make_compile_response("running", "Compile started.")
        final_poll = _make_poll_response("success")

        output = self._run_compile_call(initial, final_poll)

        self.assertNotIn("isCompileSuccess", output)
        self.assertNotIn("isDeploySuccess", output)


class TestCompileCallMessageOnFailure(unittest.TestCase):
    """compile_call should print compile/deploy result flags on failure (except for compile-only command)."""

    def setUp(self):
        self._original_if_compiling = jugglib.if_compiling
        jugglib.if_compiling = jugglib.IF_COMPILING_INTERRUPT

    def tearDown(self):
        jugglib.if_compiling = self._original_if_compiling

    def test_failure_prints_compile_and_deploy_result(self):
        structured = {
            "status": "ERROR",
            "message": "deploy failed.",
            "data": {
                "status": "failed",
                "message": "deploy failed.",
                "jobId": "job-123",
                "isCompileSuccess": True,
                "isDeploySuccess": False,
                "detail": "No device found. Stop deploying.",
                "logPath": "build/jugg/log/compile_latest.log",
            },
        }

        with \
            patch.object(jugglib, "resolve_project_dir", return_value="/proj"), \
            patch.object(jugglib, "resolve_port", return_value=12320), \
            patch.object(jugglib, "raw_call", return_value={"result": {"structuredContent": structured}}):
            captured = io.StringIO()
            with patch("sys.stderr", captured):
                with self.assertRaises(SystemExit):
                    jugglib.compile_call("deploy")

        output = captured.getvalue()
        self.assertIn("isCompileSuccess: true", output)
        self.assertIn("isDeploySuccess: false", output)

    def test_failure_prefers_data_message(self):
        structured = {
            "status": "ERROR",
            "message": "deploy failed. Reason: deploy failed.",
            "data": {
                "status": "failed",
                "message": "No device found. Stop deploying.",
                "jobId": "job-123",
                "isCompileSuccess": True,
                "isDeploySuccess": False,
                "detail": "No device found. Stop deploying.",
                "logPath": "build/jugg/log/compile_latest.log",
            },
        }

        with \
            patch.object(jugglib, "resolve_project_dir", return_value="/proj"), \
            patch.object(jugglib, "resolve_port", return_value=12320), \
            patch.object(jugglib, "raw_call", return_value={"result": {"structuredContent": structured}}):
            captured = io.StringIO()
            with patch("sys.stderr", captured):
                with self.assertRaises(SystemExit):
                    jugglib.compile_call("deploy")

        output = captured.getvalue()
        self.assertIn("message: No device found. Stop deploying.", output)
        self.assertNotIn("message: deploy failed. Reason: deploy failed.", output)

    def test_compile_failure_hides_deploy_result(self):
        structured = {
            "status": "ERROR",
            "message": "compile failed.",
            "data": {
                "status": "failed",
                "message": "compile failed.",
                "jobId": "job-123",
                "isCompileSuccess": False,
                "isDeploySuccess": False,
                "detail": "Compilation failed.",
                "logPath": "build/jugg/log/compile_latest.log",
            },
        }

        with \
            patch.object(jugglib, "resolve_project_dir", return_value="/proj"), \
            patch.object(jugglib, "resolve_port", return_value=12320), \
            patch.object(jugglib, "raw_call", return_value={"result": {"structuredContent": structured}}):
            captured = io.StringIO()
            with patch("sys.stderr", captured):
                with self.assertRaises(SystemExit):
                    jugglib.compile_call("compile")

        output = captured.getvalue()
        self.assertNotIn("isCompileSuccess", output)
        self.assertNotIn("isDeploySuccess", output)

    def test_gradle_build_failure_prints_detail(self):
        structured = {
            "status": "ERROR",
            "message": "gradle-build failed.",
            "data": {
                "status": "failed",
                "message": "Compile project failed, please check the error message.",
                "jobId": "job-123",
                "isCompileSuccess": False,
                "isDeploySuccess": False,
                "detail": "\n".join([
                    "[Jugg] Found error in logs:",
                    "e: java.lang.IllegalAccessError: superclass access check failed",
                    "> Task :library1:kaptGenerateStubsDebugKotlin FAILED",
                ]),
                "logPath": "build/jugg/log/compile_latest.log",
            },
        }

        with \
            patch.object(jugglib, "resolve_project_dir", return_value="/proj"), \
            patch.object(jugglib, "resolve_port", return_value=12320), \
            patch.object(jugglib, "raw_call", return_value={"result": {"structuredContent": structured}}):
            captured = io.StringIO()
            with patch("sys.stderr", captured):
                with self.assertRaises(SystemExit):
                    jugglib.compile_call("gradle-build")

        output = captured.getvalue()
        self.assertIn("detail:", output)
        self.assertIn("[Jugg] Found error in logs:", output)
        self.assertIn("java.lang.IllegalAccessError", output)
        self.assertIn("> Task :library1:kaptGenerateStubsDebugKotlin FAILED", output)


class TestCompileIdleWait(unittest.TestCase):
    """compile_call should wait for status.isCompiling=false before triggering compile-like tools."""

    def setUp(self):
        self._original_if_compiling = jugglib.if_compiling

    def tearDown(self):
        jugglib.if_compiling = self._original_if_compiling

    def test_wait_mode_polls_status_until_idle_before_compile(self):
        jugglib.if_compiling = "wait"
        initial = _make_compile_response("success", "Compile succeeded immediately.")
        status_busy = _status_response(True)
        status_idle = _status_response(False)

        with \
            patch.object(jugglib, "resolve_project_dir", return_value="/proj"), \
            patch.object(jugglib, "resolve_port", return_value=12320), \
            patch.object(jugglib, "raw_call") as mock_raw_call, \
            patch.object(jugglib.time, "sleep") as mock_sleep, \
            patch("sys.stderr", new_callable=io.StringIO), \
            patch("sys.stdout", new_callable=io.StringIO):
            mock_raw_call.side_effect = [
                status_busy,
                status_busy,
                status_idle,
                {"result": {"structuredContent": initial}},
            ]

            jugglib.compile_call("compile")

        self.assertEqual(
            [
                ("status", {"projectDir": "/proj", "refreshChanges": False}),
                ("status", {"projectDir": "/proj", "refreshChanges": False}),
                ("status", {"projectDir": "/proj", "refreshChanges": False}),
                ("compile", {"projectDir": "/proj"}),
            ],
            [(call[0][1], call[0][2]) for call in mock_raw_call.call_args_list],
        )
        mock_sleep.assert_called_with(5.0)

    def test_interrupt_mode_skips_status_poll(self):
        jugglib.if_compiling = "interrupt"
        initial = _make_compile_response("success", "Compile succeeded immediately.")

        with \
            patch.object(jugglib, "resolve_project_dir", return_value="/proj"), \
            patch.object(jugglib, "resolve_port", return_value=12320), \
            patch.object(jugglib, "raw_call", return_value={"result": {"structuredContent": initial}}) as mock_raw_call, \
            patch("sys.stderr", new_callable=io.StringIO), \
            patch("sys.stdout", new_callable=io.StringIO):
            jugglib.compile_call("compile")

        mock_raw_call.assert_called_once_with(12320, "compile", {"projectDir": "/proj"})

    def test_wait_mode_uses_single_status_when_already_idle(self):
        jugglib.if_compiling = "wait"
        initial = _make_compile_response("success", "Compile succeeded immediately.")
        status_idle = _status_response(False)

        with \
            patch.object(jugglib, "resolve_project_dir", return_value="/proj"), \
            patch.object(jugglib, "resolve_port", return_value=12320), \
            patch.object(jugglib, "raw_call") as mock_raw_call, \
            patch("sys.stderr", new_callable=io.StringIO), \
            patch("sys.stdout", new_callable=io.StringIO):
            mock_raw_call.side_effect = [
                status_idle,
                {"result": {"structuredContent": initial}},
            ]
            jugglib.compile_call("compile")

        self.assertEqual(
            [
                ("status", {"projectDir": "/proj", "refreshChanges": False}),
                ("compile", {"projectDir": "/proj"}),
            ],
            [(call[0][1], call[0][2]) for call in mock_raw_call.call_args_list],
        )

    def test_on_waiting_not_called_when_already_idle(self):
        with patch.object(jugglib, "_fetch_is_compiling", return_value=False) as mock_fetch:
            on_waiting = Mock()
            jugglib.wait_for_compile_idle(12320, "/proj", on_waiting=on_waiting)

        mock_fetch.assert_called_once_with(12320, "/proj")
        on_waiting.assert_not_called()

    def test_on_waiting_called_only_after_compiling_detected(self):
        with patch.object(jugglib, "_fetch_is_compiling", side_effect=[True, False]) as mock_fetch:
            on_waiting = Mock()
            jugglib.wait_for_compile_idle(12320, "/proj", on_waiting=on_waiting)

        self.assertEqual(2, mock_fetch.call_count)
        on_waiting.assert_called_once()

    def test_wait_mode_prints_existing_compile_heartbeat_after_interval(self):
        fetch_results = [True, True, True, True, False]
        monotonic_values = [0.0, 10.0, 29.0, 30.0]

        with \
            patch.object(jugglib, "_fetch_is_compiling", side_effect=fetch_results), \
            patch.object(jugglib.time, "sleep"), \
            patch.object(jugglib.time, "monotonic", side_effect=monotonic_values), \
            patch("sys.stderr", new_callable=io.StringIO) as stderr:
            jugglib.wait_for_compile_idle(12320, "/proj")

        output = stderr.getvalue()
        self.assertEqual(1, output.count("waiting for previous compile..."))
        self.assertNotIn("[Jugg]", output)


class TestPollCompileWaitTimeout(unittest.TestCase):
    """poll_compile should call get-compile-status immediately with waitTimeoutMs."""

    def test_poll_compile_calls_get_status_with_wait_timeout(self):
        initial = _make_compile_response("running", "Compile started.")
        final = _make_poll_response("success")

        with \
            patch.object(jugglib, "raw_call", return_value={"result": {"structuredContent": final}}) as mock_raw_call, \
            patch.object(jugglib.time, "sleep") as mock_sleep:
            structured = jugglib.poll_compile(12320, "/proj", initial)

        self.assertEqual("success", structured.get("data", {}).get("status"))
        mock_raw_call.assert_called_once_with(
            12320,
            "get-compile-status",
            {"projectDir": "/proj", "jobId": "job-123", "waitTimeoutMs": 5000},
        )
        mock_sleep.assert_not_called()

    def test_poll_compile_prints_running_indicator_to_stderr(self):
        initial = _make_compile_response("running", "Compile started.")
        running = _make_poll_response("running", "Compiling files (3/12)...")
        final = _make_poll_response("success")

        with \
            patch.object(jugglib, "raw_call", side_effect=[ \
                {"result": {"structuredContent": running}}, \
                {"result": {"structuredContent": final}}, \
            ]), \
            patch("sys.stderr", new_callable=io.StringIO) as stderr:
            structured = jugglib.poll_compile(12320, "/proj", initial)

        self.assertEqual("success", structured.get("data", {}).get("status"))
        self.assertIn("Compiling files (3/12)...", stderr.getvalue())
        self.assertNotIn("[Jugg]", stderr.getvalue())

    def test_poll_compile_throttles_repeated_plain_indicator_output(self):
        initial = _make_compile_response("running", "Compile started.")
        running = _make_poll_response("running", "Compiling files (3/12)...")
        final = _make_poll_response("success")

        with \
            patch.object(jugglib, "raw_call", side_effect=[ \
                {"result": {"structuredContent": running}}, \
                {"result": {"structuredContent": running}}, \
                {"result": {"structuredContent": running}}, \
                {"result": {"structuredContent": final}}, \
            ]), \
            patch.object(jugglib.time, "monotonic", side_effect=[0.0, 10.0, 29.0]), \
            patch("sys.stderr", new_callable=io.StringIO) as stderr:
            jugglib.poll_compile(12320, "/proj", initial)

        output = stderr.getvalue()
        self.assertEqual(1, output.count("Compiling files (3/12)..."))
        self.assertNotIn("[Jugg]", output)

    def test_poll_compile_updates_rich_spinner_label_without_printing_indicator(self):
        original_spinner_enabled = jugglib.spinner_enabled
        jugglib.spinner_enabled = True
        initial = _make_compile_response("running", "Compile started.")
        running = _make_poll_response("running", "Configured :common:router:arouter-api...")
        final = _make_poll_response("success")
        spinner_label = ["Running Gradle build"]

        try:
            with \
                patch.object(jugglib, "raw_call", side_effect=[ \
                    {"result": {"structuredContent": running}}, \
                    {"result": {"structuredContent": final}}, \
                ]), \
                patch("sys.stderr", new_callable=io.StringIO) as stderr:
                jugglib.poll_compile(12320, "/proj", initial, progress_label=spinner_label)
        finally:
            jugglib.spinner_enabled = original_spinner_enabled

        self.assertEqual("Configured :common:router:arouter-api...", spinner_label[0])
        self.assertEqual("", stderr.getvalue())

    def test_poll_compile_does_not_print_running_indicator_in_json_mode(self):
        original_json_mode = jugglib.json_mode
        jugglib.json_mode = True
        initial = _make_compile_response("running", "Compile started.")
        running = _make_poll_response("running", "Compiling files (3/12)...")
        final = _make_poll_response("success")

        try:
            with \
                patch.object(jugglib, "raw_call", side_effect=[ \
                    {"result": {"structuredContent": running}}, \
                    {"result": {"structuredContent": final}}, \
                ]), \
                patch("sys.stderr", new_callable=io.StringIO) as stderr:
                jugglib.poll_compile(12320, "/proj", initial)
        finally:
            jugglib.json_mode = original_json_mode

        self.assertEqual("", stderr.getvalue())

    def test_poll_compile_applies_initial_running_indicator_immediately(self):
        original_spinner_enabled = jugglib.spinner_enabled
        jugglib.spinner_enabled = True
        initial = _make_compile_response("running", "Compile started.")
        initial["data"]["indicator"] = {"text": "Start gradle compiling..."}
        final = _make_poll_response("success")
        spinner_label = ["Deploying"]
        observed_before_poll = []

        def fake_raw_call(_port, _tool, _params):
            observed_before_poll.append(spinner_label[0])
            return {"result": {"structuredContent": final}}

        try:
            with patch.object(jugglib, "raw_call", side_effect=fake_raw_call):
                jugglib.poll_compile(12320, "/proj", initial, progress_label=spinner_label)
        finally:
            jugglib.spinner_enabled = original_spinner_enabled

        self.assertEqual(["Start gradle compiling..."], observed_before_poll)

    def test_raw_call_sends_short_soft_timeout_meta_for_compile_triggers(self):
        captured_bodies = []

        def fake_http_post(_port, body, timeout=120):
            captured_bodies.append(json.loads(body))
            return {"result": {"structuredContent": {"status": "OK", "data": {}}}}

        with patch.object(jugglib, "http_post", side_effect=fake_http_post):
            jugglib.raw_call(12320, "deploy", {"projectDir": "/proj"})
            jugglib.raw_call(12320, "status", {"projectDir": "/proj"})

        self.assertEqual(2, len(captured_bodies))
        deploy_params = captured_bodies[0]["params"]
        status_params = captured_bodies[1]["params"]
        self.assertEqual(
            {"softTimeoutMs": jugglib.COMPILE_TRIGGER_SOFT_TIMEOUT_MS},
            deploy_params.get("_meta"),
        )
        self.assertNotIn("_meta", status_params)


class TestSpinnerRendering(unittest.TestCase):
    """Spinner rendering should clear stale characters when labels shrink."""

    def test_spinner_pads_shorter_label_frame(self):
        original_spinner_enabled = jugglib.spinner_enabled
        jugglib.spinner_enabled = True
        stop_event = Mock()
        stop_event.is_set.side_effect = [False, False, True]
        label = ["Executed :jooxlivelib:createFullJarDebug...(run 3min)"]
        writes = []

        def fake_sleep(_seconds):
            label[0] = "Executed :jooxlivelib:createFullJarDebug..."

        try:
            with \
                patch("sys.stderr.isatty", return_value=True), \
                patch("sys.stderr.write", side_effect=lambda text: writes.append(text)), \
                patch("sys.stderr.flush"), \
                patch.object(jugglib.time, "sleep", side_effect=fake_sleep):
                jugglib._run_spinner(stop_event, label)
        finally:
            jugglib.spinner_enabled = original_spinner_enabled

        self.assertGreaterEqual(len(writes), 2)
        self.assertNotIn("......", writes[0])
        self.assertNotIn("......", writes[1])
        self.assertNotIn("min)...", writes[0])
        self.assertTrue(writes[1].endswith(" " * len("(run 3min)")))

    def test_spinner_appends_ellipsis_only_when_missing(self):
        original_spinner_enabled = jugglib.spinner_enabled
        jugglib.spinner_enabled = True
        stop_event = Mock()
        stop_event.is_set.side_effect = [False, False, True]
        label = ["Deploying"]
        writes = []

        def fake_sleep(_seconds):
            label[0] = "Start gradle compiling..."

        try:
            with \
                patch("sys.stderr.isatty", return_value=True), \
                patch("sys.stderr.write", side_effect=lambda text: writes.append(text)), \
                patch("sys.stderr.flush"), \
                patch.object(jugglib.time, "sleep", side_effect=fake_sleep):
                jugglib._run_spinner(stop_event, label)
        finally:
            jugglib.spinner_enabled = original_spinner_enabled

        self.assertIn("Deploying...", writes[0])
        self.assertIn("Start gradle compiling...", writes[1])
        self.assertNotIn("Start gradle compiling......", writes[1])


class TestTargetDevicesCliOutput(unittest.TestCase):
    """CLI plain output should surface targetDevices for deploy/gradle/device calls."""

    def test_compile_call_prints_target_devices_on_deploy_success_and_failure(self):
        devices = [{"serial": "emulator-5554", "name": "Pixel_6 [emulator-5554]", "api": 35}]
        success_resp = {
            "result": {
                "structuredContent": {
                    "status": "OK",
                    "message": "deploy executed successfully.",
                    "data": {
                        "status": "success",
                        "isFinal": True,
                        "isCompileSuccess": True,
                        "isDeploySuccess": True,
                        "targetDevices": devices,
                        "logPath": "/tmp/compile_latest.log",
                    },
                }
            }
        }
        stdout = io.StringIO()
        with patch.object(jugglib, "resolve_project_dir", return_value="/proj"), \
             patch.object(jugglib, "resolve_port", return_value=12320), \
             patch.object(jugglib, "wait_for_compile_idle"), \
             patch.object(jugglib, "raw_call", return_value=success_resp), \
             contextlib.redirect_stdout(stdout):
            jugglib.compile_call("deploy", json_mode=False)

        self.assertIn(
            f"targetDevices: {json.dumps(devices, ensure_ascii=False)}",
            stdout.getvalue(),
        )

        failed_resp = {
            "result": {
                "structuredContent": {
                    "status": "ERROR",
                    "message": "deploy failed.",
                    "data": {
                        "status": "failed",
                        "isFinal": True,
                        "isCompileSuccess": True,
                        "isDeploySuccess": False,
                        "targetDevices": devices,
                        "logPath": "/tmp/compile_latest.log",
                    },
                }
            }
        }
        stderr = io.StringIO()
        with patch.object(jugglib, "resolve_project_dir", return_value="/proj"), \
             patch.object(jugglib, "resolve_port", return_value=12320), \
             patch.object(jugglib, "wait_for_compile_idle"), \
             patch.object(jugglib, "raw_call", return_value=failed_resp), \
             contextlib.redirect_stderr(stderr):
            with self.assertRaises(SystemExit) as ctx:
                jugglib.compile_call("deploy", json_mode=False)
        self.assertEqual(1, ctx.exception.code)
        self.assertIn(
            f"targetDevices: {json.dumps(devices, ensure_ascii=False)}",
            stderr.getvalue(),
        )

    def test_simple_call_prints_target_devices_on_error(self):
        devices = [{"serial": "RF8M82H39HD", "name": "samsung-sm_n9750", "api": 31}]
        err_resp = {
            "result": {
                "structuredContent": {
                    "status": "ERROR",
                    "message": "tap failed.",
                    "data": {"targetDevices": devices},
                }
            }
        }
        stderr = io.StringIO()
        with patch.object(jugglib, "resolve_project_dir", return_value="/proj"), \
             patch.object(jugglib, "resolve_port", return_value=12320), \
             patch.object(jugglib, "raw_call", return_value=err_resp), \
             contextlib.redirect_stderr(stderr):
            with self.assertRaises(SystemExit) as ctx:
                jugglib.simple_call("tap", json_mode=False)
        self.assertEqual(1, ctx.exception.code)
        self.assertIn(
            f"targetDevices: {json.dumps(devices, ensure_ascii=False)}",
            stderr.getvalue(),
        )


if __name__ == "__main__":
    unittest.main()
