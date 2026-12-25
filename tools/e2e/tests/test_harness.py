"""Unit and real-process smoke tests for the Jugg Standalone CLI E2E harness."""

from __future__ import annotations

import hashlib
import io
import json
import os
from pathlib import Path
import shutil
import signal
import socket
import tempfile
import threading
import unittest
from unittest import mock
from unittest.suite import _ErrorHolder
import urllib.error
import urllib.request
import uuid
import xml.etree.ElementTree as ET
import zipfile

from tools.e2e.harness.artifacts import ArtifactCollector
from tools.e2e.harness.case_spec import E2eTestCase, IncrementalCaseSpec
from tools.e2e.harness.context import (
    DEFAULT_JUGG_PORT_MAX,
    DEFAULT_JUGG_PORT_MIN,
    PortRangeAllocator,
)
from tools.e2e.harness.device import (
    AdbDevice,
    DeviceManager,
    list_online_devices,
    parse_adb_devices,
    parse_avd_list,
    parse_pidof,
    parse_version_code,
)
from tools.e2e.harness.jugg_client import CliResult
from tools.e2e.harness.mock_server import MockJuggServer
from tools.e2e.harness.run_config import CliRunConfigurationHelper
from tools.e2e.harness.workspace import ProjectWorkspace
import tools.e2e.run_e2e as run_e2e
from tools.e2e.run_e2e import RecordingTestResult, TestCaseRecord, write_junit_xml

_LOOPBACK_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))


class TestPortRangeAllocator(unittest.TestCase):
    """Verify PortRangeAllocator avoids default ports, bound sockets, and races."""

    def setUp(self) -> None:
        self.tmp_dir = Path(tempfile.mkdtemp(prefix="jugg-e2e-port-test-"))
        self.addCleanup(lambda: shutil.rmtree(str(self.tmp_dir), ignore_errors=True))

    def test_allocates_disjoint_blocks_outside_default_jugg_ports(self) -> None:
        allocator = PortRangeAllocator(
            min_port=16000,
            max_port=16200,
            state_dir=self.tmp_dir,
        )
        r1 = allocator.allocate(width=10)
        r2 = allocator.allocate(width=10)
        try:
            self.assertEqual(r1[1] - r1[0] + 1, 10)
            self.assertEqual(r2[1] - r2[0] + 1, 10)
            self.assertTrue(r1[1] < r2[0] or r2[1] < r1[0])
            for start, end in (r1, r2):
                self.assertTrue(end < DEFAULT_JUGG_PORT_MIN or start > DEFAULT_JUGG_PORT_MAX)
        finally:
            allocator.release(r1)
            allocator.release(r2)

    def test_skips_actively_bound_loopback_port(self) -> None:
        # Find an actually free block first, then occupy one port inside it.
        probe_alloc = PortRangeAllocator(min_port=17000, max_port=17500, state_dir=self.tmp_dir / "p")
        candidate = probe_alloc.allocate(width=5)
        probe_alloc.release(candidate)

        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        try:
            sock.bind(("127.0.0.1", candidate[0] + 2))
            sock.listen(1)

            allocator = PortRangeAllocator(
                min_port=candidate[0],
                max_port=candidate[0] + 50,
                state_dir=self.tmp_dir / "a",
            )
            allocated = allocator.allocate(width=5)
            try:
                occupied_port = candidate[0] + 2
                self.assertFalse(allocated[0] <= occupied_port <= allocated[1])
            finally:
                allocator.release(allocated)
        finally:
            sock.close()

    def test_thread_safe_concurrent_allocations_and_release(self) -> None:
        allocator = PortRangeAllocator(
            min_port=18000,
            max_port=18500,
            state_dir=self.tmp_dir,
        )
        results: list[tuple[int, int]] = []
        lock = threading.Lock()

        def worker() -> None:
            block = allocator.allocate(width=5)
            with lock:
                results.append(block)

        threads = [threading.Thread(target=worker) for _ in range(8)]
        for t in threads:
            t.start()
        for t in threads:
            t.join()

        self.assertEqual(len(results), 8)
        occupied: set[int] = set()
        for start, end in results:
            for port in range(start, end + 1):
                self.assertNotIn(port, occupied)
                occupied.add(port)
            allocator.release((start, end))

        reused = allocator.allocate(width=5)
        allocator.release(reused)
        self.assertEqual(reused[1] - reused[0] + 1, 5)


class TestCliRunConfigurationHelper(unittest.TestCase):
    """Verify CliRunConfiguration schema v1 read/write/mutation helpers."""

    def setUp(self) -> None:
        self.tmp_dir = Path(tempfile.mkdtemp(prefix="jugg-e2e-rc-test-"))
        self.addCleanup(lambda: shutil.rmtree(str(self.tmp_dir), ignore_errors=True))
        self.helper = CliRunConfigurationHelper(self.tmp_dir)

    def test_save_select_and_load_current_conforms_to_schema_v1(self) -> None:
        self.assertIsNone(self.helper.load_current())

        saved = self.helper.save_and_select({
            "moduleName": "app",
            "variant": "debug",
            "compileCommand": "./gradlew :app:assembleDebug",
        })
        self.assertEqual(saved["schemaVersion"], 1)
        uuid.UUID(saved["id"])

        pointer = json.loads(self.helper.current_pointer_file.read_text(encoding="utf-8"))
        self.assertEqual(pointer, {"schemaVersion": 1, "configId": saved["id"]})

        loaded = self.helper.load_current()
        self.assertIsNotNone(loaded)
        assert loaded is not None
        self.assertEqual(loaded["id"], saved["id"])
        self.assertEqual(loaded["buildTarget"], "APP")
        self.assertEqual(loaded["syncMode"], "iFt")

    def test_variant_target_script_and_remote_helpers(self) -> None:
        at_cfg = self.helper.switch_to_android_test()
        self.assertEqual(at_cfg["buildTarget"], "ANDROID_TEST")
        self.assertIn("assembleDebugAndroidTest", at_cfg["compileCommand"])

        rel_cfg = self.helper.switch_to_release()
        self.assertEqual(rel_cfg["buildTarget"], "APP")
        self.assertEqual(rel_cfg["variant"], "release")
        self.assertEqual(rel_cfg["compileCommand"], "./gradlew :app:assembleRelease")
        self.assertEqual(rel_cfg["outputApkName"], "app/build/outputs/apk/release/*.apk")

        sign_cfg = self.helper.configure_custom_sign_script("scripts/sign.sh", enabled=True)
        self.assertTrue(sign_cfg["enableCustomApkSignScript"])
        self.assertEqual(sign_cfg["customApkSignScript"], "scripts/sign.sh")

        inst_cfg = self.helper.configure_custom_install_script("scripts/install.sh", enabled=True)
        self.assertTrue(inst_cfg["enableCustomApkInstallScript"])
        self.assertEqual(inst_cfg["customApkInstallScript"], "scripts/install.sh")

        ssh_cfg = self.helper.configure_remote_ssh(
            host="10.0.0.8",
            user="builder",
            port=2222,
            remote_sync_path="/workspace/app",
            sync_mode="rsync",
        )
        self.assertTrue(ssh_cfg["isRemoteCompile"])
        self.assertEqual(ssh_cfg["remoteSshIp"], "10.0.0.8")
        self.assertEqual(ssh_cfg["remoteSshUser"], "builder")
        self.assertEqual(ssh_cfg["remoteSshPort"], 2222)
        self.assertEqual(ssh_cfg["remoteSyncPath"], "/workspace/app")
        self.assertEqual(ssh_cfg["syncMode"], "rsync")

    def test_rejects_unknown_fields(self) -> None:
        with self.assertRaises(ValueError):
            self.helper.save_and_select({"nonExistentField": True})


