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
import time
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
        branch_b_snap_id: Optional[str] = None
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

            # 4. Switch back to branch A, edit Kotlin probe, and trigger normal IDEA Run -> must prompt to back up
            #    branch B before overwriting, auto-recover branch A without Gradle, and skip BuildChangesConfirmDialog!
            _run_git(self.workspace.project_dir, "checkout", "-q", orig_branch)
            self.workspace.replace_text(KOTLIN_PROBE_REL, '= "kotlin_v1"', '= "kotlin_ide_recovered"')
            client.refresh_file_changes()

            client.invoke(
                "com.sickworm.intellij.jugg.ide.e2e.IdeE2eServer",
                "clearQueuedDialogResults",
                [],
                include_project_dir=False,
                edt=False,
            ).raise_for_error("clearQueuedDialogResults before returning to branch A")
            client.invoke(
                "com.sickworm.intellij.jugg.ide.e2e.IdeE2eServer",
                "queueDialogResult",
                ["POSITIVE", False],
                include_project_dir=False,
                edt=False,
            ).raise_for_error("queueDialogResult(POSITIVE) for branch-switch backup")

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

            captured_dialog = client.invoke(
                "com.sickworm.intellij.jugg.ide.e2e.IdeE2eServer",
                "lastInterceptedDialog",
                [],
                include_project_dir=False,
                edt=False,
            ).raise_for_error("lastInterceptedDialog after branch-switch backup")
            self.assertIsInstance(captured_dialog, dict, f"Expected branch-switch backup dialog: {captured_dialog}")
            self.assertEqual(captured_dialog.get("title"), "Back up compilation cache before switching")
            self.assertIn(branch_b, captured_dialog.get("content", ""))
            self.assertIn(orig_branch, captured_dialog.get("content", ""))

            listed_after_return = cli.cache("list", timeout=60)
            self.assertTrue(listed_after_return.ok, listed_after_return.stdout)
            snaps = listed_after_return.data.get("snapshots") or []
            branch_b_entries = [s for s in snaps if s.get("branch") == branch_b]
            self.assertTrue(branch_b_entries, f"Expected branch B snapshot to be backed up: {listed_after_return.stdout}")
            branch_b_snap_id = branch_b_entries[0].get("id")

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
            try:
                client.invoke(
                    "com.sickworm.intellij.jugg.ide.e2e.IdeE2eServer",
                    "clearQueuedDialogResults",
                    [],
                    include_project_dir=False,
                    edt=False,
                )
            except Exception:
                pass
            for sid in (branch_b_snap_id, snap_id):
                if sid is not None:
                    try:
                        cli.cache("drop", sid, timeout=60)
                    except Exception:
                        pass
            _run_git(self.workspace.project_dir, "checkout", "--", KOTLIN_PROBE_REL, check=False)
            _run_git(self.workspace.project_dir, "checkout", "-q", orig_branch, check=False)
            _run_git(self.workspace.project_dir, "branch", "-D", branch_b, check=False)
            try:
                client.refresh_file_changes()
            except Exception:
                pass


