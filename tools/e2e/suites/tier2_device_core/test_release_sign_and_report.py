"""Tier 2 E2E suite: release minify, custom sign/install scripts, and report safety."""

from __future__ import annotations

import hashlib
import json
from pathlib import Path
import re
import stat
import sys
from typing import Any, Dict, Optional
import unittest
import urllib.request
import zipfile

from tools.e2e.harness import (
    AdbDevice,
    ArtifactCollector,
    CliResult,
    CliRunConfigurationHelper,
    DeviceManager,
    E2eTestCase,
    IsolatedWorker,
    JuggClient,
    MockJuggServer,
    ProjectWorkspace,
    get_runtime_context,
)
from tools.e2e.suites.tier2_device_core._helpers import (
    APP_PACKAGE,
    assert_incremental_deploy_ok,
    launch_probe_and_read_snapshot,
    resolve_tier2_device,
)

KOTLIN_PROBE_REL = (
    "app/src/main/java/com/sickworm/jugg/demo/testcase/e2e/E2eKotlinProbe.kt"
)
STRINGS_XML_REL = "app/src/main/res/values/strings.xml"

SENTINEL_SECRET = "E2E_TOP_SECRET_PW_999"
PUBLIC_REPORT_URL = "https://jugg.sickworm.com/report_issue"
_LOCAL_FILE_RE = re.compile(r"^\s*Local file:\s*(.+?)\s*$", re.MULTILINE)
_REPORT_HTTPS_SANDBOX_OPTS = (
    "-Dhttp.proxyHost=127.0.0.1 "
    "-Dhttp.proxyPort=1 "
    "-Dhttps.proxyHost=127.0.0.1 "
    "-Dhttps.proxyPort=1 "
    "-Dhttp.nonProxyHosts=127.0.0.1|localhost"
)
_LOOPBACK_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def _discover_worker_mcp_port(worker: IsolatedWorker) -> int:
    """Resolve the active standalone daemon HTTP port for an isolated worker."""
    port_cache = worker.cache_dir / "port"
    if port_cache.is_file():
        raw = port_cache.read_text(encoding="utf-8", errors="replace").strip()
        if raw.isdigit():
            return int(raw)
    start, end = worker.port_range
    for port in range(start, end + 1):
        try:
            body = json.dumps({
                "jsonrpc": "2.0",
                "id": 1,
                "method": "tools/list",
                "params": {},
            }).encode("utf-8")
            req = urllib.request.Request(
                f"http://127.0.0.1:{port}/jugg-mcp",
                data=body,
                headers={"Content-Type": "application/json"},
                method="POST",
            )
            with _LOOPBACK_OPENER.open(req, timeout=2) as resp:
                if resp.status == 200:
                    return port
        except Exception:
            continue
    raise RuntimeError(
        f"Unable to discover active MCP port for worker in range {worker.port_range_str}"
    )