class TestProjectWorkspace(unittest.TestCase):
    """Verify ProjectWorkspace creation, mutations, and baseline-preserving restore."""

    def test_restore_sources_preserves_jugg_caches_and_local_properties(self) -> None:
        with ProjectWorkspace.create_minimal_gradle_project(
            "ws_restore_test",
            with_android_app=True,
            with_gradlew=False,
        ) as ws:
            main_kt = "app/src/main/java/com/example/minimal/MainActivity.kt"
            original_kt = ws.read_text(main_kt)

            # Simulate incremental baseline files that MUST survive restore_sources().
            ws.write_text("build/jugg/database/deploy_cache.db", "cached-db")
            ws.write_text(".gradle/jugg/jugg-runtime.jar", "runtime-jar")
            ws.write_text("local.properties", "sdk.dir=/fake/android/sdk\n")

            # Apply tracked edit, untracked file, and IncrementalCaseSpec edit.
            spec = IncrementalCaseSpec(
                name="mutate_main_and_add_helper",
                edits=[
                    (main_kt, "class MainActivity", "class MainActivity { fun hi() = 1 }"),
                    ("app/src/main/java/com/example/minimal/Extra.kt", "package com.example.minimal\nclass Extra\n"),
                ],
            )
            spec.apply_edits(ws)
            self.assertIn("fun hi()", ws.read_text(main_kt))
            self.assertTrue(ws.exists("app/src/main/java/com/example/minimal/Extra.kt"))

            ws.restore_sources()

            # Source mutations are reverted and untracked source files removed.
            self.assertEqual(ws.read_text(main_kt), original_kt)
            self.assertFalse(ws.exists("app/src/main/java/com/example/minimal/Extra.kt"))

            # Baseline artifacts and local.properties survive intact.
            self.assertEqual(ws.read_text("build/jugg/database/deploy_cache.db"), "cached-db")
            self.assertEqual(ws.read_text(".gradle/jugg/jugg-runtime.jar"), "runtime-jar")
            self.assertEqual(ws.read_text("local.properties"), "sdk.dir=/fake/android/sdk\n")


class TestJUnitXmlAndArtifacts(unittest.TestCase):
    """Verify JUnit XML serialization and ArtifactCollector behavior."""

    def setUp(self) -> None:
        self.tmp_dir = Path(tempfile.mkdtemp(prefix="jugg-e2e-xml-test-"))
        self.addCleanup(lambda: shutil.rmtree(str(self.tmp_dir), ignore_errors=True))

    def test_write_junit_xml_produces_standard_schema(self) -> None:
        xml_path = self.tmp_dir / "report.xml"
        records = [
            TestCaseRecord("pkg.Suite", "test_ok", "pkg.Suite.test_ok", 0.125, "passed"),
            TestCaseRecord(
                "pkg.Suite", "test_fail", "pkg.Suite.test_fail", 0.250, "failure",
                message="expected 1 == 2", details="Traceback...", error_type="AssertionError",
            ),
            TestCaseRecord(
                "pkg.Suite", "test_err", "pkg.Suite.test_err", 0.050, "error",
                message="boom", details="RuntimeError: boom", error_type="RuntimeError",
            ),
            TestCaseRecord(
                "pkg.Suite", "test_skip", "pkg.Suite.test_skip", 0.001, "skipped",
                message="no device attached",
            ),
        ]
        write_junit_xml(xml_path, records, suite_name="unit-check")

        root = ET.parse(str(xml_path)).getroot()
        self.assertEqual(root.tag, "testsuite")
        self.assertEqual(root.attrib["name"], "unit-check")
        self.assertEqual(root.attrib["tests"], "4")
        self.assertEqual(root.attrib["failures"], "1")
        self.assertEqual(root.attrib["errors"], "1")
        self.assertEqual(root.attrib["skipped"], "1")

        cases = root.findall("testcase")
        self.assertEqual(len(cases), 4)
        self.assertIsNotNone(cases[1].find("failure"))
        self.assertIsNotNone(cases[2].find("error"))
        self.assertIsNotNone(cases[3].find("skipped"))

    def test_artifact_collector_writes_extra_texts(self) -> None:
        collector = ArtifactCollector(self.tmp_dir / "artifacts")
        out_dir = collector.collect(
            "tools.e2e.tests.Suite.test_case/with spaces",
            extra_texts={"cli_stdout": "hello world\n"},
        )
        self.assertTrue(out_dir.is_dir())
        self.assertEqual((out_dir / "cli_stdout.txt").read_text(encoding="utf-8"), "hello world\n")

    def test_artifact_collector_captures_device_diagnostics_and_standalone_log(self) -> None:
        proj = self.tmp_dir / "demo_proj"
        standalone_log = proj / "build" / "jugg" / "log" / "standlone_cli" / "compile_latest.log"
        standalone_log.parent.mkdir(parents=True, exist_ok=True)
        standalone_log.write_text("standalone compile log\n", encoding="utf-8")

        class _FakeDevice:
            def capture_diagnostics(self) -> str:
                return "mCurrentFocus=Window{123 McpTestActivity}\n"

        collector = ArtifactCollector(self.tmp_dir / "artifacts")
        out_dir = collector.collect(
            "tools.e2e.tests.Suite.test_device_diag",
            project_dir=proj,
            device=_FakeDevice(),
        )
        self.assertEqual(
            (out_dir / "project_compile_latest.log").read_text(encoding="utf-8"),
            "standalone compile log\n",
        )
        self.assertIn(
            "mCurrentFocus=Window{123 McpTestActivity}",
            (out_dir / "device_diagnostics.txt").read_text(encoding="utf-8"),
        )

    def test_recording_result_captures_subtest_failures_errors_and_nonzero_exit(self) -> None:
        class _SubTestSample(unittest.TestCase):
            def test_with_failing_subtest(self) -> None:
                with self.subTest(case="ok"):
                    self.assertEqual(1, 1)
                with self.subTest(file="ABC.java"):
                    self.assertEqual(1, 2, "subtest mismatch")

            def test_with_erroring_subtest(self) -> None:
                with self.subTest(case="boom"):
                    raise RuntimeError("subtest boom")

            def test_passing_subtests(self) -> None:
                with self.subTest(case="pass_a"):
                    self.assertTrue(True)
                with self.subTest(case="pass_b"):
                    self.assertTrue(True)

        suite = unittest.TestSuite([
            _SubTestSample("test_with_failing_subtest"),
            _SubTestSample("test_with_erroring_subtest"),
            _SubTestSample("test_passing_subtests"),
        ])
        runner = unittest.TextTestRunner(
            stream=io.StringIO(),
            verbosity=0,
            resultclass=RecordingTestResult,
        )
        result = runner.run(suite)
        assert isinstance(result, RecordingTestResult)

        outcomes = [rec.outcome for rec in result.records]
        self.assertEqual(outcomes, ["failure", "error", "passed"])

        fail_rec = result.records[0]
        self.assertTrue(fail_rec.classname.endswith("._SubTestSample"))
        self.assertIn("test_with_failing_subtest", fail_rec.name)
        self.assertIn("ABC.java", fail_rec.name)
        self.assertIn("subtest mismatch", fail_rec.details)

        err_rec = result.records[1]
        self.assertEqual(err_rec.error_type, "RuntimeError")
        self.assertIn("subtest boom", err_rec.details)

        # Verify _ErrorHolder IDs split into (classname, lifecycle_hook).
        holder = _ErrorHolder("setUpClass (tools.e2e.suites.TestDemo)")
        self.assertEqual(
            RecordingTestResult._split_id(holder),
            ("tools.e2e.suites.TestDemo", "setUpClass"),
        )

        # Verify run_e2e.main() writes <failure> in JUnit XML and exits non-zero.
        xml_path = self.tmp_dir / "subtest-report.xml"
        with mock.patch.object(
            run_e2e,
            "discover_tests",
            return_value=[_SubTestSample("test_with_failing_subtest")],
        ), mock.patch.object(run_e2e, "set_runtime_context"):
            stderr_buf = io.StringIO()
            with mock.patch("sys.stderr", stderr_buf):
                rc = run_e2e.main(["--tier", "harness", "--junit-xml", str(xml_path)])

        self.assertEqual(rc, 1)
        root = ET.parse(str(xml_path)).getroot()
        self.assertEqual(root.attrib["tests"], "1")
        self.assertEqual(root.attrib["failures"], "1")
        self.assertEqual(root.attrib["errors"], "0")
        tc = root.find("testcase")
        self.assertIsNotNone(tc)
        assert tc is not None
        self.assertIsNotNone(tc.find("failure"))

    def test_cli_result_expect_json_rejects_malformed_or_missing_json(self) -> None:
        bad_json = CliResult(
            args=["jugg", "--console=json", "status"],
            returncode=0,
            stdout="not valid json",
            stderr="",
            json_data=None,
            duration_s=0.05,
            expect_json=True,
        )
        self.assertFalse(bad_json.ok)

        plain_ok = CliResult(
            args=["jugg", "--console=plain", "status"],
            returncode=0,
            stdout="status: OK\n",
            stderr="",
            json_data=None,
            duration_s=0.05,
            expect_json=False,
        )
        self.assertTrue(plain_ok.ok)

        valid_json = CliResult(
            args=["jugg", "--console=json", "status"],
            returncode=0,
            stdout='{"status":"OK","data":{}}',
            stderr="",
            json_data={"status": "OK", "data": {}},
            duration_s=0.05,
            expect_json=True,
        )
        self.assertTrue(valid_json.ok)


