"""Tier 1 E2E suite: WatchService file-change tracking, exclusions, and status reconciliation."""

from __future__ import annotations

import json
import os
from pathlib import Path
import re
import shutil
import subprocess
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
E2E_KOTLIN_PROBE_REL = "app/src/main/java/com/sickworm/jugg/demo/testcase/e2e/E2eKotlinProbe.kt"
E2E_KOTLIN_PROBE_DEX_REL = (
    "build/jugg/build/staging/classes/com/sickworm/jugg/demo/testcase/e2e/E2eKotlinProbe.dex"
)
NEW_SUBDIR_FILE_REL = (
    "app/src/main/java/com/example/myapplication/e2e_watch_dir/E2eWatchProbe.kt"
)
WORKTREE_UNTRACKED_REL = (
    "app/src/main/java/com/sickworm/jugg/demo/testcase/e2e/E2eWorktreeUntracked.kt"
)
IGNORED_BUILD_FILE_REL = "app/build/tmp/e2e_ignored.kt"
SHA40_RE = re.compile(r"^[0-9a-f]{40}$")


def _run_git(project_dir: Path, *args: str) -> subprocess.CompletedProcess:
    env = os.environ.copy()
    env["GIT_TERMINAL_PROMPT"] = "0"
    return subprocess.run(
        ["git", *args],
        cwd=str(project_dir),
        env=env,
        capture_output=True,
        text=True,
        check=True,
    )


def _read_worktree_head_file(worktree_dir: Path) -> str:
    git_pointer = worktree_dir / ".git"
    raw = git_pointer.read_text(encoding="utf-8").strip()
    if not raw.startswith("gitdir:"):
        raise AssertionError(f"Expected worktree .git file with 'gitdir:' prefix, got: {raw!r}")
    gitdir_str = raw[len("gitdir:"):].strip()
    gitdir = Path(gitdir_str)
    if not gitdir.is_absolute():
        gitdir = (worktree_dir / gitdir).resolve()
    return (gitdir / "HEAD").read_text(encoding="utf-8").strip()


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


