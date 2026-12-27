"""Tier 2 E2E suite: release minify and custom APK sign/install scripts.

Report redaction and MockJuggServer coverage lives in
``tools/e2e/suites/tier1_no_device/test_report_and_mock_server.py``.
"""

from __future__ import annotations

from pathlib import Path
import re
import stat
import sys
from typing import Optional
import unittest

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
    resolve_tier2_device,
)

KOTLIN_PROBE_REL = (
    "app/src/main/java/com/sickworm/jugg/demo/testcase/e2e/E2eKotlinProbe.kt"
)
STRINGS_XML_REL = "app/src/main/res/values/strings.xml"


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
