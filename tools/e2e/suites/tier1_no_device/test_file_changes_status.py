"""Tier 1 E2E suite: WatchService file-change tracking, exclusions, and status reconciliation."""

from __future__ import annotations

import os
import time
from typing import Optional

from tools.e2e.harness import (
    ArtifactCollector,
    CliResult,
    E2eTestCase,
    IsolatedWorker,
    JuggClient,
    ProjectWorkspace,
    get_runtime_context,
)

NO_DEVICE_SERIAL = "nonexistent-e2e-serial-000"
MAIN_ACTIVITY_REL = "app/src/main/java/com/example/myapplication/MainActivity.kt"
NEW_SUBDIR_FILE_REL = (
    "app/src/main/java/com/example/myapplication/e2e_watch_dir/E2eWatchProbe.kt"
)
IGNORED_BUILD_FILE_REL = "app/build/tmp/e2e_ignored.kt"


def _real_path(path: str) -> str:
    return os.path.realpath(path)


def _status_real_paths(result: CliResult) -> list[str]:
    files = result.data.get("files")
    if not isinstance(files, list):
        return []
    return [_real_path(str(item)) for item in files]


class TestFileChangesAndStatus(E2eTestCase):
    """Verify live file watching, exclusions, cleanup, and Git reconciliation across restarts."""

    workspace: ProjectWorkspace
    worker: IsolatedWorker
    client: JuggClient
    pre_baseline_status: CliResult
    baseline_gradle_result: CliResult

    @classmethod
    def setUpClass(cls) -> None:
        super().setUpClass()
        ctx = get_runtime_context()
        cls.workspace = ProjectWorkspace.from_demo_project(
            repo_root=ctx.repo_root,
            keep_dir=ctx.keep_artifacts,
        )
        cls.worker = None  # type: ignore[assignment]
        try:
            cls.worker = IsolatedWorker(ctx=ctx, name="tier1_file_changes_status")
            cls.client = JuggClient(cls.worker, project_dir=cls.workspace.project_dir)

            # Launch the isolated daemon with ANDROID_SERIAL isolated from any attached device.
            cls.pre_baseline_status = cls.client.status(
                refresh_changes=True,
                env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL},
                timeout=120,
            )

            # Establish one full Gradle baseline so WatchService and Git reconciliation activate.
            cls.baseline_gradle_result = cls.client.gradle_build(
                serial=NO_DEVICE_SERIAL,
                env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL},
                timeout=600,
            )
            if cls.baseline_gradle_result.is_compile_success is not True:
                raise RuntimeError(
                    "Failed to establish Gradle baseline in setUpClass: "
                    f"rc={cls.baseline_gradle_result.returncode}, "
                    f"message={cls.baseline_gradle_result.message!r}\n"
                    f"STDOUT:\n{cls.baseline_gradle_result.stdout}\n"
                    f"STDERR:\n{cls.baseline_gradle_result.stderr}"
                )
        except Exception:
            try:
                ArtifactCollector(ctx.artifacts_dir).collect(
                    f"{cls.__module__}.{cls.__name__}.setUpClass",
                    worker=cls.worker,
                    project_dir=cls.workspace.project_dir,
                )
            except Exception:
                pass
            if cls.worker is not None:
                cls.worker.close()
            cls.workspace.close()
            raise

    @classmethod
    def tearDownClass(cls) -> None:
        try:
            if getattr(cls, "worker", None) is not None:
                cls.worker.close()
        finally:
            if getattr(cls, "workspace", None) is not None:
                cls.workspace.close()
            super().tearDownClass()

    def setUp(self) -> None:
        super().setUp()
        self._e2e_workers.append(self.worker)
        self._e2e_workspaces.append(self.workspace)

    def _poll_status_for_file(
        self,
        rel_path: str,
        *,
        expected_present: bool,
        refresh_changes: bool = True,
        timeout_s: float = 8.0,
        interval_s: float = 0.4,
    ) -> CliResult:
        target = _real_path(str(self.workspace.path(rel_path)))
        deadline = time.monotonic() + timeout_s
        last_result: Optional[CliResult] = None
        while True:
            result = self.client.status(
                refresh_changes=refresh_changes,
                timeout=60,
            )
            self.assert_cli_ok(result, "status poll")
            last_result = result
            present = target in _status_real_paths(result)
            if present == expected_present:
                return result
            if time.monotonic() >= deadline:
                return last_result
            time.sleep(interval_s)

    def test_01_status_before_and_after_baseline(self) -> None:
        """Verify status reports no baseline initially and clean baseline after full build."""
        self.assert_cli_ok(self.pre_baseline_status, "pre-baseline status")
        self.assertIs(self.pre_baseline_status.data.get("hasBeenFullCompiled"), False)
        self.assertIs(self.pre_baseline_status.data.get("needFallback"), True)
        self.assertEqual(
            self.pre_baseline_status.data.get("pendingModifiedFiles", {}).get("total"),
            0,
        )

        complete_flag = (
            self.workspace.project_dir
            / "build"
            / "jugg"
            / "database"
            / "compile_context.db"
            / "complete_flag"
        )
        self.assertTrue(complete_flag.is_file(), f"Missing baseline flag: {complete_flag}")

        post = self.client.status(refresh_changes=True, timeout=60)
        self.assert_cli_ok(post, "post-baseline status")
        self.assertIs(post.data.get("hasBeenFullCompiled"), True)
        self.assertIs(post.data.get("needFallback"), False)
        self.assertIs(post.data.get("hasDevice"), False)
        self.assertEqual(post.data.get("pendingModifiedFiles", {}).get("total"), 0)
        self.assertEqual(post.data.get("files"), [])

    def test_02_watch_service_live_edit_and_revert(self) -> None:
        """Verify editing MainActivity.kt is detected live and restoring clears pending changes."""
        target = _real_path(str(self.workspace.path(MAIN_ACTIVITY_REL)))
        try:
            self.workspace.replace_text(
                MAIN_ACTIVITY_REL,
                '"[JUGG_BENCH] MAIN_ACTIVITY_READY"',
                '"[JUGG_BENCH] MAIN_ACTIVITY_READY_WATCH_E2E"',
            )
            # Assert live WatchServiceFileChangeMonitor detection without forcing a Git scan.
            detected = self._poll_status_for_file(
                MAIN_ACTIVITY_REL,
                expected_present=True,
                refresh_changes=False,
                timeout_s=15.0,
            )
            self.assertIn(
                target,
                _status_real_paths(detected),
                f"Expected WatchService to detect edited file with refresh_changes=False: {detected.json_data}",
            )
            pending = detected.data.get("pendingModifiedFiles", {})
            self.assertGreaterEqual(pending.get("total", 0), 1)
            self.assertGreaterEqual(pending.get("Kotlin", 0), 1)

            self.workspace.restore_sources()
            # StandaloneProjectServices.refreshChangedFiles() calls updateChangedFiles()
            # rather than rollbackUnchangedFiles(), so an in-place revert of a tracked file
            # is reconciled when recovering from Git across a daemon restart (while deleted
            # untracked files clear immediately, verified in test_03).
            stop_result = self.worker.stop(timeout=30)
            self.assertEqual(stop_result.returncode, 0, f"jugg stop failed: {stop_result.stderr}")
            reverted = self.client.status(
                refresh_changes=True,
                env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL},
                timeout=120,
            )
            self.assert_cli_ok(reverted, "status after revert and daemon restart")
            self.assertNotIn(
                target,
                _status_real_paths(reverted),
                f"Expected reverted file cleared from pending changes: {reverted.json_data}",
            )
            self.assertEqual(reverted.data.get("pendingModifiedFiles", {}).get("total"), 0)
        finally:
            self.workspace.restore_sources()

    def test_03_new_subdirectory_and_source_file_detection(self) -> None:
        """Verify a newly created subdirectory and Kotlin file are detected and cleared on delete."""
        target = _real_path(str(self.workspace.path(NEW_SUBDIR_FILE_REL)))
        try:
            self.workspace.write_text(
                NEW_SUBDIR_FILE_REL,
                "package com.example.myapplication.e2e_watch_dir\n\n"
                "class E2eWatchProbe {\n"
                "    fun ping(): String = \"ok\"\n"
                "}\n",
            )
            # Assert live WatchService detects the newly created subdirectory and Kotlin file.
            detected = self._poll_status_for_file(
                NEW_SUBDIR_FILE_REL,
                expected_present=True,
                refresh_changes=False,
                timeout_s=15.0,
            )
            self.assertIn(
                target,
                _status_real_paths(detected),
                f"Expected WatchService to detect new source file in nested directory "
                f"with refresh_changes=False: {detected.json_data}",
            )

            self.workspace.restore_sources()
            cleaned = self._poll_status_for_file(
                NEW_SUBDIR_FILE_REL,
                expected_present=False,
                refresh_changes=True,
                timeout_s=8.0,
            )
            self.assertNotIn(
                target,
                _status_real_paths(cleaned),
                f"Expected deleted new source file to disappear from status: {cleaned.json_data}",
            )
        finally:
            self.workspace.restore_sources()

    def test_04_build_output_exclusion(self) -> None:
        """Verify files written under app/build/ are never reported as pending source changes."""
        ignored_target = _real_path(str(self.workspace.path(IGNORED_BUILD_FILE_REL)))
        try:
            self.workspace.write_text(
                IGNORED_BUILD_FILE_REL,
                "package com.example.ignored\n\nclass E2eIgnored\n",
            )
            time.sleep(1.0)
            result = self.client.status(
                refresh_changes=True,
                timeout=60,
            )
            self.assert_cli_ok(result, "status after build output write")
            self.assertNotIn(
                ignored_target,
                _status_real_paths(result),
                f"Build output file must not be tracked as pending change: {result.json_data}",
            )
        finally:
            self.workspace.delete_file(IGNORED_BUILD_FILE_REL, missing_ok=True)

    def test_05_git_reconciliation_across_daemon_restart(self) -> None:
        """Verify mutations made while the daemon is stopped are detected after auto-restart."""
        target = _real_path(str(self.workspace.path(MAIN_ACTIVITY_REL)))
        try:
            stop_result = self.worker.stop(timeout=30)
            self.assertEqual(
                stop_result.returncode,
                0,
                f"jugg stop failed: stdout={stop_result.stdout}\nstderr={stop_result.stderr}",
            )
            self.assertEqual(
                self.worker.list_active_lease_pids(),
                [],
                "Standalone daemon still holds active lease after stop",
            )

            # Mutate tracked source while no daemon process is running.
            self.workspace.replace_text(
                MAIN_ACTIVITY_REL,
                '"[JUGG_BENCH] MAIN_ACTIVITY_READY"',
                '"[JUGG_BENCH] MAIN_ACTIVITY_READY_OFFLINE_E2E"',
            )

            # Calling status auto-restarts the isolated daemon and runs Git recovery/reconciliation.
            restarted = self.client.status(
                refresh_changes=True,
                env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL},
                timeout=120,
            )
            self.assert_cli_ok(restarted, "status after daemon restart")
            self.assertIs(restarted.data.get("hasBeenFullCompiled"), True)
            self.assertIn(
                target,
                _status_real_paths(restarted),
                f"Expected offline edit detected via Git reconciliation: {restarted.json_data}",
            )
            self.assertTrue(
                self.worker.list_active_lease_pids(),
                "Expected isolated daemon to auto-restart and hold an active lease",
            )
        finally:
            self.workspace.restore_sources()
            self.worker.stop(timeout=30)