class TestDeviceParsers(unittest.TestCase):
    """Verify deterministic ADB and emulator output parsers in device.py."""

    def test_parse_adb_devices_handles_banner_metadata_and_states(self) -> None:
        raw = "\n".join([
            "* daemon not running; starting now at tcp:5037",
            "* daemon started successfully",
            "List of devices attached",
            "emulator-5554\tdevice product:sdk_gphone64_arm64 model:sdk_gphone64_arm64",
            "emulator-5556\toffline",
            "RF8M82H39HD            unauthorized usb:0-1.1",
            "192.168.1.42:5555\tdevice",
            "",
        ])
        parsed = parse_adb_devices(raw)
        self.assertEqual(
            parsed,
            [
                ("emulator-5554", "device"),
                ("emulator-5556", "offline"),
                ("RF8M82H39HD", "unauthorized"),
                ("192.168.1.42:5555", "device"),
            ],
        )

    def test_list_online_devices_filters_non_device_states(self) -> None:
        fake_stdout = (
            "List of devices attached\n"
            "emulator-5554\tdevice\n"
            "emulator-5556\toffline\n"
            "serial-usb\tunauthorized\n"
        )
        fake_proc = mock.Mock(returncode=0, stdout=fake_stdout, stderr="")
        with mock.patch("tools.e2e.harness.device.subprocess.run", return_value=fake_proc):
            online = list_online_devices(adb_path="/fake/adb")
        self.assertEqual(online, ["emulator-5554"])

    def test_parse_version_code_pidof_and_avd_list(self) -> None:
        dumpsys = (
            "Packages:\n"
            "  Package [com.example.myapplication] (abc123):\n"
            "    userId=10185\n"
            "    versionCode=42 minSdk=21 targetSdk=33\n"
            "    versionName=1.0\n"
        )
        self.assertEqual(parse_version_code(dumpsys), 42)
        self.assertIsNone(parse_version_code("Unable to find package: foo"))

        self.assertEqual(parse_pidof("12345 67890\n"), 12345)
        self.assertIsNone(parse_pidof("   \n"))

        avd_out = "INFO    | Storing crashdata\nPixel_6\nSystemApp_AOSP_API35\n"
        self.assertEqual(parse_avd_list(avd_out), ["Pixel_6", "SystemApp_AOSP_API35"])


