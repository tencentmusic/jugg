"""Tier 2 E2E suite: Git-backed committed-change deploy and multi-round daemon restart recovery."""

from __future__ import annotations

import os
from pathlib import Path
import subprocess
import sys
from typing import Optional

from tools.e2e.harness import (
    AdbDevice,
    ArtifactCollector,
    CliResult,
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

JAVA_PROBE_REL = "app/src/main/java/com/sickworm/jugg/demo/testcase/e2e/E2eJavaProbe.java"
KOTLIN_PROBE_REL = "app/src/main/java/com/sickworm/jugg/demo/testcase/e2e/E2eKotlinProbe.kt"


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


class TestGitRecoveryFlowE2e(E2eTestCase):
    """Verify committed-HEAD incremental deploys, multi-round daemon restart recovery, and stopped-app recovery."""

    device: AdbDevice
    device_manager: Optional[DeviceManager]
    workspace: ProjectWorkspace
    worker: IsolatedWorker
    client: JuggClient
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
            cls.worker = IsolatedWorker(ctx=ctx, name="tier2_git_recovery_flow")
            cls.client = JuggClient(
                cls.worker,
                project_dir=cls.workspace.project_dir,
                default_serial=cls.device.serial,
            )

            cls.baseline_result = cls.client.gradle_build(timeout=600)
            if (
                not cls.baseline_result.ok
                or cls.baseline_result.is_compile_success is not True
                or cls.baseline_result.is_deploy_success is not True
            ):
                raise RuntimeError(
                    "Baseline gradle-build failed in TestGitRecoveryFlowE2e.setUpClass: "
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

    def _persisted_deployed_dex_map(self) -> dict[str, Path]:
        dex_dir = self.workspace.path("build/jugg/database/compile_context.db/deployed/classes")
        if not dex_dir.is_dir():
            return {}
        return {p.name: p for p in dex_dir.rglob("*.dex") if p.is_file()}

    def _restore_and_sync_baseline(self, context: str) -> None:
        exc_in_flight = sys.exc_info()[0] is not None
        try:
            self.workspace.restore_sources()
            refresh = self.client.status(refresh_changes=True, timeout=120)
            if not exc_in_flight:
                self.assert_cli_ok(refresh, f"{context}: post-restore status")
            res = self.client.deploy(timeout=240)
            if not exc_in_flight:
                assert_incremental_deploy_ok(
                    self,
                    res,
                    allow_noop=True,
                    context=f"{context}: restore sync",
                )
        except Exception:
            if not exc_in_flight:
                raise

    def test_01_committed_pulled_change_deploys_incrementally(self) -> None:
        """Mutating and committing a source while daemon is stopped deploys incrementally via Git HEAD diff."""
        original_head = _run_git(self.workspace.project_dir, "rev-parse", "HEAD").stdout.strip()
        try:
            # Stop the daemon so WatchService receives zero file events during the pulled commit.
            stop_res = self.worker.stop(timeout=30)
            self.assertEqual(stop_res.returncode, 0, f"stop failed: {stop_res.stderr}")
            self.assertEqual(self.worker.list_active_lease_pids(), [])

            self.workspace.replace_text(
                KOTLIN_PROBE_REL,
                'fun getValue(): String = "kotlin_v1"',
                'fun getValue(): String = "kotlin_pulled_commit_v2"',
            )
            _run_git(self.workspace.project_dir, "add", KOTLIN_PROBE_REL)
            _run_git(
                self.workspace.project_dir,
                "commit",
                "-q",
                "-m",
                "simulate pulled source change",
            )

            # Deploy auto-restarts the daemon, reconciles HEAD delta, and deploys incrementally.
            deploy_res = self.client.deploy(timeout=240)
            assert_incremental_deploy_ok(
                self,
                deploy_res,
                expected_filenames=("E2eKotlinProbe.kt",),
                context="deploy after committed pulled change",
            )
            snap = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(
                snap.get("kotlin"),
                "kotlin_pulled_commit_v2",
                f"Expected pulled committed change on device, got {snap}",
            )
        finally:
            _run_git(self.workspace.project_dir, "reset", "--hard", original_head)
            self._restore_and_sync_baseline("test_01_committed_pulled_change")

    def test_02_multi_round_recovery_across_daemon_restarts(self) -> None:
        """Two incremental deploy rounds separated by daemon restarts preserve cumulative deployed history."""
        try:
            # Round 1: Java edit -> incremental deploy.
            self.workspace.replace_text(
                JAVA_PROBE_REL,
                'return "java_v1";',
                'return "java_recover_r1";',
            )
            self.assert_cli_ok(
                self.client.status(refresh_changes=True, timeout=60),
                "round 1 status refresh",
            )
            res_r1 = self.client.deploy(timeout=240)
            assert_incremental_deploy_ok(
                self,
                res_r1,
                expected_filenames=("E2eJavaProbe.java",),
                context="recovery round 1 deploy",
            )
            post_r1_status = self.client.status(refresh_changes=True, timeout=60)
            self.assert_cli_ok(post_r1_status, "status after round 1 deploy")
            self.assertEqual(post_r1_status.data.get("pendingModifiedFiles", {}).get("total"), 0)
            dex_after_r1 = self._persisted_deployed_dex_map()
            self.assertIn(
                "E2eJavaProbe.dex",
                dex_after_r1,
                f"Expected E2eJavaProbe.dex persisted after round 1: {sorted(dex_after_r1)}",
            )
            self.assertIn(b"java_recover_r1", dex_after_r1["E2eJavaProbe.dex"].read_bytes())

            # Restart #1: stop daemon and confirm recovered baseline with zero pending files.
            stop1 = self.worker.stop(timeout=30)
            self.assertEqual(stop1.returncode, 0, f"stop #1 failed: {stop1.stderr}")
            self.assertEqual(self.worker.list_active_lease_pids(), [])

            rec1 = self.client.status(refresh_changes=True, timeout=120)
            self.assert_cli_ok(rec1, "status after restart #1")
            self.assertIs(rec1.data.get("hasBeenFullCompiled"), True)
            self.assertIs(rec1.data.get("needFallback"), False)
            self.assertEqual(rec1.data.get("pendingModifiedFiles", {}).get("total"), 0)

            # Round 2: Kotlin edit -> incremental deploy on recovered daemon.
            self.workspace.replace_text(
                KOTLIN_PROBE_REL,
                'fun getValue(): String = "kotlin_v1"',
                'fun getValue(): String = "kotlin_recover_r2"',
            )
            self.assert_cli_ok(
                self.client.status(refresh_changes=True, timeout=60),
                "round 2 status refresh",
            )
            res_r2 = self.client.deploy(timeout=240)
            assert_incremental_deploy_ok(
                self,
                res_r2,
                expected_filenames=("E2eKotlinProbe.kt",),
                context="recovery round 2 deploy",
            )
            post_r2_status = self.client.status(refresh_changes=True, timeout=60)
            self.assert_cli_ok(post_r2_status, "status after round 2 deploy")
            self.assertEqual(post_r2_status.data.get("pendingModifiedFiles", {}).get("total"), 0)
            dex_after_r2 = self._persisted_deployed_dex_map()
            self.assertIn("E2eJavaProbe.dex", dex_after_r2)
            self.assertIn("E2eKotlinProbe.dex", dex_after_r2)
            self.assertIn(b"java_recover_r1", dex_after_r2["E2eJavaProbe.dex"].read_bytes())
            self.assertIn(b"kotlin_recover_r2", dex_after_r2["E2eKotlinProbe.dex"].read_bytes())

            snap_r2 = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(snap_r2.get("java"), "java_recover_r1", f"snap_r2={snap_r2}")
            self.assertEqual(snap_r2.get("kotlin"), "kotlin_recover_r2", f"snap_r2={snap_r2}")

            # Restart #2: verify both rounds remain recovered and persisted.
            stop2 = self.worker.stop(timeout=30)
            self.assertEqual(stop2.returncode, 0, f"stop #2 failed: {stop2.stderr}")
            self.assertEqual(self.worker.list_active_lease_pids(), [])

            rec2 = self.client.status(refresh_changes=True, timeout=120)
            self.assert_cli_ok(rec2, "status after restart #2")
            self.assertIs(rec2.data.get("hasBeenFullCompiled"), True)
            self.assertIs(rec2.data.get("needFallback"), False)
            self.assertEqual(rec2.data.get("pendingModifiedFiles", {}).get("total"), 0)
            dex_after_restart2 = self._persisted_deployed_dex_map()
            self.assertIn("E2eJavaProbe.dex", dex_after_restart2)
            self.assertIn("E2eKotlinProbe.dex", dex_after_restart2)
            self.assertIn(b"java_recover_r1", dex_after_restart2["E2eJavaProbe.dex"].read_bytes())
            self.assertIn(b"kotlin_recover_r2", dex_after_restart2["E2eKotlinProbe.dex"].read_bytes())
        finally:
            self._restore_and_sync_baseline("test_02_multi_round_recovery")

    def test_03_recovery_when_app_stopped_restarts_and_deploys(self) -> None:
        """Daemon restart while app is force-stopped still recovers baseline and deploys incrementally."""
        try:
            self.workspace.replace_text(
                JAVA_PROBE_REL,
                'return "java_v1";',
                'return "java_before_stop";',
            )
            self.assert_cli_ok(
                self.client.status(refresh_changes=True, timeout=60),
                "pre-stop status refresh",
            )
            res1 = self.client.deploy(timeout=240)
            assert_incremental_deploy_ok(
                self,
                res1,
                expected_filenames=("E2eJavaProbe.java",),
                context="deploy before force-stop",
            )

            # Force-stop the app on device, then stop the daemon.
            self.device.force_stop(APP_PACKAGE)
            self.assertIsNone(
                self.device.pidof(APP_PACKAGE),
                f"Expected {APP_PACKAGE} to be stopped before daemon restart",
            )
            stop_res = self.worker.stop(timeout=30)
            self.assertEqual(stop_res.returncode, 0, f"stop failed: {stop_res.stderr}")
            self.assertEqual(self.worker.list_active_lease_pids(), [])

            # Restart daemon while app is stopped -> baseline must still recover cleanly.
            rec_status = self.client.status(refresh_changes=True, timeout=120)
            self.assert_cli_ok(rec_status, "status after daemon restart with stopped app")
            self.assertIs(rec_status.data.get("hasBeenFullCompiled"), True)
            self.assertIs(rec_status.data.get("needFallback"), False)
            self.assertEqual(rec_status.data.get("pendingModifiedFiles", {}).get("total"), 0)

            # Relaunch app and confirm previously deployed change is still active.
            snap_relaunched = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(
                snap_relaunched.get("java"),
                "java_before_stop",
                f"Expected prior incremental change active after relaunch: {snap_relaunched}",
            )

            # Subsequent incremental deploy must succeed without Gradle fallback.
            self.workspace.replace_text(
                JAVA_PROBE_REL,
                'return "java_before_stop";',
                'return "java_after_stop_recover";',
            )
            self.assert_cli_ok(
                self.client.status(refresh_changes=True, timeout=60),
                "post-relaunch status refresh",
            )
            res2 = self.client.deploy(timeout=240)
            assert_incremental_deploy_ok(
                self,
                res2,
                expected_filenames=("E2eJavaProbe.java",),
                context="incremental deploy after stopped-app recovery",
            )
            snap_after = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(
                snap_after.get("java"),
                "java_after_stop_recover",
                f"Expected post-recovery incremental update on device: {snap_after}",
            )
        finally:
            self._restore_and_sync_baseline("test_03_recovery_when_app_stopped")

    def test_04_branch_switch_snapshot_auto_recover_and_device_verify(self) -> None:
        """Save branch A snapshot, full-build/deploy branch B, switch back to A and auto-recover incrementally."""
        orig_branch = _run_git(self.workspace.project_dir, "rev-parse", "--abbrev-ref", "HEAD").stdout.strip()
        snap_id: Optional[str] = None
        try:
            save_res = self.client.cache("save", timeout=300)
            self.assert_cli_ok(save_res, "cache save on branch A")
            snap_id = save_res.data.get("snapshotId")
            self.assertTrue(isinstance(snap_id, str) and snap_id.startswith("snap_"))

            # Switch to branch B, edit Java probe + app/build.gradle, commit, and full-build + deploy B
            # to overwrite active cache & device (so returning to branch A triggers BuildFile fallback).
            _run_git(self.workspace.project_dir, "checkout", "-q", "-b", "e2e/branch-b")
            self.workspace.replace_text(JAVA_PROBE_REL, 'return "java_v1";', 'return "java_branch_b";')
            app_build_gradle = self.workspace.project_dir / "app" / "build.gradle"
            app_build_gradle.write_text(
                app_build_gradle.read_text(encoding="utf-8") + "\n// e2e branch-b build file marker\n",
                encoding="utf-8",
            )
            _run_git(self.workspace.project_dir, "add", JAVA_PROBE_REL, "app/build.gradle")
            _run_git(self.workspace.project_dir, "commit", "-q", "-m", "Branch B change")
            res_b = self.client.gradle_build(timeout=600)
            self.assert_cli_ok(res_b, "branch B gradle-build")
            snap_b = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(snap_b.get("java"), "java_branch_b")

            # Switch back to branch A, change Kotlin probe, and run normal deploy -> auto-recovers A without Gradle!
            _run_git(self.workspace.project_dir, "checkout", "-q", orig_branch)
            self.workspace.replace_text(KOTLIN_PROBE_REL, '= "kotlin_v1"', '= "kotlin_branch_a_recovered"')
            res_a = self.client.deploy(timeout=240)
            assert_incremental_deploy_ok(
                self,
                res_a,
                expected_filenames=("E2eKotlinProbe.kt",),
                context="branch A deploy after auto-recovery",
            )
            log_path = res_a.data.get("logPath")
            self.assertTrue(isinstance(log_path, str) and Path(log_path).is_file(), f"Missing logPath: {res_a.data}")
            log_text = Path(log_path).read_text(encoding="utf-8", errors="replace")
            self.assertIn(
                f"Auto-recovered cache snapshot {snap_id}",
                log_text,
                "Expected pre-fallback auto-recovery log entry for branch A snapshot",
            )
            snap_a = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(snap_a.get("java"), "java_v1", f"Branch B patch leaked into branch A: {snap_a}")
            self.assertEqual(snap_a.get("kotlin"), "kotlin_branch_a_recovered")
        finally:
            if snap_id is not None:
                self.client.cache("drop", snap_id, timeout=60)
            _run_git(self.workspace.project_dir, "checkout", "-q", orig_branch)
            try:
                _run_git(self.workspace.project_dir, "branch", "-D", "e2e/branch-b")
            except Exception:
                pass
            self._restore_and_sync_baseline("test_04_branch_switch_snapshot_auto_recover")