class TestDetachedHeadWorktreeE2e(E2eTestCase):
    """Verify change detection, Git reconciliation, and incremental compile in a detached-HEAD git worktree."""

    def test_detached_head_worktree_detection_reconciliation_and_compile(self) -> None:
        """Create a real detached-HEAD worktree and verify live watch, restart reconciliation, compile, and boundaries."""
        repo_ws = self.create_demo_workspace(init_git=True)
        worktree_dir = (repo_ws.base_dir / "detached_worktree").resolve()

        def _cleanup_worktree() -> None:
            try:
                _run_git(repo_ws.project_dir, "worktree", "remove", "--force", str(worktree_dir))
            except Exception:
                pass
            shutil.rmtree(str(worktree_dir), ignore_errors=True)

        self.addCleanup(_cleanup_worktree)

        _run_git(repo_ws.project_dir, "worktree", "add", "--detach", str(worktree_dir), "HEAD")

        # Copy local.properties so Gradle resolves the Android SDK inside the worktree.
        src_local_props = repo_ws.project_dir / "local.properties"
        if src_local_props.is_file():
            shutil.copy2(str(src_local_props), str(worktree_dir / "local.properties"))

        # Anti-cheat invariant: .git must be a pointer file and HEAD must be a raw 40-char detached SHA.
        git_dot = worktree_dir / ".git"
        self.assertTrue(git_dot.is_file(), f"Expected worktree .git to be a file, got {git_dot}")
        self.assertFalse(git_dot.is_dir(), f"Worktree .git must not be a directory: {git_dot}")
        head_content = _read_worktree_head_file(worktree_dir)
        self.assertRegex(
            head_content,
            SHA40_RE,
            f"Expected detached-HEAD worktree HEAD file to be a 40-char SHA, got {head_content!r}",
        )
        self.assertEqual(head_content, repo_ws.initial_commit)

        worker = self.create_worker(name="detached_worktree")
        client = self.create_client(worker, project_dir=worktree_dir, default_serial=NO_DEVICE_SERIAL)

        probe_file = worktree_dir / E2E_KOTLIN_PROBE_REL
        probe_real = _real_path(str(probe_file))
        original_probe_text = probe_file.read_text(encoding="utf-8")

        def _poll_worktree_status(
            target_real: str,
            *,
            expected_present: bool,
            refresh_changes: bool,
            timeout_s: float = 15.0,
        ) -> CliResult:
            deadline = time.monotonic() + timeout_s
            last: Optional[CliResult] = None
            while True:
                res = client.status(
                    refresh_changes=refresh_changes,
                    serial=NO_DEVICE_SERIAL,
                    env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL},
                    timeout=60,
                )
                self.assert_cli_ok(res, "worktree status poll")
                last = res
                if (target_real in _status_real_paths(res)) == expected_present:
                    return res
                if time.monotonic() >= deadline:
                    return last
                time.sleep(0.4)

        try:
            # 1. Establish a real full Gradle baseline in the detached-HEAD worktree.
            baseline_res = client.gradle_build(
                serial=NO_DEVICE_SERIAL,
                env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL},
                timeout=600,
            )
            self.assertIs(
                baseline_res.is_compile_success,
                True,
                f"Worktree baseline gradle-build failed: rc={baseline_res.returncode}, "
                f"message={baseline_res.message!r}\nSTDOUT:\n{baseline_res.stdout}\nSTDERR:\n{baseline_res.stderr}",
            )
            complete_flag = (
                worktree_dir / "build" / "jugg" / "database" / "compile_context.db" / "complete_flag"
            )
            self.assertTrue(complete_flag.is_file(), f"Missing baseline complete_flag: {complete_flag}")

            history_file = (
                worktree_dir / "build" / "jugg" / "database" / "deploy_history.db" / "deploy_history.json"
            )
            self.assertTrue(history_file.is_file(), f"Missing baseline deploy_history.json: {history_file}")
            history_data = json.loads(history_file.read_text(encoding="utf-8"))
            self.assertEqual(
                history_data.get("fullCompileGitCommitHash"),
                head_content,
                f"Expected detached-HEAD commit {head_content} in deploy_history.json, got {history_data}",
            )

            clean_status = client.status(
                refresh_changes=True,
                serial=NO_DEVICE_SERIAL,
                env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL},
                timeout=60,
            )
            self.assert_cli_ok(clean_status, "worktree post-baseline status")
            self.assertIs(clean_status.data.get("hasBeenFullCompiled"), True)
            self.assertEqual(clean_status.data.get("pendingModifiedFiles", {}).get("total"), 0)

            # 2. Live WatchService detection on a modified Kotlin file inside the detached-HEAD worktree.
            live_marker = "kotlin_worktree_live_v2"
            probe_file.write_text(
                original_probe_text.replace('"kotlin_v1"', f'"{live_marker}"'),
                encoding="utf-8",
            )
            live_status = _poll_worktree_status(
                probe_real,
                expected_present=True,
                refresh_changes=False,
                timeout_s=15.0,
            )
            self.assertIn(
                probe_real,
                _status_real_paths(live_status),
                f"Expected live WatchService to detect edited file in worktree: {live_status.json_data}",
            )
            self.assertGreaterEqual(live_status.data.get("pendingModifiedFiles", {}).get("Kotlin", 0), 1)

            # 3. Stop daemon, mutate while stopped, and verify Git reconciliation across restart.
            stop_res = worker.stop(timeout=30)
            self.assertEqual(stop_res.returncode, 0, f"worktree jugg stop failed: {stop_res.stderr}")
            self.assertEqual(worker.list_active_lease_pids(), [])

            offline_marker = "kotlin_worktree_offline_v3"
            probe_file.write_text(
                original_probe_text.replace('"kotlin_v1"', f'"{offline_marker}"'),
                encoding="utf-8",
            )
            reconciled = client.status(
                refresh_changes=True,
                serial=NO_DEVICE_SERIAL,
                env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL},
                timeout=120,
            )
            self.assert_cli_ok(reconciled, "worktree status after daemon restart")
            self.assertIs(reconciled.data.get("hasBeenFullCompiled"), True)
            self.assertIn(
                probe_real,
                _status_real_paths(reconciled),
                f"Expected detached-HEAD worktree Git reconciliation to detect edit: {reconciled.json_data}",
            )

            # 4. Incremental compile must succeed without falling back to Gradle and stage updated DEX.
            compile_res = client.compile(
                env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL},
                timeout=240,
            )
            self.assert_cli_ok(compile_res, "worktree incremental compile")
            self.assertIs(compile_res.is_compile_success, True)
            self.assertNotIn("Gradle build completed", compile_res.message)
            run_result = compile_res.data.get("runResult")
            if isinstance(run_result, dict):
                self.assertIs(
                    run_result.get("isGradleCompile"),
                    False,
                    f"Unexpected full Gradle fallback in worktree: {compile_res.json_data}",
                )
            self.assertIn("E2eKotlinProbe.kt", compile_res.message)

            staged_dex = worktree_dir / E2E_KOTLIN_PROBE_DEX_REL
            self.assertTrue(staged_dex.is_file(), f"Missing staged incremental DEX: {staged_dex}")
            self.assertIn(
                offline_marker.encode("utf-8"),
                staged_dex.read_bytes(),
                f"Expected marker {offline_marker!r} inside staged DEX {staged_dex}",
            )

            # 5. Mutate again, then restore source and verify pending count returns to zero after Git reconciliation.
            probe_file.write_text(
                original_probe_text.replace('"kotlin_v1"', '"kotlin_worktree_before_revert"'),
                encoding="utf-8",
            )
            dirty_again = _poll_worktree_status(
                probe_real,
                expected_present=True,
                refresh_changes=False,
                timeout_s=15.0,
            )
            self.assertIn(probe_real, _status_real_paths(dirty_again))

            _run_git(worktree_dir, "checkout", "--", ".")
            stop_revert = worker.stop(timeout=30)
            self.assertEqual(stop_revert.returncode, 0, f"stop before revert check failed: {stop_revert.stderr}")
            reverted = client.status(
                refresh_changes=True,
                serial=NO_DEVICE_SERIAL,
                env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL},
                timeout=120,
            )
            self.assert_cli_ok(reverted, "worktree status after source revert")
            self.assertIs(reverted.data.get("hasBeenFullCompiled"), True)
            self.assertNotIn(
                probe_real,
                _status_real_paths(reverted),
                f"Expected reverted file cleared from pending changes: {reverted.json_data}",
            )
            self.assertEqual(reverted.data.get("pendingModifiedFiles", {}).get("total"), 0)

            # 6. Boundary: `git checkout --detach HEAD~0` + new untracked Kotlin file must not crash Git/status.
            _run_git(worktree_dir, "checkout", "--detach", "HEAD~0")
            self.assertRegex(_read_worktree_head_file(worktree_dir), SHA40_RE)

            untracked_file = worktree_dir / WORKTREE_UNTRACKED_REL
            untracked_real = _real_path(str(untracked_file))
            untracked_file.parent.mkdir(parents=True, exist_ok=True)
            untracked_file.write_text(
                "package com.sickworm.jugg.demo.testcase.e2e\n\n"
                "object E2eWorktreeUntracked { fun ping(): String = \"untracked_ok\" }\n",
                encoding="utf-8",
            )
            untracked_status = _poll_worktree_status(
                untracked_real,
                expected_present=True,
                refresh_changes=True,
                timeout_s=15.0,
            )
            self.assertIn(
                untracked_real,
                _status_real_paths(untracked_status),
                f"Expected untracked file detected after `git checkout --detach HEAD~0`: {untracked_status.json_data}",
            )

            untracked_file.unlink()
            cleared_untracked = _poll_worktree_status(
                untracked_real,
                expected_present=False,
                refresh_changes=True,
                timeout_s=10.0,
            )
            self.assertNotIn(untracked_real, _status_real_paths(cleared_untracked))
            self.assertEqual(cleared_untracked.data.get("pendingModifiedFiles", {}).get("total"), 0)
        finally:
            try:
                worker.stop(timeout=30)
            except Exception:
                pass
