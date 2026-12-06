"""Tests for CLI isolated configuration (--config / JUGG_CONFIG)."""

import contextlib
import io
import json
import os
import subprocess
import sys
import tempfile
import types
import unittest
from pathlib import Path
from unittest.mock import patch

SCRIPTS_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "scripts")
sys.path.insert(0, SCRIPTS_DIR)
sys.path.insert(0, os.path.join(SCRIPTS_DIR, "py"))

import jugg
import jugglib
from cmd import cmd_stop
from jugg_paths import global_root


class CliConfigIsolationTest(unittest.TestCase):

    def tearDown(self):
        jugglib.reset_config()
        jugglib.reset_runtime_selection()
        jugglib.set_project_dir_override("")
        jugglib.set_device_serial_override("")
        jugglib.set_runtime_type_override("")
        jugglib.json_mode = False
        jugglib.spinner_enabled = False

    def _write_config(self, directory: Path, payload: dict, name: str = "jugg-config.json") -> Path:
        config_path = directory / name
        config_path.write_text(json.dumps(payload), encoding="utf-8")
        return config_path

    def test_load_config_derives_cache_and_lease_dirs_and_resolves_relative_paths(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            cfg_path = self._write_config(
                root,
                {
                    "juggRootDir": "./isolated-root",
                    "portRange": [13320, 13329],
                    "launcher": "./bin/jugg-standalone",
                    "runtime": "standalone",
                },
            )

            cfg = jugglib.load_config(cfg_path)
            expected_root = (root / "isolated-root").resolve()
            self.assertEqual(expected_root, cfg.jugg_root_dir)
            self.assertEqual((13320, 13329), cfg.port_range)
            self.assertEqual(expected_root / "cache", cfg.cache_dir)
            self.assertEqual(expected_root / "instances", cfg.process_lease_dir)
            self.assertEqual((root / "bin" / "jugg-standalone").resolve(), cfg.launcher)
            self.assertEqual("standalone", cfg.runtime)

            # Verify helpers honor loaded config ahead of ambient env vars.
            with patch.dict(
                os.environ,
                {
                    "JUGG_CACHE_DIR": str(root / "ambient-cache"),
                    "JUGG_PORT_CACHE": str(root / "ambient-port"),
                    "JUGG_STANDALONE_LAUNCHER": str(root / "ambient-launcher"),
                    "JUGG_STANDALONE_LAUNCH_LOCK": str(root / "ambient-lock"),
                },
                clear=False,
            ):
                self.assertEqual(expected_root, global_root())
                self.assertEqual(expected_root / "cache", jugglib._cache_dir())
                self.assertEqual(expected_root / "cache" / "port", jugglib._port_cache_path())
                self.assertEqual((root / "bin" / "jugg-standalone").resolve(), jugglib._standalone_launcher_path())
                self.assertEqual(
                    expected_root / "locks" / "standalone.launch.lock",
                    jugglib._standalone_launch_lock_path("/any"),
                )
                self.assertEqual(range(13320, 13330), jugglib._port_range())
                self.assertEqual("13320-13329", jugglib._port_range_label())

    def test_port_range_formats_and_custom_scanning(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            cases = [
                (13325, (13325, 13325), "13325"),
                ("13326", (13326, 13326), "13326"),
                ("13320-13322", (13320, 13322), "13320-13322"),
                ([13330, 13332], (13330, 13332), "13330-13332"),
            ]
            for raw, expected_bounds, expected_label in cases:
                with self.subTest(raw=raw):
                    cfg_path = self._write_config(root, {"portRange": raw})
                    cfg = jugglib.load_config(cfg_path)
                    self.assertEqual(expected_bounds, cfg.port_range)
                    self.assertEqual(expected_label, jugglib._port_range_label())

            # Verify discover_runtime_endpoints scans only the configured port range.
            scanned_ports = []

            def fake_scan(ports):
                port_list = list(ports)
                scanned_ports.extend(port_list)
                return {p: jugglib.PortProbeResult(False, "connection refused", False) for p in port_list}

            with patch.object(jugglib, "_scan_ports", side_effect=fake_scan), \
                 patch.object(jugglib, "read_port_cache", return_value=""):
                jugglib.discover_runtime_endpoints()

            self.assertEqual([13330, 13331, 13332], scanned_ports)

            # Verify port probe failure message reports configured range.
            stderr = io.StringIO()
            with contextlib.redirect_stderr(stderr):
                jugglib._print_port_probe_failure({})
            self.assertIn("ports 13330-13332", stderr.getvalue())
            self.assertIn("13330:", stderr.getvalue())
            self.assertNotIn("12320", stderr.getvalue())

    def test_launch_standalone_and_stop_propagate_env_without_mutating_host_env(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            isolated_root = root / "iso-root"
            custom_lease = root / "custom-leases"
            launcher = root / "jugg-standalone"
            launcher.write_text("#!/bin/sh\n", encoding="utf-8")
            project_dir = root / "demo-project"
            project_dir.mkdir()

            cfg_path = self._write_config(
                root,
                {
                    "juggRootDir": str(isolated_root),
                    "portRange": [13420, 13429],
                    "launcher": str(launcher),
                    "processLeaseDir": str(custom_lease),
                },
            )
            jugglib.load_config(cfg_path)

            original_root_env = os.environ.get("JUGG_ROOT_DIR")
            original_port_env = os.environ.get("JUGG_MCP_PORT_RANGE")
            original_lease_env = os.environ.get("JUGG_PROCESS_LEASE_DIR")

            with patch.object(jugglib.subprocess, "Popen", return_value=object()) as mock_popen:
                jugglib.launch_standalone(str(project_dir))

            launch_env = mock_popen.call_args[1]["env"]
            self.assertEqual(str(isolated_root), launch_env["JUGG_ROOT_DIR"])
            self.assertEqual("13420-13429", launch_env["JUGG_MCP_PORT_RANGE"])
            self.assertEqual(str(custom_lease), launch_env["JUGG_PROCESS_LEASE_DIR"])

            completed = subprocess.CompletedProcess([], 0, "No Jugg standalone Runtime is running.\n", "")
            stdout = io.StringIO()
            with patch.object(cmd_stop.subprocess, "run", return_value=completed) as mock_run, \
                 contextlib.redirect_stdout(stdout):
                cmd_stop.cmd_stop([])

            stop_env = mock_run.call_args[1]["env"]
            self.assertEqual(str(isolated_root), stop_env["JUGG_ROOT_DIR"])
            self.assertEqual("13420-13429", stop_env["JUGG_MCP_PORT_RANGE"])
            self.assertEqual(str(custom_lease), stop_env["JUGG_PROCESS_LEASE_DIR"])

            # Host process environment must remain untouched.
            self.assertEqual(original_root_env, os.environ.get("JUGG_ROOT_DIR"))
            self.assertEqual(original_port_env, os.environ.get("JUGG_MCP_PORT_RANGE"))
            self.assertEqual(original_lease_env, os.environ.get("JUGG_PROCESS_LEASE_DIR"))

    def test_jugg_main_supports_config_flag_env_and_runtime_override_precedence(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            isolated_root = root / "e2e-root"
            cfg_path = self._write_config(
                root,
                {
                    "juggRootDir": str(isolated_root),
                    "portRange": [13520, 13525],
                    "runtime": "standalone",
                },
            )
            seen = []

            def fake_status(_args):
                seen.append((jugglib.runtime_type_override, jugglib._port_range_label(), global_root()))

            fake_module = types.SimpleNamespace(cmd_status=fake_status)

            # 1. --config <path> applies config runtime and portRange.
            with patch.object(sys, "argv", ["jugg.py", "--config", str(cfg_path), "status"]), \
                 patch("importlib.import_module", return_value=fake_module):
                jugg.main()
            self.assertEqual([("standalone", "13520-13525", isolated_root)], seen)

            # 2. Explicit --runtime overrides config's runtime.
            seen.clear()
            with patch.object(sys, "argv", ["jugg.py", f"--config={cfg_path}", "--runtime=idea", "status"]), \
                 patch("importlib.import_module", return_value=fake_module):
                jugg.main()
            self.assertEqual([("idea", "13520-13525", isolated_root)], seen)

            # 3. JUGG_CONFIG env var is used when --config flag is omitted.
            seen.clear()
            with patch.dict(os.environ, {"JUGG_CONFIG": str(cfg_path)}, clear=False), \
                 patch.object(sys, "argv", ["jugg.py", "status"]), \
                 patch("importlib.import_module", return_value=fake_module):
                jugg.main()
            self.assertEqual([("standalone", "13520-13525", isolated_root)], seen)

    def test_invalid_configs_fail_fast_with_exit_code_1(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            missing = root / "does-not-exist.json"
            bad_json = root / "bad.json"
            bad_json.write_text("{not valid json", encoding="utf-8")

            invalid_payloads = [
                ("non_object", "[]"),
                ("unknown_key", json.dumps({"unknownField": 1})),
                ("inverted_port_range", json.dumps({"portRange": [13329, 13320]})),
                ("out_of_range_port", json.dumps({"portRange": 70000})),
                ("bool_port", json.dumps({"portRange": True})),
                ("bad_port_str", json.dumps({"portRange": "13320-abc"})),
                ("bad_runtime", json.dumps({"runtime": "ci"})),
                ("blank_root", json.dumps({"juggRootDir": "   "})),
            ]
            test_files = [("missing", missing), ("bad_json", bad_json)]
            for name, content in invalid_payloads:
                path = root / f"{name}.json"
                path.write_text(content, encoding="utf-8")
                test_files.append((name, path))

            for label, path in test_files:
                with self.subTest(case=label):
                    stderr = io.StringIO()
                    with patch.object(sys, "argv", ["jugg.py", "--config", str(path), "status"]), \
                         contextlib.redirect_stderr(stderr), \
                         self.assertRaises(SystemExit) as raised:
                        jugg.main()
                    self.assertEqual(1, raised.exception.code)
                    self.assertIn("failed to load config", stderr.getvalue())

    def test_malformed_port_range_env_exits_cleanly_without_traceback(self):
        for bad_env in ("abc", "0", "70000", "13329-13320", "13320-13325-13329"):
            with self.subTest(JUGG_MCP_PORT_RANGE=bad_env):
                stderr = io.StringIO()
                with patch.dict(os.environ, {"JUGG_MCP_PORT_RANGE": bad_env}, clear=False), \
                     patch.object(sys, "argv", ["jugg.py", "status"]), \
                     contextlib.redirect_stderr(stderr), \
                     self.assertRaises(SystemExit) as raised:
                    jugg.main()
                self.assertEqual(1, raised.exception.code)
                self.assertIn("invalid JUGG_MCP_PORT_RANGE", stderr.getvalue())
                self.assertNotIn("Traceback", stderr.getvalue())


if __name__ == "__main__":
    unittest.main()
