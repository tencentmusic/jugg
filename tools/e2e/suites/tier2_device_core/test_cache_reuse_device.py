"""Tier 2 device-core E2E suite: cross-worktree cache copy -> device deploy & alternating worktree deploys."""

from __future__ import annotations

import os
from pathlib import Path
import shutil
import subprocess
import tempfile
from typing import List, Optional, Tuple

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
STRINGS_XML_REL = "app/src/main/res/values/strings.xml"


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


def _replace_in_file(path: Path, old: str, new: str) -> None:
    content = path.read_text(encoding="utf-8")
    if old not in content:
        raise AssertionError(f"Expected snippet {old!r} not found in {path}")
    path.write_text(content.replace(old, new, 1), encoding="utf-8")


class TestCacheReuseDeviceE2e(E2eTestCase):
    """Device-backed Tier 2 suite for cross-worktree cache copy deploy and alternating dual-worktree deploys.

    Uses a compile-only baseline in main checkout A (without installing on the device) so T2-02
    verifies the exact Skill workflow: prepare A with ``jugg compile``, copy to worktree B, and
    perform the first device ``jugg deploy`` from B without running Gradle.
    """

    device: AdbDevice
    device_manager: Optional[DeviceManager]
    workspace: ProjectWorkspace
    worker: IsolatedWorker
    client_a: JuggClient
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
            cls.worker = IsolatedWorker(ctx=ctx, name="tier2_cache_reuse_device")
            cls.client_a = JuggClient(
                cls.worker,
                project_dir=cls.workspace.project_dir,
                default_serial=cls.device.serial,
            )

            # Prepare main checkout A with compile-only (must NOT install or launch on the device).
            cls.baseline_result = cls.client_a.compile(timeout=600)
            if (
                not cls.baseline_result.ok
                or cls.baseline_result.is_compile_success is not True
                or cls.baseline_result.data.get("runResult", {}).get("isGradleCompile") is not True
            ):
                raise RuntimeError(
                    "Baseline compile-only failed in TestCacheReuseDeviceE2e.setUpClass: "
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
                    project_dir=cls.workspace.project_dir if cls.workspace is not None else None,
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

    def _cleanup_worktrees(self, parent: Path, entries: List[Tuple[Path, str]]) -> None:
        for wt_dir, branch in entries:
            try:
                _run_git(self.workspace.project_dir, "worktree", "remove", "--force", str(wt_dir), check=False)
            except Exception:
                pass
            try:
                _run_git(self.workspace.project_dir, "branch", "-D", branch, check=False)
            except Exception:
                pass
        shutil.rmtree(parent, ignore_errors=True)

    def test_01_t202_compile_only_main_copy_to_worktree_and_first_device_deploy(self) -> None:
        """T2-02: Main A compile-only (app uninstalled) -> copy to B -> edit Kotlin + resource -> first deploy from B."""
        # Confirm A's compile-only baseline did not install the app on the device.
        self.assertFalse(
            self.device.is_installed(APP_PACKAGE),
            "Expected app to remain uninstalled after main checkout A ran compile-only",
        )

        wt_parent = Path(tempfile.mkdtemp(prefix="jugg_e2e_t202_"))
        created: List[Tuple[Path, str]] = []
        try:
            wt_b = wt_parent / "wt_b"
            _run_git(self.workspace.project_dir, "worktree", "add", "-b", "e2e/t202-wt-b", str(wt_b))
            created.append((wt_b, "e2e/t202-wt-b"))

            client_b = JuggClient(self.worker, project_dir=wt_b, default_serial=self.device.serial)
            copy_res = client_b.cache("copy", "--from", str(self.workspace.project_dir), timeout=300)
            self.assert_cli_ok(copy_res, "T2-02 cache copy A -> B")
            self.assertEqual(copy_res.data.get("outcome"), "copied")

            # Modify Kotlin source and XML string resource in B, then perform first deploy onto device.
            _replace_in_file(wt_b / KOTLIN_PROBE_REL, '= "kotlin_v1"', '= "kotlin_t202_wt_b"')
            _replace_in_file(
                wt_b / STRINGS_XML_REL,
                ">string_v1<",
                ">string_t202_wt_b<",
            )
            deploy_b = client_b.deploy(timeout=240)
            assert_incremental_deploy_ok(
                self,
                deploy_b,
                expected_filenames=("E2eKotlinProbe.kt", "strings.xml"),
                context="T2-02 first deploy from worktree B without Gradle",
            )
            self.assertTrue(self.device.is_installed(APP_PACKAGE))
            snap_b = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(snap_b.get("java"), "java_v1", f"Unexpected Java probe: {snap_b}")
            self.assertEqual(snap_b.get("kotlin"), "kotlin_t202_wt_b", f"Unexpected Kotlin probe: {snap_b}")
            self.assertEqual(snap_b.get("string"), "string_t202_wt_b", f"Unexpected string probe: {snap_b}")
        finally:
            self._cleanup_worktrees(wt_parent, created)

    def test_02_t203_dual_worktree_alternating_deploy_on_same_device(self) -> None:
        """T2-03: Alternating deploys from main A and linked worktree B to the same device without patch leakage."""
        wt_parent = Path(tempfile.mkdtemp(prefix="jugg_e2e_t203_"))
        created: List[Tuple[Path, str]] = []
        try:
            # 1. Deploy from A with A-specific Java & Kotlin probes.
            self.workspace.replace_text(JAVA_PROBE_REL, 'return "java_v1";', 'return "java_wt_a";')
            self.workspace.replace_text(KOTLIN_PROBE_REL, '= "kotlin_v1"', '= "kotlin_wt_a"')
            deploy_a1 = self.client_a.deploy(timeout=240)
            assert_incremental_deploy_ok(
                self,
                deploy_a1,
                expected_filenames=("E2eJavaProbe.java", "E2eKotlinProbe.kt"),
                context="T2-03 deploy from A (round 1)",
            )
            snap_a1 = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(snap_a1.get("java"), "java_wt_a", snap_a1)
            self.assertEqual(snap_a1.get("kotlin"), "kotlin_wt_a", snap_a1)

            # 2. Create worktree B, copy cache from A, set B-specific probes, and deploy to the SAME device.
            wt_b = wt_parent / "wt_b"
            _run_git(self.workspace.project_dir, "worktree", "add", "-b", "e2e/t203-wt-b", str(wt_b))
            created.append((wt_b, "e2e/t203-wt-b"))

            client_b = JuggClient(self.worker, project_dir=wt_b, default_serial=self.device.serial)
            copy_res = client_b.cache("copy", "--from", str(self.workspace.project_dir), timeout=300)
            self.assert_cli_ok(copy_res, "T2-03 cache copy A -> B")
            self.assertEqual(copy_res.data.get("outcome"), "copied")

            _replace_in_file(wt_b / JAVA_PROBE_REL, 'return "java_v1";', 'return "java_wt_b";')
            _replace_in_file(wt_b / KOTLIN_PROBE_REL, '= "kotlin_v1"', '= "kotlin_wt_b"')
            deploy_b = client_b.deploy(timeout=240)
            assert_incremental_deploy_ok(
                self,
                deploy_b,
                expected_filenames=("E2eJavaProbe.java", "E2eKotlinProbe.kt"),
                context="T2-03 deploy from worktree B",
            )
            snap_b = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(snap_b.get("java"), "java_wt_b", f"A leaked into B: {snap_b}")
            self.assertEqual(snap_b.get("kotlin"), "kotlin_wt_b", f"A leaked into B: {snap_b}")

            # 3. Switch back to A, modify Kotlin probe only, and deploy again -> device must show A's Java + new Kotlin.
            self.workspace.replace_text(KOTLIN_PROBE_REL, '= "kotlin_wt_a"', '= "kotlin_wt_a2"')
            deploy_a2 = self.client_a.deploy(timeout=240)
            assert_incremental_deploy_ok(
                self,
                deploy_a2,
                expected_filenames=("E2eKotlinProbe.kt",),
                context="T2-03 deploy back from A (round 2)",
            )
            snap_a2 = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(snap_a2.get("java"), "java_wt_a", f"Worktree B leaked into A: {snap_a2}")
            self.assertEqual(snap_a2.get("kotlin"), "kotlin_wt_a2", f"Unexpected Kotlin probe in A round 2: {snap_a2}")
        finally:
            self.workspace.restore_sources()
            self._cleanup_worktrees(wt_parent, created)
