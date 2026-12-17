"""IDE E2E Suite: IDEA Host cache snapshot save and automatic pre-fallback recovery on IDEA Run.

Covers:
- IDE-01: In an isolated Android Studio instance, run a baseline Jugg Run Configuration, save a
  branch cache snapshot via ``jugg --runtime idea cache save``, switch to branch B and overwrite
  active cache/device via a full Gradle IDEA Run, then switch back to branch A and trigger a
  normal IDEA Run via ``IdeE2eServer``. Verifies that ``JuggManager`` auto-recovers the snapshot
  under its write lock without triggering Gradle, refreshes Control Panel / CompileContext /
  FileChangeManager, and deploys A's baseline Java + current Kotlin edit with zero B leakage.
"""

from __future__ import annotations

import os
from pathlib import Path
import subprocess
import unittest
from typing import Optional

from tools.e2e.harness import (
    AdbDevice,
    DeviceManager,
    ProjectWorkspace,
)
from tools.e2e.suites.tier2_device_core._helpers import (
    APP_PACKAGE,
    launch_probe_and_read_snapshot,
)
from tools.e2e.ide.ide_harness import (
    IdeE2eConfig,
    IsolatedStudioInstance,
    get_ide_e2e_config,
    pin_workspace_gradle_jdk17,
    read_combined_jugg_logs,
    write_idea_jugg_run_config,
)

JAVA_PROBE_REL = "app/src/main/java/com/sickworm/jugg/demo/testcase/e2e/E2eJavaProbe.java"
KOTLIN_PROBE_REL = "app/src/main/java/com/sickworm/jugg/demo/testcase/e2e/E2eKotlinProbe.kt"
APP_BUILD_GRADLE_REL = "app/build.gradle"


def _run_git(project_dir: Path, *args: str, check: bool = True) -> subprocess.CompletedProcess:
    env = os.environ.copy()
    env["GIT_TERMINAL_PROMPT"] = "0"
    return subprocess.run(
        ["git", *args],
        cwd=str(project_dir),
        env=env,
        capture_output=True,
        text=True,
        check=check,
    )