class TestDeviceManagerUnit(unittest.TestCase):
    """Mocked unit tests for DeviceManager safety, multi-device boot, and cleanup."""

    def test_ensure_online_device_ignores_physical_phone_by_default(self) -> None:
        manager = DeviceManager(adb_path="/fake/adb", emulator_path="/fake/emulator")
        booted_device = AdbDevice("emulator-5554", adb_path="/fake/adb")
        booted_handle = mock.Mock()

        with mock.patch(
            "tools.e2e.harness.device.list_online_devices",
            return_value=["RF8M82H39HD"],
        ), mock.patch.object(
            manager,
            "start_emulator",
            return_value=(booted_device, booted_handle),
        ) as start_mock:
            dev = manager.ensure_online_device(allow_physical=False)

        self.assertEqual(dev.serial, "emulator-5554")
        start_mock.assert_called_once()

    def test_ensure_online_device_allows_physical_when_opted_in_or_preferred(self) -> None:
        manager = DeviceManager(adb_path="/fake/adb", emulator_path="/fake/emulator")

        with mock.patch(
            "tools.e2e.harness.device.list_online_devices",
            return_value=["RF8M82H39HD"],
        ), mock.patch.object(AdbDevice, "wait_boot_completed") as wait_mock:
            dev_allowed = manager.ensure_online_device(allow_physical=True)
            dev_explicit = manager.ensure_online_device(preferred_serial="RF8M82H39HD")

        self.assertEqual(dev_allowed.serial, "RF8M82H39HD")
        self.assertEqual(dev_explicit.serial, "RF8M82H39HD")
        self.assertEqual(wait_mock.call_count, 2)

    def test_ensure_multiple_devices_skips_physical_and_boots_missing_emulator(self) -> None:
        manager = DeviceManager(adb_path="/fake/adb", emulator_path="/fake/emulator")
        second_dev = AdbDevice("emulator-5556", adb_path="/fake/adb")
        second_handle = mock.Mock()

        def _fake_avd_name(dev_self: AdbDevice) -> str:
            return "Pixel_6" if dev_self.serial == "emulator-5554" else "Pixel_7"

        with mock.patch(
            "tools.e2e.harness.device.list_online_devices",
            return_value=["RF8M82H39HD", "emulator-5554"],
        ), mock.patch(
            "tools.e2e.harness.device.list_avds",
            return_value=["Pixel_6", "Pixel_7"],
        ), mock.patch.object(
            AdbDevice,
            "wait_boot_completed",
        ), mock.patch.object(
            AdbDevice,
            "get_avd_name",
            autospec=True,
            side_effect=_fake_avd_name,
        ), mock.patch.object(
            manager,
            "start_emulator",
            return_value=(second_dev, second_handle),
        ) as start_mock:
            devices = manager.ensure_multiple_devices(count=2, allow_physical=False)

        self.assertEqual([d.serial for d in devices], ["emulator-5554", "emulator-5556"])
        start_mock.assert_called_once_with(
            avd_name="Pixel_7",
            boot_timeout=180,
            headless=True,
            read_only=False,
        )

    def test_start_emulator_stops_process_on_boot_timeout_and_keyboard_interrupt(self) -> None:
        tmp_dir = Path(tempfile.mkdtemp(prefix="jugg-e2e-dev-test-"))
        self.addCleanup(lambda: shutil.rmtree(str(tmp_dir), ignore_errors=True))

        for exc_cls in (TimeoutError, KeyboardInterrupt):
            with self.subTest(exc=exc_cls.__name__):
                manager = DeviceManager(
                    adb_path="/fake/adb",
                    emulator_path="/fake/emulator",
                    log_dir=tmp_dir,
                )
                fake_proc = mock.Mock()
                fake_proc.poll.return_value = None
                fake_proc.pid = 99999

                with mock.patch.object(
                    manager,
                    "_running_avd_names",
                    return_value=set(),
                ), mock.patch.object(
                    manager,
                    "_select_avd",
                    return_value=("Pixel_6", False),
                ), mock.patch.object(
                    manager,
                    "_pick_free_console_port",
                    return_value=5560,
                ), mock.patch(
                    "tools.e2e.harness.device.subprocess.Popen",
                    return_value=fake_proc,
                ), mock.patch.object(
                    AdbDevice,
                    "wait_boot_completed",
                    side_effect=exc_cls("boot interrupted"),
                ), mock.patch.object(
                    manager,
                    "stop_emulator",
                    wraps=manager.stop_emulator,
                ) as stop_mock, mock.patch.object(
                    AdbDevice,
                    "adb",
                    return_value=mock.Mock(returncode=0, stdout="", stderr=""),
                ):
                    fake_proc.wait.return_value = 0
                    with self.assertRaises(exc_cls):
                        manager.start_emulator(avd_name="Pixel_6", boot_timeout=10)

                stop_mock.assert_called_once()
                self.assertEqual(manager.started_emulators, [])

    def test_start_activity_quotes_string_extras_and_checks_am_start_errors(self) -> None:
        dev = AdbDevice("emulator-5554", adb_path="/fake/adb")
        ok_proc = mock.Mock(
            returncode=0,
            stdout="Warning: Activity not started, intent has been delivered to currently running top-most instance.\n",
            stderr="",
        )
        with mock.patch.object(dev, "shell", return_value=ok_proc) as shell_mock:
            dev.start_activity(
                "com.example/.ProbeActivity",
                extras={"e2e_nonce": "abc 123;id", "flag": True, "count": 3},
                single_top=True,
                check=True,
            )

        called_args = shell_mock.call_args[0][0]
        self.assertIn("--activity-single-top", called_args)
        self.assertIn("'abc 123;id'", called_args)
        self.assertIn("--ez", called_args)
        self.assertIn("--ei", called_args)

        err_proc = mock.Mock(
            returncode=0,
            stdout="Starting: Intent { cmp=com.example/.Missing }\nError type 3\nError: Activity class does not exist.\n",
            stderr="",
        )
        with mock.patch.object(dev, "shell", return_value=err_proc):
            with self.assertRaises(RuntimeError):
                dev.start_activity("com.example/.Missing", check=True)