class TestIdeMultiVariantCacheRecovery(unittest.TestCase):
    """Isolated Android Studio E2E suite for multi-variant compile-command switch backup & recovery (Issue #74)."""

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
            cls.workspace.append_text("gradle.properties", "\njuggFlavorFixture=true\n")
            cls.workspace.commit("Enable product flavor fixture for IDE multi-variant cache E2E")

            write_idea_jugg_run_config(
                cls.workspace.project_dir,
                name="jugg_e2e_free",
                compile_command="./gradlew :app:assembleFreeDebug",
                output_apk_name="build/app/outputs/apk/free/debug/*.apk",
            )
            write_idea_jugg_run_config(
                cls.workspace.project_dir,
                name="jugg_e2e_pro",
                compile_command="./gradlew :app:assembleProDebug",
                output_apk_name="build/app/outputs/apk/pro/debug/*.apk",
            )
            write_idea_jugg_run_config(
                cls.workspace.project_dir,
                name="jugg_e2e_free_extra",
                compile_command="./gradlew :app:assembleFreeDebug -PjuggTag=extra",
                output_apk_name="build/app/outputs/apk/free/debug/*.apk",
            )

            cls.studio = IsolatedStudioInstance(
                config=cls.config,
                plugin_zip=cls.config.require_plugin_zip(),
                name="suite_ide_multivariant_cache",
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
            cls._cleanup_all(collect_label="suite_ide_multivariant_setUpClass_failure")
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

    def _queue_dialog(self, result: str, checkbox: bool = False) -> None:
        assert self.studio is not None
        self.studio.client.invoke(
            "com.sickworm.intellij.jugg.ide.e2e.IdeE2eServer",
            "queueDialogResult",
            [result, checkbox],
            include_project_dir=False,
            edt=False,
        ).raise_for_error(f"queueDialogResult({result}, {checkbox})")

    def _clear_queued_dialogs(self) -> None:
        assert self.studio is not None
        self.studio.client.invoke(
            "com.sickworm.intellij.jugg.ide.e2e.IdeE2eServer",
            "clearQueuedDialogResults",
            [],
            include_project_dir=False,
            edt=False,
        ).raise_for_error("clearQueuedDialogResults")

    def _last_captured_dialog(self) -> Optional[dict]:
        assert self.studio is not None
        res = self.studio.client.invoke(
            "com.sickworm.intellij.jugg.ide.e2e.IdeE2eServer",
            "lastInterceptedDialog",
            [],
            include_project_dir=False,
            edt=False,
        )
        val = res.raise_for_error("lastInterceptedDialog")
        return val if isinstance(val, dict) else None

    def _update_panel_setting(self, key: str, label: str, value: str) -> None:
        assert self.studio is not None
        self.studio.client.invoke(
            "panel",
            "updateSettingValue",
            [key, label, value],
            edt=True,
        ).raise_for_error(f"panel.updateSettingValue({key}={value})")

    def test_01_ide02_control_panel_auto_pingpong_fast_dedup_and_no_variant_leak(self) -> None:
        """IDE-02: Control Panel settings + auto switch backup/recovery ping-pong + fast dedup skip + no variant leak."""
        assert self.studio is not None
        assert self.workspace is not None
        client = self.studio.client
        client.wait_for_device_ready(serial=self.device.serial)
        cli = self.studio.make_cli_client(
            project_dir=self.workspace.project_dir,
            default_serial=self.device.serial,
            runtime="idea",
        )

        # 1. Configure cache snapshot settings through Control Panel controller and verify model snapshot.
        self._update_panel_setting(
            "cacheBackupOnCompileCommandChange",
            "Back up cache when switching branch or compile command",
            "auto",
        )
        self._update_panel_setting(
            "maxCacheSnapshotsPerProject",
            "Maximum cache snapshots per project",
            "3",
        )
        self._update_panel_setting(
            "maxCacheSnapshotSizeGiB",
            "Maximum cache snapshot size (GiB)",
            "10",
        )
        panel_settings = (client.panel_snapshot().get("settings") or {})
        self.assertEqual(panel_settings.get("cacheBackupOnCompileCommandChange"), "auto", panel_settings)
        self.assertEqual(panel_settings.get("maxCacheSnapshotsPerProject"), 3, panel_settings)
        self.assertEqual(panel_settings.get("maxCacheSnapshotSizeGiB"), 10, panel_settings)

        # 2. Baseline full IDEA Run for freeDebug.
        prev_id = client.latest_run_id()
        self.assertEqual(client.run_configuration("run", "jugg_e2e_free"), "jugg_e2e_free")
        free_base = client.wait_for_run_completion(prev_task_id=prev_id, timeout=360.0)
        self.assertEqual(free_base.get("status"), "SUCCEEDED", f"freeDebug baseline failed: {free_base}")
        snap_free0 = launch_probe_and_read_snapshot(self.device)
        self.assertEqual(snap_free0.get("string"), "string_v1", snap_free0)

        # 3. Switch to proDebug in auto mode -> automatically backs up freeDebug (with Task.Modal) before Gradle.
        prev_id = client.latest_run_id()
        self.assertEqual(client.run_configuration("run", "jugg_e2e_pro"), "jugg_e2e_pro")
        pro_base = client.wait_for_run_completion(prev_task_id=prev_id, timeout=360.0)
        self.assertEqual(pro_base.get("status"), "SUCCEEDED", f"proDebug baseline failed: {pro_base}")
        snap_pro0 = launch_probe_and_read_snapshot(self.device)
        self.assertEqual(snap_pro0.get("string"), "pro_flavor_string_v1", snap_pro0)

        listed_after_pro = cli.cache("list", timeout=60)
        self.assertTrue(listed_after_pro.ok, listed_after_pro.stdout)
        self.assertEqual(listed_after_pro.data.get("count"), 1, listed_after_pro.stdout)

        # 4. Edit Kotlin probe and switch back to freeDebug -> auto-backups proDebug and auto-recovers freeDebug incrementally.
        self.workspace.replace_text(KOTLIN_PROBE_REL, '= "kotlin_v1"', '= "kotlin_ide02_free"')
        client.refresh_file_changes()
        prev_id = client.latest_run_id()
        self.assertEqual(client.run_configuration("run", "jugg_e2e_free"), "jugg_e2e_free")
        free_back = client.wait_for_run_completion(prev_task_id=prev_id, timeout=240.0)
        self.assertEqual(free_back.get("status"), "SUCCEEDED", f"freeDebug return failed: {free_back}")
        self.assertEqual(free_back.get("compileMode"), "INCREMENTAL", free_back)

        snap_free1 = launch_probe_and_read_snapshot(self.device)
        self.assertEqual(snap_free1.get("string"), "string_v1", f"pro leaked into freeDebug: {snap_free1}")
        self.assertEqual(snap_free1.get("kotlin"), "kotlin_ide02_free", snap_free1)

        # 5. Switch to proDebug (saves updated freeDebug -> recovers proDebug incrementally with kotlin_ide02_free).
        prev_id = client.latest_run_id()
        self.assertEqual(client.run_configuration("run", "jugg_e2e_pro"), "jugg_e2e_pro")
        pro_back = client.wait_for_run_completion(prev_task_id=prev_id, timeout=240.0)
        self.assertEqual(pro_back.get("status"), "SUCCEEDED", f"proDebug return failed: {pro_back}")
        self.assertEqual(pro_back.get("compileMode"), "INCREMENTAL", pro_back)
        snap_pro1 = launch_probe_and_read_snapshot(self.device)
        self.assertEqual(snap_pro1.get("string"), "pro_flavor_string_v1", snap_pro1)
        self.assertEqual(snap_pro1.get("kotlin"), "kotlin_ide02_free", snap_pro1)

        # 6. Switch to freeDebug (saves updated proDebug -> restores freeDebug with zero new file changes).
        prev_id = client.latest_run_id()
        self.assertEqual(client.run_configuration("run", "jugg_e2e_free"), "jugg_e2e_free")
        free_no_edit = client.wait_for_run_completion(prev_task_id=prev_id, timeout=240.0)
        self.assertEqual(free_no_edit.get("status"), "SUCCEEDED", f"freeDebug no-edit return failed: {free_no_edit}")
        self.assertEqual(free_no_edit.get("compileMode"), "INCREMENTAL", free_no_edit)

        # 7. Immediately switch back to proDebug with zero changes -> fast dedup skips backup completely!
        prev_id = client.latest_run_id()
        self.assertEqual(client.run_configuration("run", "jugg_e2e_pro"), "jugg_e2e_pro")
        pro_dedup = client.wait_for_run_completion(prev_task_id=prev_id, timeout=240.0)
        self.assertEqual(pro_dedup.get("status"), "SUCCEEDED", f"proDebug dedup return failed: {pro_dedup}")
        self.assertEqual(pro_dedup.get("compileMode"), "INCREMENTAL", pro_dedup)

        logs = read_combined_jugg_logs(self.workspace.project_dir, self.studio)
        self.assertIn(
            "Skipping compile-command switch cache backup; active baseline already matches",
            logs,
            "Expected fast dedup skip log when switching away from an unchanged restored baseline",
        )

    def test_02_ide03_ask_dialog_cancel_quota_warning_and_target_protection(self) -> None:
        """IDE-03: ask mode dialog cancel, quota limit warning, target-snapshot eviction protection, and remember choice."""
        assert self.studio is not None
        assert self.workspace is not None
        client = self.studio.client
        client.wait_for_device_ready(serial=self.device.serial)
        cli = self.studio.make_cli_client(
            project_dir=self.workspace.project_dir,
            default_serial=self.device.serial,
            runtime="idea",
        )

        self._clear_queued_dialogs()
        try:
            # 1. Switch policy to "ask" and tighten per-project quota to 2 via Control Panel.
            self._update_panel_setting(
                "cacheBackupOnCompileCommandChange",
                "Back up cache when switching branch or compile command",
                "ask",
            )
            self._update_panel_setting(
                "maxCacheSnapshotsPerProject",
                "Maximum cache snapshots per project",
                "2",
            )

            # Rebuild proDebug via Force Gradle so its full-build baseline differs from its saved snapshot
            # (ask mode skips re-prompting on ordinary incremental source deploys of the same full baseline).
            self.workspace.replace_text(KOTLIN_PROBE_REL, '= "kotlin_ide02_free"', '= "kotlin_ide03_pro"')
            client.refresh_file_changes()
            client.invoke(
                "com.sickworm.intellij.jugg.compiler.ForceGradleCompileHelper",
                "setForceGradleCompileNextTime",
                [True],
                include_project_dir=False,
                edt=True,
            ).raise_for_error("setForceGradleCompileNextTime(true) for IDE-03 proDebug baseline refresh")
            prev_id = client.latest_run_id()
            self.assertEqual(client.run_configuration("run", "jugg_e2e_pro"), "jugg_e2e_pro")
            pro_dirty = client.wait_for_run_completion(prev_task_id=prev_id, timeout=360.0)
            self.assertEqual(pro_dirty.get("status"), "SUCCEEDED", pro_dirty)

            # 2. Queue CANCEL -> switching to jugg_e2e_free_extra must cancel during precheck without entering Gradle.
            #    (Pre-compile cancel exits before onCompileStarted, so it records a CANCELED user action event without adding a recentRun.)
            self._queue_dialog("CANCEL", False)
            prev_id = client.latest_run_id()
            self.assertEqual(client.run_configuration("run", "jugg_e2e_free_extra"), "jugg_e2e_free_extra")
            deadline = time.time() + 60.0
            cancel_dialog = None
            while time.time() < deadline:
                cancel_dialog = self._last_captured_dialog()
                if cancel_dialog is not None:
                    st = cli.status(refresh_changes=False, timeout=30)
                    if st.ok and st.data.get("isCompiling") is False:
                        break
                time.sleep(0.5)
            self.assertIsNotNone(cancel_dialog, "Expected ask backup dialog to be captured on CANCEL")
            assert cancel_dialog is not None
            self.assertEqual(cancel_dialog.get("title"), "Back up compilation cache before switching")
            self.assertIn("assembleProDebug", cancel_dialog.get("content", ""))
            self.assertIn("-PjuggTag=extra", cancel_dialog.get("content", ""))
            self.assertEqual(client.latest_run_id(), prev_id, "Canceled backup prompt must not start a Gradle compile")
            recent_events = client.panel_snapshot().get("recentEvents") or []
            self.assertTrue(
                any(
                    ev.get("title") == "Back up cache on compile command change"
                    and ev.get("status") == "CANCELED"
                    for ev in recent_events
                ),
                f"Expected CANCELED user action event in Control Panel: {recent_events[-5:]}",
            )

            # 3. Queue NEGATIVE (Don't back up) -> full Gradle builds jugg_e2e_free_extra while
            #    keeping the 2 existing snapshots (oldest = freeDebug, newer = proDebug).
            self._queue_dialog("NEGATIVE", False)
            prev_id = client.latest_run_id()
            self.assertEqual(client.run_configuration("run", "jugg_e2e_free_extra"), "jugg_e2e_free_extra")
            extra_full = client.wait_for_run_completion(prev_task_id=prev_id, timeout=360.0)
            self.assertEqual(extra_full.get("status"), "SUCCEEDED", f"free_extra full build failed: {extra_full}")

            listed_before = cli.cache("list", timeout=60)
            self.assertTrue(listed_before.ok, listed_before.stdout)
            self.assertEqual(listed_before.data.get("count"), 2, listed_before.stdout)

            # 4. Queue POSITIVE + remember=True -> switch from active jugg_e2e_free_extra to oldest snapshot jugg_e2e_free.
            #    Must warn about 2/2 limit replacing proDebug (NOT incoming target freeDebug!), recover freeDebug
            #    incrementally, and persist cacheBackupOnCompileCommandChange=auto into Control Panel!
            self._queue_dialog("POSITIVE", True)
            prev_id = client.latest_run_id()
            self.assertEqual(client.run_configuration("run", "jugg_e2e_free"), "jugg_e2e_free")
            recovered_free = client.wait_for_run_completion(prev_task_id=prev_id, timeout=240.0)
            self.assertEqual(recovered_free.get("status"), "SUCCEEDED", f"Target freeDebug recovery failed: {recovered_free}")
            self.assertEqual(
                recovered_free.get("compileMode"),
                "INCREMENTAL",
                f"Expected freeDebug to survive eviction and auto-recover incrementally: {recovered_free}",
            )

            quota_dialog = self._last_captured_dialog()
            self.assertIsNotNone(quota_dialog, "Expected quota warning dialog to be captured")
            assert quota_dialog is not None
            dialog_html = quota_dialog.get("content", "")
            self.assertIn("Cache snapshot limit reached (2/2)", dialog_html, dialog_html)
            self.assertIn("assembleProDebug", dialog_html, f"Expected evicted snapshot to be proDebug: {dialog_html}")
            self.assertIn("Settings", dialog_html, dialog_html)

            # Verify Control Panel refreshed to "auto" from the Remember checkbox.
            panel_settings = (client.panel_snapshot().get("settings") or {})
            self.assertEqual(
                panel_settings.get("cacheBackupOnCompileCommandChange"),
                "auto",
                f"Remember choice checkbox must persist auto into Control Panel: {panel_settings}",
            )

            # Verify stored snapshots are now freeDebug + free_extra (proDebug was evicted, freeDebug survived!).
            listed_after = cli.cache("list", timeout=60)
            self.assertTrue(listed_after.ok, listed_after.stdout)
            self.assertEqual(listed_after.data.get("count"), 2, listed_after.stdout)
            variants_and_cmds = [
                f"{item.get('variant')}:{item.get('id')}" for item in (listed_after.data.get("snapshots") or [])
            ]
            self.assertTrue(
                all(item.get("variant") == "freeDebug" for item in (listed_after.data.get("snapshots") or [])),
                f"Expected proDebug to be evicted and freeDebug + free_extra kept, got {variants_and_cmds}",
            )
        finally:
            self._clear_queued_dialogs()
            _run_git(self.workspace.project_dir, "checkout", "--", KOTLIN_PROBE_REL, check=False)