class TestIdeCacheRecovery(unittest.TestCase):
    """Isolated Android Studio E2E test for IDEA-hosted cache save and Run auto-recovery."""

    config: IdeE2eConfig
    device: AdbDevice
    device_manager: Optional[DeviceManager] = None
    workspace: Optional[ProjectWorkspace] = None
    studio: Optional[IsolatedStudioInstance] = None

    @classmethod
    def setUpClass(cls) -> None:
        super().setUpClass()
        cls.config = get_ide_e2e_config()
        cls.device_manager = DeviceManager()
        cls.workspace = None
        cls.studio = None

        try:
            if cls.config.serial:
                cls.device = cls.device_manager.ensure_online_device(
                    preferred_serial=cls.config.serial
                )
            else:
                cls.device = cls.device_manager.ensure_online_device(allow_physical=False)
            cls.device.wake_and_unlock()
            cls.device.uninstall(APP_PACKAGE)

            cls.workspace = ProjectWorkspace.from_demo_project(
                repo_root=cls.config.repo_root,
                keep_dir=cls.config.keep_artifacts,
            )
            pin_workspace_gradle_jdk17(cls.workspace)

            write_idea_jugg_run_config(
                cls.workspace.project_dir,
                name="jugg_e2e_app",
                compile_command="./gradlew :app:assembleDebug",
                output_apk_name="build/app/outputs/apk/debug/*.apk",
            )

            cls.studio = IsolatedStudioInstance(
                config=cls.config,
                plugin_zip=cls.config.require_plugin_zip(),
                name="suite_ide_cache_recovery",
                allowed_serials=[cls.device.serial],
            )
            cls.studio.start(
                cls.workspace.project_dir,
                wait_e2e=True,
                wait_mcp=True,
                wait_device=True,
                device_serial=cls.device.serial,
                timeout=240.0,
            )
            cls.studio.client.sync_event("SUCCEEDED")
        except BaseException:
            cls._cleanup_all(collect_label="suite_ide_cache_setUpClass_failure")
            raise

    @classmethod
    def _cleanup_all(cls, collect_label: Optional[str] = None) -> None:
        if collect_label and cls.studio is not None:
            try:
                cls.studio.collect_logs(cls.config.artifacts_dir / collect_label)
            except Exception:
                pass
        try:
            if cls.studio is not None:
                cls.studio.close()
        finally:
            try:
                if cls.workspace is not None:
                    cls.workspace.close()
            finally:
                if cls.device_manager is not None:
                    cls.device_manager.stop_started_emulators()

    @classmethod
    def tearDownClass(cls) -> None:
        try:
            cls._cleanup_all()
        finally:
            super().tearDownClass()

    def test_01_ide_cache_save_and_auto_recover_on_run(self) -> None:
        """IDE-01: IDEA baseline Run -> cache save -> branch B Gradle Run -> return to A -> IDEA Run auto-recovers."""
        assert self.studio is not None
        assert self.workspace is not None
        client = self.studio.client
        client.wait_for_device_ready(serial=self.device.serial)

        cli = self.studio.make_cli_client(
            project_dir=self.workspace.project_dir,
            default_serial=self.device.serial,
            runtime="idea",
        )
        orig_branch = _run_git(self.workspace.project_dir, "rev-parse", "--abbrev-ref", "HEAD").stdout.strip()
        snap_id: Optional[str] = None
        branch_b = "ide-e2e/cache-branch-b"

        try:
            # 1. Baseline full IDEA Run on branch A.
            prev_id = client.latest_run_id()
            self.assertEqual(client.run_configuration("run", "jugg_e2e_app"), "jugg_e2e_app")
            base_summary = client.wait_for_run_completion(prev_task_id=prev_id, timeout=360.0)
            self.assertEqual(base_summary.get("status"), "SUCCEEDED", f"Baseline IDE Run failed: {base_summary}")

            snap_a0 = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(snap_a0.get("java"), "java_v1", snap_a0)
            self.assertEqual(snap_a0.get("kotlin"), "kotlin_v1", snap_a0)

            # 2. Save branch A snapshot through the IDEA MCP runtime.
            save_res = cli.cache("save", timeout=300)
            self.assertTrue(save_res.ok, f"IDEA cache save failed: {save_res.stdout}\n{save_res.stderr}")
            self.assertIn(save_res.data.get("outcome"), ("saved", "unchanged"), save_res.stdout)
            snap_id = save_res.data.get("snapshotId")
            self.assertTrue(isinstance(snap_id, str) and snap_id.startswith("snap_"), save_res.stdout)

            # 3. Switch to branch B with a build.gradle + Java probe change, run full IDEA Run to overwrite cache & device.
            # Set Force Gradle for branch B so IDEA executes a full build directly instead of blocking on BuildChangesConfirmDialog.
            _run_git(self.workspace.project_dir, "checkout", "-q", "-b", branch_b)
            self.workspace.replace_text(JAVA_PROBE_REL, 'return "java_v1";', 'return "java_ide_branch_b";')
            build_gradle = self.workspace.path(APP_BUILD_GRADLE_REL)
            build_gradle.write_text(
                build_gradle.read_text(encoding="utf-8") + "\n// ide e2e branch b gradle change\n",
                encoding="utf-8",
            )
            _run_git(self.workspace.project_dir, "add", JAVA_PROBE_REL, APP_BUILD_GRADLE_REL)
            _run_git(self.workspace.project_dir, "commit", "-q", "-m", "IDE E2E branch B change")
            client.refresh_file_changes()

            client.invoke(
                "com.sickworm.intellij.jugg.compiler.ForceGradleCompileHelper",
                "setForceGradleCompileNextTime",
                [True],
                include_project_dir=False,
                edt=True,
            ).raise_for_error("setForceGradleCompileNextTime(true) for branch B")

            prev_id = client.latest_run_id()
            self.assertEqual(client.run_configuration("run", "jugg_e2e_app"), "jugg_e2e_app")
            b_summary = client.wait_for_run_completion(prev_task_id=prev_id, timeout=360.0)
            self.assertEqual(b_summary.get("status"), "SUCCEEDED", f"Branch B IDE Run failed: {b_summary}")

            snap_b = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(snap_b.get("java"), "java_ide_branch_b", snap_b)

            # 4. Switch back to branch A, edit Kotlin probe, and trigger normal IDEA Run -> must auto-recover without Gradle
            #    and without prompting BuildChangesConfirmDialog!
            _run_git(self.workspace.project_dir, "checkout", "-q", orig_branch)
            self.workspace.replace_text(KOTLIN_PROBE_REL, '= "kotlin_v1"', '= "kotlin_ide_recovered"')
            client.refresh_file_changes()

            prev_id = client.latest_run_id()
            self.assertEqual(client.run_configuration("run", "jugg_e2e_app"), "jugg_e2e_app")
            recovered_summary = client.wait_for_run_completion(prev_task_id=prev_id, timeout=240.0)
            self.assertEqual(
                recovered_summary.get("status"),
                "SUCCEEDED",
                f"Recovered IDE Run failed: {recovered_summary}",
            )
            self.assertEqual(
                recovered_summary.get("compileMode"),
                "INCREMENTAL",
                f"Expected IDEA Run to auto-recover and compile incrementally, got: {recovered_summary}",
            )

            logs = read_combined_jugg_logs(self.workspace.project_dir, self.studio)
            self.assertIn(
                f"Auto-recovered cache snapshot {snap_id}",
                logs,
                "Expected JuggManager/JuggCompilerHelper auto-recovery log for branch A snapshot",
            )

            # Verify Control Panel snapshot & live device probe (Java=A, Kotlin=current edit, zero B leakage).
            panel = client.panel_snapshot()
            recent_runs = panel.get("recentRuns") or []
            self.assertTrue(recent_runs, f"Expected Control Panel recentRuns to be populated: {panel}")
            self.assertEqual(recent_runs[0].get("compileMode"), "INCREMENTAL", recent_runs[0])

            snap_a = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(snap_a.get("java"), "java_v1", f"Branch B leaked into IDE branch A: {snap_a}")
            self.assertEqual(snap_a.get("kotlin"), "kotlin_ide_recovered", snap_a)
        finally:
            if snap_id is not None:
                try:
                    cli.cache("drop", snap_id, timeout=60)
                except Exception:
                    pass
            _run_git(self.workspace.project_dir, "checkout", "--", KOTLIN_PROBE_REL, check=False)
            _run_git(self.workspace.project_dir, "checkout", "-q", orig_branch, check=False)
            _run_git(self.workspace.project_dir, "branch", "-D", branch_b, check=False)
            try:
                client.refresh_file_changes()
            except Exception:
                pass