def _call_mcp_tool(
    port: int,
    tool_name: str,
    arguments: Dict[str, Any],
    timeout: int = 60,
) -> Dict[str, Any]:
    """Send a JSON-RPC 2.0 tools/call request directly to the isolated daemon."""
    payload = json.dumps({
        "jsonrpc": "2.0",
        "id": 1,
        "method": "tools/call",
        "params": {
            "name": tool_name,
            "arguments": arguments,
        },
    }).encode("utf-8")
    req = urllib.request.Request(
        f"http://127.0.0.1:{port}/jugg-mcp",
        data=payload,
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    with _LOOPBACK_OPENER.open(req, timeout=timeout) as resp:
        envelope = json.loads(resp.read().decode("utf-8"))
    result = envelope.get("result")
    if isinstance(result, dict):
        structured = result.get("structuredContent")
        if isinstance(structured, dict):
            return structured
    return envelope


def _extract_report_zip_path(stdout: str) -> Path:
    """Parse the Local file path emitted by ``jugg report``."""
    match = _LOCAL_FILE_RE.search(stdout)
    if not match:
        raise AssertionError(
            f"Could not find 'Local file:' line in jugg report output:\n{stdout}"
        )
    return Path(match.group(1).strip())


class TestReleaseAndCustomScriptsE2e(E2eTestCase):
    """Verify release minify incremental deploy, custom APK sign scripts, and standalone install rejection."""

    device: AdbDevice
    device_manager: Optional[DeviceManager]
    workspace: ProjectWorkspace
    worker: IsolatedWorker
    client: JuggClient
    run_config: CliRunConfigurationHelper
    baseline_result: CliResult

    @classmethod
    def setUpClass(cls) -> None:
        super().setUpClass()
        ctx = get_runtime_context()
        cls.device_manager = None
        cls.workspace = None  # type: ignore[assignment]
        cls.worker = None  # type: ignore[assignment]
        try:
            cls.device, cls.device_manager = resolve_tier2_device(ctx)
            cls.device.uninstall(APP_PACKAGE)
            cls.workspace = ProjectWorkspace.from_demo_project(
                repo_root=ctx.repo_root,
                keep_dir=ctx.keep_artifacts,
            )

            # Keep Application and AppComponentFactory subclasses in the isolated demo workspace
            # so BootstrapApplication can instantiate MyApplication under AGP 7.3.1 release R8.
            # Keep E2eKotlinProbe.getValue() with allowobfuscation so R8 still obfuscates its
            # names (exercising DexMinifyCompiler remapping) without constant-folding it away.
            cls.workspace.append_text(
                "app/proguard-rules.pro",
                (
                    "\n# E2E release minify fixture: preserve manifest Application & AppComponentFactory\n"
                    "-keep class * extends android.app.Application { *; }\n"
                    "-keep class * extends android.app.AppComponentFactory { *; }\n"
                    "-keep,allowobfuscation class com.sickworm.jugg.demo.testcase.e2e.E2eKotlinProbe {\n"
                    "    public java.lang.String getValue();\n"
                    "}\n"
                ),
            )
            cls.workspace.commit(
                "e2e fixture: keep Application and AppComponentFactory for release minify",
                paths=("app/proguard-rules.pro",),
            )

            cls.worker = IsolatedWorker(ctx=ctx, name="tier2_release_and_scripts")
            cls.client = JuggClient(
                cls.worker,
                project_dir=cls.workspace.project_dir,
                default_serial=cls.device.serial,
            )
            cls.run_config = CliRunConfigurationHelper(cls.workspace.project_dir)
            cls.run_config.switch_to_release(
                module_name="app",
                variant="release",
                compile_command="./gradlew :app:assembleRelease",
                output_apk_name="build/app/outputs/apk/release/*.apk",
            )
            cls.baseline_result = cls.client.gradle_build(timeout=600)
            if (
                not cls.baseline_result.ok
                or cls.baseline_result.is_compile_success is not True
                or cls.baseline_result.is_deploy_success is not True
            ):
                raise RuntimeError(
                    "Release minify baseline gradle-build failed in setUpClass: "
                    f"rc={cls.baseline_result.returncode}, "
                    f"message={cls.baseline_result.message!r}\n"
                    f"STDOUT:\n{cls.baseline_result.stdout}\n"
                    f"STDERR:\n{cls.baseline_result.stderr}"
                )
        except BaseException:
            try:
                ArtifactCollector(ctx.artifacts_dir).collect(
                    f"{cls.__module__}.{cls.__name__}.setUpClass",
                    worker=cls.worker,
                    project_dir=(
                        cls.workspace.project_dir if cls.workspace is not None else None
                    ),
                )
            except Exception:
                pass
            try:
                if cls.worker is not None:
                    try:
                        cls.worker.stop(timeout=30)
                    finally:
                        cls.worker.close()
            finally:
                try:
                    if cls.workspace is not None:
                        cls.workspace.close()
                finally:
                    if cls.device_manager is not None:
                        cls.device_manager.stop_started_emulators()
            raise

    @classmethod
    def tearDownClass(cls) -> None:
        try:
            if getattr(cls, "worker", None) is not None:
                try:
                    cls.worker.stop(timeout=30)
                finally:
                    cls.worker.close()
        finally:
            try:
                if getattr(cls, "workspace", None) is not None:
                    cls.workspace.close()
            finally:
                try:
                    if getattr(cls, "device_manager", None) is not None:
                        cls.device_manager.stop_started_emulators()
                finally:
                    super().tearDownClass()

    def setUp(self) -> None:
        super().setUp()
        self._e2e_workers.append(self.worker)
        self._e2e_workspaces.append(self.workspace)

    def _assert_cli_failed(self, result: CliResult, context: str) -> None:
        """Assert that a CliResult failed (either non-zero exit code or structured error)."""
        self.assertFalse(
            result.ok,
            f"{context}: expected CLI command to fail, got ok result: "
            f"rc={result.returncode}, json={result.json_data}, stdout={result.stdout!r}",
        )

    def _write_executable_script(self, rel_path: str, content: str) -> Path:
        script_path = self.workspace.project_dir / rel_path
        script_path.parent.mkdir(parents=True, exist_ok=True)
        script_path.write_text(content, encoding="utf-8")
        script_path.chmod(
            script_path.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH
        )
        return script_path

    def test_01_release_minify_baseline_and_incremental_deploy(self) -> None:
        """Verify minified release baseline (with R8 mapping.txt) and incremental Kotlin + string deploy."""
        mapping_file = (
            self.workspace.project_dir
            / "build"
            / "app"
            / "outputs"
            / "mapping"
            / "release"
            / "mapping.txt"
        )
        self.assertTrue(
            mapping_file.is_file(),
            f"Expected R8 obfuscation mapping.txt after release baseline build: {mapping_file}",
        )

        base_snapshot = launch_probe_and_read_snapshot(self.device)
        self.assertEqual(
            base_snapshot.get("kotlin"),
            "kotlin_v1",
            f"Unexpected release baseline kotlin probe: {base_snapshot}",
        )
        self.assertEqual(
            base_snapshot.get("string"),
            "string_v1",
            f"Unexpected release baseline string probe: {base_snapshot}",
        )

        try:
            self.workspace.replace_text(
                KOTLIN_PROBE_REL,
                'fun getValue(): String = "kotlin_v1"',
                'fun getValue(): String = "kotlin_release_v2"',
            )
            self.workspace.replace_text(
                STRINGS_XML_REL,
                '<string name="e2e_probe_string">string_v1</string>',
                '<string name="e2e_probe_string">string_release_v2</string>',
            )
            refresh = self.client.status(refresh_changes=True, timeout=60)
            self.assert_cli_ok(refresh, "refresh before release incremental deploy")

            inc_res = self.client.deploy(timeout=300)
            assert_incremental_deploy_ok(
                self,
                inc_res,
                expected_filenames=("E2eKotlinProbe.kt", "strings.xml"),
                context="release minify incremental deploy",
            )

            updated_snapshot = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(
                updated_snapshot.get("kotlin"),
                "kotlin_release_v2",
                f"Expected updated Kotlin value in release app: {updated_snapshot}",
            )
            self.assertEqual(
                updated_snapshot.get("string"),
                "string_release_v2",
                f"Expected updated string resource in release app: {updated_snapshot}",
            )
            self.assertTrue(
                self.device.pidof(APP_PACKAGE),
                "Release app process should remain alive after incremental deploy",
            )
        finally:
            self.workspace.restore_sources()
            self.client.status(refresh_changes=True, timeout=60)

    @unittest.skipIf(sys.platform == "win32", "POSIX shell script fixture")
    def test_02_custom_apk_sign_script_success_and_failure(self) -> None:
        """Verify custom APK sign script executes on embedded deploy and exposes non-zero exit failures."""
        marker_file = self.worker.base_dir / "e2e_custom_sign_marker.txt"
        ok_script_rel = "scripts/e2e-sign-ok.sh"
        fail_script_rel = "scripts/e2e-sign-fail.sh"
        ok_script: Optional[Path] = None
        fail_script: Optional[Path] = None

        try:
            if marker_file.exists():
                marker_file.unlink()
            ok_script = self._write_executable_script(
                ok_script_rel,
                (
                    "#!/bin/bash\n"
                    "set -eu\n"
                    f'printf \'%s\\n\' "$1" >> "{marker_file}"\n'
                    'exec "$(dirname "$0")/sign-system-apk.sh" "$1"\n'
                ),
            )
            fail_script = self._write_executable_script(
                fail_script_rel,
                (
                    "#!/bin/bash\n"
                    'echo "E2E_CUSTOM_SIGN_SCRIPT_FAILURE" >&2\n'
                    "exit 42\n"
                ),
            )

            set_emb = self.client.settings(
                "set", "isEmbeddedToApk", "true", "--confirm", "true", timeout=60
            )
            self.assert_cli_ok(set_emb, "enable isEmbeddedToApk")

            self.run_config.configure_custom_sign_script(f"./{ok_script_rel}", enabled=True)

            self.workspace.replace_text(
                KOTLIN_PROBE_REL,
                'fun getValue(): String = "kotlin_v1"',
                'fun getValue(): String = "kotlin_custom_sign_ok"',
            )
            refresh_ok = self.client.status(refresh_changes=True, timeout=60)
            self.assert_cli_ok(refresh_ok, "refresh before custom sign success deploy")

            deploy_ok = self.client.deploy(timeout=300)
            assert_incremental_deploy_ok(
                self,
                deploy_ok,
                expected_filenames=("E2eKotlinProbe.kt",),
                context="custom APK sign script success deploy",
            )

            self.assertTrue(
                marker_file.is_file(),
                f"Expected custom sign script marker file to be created: {marker_file}",
            )
            marker_lines = [
                line.strip()
                for line in marker_file.read_text(encoding="utf-8").splitlines()
                if line.strip()
            ]
            self.assertTrue(
                any(".apk" in line for line in marker_lines),
                f"Expected custom sign script marker to record an APK path, got: {marker_lines}",
            )

            snapshot = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(
                snapshot.get("kotlin"),
                "kotlin_custom_sign_ok",
                f"Expected device to run APK signed by custom sign script: {snapshot}",
            )

            # Now point to a failing sign script (exit 42) and verify deploy fails cleanly.
            self.run_config.configure_custom_sign_script(f"./{fail_script_rel}", enabled=True)
            self.workspace.replace_text(
                KOTLIN_PROBE_REL,
                'fun getValue(): String = "kotlin_custom_sign_ok"',
                'fun getValue(): String = "kotlin_custom_sign_fail"',
            )
            refresh_fail = self.client.status(refresh_changes=True, timeout=60)
            self.assert_cli_ok(refresh_fail, "refresh before failing sign script deploy")

            deploy_fail = self.client.deploy(timeout=300)
            self._assert_cli_failed(deploy_fail, "failing custom APK sign script deploy")
            self.assertIs(
                deploy_fail.is_deploy_success,
                False,
                f"Expected isDeploySuccess=False when sign script exits 42: {deploy_fail.json_data}",
            )
            combined = "\n".join([
                deploy_fail.message,
                str(deploy_fail.data.get("detail", "")),
                deploy_fail.stdout,
                deploy_fail.stderr,
            ])
            has_marker = "E2E_CUSTOM_SIGN_SCRIPT_FAILURE" in combined
            has_exit_code = (
                re.search(r"exit(?:\s+code)?\s*[:=]?\s*42\b", combined, re.IGNORECASE)
                is not None
            )
            self.assertTrue(
                has_marker or has_exit_code,
                f"Expected sign script failure marker or exit code 42 in diagnostics:\n{combined}",
            )
        finally:
            self.run_config.configure_custom_sign_script("", enabled=False)
            self.client.settings("reset", "isEmbeddedToApk", timeout=60)
            self.workspace.restore_sources()
            for tmp in (ok_script, fail_script, marker_file):
                if tmp is not None and tmp.exists():
                    try:
                        tmp.unlink()
                    except OSError:
                        pass
            self.client.status(refresh_changes=True, timeout=60)

    @unittest.skipIf(sys.platform == "win32", "POSIX shell script fixture")
    def test_03_custom_apk_install_script_rejected_in_standalone(self) -> None:
        """Standalone runtime rejects custom APK install scripts explicitly instead of ignoring them."""
        install_script_rel = "scripts/e2e-install.sh"
        install_script: Optional[Path] = None
        try:
            install_script = self._write_executable_script(
                install_script_rel,
                "#!/bin/bash\necho 'E2E_INSTALL_SCRIPT_SHOULD_NOT_RUN'\nexit 0\n",
            )
            self.run_config.configure_custom_install_script(
                f"./{install_script_rel}",
                enabled=True,
            )

            res = self.client.clean_reinstall(timeout=300)
            self._assert_cli_failed(res, "clean-reinstall with custom APK install script")
            self.assertIs(
                res.is_deploy_success,
                False,
                f"Expected isDeploySuccess=False when custom install script is configured: {res.json_data}",
            )
            combined = "\n".join([
                res.message,
                str(res.data.get("detail", "")),
                res.stdout,
                res.stderr,
            ]).lower()
            self.assertIn(
                "not supported by this deploy host",
                combined,
                f"Expected explicit unsupported deploy host error, got:\n{combined}",
            )
        finally:
            self.run_config.configure_custom_install_script("", enabled=False)
            if install_script is not None and install_script.exists():
                try:
                    install_script.unlink()
                except OSError:
                    pass


class TestReportAndMockServerE2e(E2eTestCase):
    """Verify local report review, secret redaction, tamper rejection, and mock serverUrl settings.

    ``mock_server`` intercepts the configurable ``serverUrl`` (``JuggServer``) setting, while
    the daemon JVM HTTPS proxy sandbox (``-Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=1``)
    guarantees that zero outbound HTTPS report uploads can leave loopback.
    """

    device: AdbDevice
    device_manager: Optional[DeviceManager]
    workspace: ProjectWorkspace
    worker: IsolatedWorker
    client: JuggClient
    mock_server: MockJuggServer
    probe_log_path: Path

    @classmethod
    def setUpClass(cls) -> None:
        super().setUpClass()
        ctx = get_runtime_context()
        cls.device_manager = None
        cls.workspace = None  # type: ignore[assignment]
        cls.worker = None  # type: ignore[assignment]
        cls.mock_server = None  # type: ignore[assignment]
        try:
            cls.device, cls.device_manager = resolve_tier2_device(ctx)
            cls.workspace = ProjectWorkspace.from_demo_project(
                repo_root=ctx.repo_root,
                keep_dir=ctx.keep_artifacts,
            )
            cls.worker = IsolatedWorker(
                ctx=ctx,
                name="tier2_report_and_mock",
                extra_env={
                    # Inject via both JUGG_STANDALONE_OPTS (dist launcher) and JAVA_TOOL_OPTIONS
                    # (installed bundle launcher) so outbound report uploads can never escape loopback.
                    "JUGG_STANDALONE_OPTS": _REPORT_HTTPS_SANDBOX_OPTS,
                    "JAVA_TOOL_OPTIONS": _REPORT_HTTPS_SANDBOX_OPTS,
                },
            )
            cls.client = JuggClient(
                cls.worker,
                project_dir=cls.workspace.project_dir,
                default_serial=cls.device.serial,
            )
            cls.mock_server = MockJuggServer().start()

            # Configure a sentinel secret in defaultCompileSettings and point serverUrl (JuggServer)
            # to MockJuggServer. Outbound HTTPS report endpoints remain blocked at loopback by the
            # JVM proxy sandbox above.
            template_json = json.dumps({"remoteSshPassword": SENTINEL_SECRET})
            set_secret = cls.client.settings(
                "set", "defaultCompileSettings", template_json, timeout=60
            )
            if not set_secret.ok:
                raise RuntimeError(
                    f"Failed to configure defaultCompileSettings: {set_secret.json_data or set_secret.stderr}"
                )

            set_url = cls.client.settings(
                "set", "serverUrl", cls.mock_server.base_url, "--confirm", "true", timeout=60
            )
            if not set_url.ok:
                raise RuntimeError(
                    f"Failed to configure serverUrl: {set_url.json_data or set_url.stderr}"
                )

            # Register the project so Jugg log directories are initialized.
            status = cls.client.status(timeout=180)
            if not status.ok:
                raise RuntimeError(
                    f"Failed initial status in TestReportAndMockServerE2e: {status.json_data or status.stderr}"
                )

            # Seed a Jugg log file in JuggPathManager.logDir containing the sentinel secret
            # to prove non-vacuous redaction during report-prepare.
            logs_root = cls.worker.jugg_root_dir / "log"
            standalone_dirs = [p for p in logs_root.rglob("standlone_cli") if p.is_dir()]
            if not standalone_dirs:
                raise RuntimeError(
                    f"Could not locate standlone_cli log directory under {logs_root}"
                )
            log_dir = standalone_dirs[0].parent
            cls.probe_log_path = log_dir / "e2e_redaction_probe.log"
            cls.probe_log_path.write_text(
                f"2026-12-07 INFO E2E probe line containing secret={SENTINEL_SECRET} "
                f"and raw {SENTINEL_SECRET}\n",
                encoding="utf-8",
            )
        except BaseException:
            try:
                ArtifactCollector(ctx.artifacts_dir).collect(
                    f"{cls.__module__}.{cls.__name__}.setUpClass",
                    worker=cls.worker,
                    project_dir=(
                        cls.workspace.project_dir if cls.workspace is not None else None
                    ),
                )
            except Exception:
                pass
            try:
                if cls.mock_server is not None:
                    cls.mock_server.stop()
            finally:
                try:
                    if cls.worker is not None:
                        try:
                            cls.worker.stop(timeout=30)
                        finally:
                            cls.worker.close()
                finally:
                    try:
                        if cls.workspace is not None:
                            cls.workspace.close()
                    finally:
                        if cls.device_manager is not None:
                            cls.device_manager.stop_started_emulators()
            raise

    @classmethod
    def tearDownClass(cls) -> None:
        try:
            if getattr(cls, "mock_server", None) is not None:
                cls.mock_server.stop()
        finally:
            try:
                if getattr(cls, "worker", None) is not None:
                    try:
                        cls.worker.stop(timeout=30)
                    finally:
                        cls.worker.close()
            finally:
                try:
                    if getattr(cls, "workspace", None) is not None:
                        cls.workspace.close()
                finally:
                    try:
                        if getattr(cls, "device_manager", None) is not None:
                            cls.device_manager.stop_started_emulators()
                    finally:
                        super().tearDownClass()

    def setUp(self) -> None:
        super().setUp()
        self._e2e_workers.append(self.worker)
        self._e2e_workspaces.append(self.workspace)

    def test_01_report_reject_keeps_local_zip_and_redacts_secrets(self) -> None:
        """Declining upload keeps the local ZIP and redacts sentinel secrets across every entry."""
        res = self.client.report(stdin_text="n\n", console="plain", timeout=120)
        self.assertEqual(
            res.returncode,
            0,
            f"Expected jugg report with 'n' to exit 0:\nSTDOUT:\n{res.stdout}\nSTDERR:\n{res.stderr}",
        )
        self.assertIn("Diagnostics bundle prepared:", res.stdout)
        self.assertIn("Total size:", res.stdout)
        self.assertIn("Upload destination:", res.stdout)
        self.assertIn("Files to upload:", res.stdout)
        self.assertIn(
            "Upload canceled. The diagnostics bundle was kept locally.",
            res.stdout,
        )
        self.assertEqual(
            len(self.mock_server.report_requests),
            0,
            "Declining upload must not send any request to /report_issue",
        )

        zip_path = _extract_report_zip_path(res.stdout)
        self.assertTrue(
            zip_path.is_file(),
            f"Expected local diagnostics ZIP to exist on disk: {zip_path}",
        )

        with zipfile.ZipFile(str(zip_path), "r") as zf:
            names = zf.namelist()
            self.assertIn("diagnostics/manifest.json", names)
            log_entries = [n for n in names if n.startswith("diagnostics/logs/")]
            self.assertTrue(
                log_entries,
                f"Expected diagnostics/logs/* entries in report ZIP, got: {names}",
            )
            probe_entry_name = "diagnostics/logs/e2e_redaction_probe.log"
            self.assertIn(
                probe_entry_name,
                names,
                f"Expected seeded probe log in report ZIP, got: {names}",
            )

            for entry_name in names:
                text = zf.read(entry_name).decode("utf-8", errors="replace")
                self.assertNotIn(
                    SENTINEL_SECRET,
                    text,
                    f"Sentinel secret leaked inside report ZIP entry {entry_name!r}",
                )

            redacted_probe = zf.read(probe_entry_name).decode("utf-8", errors="replace")
            self.assertIn(
                "[REDACTED]",
                redacted_probe,
                f"Expected [REDACTED] marker in {probe_entry_name}, got: {redacted_probe!r}",
            )

    def test_02_report_json_mode_still_prompts_and_eof_keeps_local_zip(self) -> None:
        """Even under --console=json, jugg report prints interactive review and keeps ZIP on EOF."""
        res = self.client.report(stdin_text="", console="json", timeout=120)
        self.assertEqual(
            res.returncode,
            0,
            f"Expected jugg --console=json report with EOF to exit 0:\n"
            f"STDOUT:\n{res.stdout}\nSTDERR:\n{res.stderr}",
        )
        self.assertIn("Diagnostics bundle prepared:", res.stdout)
        self.assertIn("Upload this diagnostics bundle? [Y/n]:", res.stdout)
        self.assertIn(
            "Upload canceled. The diagnostics bundle was kept locally.",
            res.stdout,
        )
        self.assertEqual(
            len(self.mock_server.report_requests),
            0,
            "EOF on review prompt must not trigger upload",
        )

        zip_path = _extract_report_zip_path(res.stdout)
        self.assertTrue(
            zip_path.is_file(),
            f"Expected local diagnostics ZIP to remain on disk after EOF: {zip_path}",
        )
        self.assertTrue(
            zipfile.is_zipfile(str(zip_path)),
            f"Expected valid ZIP archive at {zip_path}",
        )

    def test_03_report_upload_rejects_tampered_zip_before_network(self) -> None:
        """Tampering with a prepared ZIP causes report-upload to fail locally before HTTPS."""
        port = _discover_worker_mcp_port(self.worker)
        prepared = _call_mcp_tool(
            port,
            "report-prepare",
            {"projectDir": str(self.workspace.project_dir)},
        )
        self.assertEqual(
            prepared.get("status"),
            "OK",
            f"Direct MCP report-prepare failed: {prepared}",
        )
        prep_data = prepared.get("data", {})
        report_id = str(prep_data.get("reportId", ""))
        sha256 = str(prep_data.get("sha256", ""))
        file_path = Path(str(prep_data.get("filePath", "")))

        self.assertTrue(report_id, f"Missing reportId in report-prepare response: {prepared}")
        self.assertEqual(len(sha256), 64, f"Invalid sha256 in report-prepare response: {prepared}")
        self.assertTrue(file_path.is_file(), f"Prepared ZIP does not exist: {file_path}")

        # Tamper with the ZIP on disk so SHA-256 verification fails locally before any network I/O.
        with file_path.open("ab") as fp:
            fp.write(b"E2E_TAMPERED_PAYLOAD")

        upload_resp = _call_mcp_tool(
            port,
            "report-upload",
            {
                "projectDir": str(self.workspace.project_dir),
                "reportId": report_id,
                "sha256": sha256,
            },
        )
        self.assertEqual(
            upload_resp.get("status"),
            "ERROR",
            f"Expected report-upload to reject tampered ZIP locally, got: {upload_resp}",
        )
        upload_msg = str(upload_resp.get("message", ""))
        self.assertIn(
            "changed after confirmation",
            upload_msg.lower(),
            f"Expected tamper rejection message from IssueReportBundleReader, got: {upload_msg!r}",
        )
        self.assertEqual(
            len(self.mock_server.report_requests),
            0,
            "Tampered ZIP must be rejected locally before any network upload",
        )

    def test_04_settings_server_url_points_to_mock_server_and_resets(self) -> None:
        """Verify serverUrl pins to MockJuggServer (-1 expiry) and resets back to automatic selection."""
        self.addCleanup(
            lambda: self.client.settings(
                "set",
                "serverUrl",
                self.mock_server.base_url,
                "--confirm",
                "true",
                timeout=60,
            )
        )
        get_before = self.client.settings("get", "serverUrl", timeout=60)
        self.assert_cli_ok(get_before, "settings get serverUrl")
        self.assertEqual(
            get_before.data.get("value"),
            self.mock_server.base_url,
            f"Expected serverUrl to match mock server: {get_before.json_data}",
        )

        expire_before = self.client.settings("get", "serverExpireTimeMill", timeout=60)
        self.assert_cli_ok(expire_before, "settings get serverExpireTimeMill before reset")
        self.assertEqual(
            expire_before.data.get("value"),
            -1,
            f"Expected pinned custom serverExpireTimeMill=-1 before reset: {expire_before.json_data}",
        )

        reset_res = self.client.settings("reset", "serverUrl", timeout=60)
        self.assert_cli_ok(reset_res, "settings reset serverUrl")
        self.assertIs(
            reset_res.data.get("changed"),
            True,
            f"Expected settings reset serverUrl to report changed=True: {reset_res.json_data}",
        )

        # After reset, automatic selection restores non-negative expiry (0 if no bundled rule
        # matched, or >0 with a selected automatic serverUrl).
        expire_after = self.client.settings("get", "serverExpireTimeMill", timeout=60)
        self.assert_cli_ok(expire_after, "settings get serverExpireTimeMill after reset")
        expire_val = expire_after.data.get("value")
        self.assertIsInstance(
            expire_val,
            int,
            f"Expected integer serverExpireTimeMill after reset: {expire_after.json_data}",
        )
        self.assertGreaterEqual(
            expire_val,
            0,
            f"Expected automatic serverExpireTimeMill >= 0 after reset: {expire_after.json_data}",
        )

        get_after = self.client.settings("get", "serverUrl", timeout=60)
        self.assert_cli_ok(get_after, "settings get serverUrl after reset")
        if expire_val > 0:
            self.assertNotEqual(
                get_after.data.get("value"),
                self.mock_server.base_url,
                f"Expected automatic serverUrl to replace mock URL when expiry > 0: {get_after.json_data}",
            )

    def _assert_sandbox_network_upload_failure(self, text: str, context: str) -> None:
        """Assert that a report-upload failure happened at the sandboxed network layer, not locally."""
        self.assertIn(
            "report-upload failed.",
            text,
            f"{context}: expected failure in report-upload stage:\n{text}",
        )
        lower = text.lower()
        for unexpected_local_err in (
            "changed after confirmation",
            "invalid report id",
            "invalid diagnostics",
            "does not exist",
            "unredacted",
            "upload url",
            "not found",
            "unknown tool",
            "tool_not_found",
            "invalid_params",
        ):
            self.assertNotIn(
                unexpected_local_err,
                lower,
                f"{context}: expected network/proxy failure rather than local error "
                f"{unexpected_local_err!r}:\n{text}",
            )
        network_tokens = (
            "127.0.0.1",
            "connect",
            "refused",
            "proxy",
            "socket",
            "timeout",
            "ssl",
            "eof",
        )
        self.assertTrue(
            any(token in lower for token in network_tokens),
            f"{context}: expected explicit network/proxy rejection token {network_tokens} in:\n{text}",
        )

    def test_05_report_confirm_upload_sandbox_failure_preserves_zip(self) -> None:
        """REP-01b: Confirming ``jugg report`` reaches report-upload, fails cleanly under HTTPS sandbox, and preserves local ZIP.

        CLI ``report-prepare`` / ``report-upload`` intentionally targets the fixed public endpoint
        (``https://jugg.sickworm.com/report_issue``) rather than custom ``serverUrl`` so logs remain
        redacted. Positive HTTP 200 multipart upload coverage is owned by L1 tests
        (``IssueReportUploaderTest`` / ``ReportIssueMcpToolActionTest``), while this E2E verifies the
        live interactive confirmation -> local SHA-256 verification -> network failure -> local ZIP
        preservation flow without leaking any outbound traffic past loopback.
        """
        self.mock_server.clear_requests()

        # Part 1: interactive `jugg report` with 'y\n' under _REPORT_HTTPS_SANDBOX_OPTS.
        res = self.client.report(stdin_text="y\n", console="plain", timeout=120)
        self.assertNotEqual(
            res.returncode,
            0,
            f"Expected jugg report confirmation to fail under HTTPS loopback sandbox:\n"
            f"STDOUT:\n{res.stdout}\nSTDERR:\n{res.stderr}",
        )
        self.assertIn("Diagnostics bundle prepared:", res.stdout)
        self.assertIn(
            f"Upload destination: {PUBLIC_REPORT_URL}",
            res.stdout,
            f"Expected public upload destination in review output:\n{res.stdout}",
        )
        self.assertIn("Upload this diagnostics bundle? [Y/n]:", res.stdout)
        self.assertNotIn(
            "Upload canceled.",
            res.stdout,
            f"Confirming with 'y' must not be treated as user cancellation:\n{res.stdout}",
        )

        self.assertIn(
            "status: ERROR",
            res.stderr,
            f"Expected structured CLI error on stderr:\nSTDOUT:\n{res.stdout}\nSTDERR:\n{res.stderr}",
        )
        self._assert_sandbox_network_upload_failure(res.stderr, "CLI jugg report confirm upload")
        self.assertEqual(
            len(self.mock_server.report_requests),
            0,
            "CLI report-upload must not redirect redacted public uploads to custom serverUrl",
        )

        # Verify local ZIP remains intact, valid, and redacted on disk after upload failure.
        cli_zip_path = _extract_report_zip_path(res.stdout)
        self.assertTrue(
            cli_zip_path.is_file(),
            f"Expected local diagnostics ZIP to remain on disk after upload failure: {cli_zip_path}",
        )
        self.assertTrue(
            zipfile.is_zipfile(str(cli_zip_path)),
            f"Expected valid ZIP archive preserved at {cli_zip_path}",
        )
        with zipfile.ZipFile(str(cli_zip_path), "r") as zf:
            names = zf.namelist()
            self.assertIn("diagnostics/manifest.json", names)
            manifest = json.loads(zf.read("diagnostics/manifest.json").decode("utf-8"))
            self.assertEqual(
                manifest.get("reportId"),
                cli_zip_path.stem,
                f"Manifest reportId should match local ZIP filename: {manifest}",
            )
            for entry_name in names:
                text = zf.read(entry_name).decode("utf-8", errors="replace")
                self.assertNotIn(
                    SENTINEL_SECRET,
                    text,
                    f"Sentinel secret leaked inside preserved ZIP entry {entry_name!r}",
                )

        # Part 2: direct MCP report-prepare -> report-upload proves exact SHA-256 passes local
        # verification, fails at HTTPS network layer, and keeps byte-identical ZIP on disk.
        port = _discover_worker_mcp_port(self.worker)
        prepared = _call_mcp_tool(
            port,
            "report-prepare",
            {"projectDir": str(self.workspace.project_dir)},
        )
        self.assertEqual(
            prepared.get("status"),
            "OK",
            f"Direct MCP report-prepare failed: {prepared}",
        )
        prep_data = prepared.get("data", {})
        report_id = str(prep_data.get("reportId", ""))
        prep_sha256 = str(prep_data.get("sha256", ""))
        prep_file_path = Path(str(prep_data.get("filePath", "")))
        self.assertEqual(
            prep_data.get("uploadUrl"),
            PUBLIC_REPORT_URL,
            f"Expected report-prepare uploadUrl={PUBLIC_REPORT_URL!r}, got: {prep_data}",
        )
        self.assertTrue(prep_file_path.is_file(), f"Missing prepared ZIP: {prep_file_path}")
        sha_before = hashlib.sha256(prep_file_path.read_bytes()).hexdigest()
        self.assertEqual(
            sha_before,
            prep_sha256.lower(),
            "On-disk ZIP SHA-256 before upload must match report-prepare digest",
        )

        upload_resp = _call_mcp_tool(
            port,
            "report-upload",
            {
                "projectDir": str(self.workspace.project_dir),
                "reportId": report_id,
                "sha256": prep_sha256,
            },
        )
        self.assertEqual(
            upload_resp.get("status"),
            "ERROR",
            f"Expected sandboxed report-upload to fail at network layer: {upload_resp}",
        )
        upload_msg = str(upload_resp.get("message", ""))
        self._assert_sandbox_network_upload_failure(upload_msg, "Direct MCP report-upload")
        self.assertTrue(
            prep_file_path.is_file(),
            f"Prepared ZIP must remain on disk after report-upload network failure: {prep_file_path}",
        )
        sha_after = hashlib.sha256(prep_file_path.read_bytes()).hexdigest()
        self.assertEqual(
            sha_after,
            prep_sha256.lower(),
            "On-disk ZIP SHA-256 after failed report-upload must remain byte-identical to prepare",
        )
        self.assertEqual(
            len(self.mock_server.report_requests),
            0,
            "No request should be sent to MockJuggServer during public report-upload",
        )