class TestMockJuggServer(unittest.TestCase):
    """Verify MockJuggServer multipart ZIP upload recording, response JSON, and failure mode."""

    @staticmethod
    def _build_multipart_body(
        boundary: str,
        fields: dict[str, str],
        file_field: str,
        filename: str,
        file_bytes: bytes,
    ) -> bytes:
        parts: list[bytes] = []
        for name, value in fields.items():
            parts.append(
                f"--{boundary}\r\n"
                f'Content-Disposition: form-data; name="{name}"\r\n\r\n'
                f"{value}\r\n".encode("utf-8")
            )
        parts.append(
            f"--{boundary}\r\n"
            f'Content-Disposition: form-data; name="{file_field}"; filename="{filename}"\r\n'
            f"Content-Type: application/zip\r\n\r\n".encode("utf-8")
            + file_bytes
            + b"\r\n"
        )
        parts.append(f"--{boundary}--\r\n".encode("utf-8"))
        return b"".join(parts)

    def test_multipart_zip_upload_and_failure_mode_round_trip(self) -> None:
        zip_buf = io.BytesIO()
        with zipfile.ZipFile(zip_buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
            zf.writestr("diagnostics/manifest.json", '{"reportId":"abcd1234"}')
            zf.writestr("diagnostics/logs/compile_1.log", "compile log line\n")
        zip_bytes = zip_buf.getvalue()
        expected_sha = hashlib.sha256(zip_bytes).hexdigest()

        boundary = "----JuggE2eTestBoundary12345"
        body = self._build_multipart_body(
            boundary=boundary,
            fields={
                "is_auto_upload": "true",
                "failed_reason": "Compile failed",
                "project_name": "android_demo_project",
            },
            file_field="file",
            filename="abcd1234.zip",
            file_bytes=zip_bytes,
        )

        with MockJuggServer(report_id_prefix="e2e-rep-") as server:
            req = urllib.request.Request(
                server.upload_url,
                data=body,
                headers={"Content-Type": f"multipart/form-data; boundary={boundary}"},
                method="POST",
            )
            with _LOOPBACK_OPENER.open(req, timeout=10) as resp:
                self.assertEqual(resp.status, 200)
                payload = json.loads(resp.read().decode("utf-8"))

            self.assertEqual(payload, {"reportId": "e2e-rep-0001"})
            self.assertEqual(len(server.requests), 1)
            recorded = server.report_requests[0]
            self.assertEqual(recorded.method, "POST")
            self.assertEqual(recorded.path, "/report_issue")
            self.assertEqual(recorded.file_name, "abcd1234.zip")
            self.assertEqual(recorded.file_sha256, expected_sha)
            self.assertEqual(recorded.sha256, expected_sha)
            self.assertEqual(recorded.assigned_report_id, "e2e-rep-0001")
            self.assertEqual(recorded.form_fields.get("is_auto_upload"), "true")
            self.assertEqual(recorded.form_fields.get("failed_reason"), "Compile failed")
            self.assertEqual(recorded.form_fields.get("project_name"), "android_demo_project")
            self.assertEqual(
                sorted(recorded.zip_entries),
                ["diagnostics/logs/compile_1.log", "diagnostics/manifest.json"],
            )
            self.assertEqual(
                recorded.zip_contents["diagnostics/logs/compile_1.log"],
                b"compile log line\n",
            )

            # Switch into HTTP 500 failure mode and verify error handling.
            server.set_failure(status_code=500, body='{"error":"boom"}')
            fail_req = urllib.request.Request(
                server.upload_url,
                data=body,
                headers={"Content-Type": f"multipart/form-data; boundary={boundary}"},
                method="POST",
            )
            with self.assertRaises(urllib.error.HTTPError) as ctx:
                _LOOPBACK_OPENER.open(fail_req, timeout=10)
            self.assertEqual(ctx.exception.code, 500)
            ctx.exception.close()
            self.assertEqual(server.requests[-1].response_status, 500)

            server.clear_failure()
            server.clear_requests()
            self.assertEqual(server.requests, [])


class TestDevicePoolSharding(unittest.TestCase):
    """Verify lane classification, device-pool-aware stage planning, and multi-stage JUnit merging."""

    def test_classify_test_lane_covers_all_tiers_and_tier3_splits(self) -> None:
        self.assertEqual(
            run_e2e.classify_test_lane("tools.e2e.tests.test_harness.TestPortRangeAllocator"),
            run_e2e.LANE_NO_DEVICE,
        )
        self.assertEqual(
            run_e2e.classify_test_lane("tools.e2e.suites.tier1_no_device.test_settings.TestSettings"),
            run_e2e.LANE_NO_DEVICE,
        )
        self.assertEqual(
            run_e2e.classify_test_lane("tier1_no_device.test_install_bundle"),
            run_e2e.LANE_NO_DEVICE,
        )
        for mod in (
            "tools.e2e.suites.tier3_extended.test_fault_injection_and_idle.TestFaults",
            "tools.e2e.suites.tier3_extended.test_hooks_and_remote.TestHooks",
            "tools.e2e.suites.tier3_extended.test_kotlin_agp_versions.TestVersions",
            "tier3_extended.test_fault_injection_and_idle",
            "tier3_extended.test_hooks_and_remote",
            "tier3_extended.test_kotlin_agp_versions",
        ):
            self.assertEqual(run_e2e.classify_test_lane(mod), run_e2e.LANE_NO_DEVICE, mod)

        for mod in (
            "tools.e2e.suites.tier2_device_core.test_deploy_core_flow.TestDeployCore",
            "tier2_device_core.test_instrument",
            "tools.e2e.suites.tier3_extended.test_special_fixtures.TestSpecialFixtures",
            "tier3_extended.test_special_fixtures",
            "tools.e2e.suites.tier3_extended.test_unclassified_future_suite",
        ):
            self.assertEqual(run_e2e.classify_test_lane(mod), run_e2e.LANE_SINGLE_DEVICE, mod)

        for mod in (
            "tools.e2e.suites.tier3_extended.test_multi_device.TestMultiDevice",
            "tier3_extended.test_multi_device",
        ):
            self.assertEqual(
                run_e2e.classify_test_lane(mod),
                run_e2e.LANE_EXCLUSIVE_MULTI_DEVICE,
                mod,
            )

    def test_one_serial_mixed_tier1_and_tier2_shards_tier1_and_serializes_tier2(self) -> None:
        class_groups = {
            "tools.e2e.suites.tier1_no_device.test_a.TestA": ["t1.a1", "t1.a2"],
            "tools.e2e.suites.tier1_no_device.test_b.TestB": ["t1.b1"],
            "tools.e2e.suites.tier1_no_device.test_c.TestC": ["t1.c1"],
            "tools.e2e.suites.tier2_device_core.test_x.TestX": ["t2.x1", "t2.x2"],
            "tools.e2e.suites.tier2_device_core.test_y.TestY": ["t2.y1"],
        }
        for serials, expected_t2_serials in (
            (["emulator-5554"], ("emulator-5554",)),
            ([], ()),
        ):
            with self.subTest(serials=serials):
                stages = run_e2e.plan_execution_stages(class_groups, workers=4, serials=serials)
                self.assertEqual([s.lane for s in stages], [
                    run_e2e.LANE_NO_DEVICE,
                    run_e2e.LANE_SINGLE_DEVICE,
                ])

                t1_stage, t2_stage = stages
                self.assertEqual(len(t1_stage.shards), 3)
                for shard in t1_stage.shards:
                    self.assertEqual(shard.serials, ())
                self.assertEqual(
                    {tid for s in t1_stage.shards for tid in s.test_ids},
                    {"t1.a1", "t1.a2", "t1.b1", "t1.c1"},
                )

                self.assertEqual(len(t2_stage.shards), 1)
                self.assertEqual(t2_stage.shards[0].serials, expected_t2_serials)
                self.assertEqual(
                    set(t2_stage.shards[0].test_ids),
                    {"t2.x1", "t2.x2", "t2.y1"},
                )

                worker_ids = [s.worker_id for st in stages for s in st.shards]
                self.assertEqual(len(worker_ids), len(set(worker_ids)))

    def test_two_serials_distributes_tier2_across_disjoint_serial_workers(self) -> None:
        class_groups = {
            "tools.e2e.suites.tier2_device_core.test_deploy_core_flow.TestCore": [
                f"core.{i}" for i in range(5)
            ],
            "tools.e2e.suites.tier2_device_core.test_deploy_modes_and_ui.TestModes": [
                f"modes.{i}" for i in range(3)
            ],
            "tools.e2e.suites.tier2_device_core.test_instrument.TestInstrument": [
                f"inst.{i}" for i in range(2)
            ],
        }
        stages = run_e2e.plan_execution_stages(
            class_groups,
            workers=4,
            serials=["emulator-5554", "emulator-5556"],
        )
        self.assertEqual(len(stages), 1)
        stage = stages[0]
        self.assertEqual(stage.lane, run_e2e.LANE_SINGLE_DEVICE)
        self.assertEqual(len(stage.shards), 2)

        self.assertEqual(stage.shards[0].serials, ("emulator-5554",))
        self.assertEqual(stage.shards[1].serials, ("emulator-5556",))
        self.assertEqual(len(stage.shards[0].test_ids), 5)
        self.assertEqual(len(stage.shards[1].test_ids), 5)

        # Verify worker commands receive only their disjoint single serial.
        args = run_e2e.build_arg_parser().parse_args([
            "--tier", "2",
            "--workers", "4",
            "--serial", "emulator-5554,emulator-5556",
        ])
        tmp_dir = Path(tempfile.mkdtemp(prefix="jugg-e2e-cmd-test-"))
        self.addCleanup(lambda: shutil.rmtree(str(tmp_dir), ignore_errors=True))
        for shard, expected_serial in zip(stage.shards, ("emulator-5554", "emulator-5556")):
            cmd = run_e2e._build_worker_command(
                shard,
                args,
                tmp_dir / f"ids_{shard.worker_id}.json",
                tmp_dir / f"rec_{shard.worker_id}.json",
            )
            serial_flags = [cmd[i + 1] for i in range(len(cmd) - 1) if cmd[i] == "--serial"]
            self.assertEqual(serial_flags, [expected_serial])

    def test_multi_device_always_placed_in_exclusive_final_stage(self) -> None:
        class_groups = {
            "tools.e2e.suites.tier3_extended.test_fault_injection_and_idle.TestIdle": ["idle.1"],
            "tools.e2e.suites.tier3_extended.test_hooks_and_remote.TestHooks": ["hooks.1"],
            "tools.e2e.suites.tier3_extended.test_special_fixtures.TestFlavors": ["flav.1"],
            "tools.e2e.suites.tier2_device_core.test_instrument.TestInst": ["inst.1"],
            "tools.e2e.suites.tier3_extended.test_multi_device.TestMultiA": ["multi.a1"],
            "tools.e2e.suites.tier3_extended.test_multi_device.TestMultiB": ["multi.b1"],
        }
        stages = run_e2e.plan_execution_stages(
            class_groups,
            workers=4,
            serials=["emulator-5554", "emulator-5556"],
        )
        self.assertEqual([s.lane for s in stages], [
            run_e2e.LANE_NO_DEVICE,
            run_e2e.LANE_SINGLE_DEVICE,
            run_e2e.LANE_EXCLUSIVE_MULTI_DEVICE,
        ])
        self.assertEqual(len(stages[0].shards), 2)
        self.assertEqual(len(stages[1].shards), 2)
        self.assertEqual(
            [s.serials for s in stages[1].shards],
            [("emulator-5554",), ("emulator-5556",)],
        )

        exclusive = stages[2]
        self.assertEqual(len(exclusive.shards), 1)
        self.assertEqual(exclusive.shards[0].serials, ("emulator-5554", "emulator-5556"))
        self.assertEqual(set(exclusive.shards[0].test_ids), {"multi.a1", "multi.b1"})

    def test_multi_stage_execution_runs_stages_sequentially_and_merges_junit_xml(self) -> None:
        tmp_dir = Path(tempfile.mkdtemp(prefix="jugg-e2e-stage-xml-"))
        self.addCleanup(lambda: shutil.rmtree(str(tmp_dir), ignore_errors=True))

        class_groups = {
            "tools.e2e.suites.tier1_no_device.test_a.TestA": ["tier1.a.test_ok"],
            "tools.e2e.suites.tier1_no_device.test_b.TestB": ["tier1.b.test_skip"],
            "tools.e2e.suites.tier2_device_core.test_x.TestX": ["tier2.x.test_ok"],
            "tools.e2e.suites.tier2_device_core.test_y.TestY": ["tier2.y.test_fail"],
            "tools.e2e.suites.tier3_extended.test_multi_device.TestMulti": ["tier3.multi.test_ok"],
        }
        stages = run_e2e.plan_execution_stages(
            class_groups,
            workers=4,
            serials=["emulator-5554", "emulator-5556"],
        )
        args = run_e2e.build_arg_parser().parse_args([
            "--tier", "all",
            "--workers", "4",
            "--serial", "emulator-5554,emulator-5556",
        ])

        events: list[tuple[str, int, tuple[str, ...]]] = []

        class _FakeProc:
            def __init__(self, worker_id: int, serials: tuple[str, ...], records_path: Path, test_ids: list[str]) -> None:
                self._worker_id = worker_id
                self._serials = serials
                self._records_path = records_path
                self._test_ids = test_ids
                self._done = False

            def poll(self):
                return 0 if self._done else None

            def wait(self, timeout=None) -> int:
                self._done = True
                events.append(("wait", self._worker_id, self._serials))
                out = []
                rc = 0
                for tid in self._test_ids:
                    cls, name = tid.rsplit(".", 1)
                    if name == "test_fail":
                        out.append({
                            "classname": cls,
                            "name": name,
                            "test_id": tid,
                            "duration_s": 0.2,
                            "outcome": "failure",
                            "message": "simulated failure",
                            "details": "AssertionError: simulated failure",
                            "error_type": "AssertionError",
                        })
                        rc = 1
                    elif name == "test_skip":
                        out.append({
                            "classname": cls,
                            "name": name,
                            "test_id": tid,
                            "duration_s": 0.01,
                            "outcome": "skipped",
                            "message": "simulated skip",
                            "details": "",
                            "error_type": "",
                        })
                    else:
                        out.append({
                            "classname": cls,
                            "name": name,
                            "test_id": tid,
                            "duration_s": 0.1,
                            "outcome": "passed",
                            "message": "",
                            "details": "",
                            "error_type": "",
                        })
                self._records_path.write_text(json.dumps(out), encoding="utf-8")
                return rc

        def _fake_popen(cmd, cwd=None):
            worker_id = int(cmd[cmd.index("--_worker-id") + 1])
            ids_path = Path(cmd[cmd.index("--_test-ids-file") + 1])
            rec_path = Path(cmd[cmd.index("--_records-json") + 1])
            serial_vals = tuple(cmd[i + 1] for i in range(len(cmd) - 1) if cmd[i] == "--serial")
            test_ids = json.loads(ids_path.read_text(encoding="utf-8"))
            events.append(("spawn", worker_id, serial_vals))
            return _FakeProc(worker_id, serial_vals, rec_path, test_ids)

        stderr_buf = io.StringIO()
        with mock.patch("tools.e2e.run_e2e.subprocess.Popen", side_effect=_fake_popen), \
                mock.patch("sys.stderr", stderr_buf):
            records = run_e2e._run_execution_stages(stages, args)

        # Verify stage barrier: all spawns+waits of stage 1 precede stage 2, which precedes stage 3.
        self.assertEqual(len(events), 10)
        self.assertEqual([e[0] for e in events[:4]], ["spawn", "spawn", "wait", "wait"])
        self.assertEqual([e[0] for e in events[4:8]], ["spawn", "spawn", "wait", "wait"])
        self.assertEqual([e[0] for e in events[8:10]], ["spawn", "wait"])
        # Verify serials delivered per stage.
        self.assertEqual({e[2] for e in events[:2]}, {()})
        self.assertEqual({e[2] for e in events[4:6]}, {("emulator-5554",), ("emulator-5556",)})
        self.assertEqual(events[8][2], ("emulator-5554", "emulator-5556"))

        xml_path = tmp_dir / "merged.xml"
        write_junit_xml(xml_path, records, suite_name="jugg-e2e-all")
        root = ET.parse(str(xml_path)).getroot()
        self.assertEqual(root.attrib["tests"], "5")
        self.assertEqual(root.attrib["failures"], "1")
        self.assertEqual(root.attrib["errors"], "0")
        self.assertEqual(root.attrib["skipped"], "1")
        recorded_ids = {
            f"{tc.attrib['classname']}.{tc.attrib['name']}"
            for tc in root.findall("testcase")
        }
        self.assertEqual(
            recorded_ids,
            {
                "tier1.a.test_ok",
                "tier1.b.test_skip",
                "tier2.x.test_ok",
                "tier2.y.test_fail",
                "tier3.multi.test_ok",
            },
        )

    def test_plan_execution_stages_normalizes_comma_separated_serials(self) -> None:
        class_groups = {
            "tools.e2e.suites.tier2_device_core.test_a.TestA": ["t2.a1"],
            "tools.e2e.suites.tier2_device_core.test_b.TestB": ["t2.b1"],
        }
        stages = run_e2e.plan_execution_stages(
            class_groups,
            workers=4,
            serials=["emulator-5554, emulator-5556", "emulator-5554"],
        )
        self.assertEqual(len(stages), 1)
        self.assertEqual(
            [s.serials for s in stages[0].shards],
            [("emulator-5554",), ("emulator-5556",)],
        )

    def test_list_flag_prints_plan_and_skips_rebuild_and_execution(self) -> None:
        class _DummyTier1(unittest.TestCase):
            def test_alpha(self) -> None:
                pass

        class _DummyTier2(unittest.TestCase):
            def test_beta(self) -> None:
                pass

        _DummyTier1.__module__ = "tools.e2e.suites.tier1_no_device.test_dummy"
        _DummyTier2.__module__ = "tools.e2e.suites.tier2_device_core.test_dummy"
        cases = [_DummyTier1("test_alpha"), _DummyTier2("test_beta")]

        stdout_buf = io.StringIO()
        stderr_buf = io.StringIO()
        with mock.patch.object(run_e2e, "discover_tests", return_value=cases), \
                mock.patch.object(run_e2e, "rebuild_artifacts") as rebuild_mock, \
                mock.patch.object(run_e2e, "set_runtime_context") as ctx_mock, \
                mock.patch.object(run_e2e, "_run_in_process") as in_proc_mock, \
                mock.patch.object(run_e2e, "_run_execution_stages") as stages_mock, \
                mock.patch("sys.stdout", stdout_buf), \
                mock.patch("sys.stderr", stderr_buf):
            rc = run_e2e.main([
                "--tier", "all",
                "--workers", "2",
                "--serial", "emulator-5554",
                "--rebuild",
                "--list",
            ])

        self.assertEqual(rc, 0)
        rebuild_mock.assert_not_called()
        ctx_mock.assert_not_called()
        in_proc_mock.assert_not_called()
        stages_mock.assert_not_called()

        out = stdout_buf.getvalue()
        self.assertIn("lane=no_device", out)
        self.assertIn("lane=single_device", out)
        self.assertIn("serials=[emulator-5554]", out)
        self.assertIn(cases[0].id(), out)
        self.assertIn(cases[1].id(), out)
        self.assertIn("Total: 2 test(s) across 2 stage(s) (tier=all)", out)

        # Zero matches with --list returns exit code 2 without side effects.
        stderr_empty = io.StringIO()
        with mock.patch.object(run_e2e, "discover_tests", return_value=[]), \
                mock.patch.object(run_e2e, "rebuild_artifacts") as rebuild_mock2, \
                mock.patch("sys.stderr", stderr_empty):
            rc_empty = run_e2e.main(["--tier", "all", "--filter", "no_such_test", "--list"])
        self.assertEqual(rc_empty, 2)
        rebuild_mock2.assert_not_called()

    def test_run_stage_shards_synthesizes_worker_process_errors(self) -> None:
        args = run_e2e.build_arg_parser().parse_args(["--tier", "1", "--workers", "2"])
        stage = run_e2e.ExecutionStagePlan(
            lane=run_e2e.LANE_NO_DEVICE,
            shards=(
                run_e2e.WorkerShardPlan(
                    worker_id=7,
                    lane=run_e2e.LANE_NO_DEVICE,
                    test_ids=("pkg.Suite.test_one",),
                ),
            ),
        )

        scenarios = (
            ("nonzero_missing_records", 1, None, "exited with code 1 without producing records"),
            (
                "nonzero_only_passing_records",
                1,
                json.dumps([{
                    "classname": "pkg.Suite",
                    "name": "test_one",
                    "test_id": "pkg.Suite.test_one",
                    "duration_s": 0.05,
                    "outcome": "passed",
                    "message": "",
                    "details": "",
                    "error_type": "",
                }]),
                "exited with code 1 with no recorded failures or errors",
            ),
            ("zero_missing_records", 0, None, "exited with code 0 without producing records"),
            ("zero_empty_records", 0, "[]", "exited with code 0 produced 0 test records"),
            ("corrupt_json_rc0", 0, "{not-valid-json", "produced unreadable records"),
            ("corrupt_json_rc1", 1, "{not-valid-json", "produced unreadable records"),
            ("non_list_json_rc0", 0, '{"bad": true}', "produced unreadable records"),
        )

        for label, exit_code, payload, expected_substr in scenarios:
            with self.subTest(scenario=label):
                coord_dir = Path(tempfile.mkdtemp(prefix="jugg-e2e-worker-err-"))
                self.addCleanup(lambda d=coord_dir: shutil.rmtree(str(d), ignore_errors=True))

                class _StubProc:
                    def __init__(self, rec_path: Path) -> None:
                        self._rec_path = rec_path
                        self._done = False

                    def poll(self):
                        return exit_code if self._done else None

                    def wait(self, timeout=None) -> int:
                        self._done = True
                        if payload is not None:
                            self._rec_path.write_text(payload, encoding="utf-8")
                        return exit_code

                def _fake_popen(cmd, cwd=None):
                    rec_path = Path(cmd[cmd.index("--_records-json") + 1])
                    return _StubProc(rec_path)

                with mock.patch("tools.e2e.run_e2e.subprocess.Popen", side_effect=_fake_popen):
                    records = run_e2e._run_stage_shards(stage, args, coord_dir)

                err_records = [r for r in records if r.error_type == "WorkerProcessError"]
                self.assertEqual(len(err_records), 1, f"records={records}")
                self.assertEqual(err_records[0].outcome, "error")
                self.assertEqual(err_records[0].name, "worker_7")
                self.assertIn(expected_substr, err_records[0].message)

    def test_resolve_rebuild_tasks_and_rebuild_artifacts(self) -> None:
        both = (":cmd_line:installDist", ":cmd_line:standaloneBundle")
        dist_only = (":cmd_line:installDist",)
        cases = (
            ("dist", "harness", dist_only),
            ("dist", "2", dist_only),
            ("dist", "3", dist_only),
            ("dist", "1", both),
            ("dist", "all", both),
            ("bundle", "harness", both),
            ("bundle", "1", both),
            ("bundle", "2", both),
            ("bundle", "3", both),
            ("bundle", "all", both),
        )
        for mode, tier, expected in cases:
            with self.subTest(mode=mode, tier=tier):
                self.assertEqual(run_e2e.resolve_rebuild_tasks(mode, tier), expected)

        fake_repo = Path("/fake/jugg/repo")
        with mock.patch("tools.e2e.run_e2e.subprocess.run") as run_mock, \
                mock.patch("sys.stdout", io.StringIO()):
            run_e2e.rebuild_artifacts("dist", "1", fake_repo)
            run_e2e.rebuild_artifacts("bundle", "2", fake_repo)
            run_e2e.rebuild_artifacts("dist", "2", fake_repo)

        self.assertEqual(run_mock.call_count, 3)
        self.assertEqual(run_mock.call_args_list[0][0][0][1:], list(both))
        self.assertEqual(run_mock.call_args_list[1][0][0][1:], list(both))
        self.assertEqual(run_mock.call_args_list[2][0][0][1:], list(dist_only))

    def test_comma_separated_suite_flag_parsing_matching_and_worker_forwarding(self) -> None:
        self.assertEqual(
            run_e2e.parse_suites(["test_settings, test_compile_and_cli", "test_settings", " , "]),
            ["test_settings", "test_compile_and_cli"],
        )

        class _SettingsCase(unittest.TestCase):
            def test_one(self) -> None:
                pass

        class _CompileCase(unittest.TestCase):
            def test_two(self) -> None:
                pass

        class _OtherCase(unittest.TestCase):
            def test_three(self) -> None:
                pass

        _SettingsCase.__module__ = "tools.e2e.suites.tier1_no_device.test_settings"
        _CompileCase.__module__ = "tools.e2e.suites.tier1_no_device.test_compile_and_cli"
        _OtherCase.__module__ = "tools.e2e.suites.tier1_no_device.test_daemon_lifecycle"

        suite_args = ["test_settings, compile_and_cli.py"]
        self.assertTrue(run_e2e._matches_suite(_SettingsCase("test_one"), suite_args))
        self.assertTrue(run_e2e._matches_suite(_CompileCase("test_two"), suite_args))
        self.assertFalse(run_e2e._matches_suite(_OtherCase("test_three"), suite_args))

        parsed_args = run_e2e.build_arg_parser().parse_args([
            "--tier", "1",
            "--suite", "test_settings, test_compile_and_cli",
            "--suite", "test_settings",
        ])
        shard = run_e2e.WorkerShardPlan(
            worker_id=0,
            lane=run_e2e.LANE_NO_DEVICE,
            test_ids=("pkg.Suite.test_one",),
        )
        cmd = run_e2e._build_worker_command(
            shard,
            parsed_args,
            Path("/tmp/ids.json"),
            Path("/tmp/rec.json"),
        )
        suite_flags = [cmd[i + 1] for i in range(len(cmd) - 1) if cmd[i] == "--suite"]
        self.assertEqual(suite_flags, ["test_settings", "test_compile_and_cli"])

    def test_main_installs_and_restores_sigterm_handler(self) -> None:
        if not hasattr(signal, "SIGTERM"):
            self.skipTest("SIGTERM not available on this platform")

        with self.assertRaises(KeyboardInterrupt):
            run_e2e._handle_sigterm(signal.SIGTERM, None)

        original_handler = signal.getsignal(signal.SIGTERM)
        observed_handlers: list[object] = []

        def _fake_discover(**_kwargs):
            observed_handlers.append(signal.getsignal(signal.SIGTERM))
            return []

        with mock.patch.object(run_e2e, "discover_tests", side_effect=_fake_discover), \
                mock.patch("sys.stderr", io.StringIO()):
            rc = run_e2e.main(["--tier", "harness"])

        self.assertEqual(rc, 2)
        self.assertEqual(observed_handlers, [run_e2e._handle_sigterm])
        self.assertEqual(signal.getsignal(signal.SIGTERM), original_handler)

    def test_select_shard_cases_preserves_classes_and_handles_empty_shard(self) -> None:
        class _AlphaSuite(unittest.TestCase):
            def test_1(self) -> None:
                pass

            def test_2(self) -> None:
                pass

            def test_3(self) -> None:
                pass

        class _BetaSuite(unittest.TestCase):
            def test_a(self) -> None:
                pass

            def test_b(self) -> None:
                pass

        class _GammaSuite(unittest.TestCase):
            def test_x(self) -> None:
                pass

        all_cases = [
            _AlphaSuite("test_1"),
            _AlphaSuite("test_2"),
            _AlphaSuite("test_3"),
            _BetaSuite("test_a"),
            _BetaSuite("test_b"),
            _GammaSuite("test_x"),
        ]
        shard0 = run_e2e.select_shard_cases(all_cases, shard_index=0, shard_count=2)
        shard1 = run_e2e.select_shard_cases(all_cases, shard_index=1, shard_count=2)
        ids0 = [c.id() for c in shard0]
        ids1 = [c.id() for c in shard1]

        # Disjoint union covers every test and keeps every class intact.
        self.assertEqual(set(ids0) & set(ids1), set())
        self.assertEqual(set(ids0) | set(ids1), {c.id() for c in all_cases})
        for cls_name in ("_AlphaSuite", "_BetaSuite", "_GammaSuite"):
            in0 = any(cls_name in tid for tid in ids0)
            in1 = any(cls_name in tid for tid in ids1)
            self.assertNotEqual(in0, in1, f"Class {cls_name} split across shards: {ids0} vs {ids1}")

        # An empty shard exits 0 cleanly instead of failing with exit code 2.
        xml_path = Path(tempfile.mkdtemp(prefix="jugg-e2e-empty-shard-")) / "empty.xml"
        self.addCleanup(lambda: shutil.rmtree(str(xml_path.parent), ignore_errors=True))
        with mock.patch.object(run_e2e, "discover_tests", return_value=[_GammaSuite("test_x")]), \
                mock.patch("sys.stderr", io.StringIO()):
            rc = run_e2e.main([
                "--tier", "harness",
                "--shard-index", "1",
                "--shard-count", "2",
                "--junit-xml", str(xml_path),
            ])
        self.assertEqual(rc, 0)
        self.assertTrue(xml_path.is_file())
        self.assertEqual(ET.parse(str(xml_path)).getroot().attrib["tests"], "0")

    def test_wake_and_unlock_omits_keycode_menu(self) -> None:
        dev = AdbDevice("emulator-5554", adb_path="/fake/adb")
        sent: list[object] = []
        with mock.patch.object(dev, "shell", side_effect=lambda cmd, **_kw: sent.append(cmd)):
            dev.wake_and_unlock()
        self.assertIn("input keyevent KEYCODE_WAKEUP", sent)
        self.assertIn("wm dismiss-keyguard", sent)
        self.assertFalse(any("82" in str(c) or "MENU" in str(c) for c in sent))

    def test_from_demo_project_enables_gradle_build_cache_cleanly(self) -> None:
        import subprocess as _subprocess

        ws = ProjectWorkspace.from_demo_project(repo_root=run_e2e.REPO_ROOT)
        self.addCleanup(ws.close)
        props = ws.read_text("gradle.properties")
        self.assertIn("org.gradle.caching=true", props)
        # Injected before initial commit so git working tree starts clean.
        status = _subprocess.run(
            ["git", "status", "--porcelain"],
            cwd=str(ws.project_dir),
            capture_output=True,
            text=True,
            check=True,
        )
        self.assertEqual(status.stdout.strip(), "")


class TestRealProcessStandaloneSmoke(E2eTestCase):
    """Real-process smoke test verifying isolated standalone daemon start, RPC, and clean stop."""

    def test_isolated_worker_dist_version_settings_and_stop(self) -> None:
        home_jugg = Path.home() / ".jugg"
        home_jugg_existed = home_jugg.exists()
        home_jugg_settings = home_jugg / "settings.json"
        home_settings_mtime = (
            home_jugg_settings.stat().st_mtime if home_jugg_settings.is_file() else None
        )
        home_instances = Path.home() / ".jugg-instances"
        home_instances_before = (
            set(os.listdir(str(home_instances))) if home_instances.is_dir() else set()
        )

        worker = self.create_worker(mode="dist", name="smoke")
        # Confirm worker isolation config stays outside default ports and user home.
        self.assertTrue(
            worker.port_range[1] < DEFAULT_JUGG_PORT_MIN
            or worker.port_range[0] > DEFAULT_JUGG_PORT_MAX
        )
        self.assertNotEqual(worker.jugg_root_dir.resolve(), home_jugg.resolve())

        client = self.create_client(worker)

        version_res = client.version(timeout=90)
        self.assert_cli_ok(version_res, "jugg version")
        self.assertEqual(version_res.data.get("runtimeType"), "standalone")
        self.assertIn("cliVersion", version_res.json_data or {})

        active_pids = worker.list_active_lease_pids()
        self.assertGreaterEqual(
            len(active_pids),
            1,
            f"Expected at least one active standalone lease PID in {worker.process_lease_dir}",
        )

        settings_res = client.settings("list", timeout=30)
        self.assert_cli_ok(settings_res, "jugg settings list")
        items = settings_res.data.get("items")
        self.assertIsInstance(items, list)
        self.assertGreater(len(items), 0)

        stop_res = client.stop(timeout=30)
        self.assert_cli_ok(stop_res, "jugg stop")
        self.assertEqual(
            worker.list_active_lease_pids(),
            [],
            f"Expected zero active lease PIDs after stop, found: {worker.read_lease_entries()}",
        )

        # Verify user's ~/.jugg and ~/.jugg-instances were untouched by our isolated worker.
        self.assertEqual(home_jugg.exists(), home_jugg_existed)
        if home_settings_mtime is not None:
            self.assertEqual(home_jugg_settings.stat().st_mtime, home_settings_mtime)
        if home_instances.is_dir():
            home_instances_after = set(os.listdir(str(home_instances)))
            new_entries = home_instances_after - home_instances_before
            for pid in active_pids:
                self.assertFalse(
                    any(name.startswith(f"{pid}-") for name in new_entries),
                    f"Isolated worker PID {pid} leaked a lease into {home_instances}",
                )


if __name__ == "__main__":
    unittest.main()
