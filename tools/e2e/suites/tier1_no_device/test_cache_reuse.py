"""Tier 1 E2E suite: cross-worktree cache copy, branch snapshot recovery, dirty round-trips, and quotas."""

from __future__ import annotations

import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
from typing import List, Optional, Tuple

from tools.e2e.harness import (
    ArtifactCollector,
    CliResult,
    CliRunConfigurationHelper,
    E2eTestCase,
    IsolatedWorker,
    JuggClient,
    ProjectWorkspace,
    get_runtime_context,
)

NO_DEVICE_SERIAL = "nonexistent-e2e-serial-000"

ABC_JAVA_REL = "app/src/main/java/com/example/myapplication/ABC.java"
MAIN_ACTIVITY_REL = "app/src/main/java/com/example/myapplication/MainActivity.kt"
JAVA_PROBE_REL = "app/src/main/java/com/sickworm/jugg/demo/testcase/e2e/E2eJavaProbe.java"
KOTLIN_PROBE_REL = "app/src/main/java/com/sickworm/jugg/demo/testcase/e2e/E2eKotlinProbe.kt"
PRO_STRINGS_XML_REL = "app/src/pro/res/values/strings.xml"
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


def _find_class_files(project_dir: Path, class_filename: str) -> List[Path]:
    """Locate compiled .class files under Jugg's relocated classpath or Gradle's app build dir."""
    roots = (
        project_dir / "build" / "jugg" / "classpath",
        project_dir / "build" / "app",
    )
    matches: List[Path] = []
    for root in roots:
        if root.is_dir():
            matches.extend(p for p in root.rglob(class_filename) if p.is_file())
    return sorted(matches)


def _read_compiled_class_bytes(project_dir: Path, class_filename: str) -> Tuple[Path, bytes]:
    """Read the newest compiled .class file (and sibling Compose LiveLiterals class if referenced)."""
    matches = _find_class_files(project_dir, class_filename)
    if not matches:
        raise AssertionError(
            f"Compiled class {class_filename!r} not found under "
            f"{project_dir / 'build' / 'jugg' / 'classpath'} or {project_dir / 'build' / 'app'}"
        )
    newest = max(matches, key=lambda p: p.stat().st_mtime_ns)
    data = newest.read_bytes()
    stem = class_filename[:-6] if class_filename.endswith(".class") else class_filename
    live_literals_name = f"LiveLiterals${stem}Kt.class"
    if live_literals_name[:-6].encode("utf-8") in data:
        sibling = newest.parent / live_literals_name
        if sibling.is_file():
            data = data + sibling.read_bytes()
    return newest, data


def _replace_in_file(path: Path, old: str, new: str) -> None:
    content = path.read_text(encoding="utf-8")
    if old not in content:
        raise AssertionError(f"Expected snippet {old!r} not found in {path}")
    path.write_text(content.replace(old, new, 1), encoding="utf-8")


class TestCacheReuse(E2eTestCase):
    """Tier 1 (no-device) E2E suite for cross-worktree cache copy and branch snapshot recovery.

    Shares one clean full-Gradle baseline in ``cls.workspace`` across the class so each test
    seeds isolated linked worktrees in seconds instead of paying full Gradle startup per case.
    """

    workspace: ProjectWorkspace
    worker: IsolatedWorker
    client: JuggClient
    baseline_result: CliResult

    @classmethod
    def setUpClass(cls) -> None:
        super().setUpClass()
        ctx = get_runtime_context()
        cls.workspace = None  # type: ignore[assignment]
        cls.worker = None  # type: ignore[assignment]
        try:
            cls.workspace = ProjectWorkspace.from_demo_project(
                repo_root=ctx.repo_root,
                keep_dir=ctx.keep_artifacts,
            )
            cls.worker = IsolatedWorker(ctx=ctx, name="tier1_cache_reuse")
            cls.client = JuggClient(cls.worker, project_dir=cls.workspace.project_dir)

            cls.baseline_result = cls.client.compile(
                timeout=600,
                env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL},
            )
            if (
                not cls.baseline_result.ok
                or cls.baseline_result.is_compile_success is not True
                or cls.baseline_result.data.get("runResult", {}).get("isGradleCompile") is not True
            ):
                raise RuntimeError(
                    "Baseline full compile failed in TestCacheReuse.setUpClass: "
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
                if cls.workspace is not None:
                    cls.workspace.close()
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
                super().tearDownClass()

    def setUp(self) -> None:
        super().setUp()
        self._e2e_workers.append(self.worker)
        self._e2e_workspaces.append(self.workspace)

    def _create_linked_worktree(
        self,
        parent_dir: Path,
        dir_name: str,
        branch_name: str,
        *,
        source_repo: Optional[Path] = None,
    ) -> Path:
        repo = source_repo if source_repo is not None else self.workspace.project_dir
        wt_dir = parent_dir / dir_name
        _run_git(repo, "worktree", "add", "-b", branch_name, str(wt_dir))
        return wt_dir

    def _remove_linked_worktrees(
        self,
        parent_dir: Path,
        entries: List[Tuple[Path, str]],
        *,
        source_repo: Optional[Path] = None,
    ) -> None:
        repo = source_repo if source_repo is not None else self.workspace.project_dir
        for wt_dir, branch_name in entries:
            try:
                _run_git(repo, "worktree", "remove", "--force", str(wt_dir), check=False)
            except Exception:
                pass
            if branch_name:
                try:
                    _run_git(repo, "branch", "-D", branch_name, check=False)
                except Exception:
                    pass
        shutil.rmtree(parent_dir, ignore_errors=True)

    def _seed_worktree_from_baseline(
        self,
        worker: IsolatedWorker,
        wt_dir: Path,
        *,
        source_dir: Optional[Path] = None,
        label: str = "seed worktree",
    ) -> JuggClient:
        src = source_dir if source_dir is not None else self.workspace.project_dir
        wt_client = JuggClient(worker, project_dir=wt_dir)
        copy_res = wt_client.cache("copy", "--from", str(src), timeout=300)
        self.assert_cli_ok(copy_res, f"cache copy ({label})")
        self.assertEqual(copy_res.data.get("outcome"), "copied", copy_res.stdout)
        return wt_client

    def test_01_clean_main_worktree_copy_and_independent_incremental_compile(self) -> None:
        """T1-01: Clean main A -> copy into worktrees B & C -> independent incremental compiles after removing A/build."""
        wt_parent = Path(tempfile.mkdtemp(prefix="jugg_e2e_t101_"))
        created: List[Tuple[Path, str]] = []
        hidden_build = self.workspace.project_dir.parent / f"{self.workspace.project_dir.name}_build_hidden"
        src_build = self.workspace.path("build")
        try:
            wt_b = self._create_linked_worktree(wt_parent, "worktree_b", "e2e/t101-wt-b")
            created.append((wt_b, "e2e/t101-wt-b"))
            wt_c = self._create_linked_worktree(wt_parent, "worktree_c", "e2e/t101-wt-c")
            created.append((wt_c, "e2e/t101-wt-c"))

            client_b = JuggClient(self.worker, project_dir=wt_b)
            client_c = JuggClient(self.worker, project_dir=wt_c)

            status_b_before = client_b.status(refresh_changes=False, timeout=60)
            self.assert_cli_ok(status_b_before, "worktree B initial status")
            self.assertIs(status_b_before.data.get("hasBeenFullCompiled"), False)

            copy_b = client_b.cache("copy", "--from", str(self.workspace.project_dir), timeout=300)
            self.assert_cli_ok(copy_b, "cache copy A -> B")
            self.assertEqual(copy_b.data.get("outcome"), "copied")

            copy_b_again = client_b.cache("copy", "--from", str(self.workspace.project_dir), timeout=120)
            self.assert_cli_ok(copy_b_again, "cache copy A -> B idempotent")
            self.assertEqual(copy_b_again.data.get("outcome"), "targetReady")

            copy_c = client_c.cache("copy", "--from", str(self.workspace.project_dir), timeout=300)
            self.assert_cli_ok(copy_c, "cache copy A -> C")
            self.assertEqual(copy_c.data.get("outcome"), "copied")

            # Edit different source files in B and C; both must compile incrementally without Gradle.
            kt_b = wt_b / MAIN_ACTIVITY_REL
            kt_b.write_text(kt_b.read_text(encoding="utf-8") + "\n// t101 worktree B edit\n", encoding="utf-8")
            compile_b = client_b.compile(timeout=240)
            self.assert_cli_ok(compile_b, "worktree B incremental compile")
            self.assertIs(compile_b.is_compile_success, True)
            self.assertIs(compile_b.data.get("runResult", {}).get("isGradleCompile"), False)

            java_c = wt_c / ABC_JAVA_REL
            java_c.write_text(java_c.read_text(encoding="utf-8") + "\n// t101 worktree C edit\n", encoding="utf-8")
            compile_c = client_c.compile(timeout=240)
            self.assert_cli_ok(compile_c, "worktree C incremental compile")
            self.assertIs(compile_c.is_compile_success, True)
            self.assertIs(compile_c.data.get("runResult", {}).get("isGradleCompile"), False)

            # B must stay self-contained after source build/ disappears and the daemon restarts.
            self.worker.stop(timeout=30)
            src_build.rename(hidden_build)
            kt_b.write_text(kt_b.read_text(encoding="utf-8") + "// t101 worktree B post-restart edit\n", encoding="utf-8")
            compile_b2 = client_b.compile(timeout=240)
            self.assert_cli_ok(compile_b2, "worktree B post-restart incremental compile")
            self.assertIs(compile_b2.is_compile_success, True)
            self.assertIs(compile_b2.data.get("runResult", {}).get("isGradleCompile"), False)
        finally:
            if hidden_build.exists() and not src_build.exists():
                self.worker.stop(timeout=30)
                hidden_build.rename(src_build)
            self._remove_linked_worktrees(wt_parent, created)

    def test_02_dirty_main_worktree_copy_bytecode_integrity(self) -> None:
        """T1-02: Dirty main (both incremental-reverted and dirty full-build) -> clean worktree B bytecode check."""
        wt_parent = Path(tempfile.mkdtemp(prefix="jugg_e2e_t102_"))
        created_main: List[Tuple[Path, str]] = []
        created_dirty: List[Tuple[Path, str]] = []
        dirty_wt_parent = Path(tempfile.mkdtemp(prefix="jugg_e2e_t102_dirty_"))
        try:
            # --- Part A: Incremental compile dirty v2 -> revert source back to v1 -> copy to B (+ staged edit in B) ---
            wt_src = self._create_linked_worktree(wt_parent, "wt_src_dirty_inc", "e2e/t102-src-inc")
            created_main.append((wt_src, "e2e/t102-src-inc"))
            client_src = self._seed_worktree_from_baseline(self.worker, wt_src, label="t102 part A src")

            _replace_in_file(wt_src / JAVA_PROBE_REL, 'return "java_v1";', 'return "java_dirty_v2";')
            inc_res = client_src.compile(timeout=240)
            self.assert_cli_ok(inc_res, "part A dirty incremental compile in src")
            self.assertIs(inc_res.is_compile_success, True)
            self.assertIs(inc_res.data.get("runResult", {}).get("isGradleCompile"), False)

            _, src_class_bytes = _read_compiled_class_bytes(wt_src, "E2eJavaProbe.class")
            self.assertIn(b"java_dirty_v2", src_class_bytes)

            # Revert source file back to v1 while src classpath still holds java_dirty_v2.
            _replace_in_file(wt_src / JAVA_PROBE_REL, 'return "java_dirty_v2";', 'return "java_v1";')
            self.assertEqual(_run_git(wt_src, "diff").stdout.strip(), "")

            wt_b = self._create_linked_worktree(wt_parent, "wt_b_part_a", "e2e/t102-wt-b-a")
            created_main.append((wt_b, "e2e/t102-wt-b-a"))
            # Add a staged (git add) Kotlin edit in B before copy to verify index changes are not missed.
            _replace_in_file(wt_b / KOTLIN_PROBE_REL, '= "kotlin_v1"', '= "kotlin_staged_b"')
            _run_git(wt_b, "add", KOTLIN_PROBE_REL)

            client_b = self._seed_worktree_from_baseline(
                self.worker, wt_b, source_dir=wt_src, label="t102 part A dst"
            )
            compile_b = client_b.compile(timeout=240)
            self.assert_cli_ok(compile_b, "part A compile in B")
            self.assertIs(compile_b.is_compile_success, True)
            self.assertIs(compile_b.data.get("runResult", {}).get("isGradleCompile"), False)

            java_cls_path, b_java_bytes = _read_compiled_class_bytes(wt_b, "E2eJavaProbe.class")
            self.assertIn(b"java_v1", b_java_bytes, f"Expected v1 in {java_cls_path}")
            self.assertNotIn(b"java_dirty_v2", b_java_bytes, f"Stale dirty v2 leaked into {java_cls_path}")

            kt_cls_path, b_kt_bytes = _read_compiled_class_bytes(wt_b, "E2eKotlinProbe.class")
            self.assertIn(b"kotlin_staged_b", b_kt_bytes, f"Staged Kotlin edit missing in {kt_cls_path}")

            # --- Part B: Dirty full Gradle build in A (uncommitted edit) -> clean linked worktree B ---
            dirty_ws = self.create_demo_workspace()
            dirty_worker = self.create_worker(name="t102_dirty_full")
            dirty_client_a = JuggClient(dirty_worker, project_dir=dirty_ws.project_dir)

            dirty_ws.replace_text(KOTLIN_PROBE_REL, '= "kotlin_v1"', '= "kotlin_dirty_full_a"')
            full_dirty_res = dirty_client_a.compile(
                timeout=600,
                env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL},
            )
            self.assert_cli_ok(full_dirty_res, "part B dirty full Gradle compile in A")
            self.assertIs(full_dirty_res.is_compile_success, True)
            self.assertIs(full_dirty_res.data.get("runResult", {}).get("isGradleCompile"), True)

            _, a_dirty_kt_bytes = _read_compiled_class_bytes(dirty_ws.project_dir, "E2eKotlinProbe.class")
            self.assertIn(b"kotlin_dirty_full_a", a_dirty_kt_bytes)

            # Linked worktree at the same HEAD has clean kotlin_v1 on disk.
            wt_clean_b = self._create_linked_worktree(
                dirty_wt_parent, "wt_clean_b", "e2e/t102-clean-b", source_repo=dirty_ws.project_dir
            )
            created_dirty.append((wt_clean_b, "e2e/t102-clean-b"))
            dirty_client_b = self._seed_worktree_from_baseline(
                dirty_worker, wt_clean_b, source_dir=dirty_ws.project_dir, label="t102 part B dst"
            )
            compile_clean_b = dirty_client_b.compile(timeout=240)
            self.assert_cli_ok(compile_clean_b, "part B incremental compile in clean worktree B")
            self.assertIs(compile_clean_b.is_compile_success, True)
            self.assertIs(compile_clean_b.data.get("runResult", {}).get("isGradleCompile"), False)

            clean_b_kt_path, clean_b_kt_bytes = _read_compiled_class_bytes(wt_clean_b, "E2eKotlinProbe.class")
            self.assertIn(b"kotlin_v1", clean_b_kt_bytes, f"Expected clean kotlin_v1 in {clean_b_kt_path}")
            self.assertNotIn(
                b"kotlin_dirty_full_a",
                clean_b_kt_bytes,
                f"Dirty main full-build class leaked into clean worktree {clean_b_kt_path}",
            )
        finally:
            self._remove_linked_worktrees(wt_parent, created_main)
            if created_dirty:
                try:
                    self._remove_linked_worktrees(
                        dirty_wt_parent, created_dirty, source_repo=dirty_ws.project_dir
                    )
                except Exception:
                    shutil.rmtree(dirty_wt_parent, ignore_errors=True)
            else:
                shutil.rmtree(dirty_wt_parent, ignore_errors=True)

    def test_03_clean_main_save_auto_recover_drop_and_hot_tx_recovery(self) -> None:
        """T1-03: Save snapshot, wipe active cache, verify status stays read-only, auto-recover, drop, and hot tx replay."""
        wt_parent = Path(tempfile.mkdtemp(prefix="jugg_e2e_t103_"))
        created: List[Tuple[Path, str]] = []
        iso_worker = self.create_worker(name="t103_auto_recover")
        snap_id: Optional[str] = None
        wt_client: Optional[JuggClient] = None
        try:
            wt = self._create_linked_worktree(wt_parent, "wt_t103", "e2e/t103-main")
            created.append((wt, "e2e/t103-main"))
            wt_client = self._seed_worktree_from_baseline(iso_worker, wt, label="t103")

            save_res = wt_client.cache("save", timeout=300)
            self.assert_cli_ok(save_res, "cache save")
            self.assertIn(save_res.data.get("outcome"), ("saved", "unchanged"))
            snap_id = save_res.data.get("snapshotId")
            self.assertTrue(isinstance(snap_id, str) and snap_id.startswith("snap_"))

            list_res = wt_client.cache("list", timeout=60)
            self.assert_cli_ok(list_res, "cache list")
            ids = [item.get("id") for item in list_res.data.get("snapshots", [])]
            self.assertIn(snap_id, ids)

            # Stop daemon and remove active DBs to simulate another branch wiping active baseline.
            iso_worker.stop(timeout=30)
            shutil.rmtree(wt / "build/jugg/database/compile_context.db", ignore_errors=True)
            shutil.rmtree(wt / "build/jugg/database/deploy_history.db", ignore_errors=True)

            # status must report missing baseline WITHOUT triggering auto-recovery.
            status_missing = wt_client.status(refresh_changes=False, timeout=120)
            self.assert_cli_ok(status_missing, "status with missing baseline")
            self.assertIs(status_missing.data.get("hasBeenFullCompiled"), False)

            # Edit Kotlin and run normal compile -> must auto-recover snapshot without Gradle.
            _replace_in_file(wt / MAIN_ACTIVITY_REL, "class MainActivity", "// t103 auto-recover\nclass MainActivity")
            compile_res = wt_client.compile(timeout=240)
            self.assert_cli_ok(compile_res, "compile with pre-fallback auto-recovery")
            self.assertIs(compile_res.is_compile_success, True)
            self.assertIs(compile_res.data.get("runResult", {}).get("isGradleCompile"), False)

            # Drop snapshot and verify active cache remains independently usable.
            assert snap_id is not None
            drop_res = wt_client.cache("drop", snap_id, timeout=60)
            self.assert_cli_ok(drop_res, "cache drop")
            self.assertEqual(drop_res.data.get("outcome"), "dropped")
            snap_id = None

            _replace_in_file(
                wt / MAIN_ACTIVITY_REL,
                "// t103 auto-recover\nclass MainActivity",
                "// t103 post-drop incremental\nclass MainActivity",
            )
            # Simulate another host dying after the first backup rename while our daemon stays hot.
            root = wt / "build/jugg"
            backup = root / ".cache_import_tmp/import_123456789abc/backup"
            backup.mkdir(parents=True)
            db = root / "database/compile_context.db"
            db.rename(backup / db.name)
            journal = root / ".cache_import_tx.json"
            journal.write_text(json.dumps({"phase": "COMMITTING", "backupDir": str(backup)}), encoding="utf-8")

            post_drop_compile = wt_client.compile(timeout=240)
            self.assertFalse(journal.exists())
            self.assertTrue((db / "complete_flag").is_file())
            self.assert_cli_ok(post_drop_compile, "compile after hot tx recovery")
            self.assertIs(post_drop_compile.is_compile_success, True)
            self.assertIs(post_drop_compile.data.get("runResult", {}).get("isGradleCompile"), False)
        finally:
            if snap_id is not None and wt_client is not None:
                wt_client.cache("drop", snap_id, timeout=60)
            self._remove_linked_worktrees(wt_parent, created)

    def test_04_dirty_main_save_branch_roundtrip_incremental_vs_fallback(self) -> None:
        """T1-04: Dirty main save -> switch B -> return & recover -> switch B again (incremental B vs fallback B)."""
        wt_parent = Path(tempfile.mkdtemp(prefix="jugg_e2e_t104_"))
        created: List[Tuple[Path, str]] = []
        extra_branches: List[str] = []
        iso_worker = self.create_worker(name="t104_dirty_roundtrip")
        snap_ids: List[str] = []
        wt_client: Optional[JuggClient] = None
        try:
            wt = self._create_linked_worktree(wt_parent, "wt_t104", "e2e/t104-dirty-main")
            created.append((wt, "e2e/t104-dirty-main"))
            wt_client = self._seed_worktree_from_baseline(iso_worker, wt, label="t104")

            # Prepare dirty uncommitted state on e2e/t104-dirty-main and compile incrementally.
            _replace_in_file(wt / JAVA_PROBE_REL, 'return "java_v1";', 'return "java_dirty_main_v2";')
            dirty_inc = wt_client.compile(timeout=240)
            self.assert_cli_ok(dirty_inc, "dirty main initial incremental compile")
            self.assertIs(dirty_inc.is_compile_success, True)
            self.assertIs(dirty_inc.data.get("runResult", {}).get("isGradleCompile"), False)

            save_main = wt_client.cache("save", timeout=300)
            self.assert_cli_ok(save_main, "save dirty main snapshot")
            snap_main_id = save_main.data.get("snapshotId")
            self.assertTrue(isinstance(snap_main_id, str) and snap_main_id.startswith("snap_"))
            snap_ids.append(snap_main_id)

            # Stash dirty main changes before switching branches.
            _run_git(wt, "stash", "push", "-m", "t104-dirty-main-wip")

            # === Sub-scenario 4a: Branch B is incremental-capable (normal source change only) ===
            _run_git(wt, "checkout", "-q", "-b", "e2e/t104-branch-inc")
            extra_branches.append("e2e/t104-branch-inc")
            _replace_in_file(wt / KOTLIN_PROBE_REL, '= "kotlin_v1"', '= "kotlin_branch_inc_v1"')
            _run_git(wt, "add", KOTLIN_PROBE_REL)
            _run_git(wt, "commit", "-q", "-m", "t104 incremental branch commit")

            inc_b1 = wt_client.compile(timeout=240)
            self.assert_cli_ok(inc_b1, "4a branch-inc first compile")
            self.assertIs(inc_b1.is_compile_success, True)
            self.assertIs(inc_b1.data.get("runResult", {}).get("isGradleCompile"), False)

            # Return to main (clean working tree) and explicitly restore dirty-main snapshot.
            _run_git(wt, "checkout", "-q", "e2e/t104-dirty-main")
            restore_main = wt_client.cache("restore", timeout=300)
            self.assert_cli_ok(restore_main, "4a explicit cache restore on main")
            self.assertEqual(restore_main.data.get("outcome"), "restored")

            # Clean tree must recompile E2eJavaProbe back to java_v1 (no stale java_dirty_main_v2).
            clean_after_restore = wt_client.compile(timeout=240)
            self.assert_cli_ok(clean_after_restore, "4a compile clean main after explicit restore")
            self.assertIs(clean_after_restore.is_compile_success, True)
            self.assertIs(clean_after_restore.data.get("runResult", {}).get("isGradleCompile"), False)
            _, clean_main_bytes = _read_compiled_class_bytes(wt, "E2eJavaProbe.class")
            self.assertIn(b"java_v1", clean_main_bytes)
            self.assertNotIn(b"java_dirty_main_v2", clean_main_bytes)

            # Re-apply dirty main stash and verify incremental compile picks up java_dirty_main_v2.
            _run_git(wt, "stash", "apply")
            dirty_after_restore = wt_client.compile(timeout=240)
            self.assert_cli_ok(dirty_after_restore, "4a compile dirty main after stash apply")
            self.assertIs(dirty_after_restore.is_compile_success, True)
            self.assertIs(dirty_after_restore.data.get("runResult", {}).get("isGradleCompile"), False)
            _, dirty_main_bytes = _read_compiled_class_bytes(wt, "E2eJavaProbe.class")
            self.assertIn(b"java_dirty_main_v2", dirty_main_bytes)

            # Switch back to branch-inc again -> must STILL stay incremental without Gradle fallback.
            _run_git(wt, "checkout", "--", JAVA_PROBE_REL)
            _run_git(wt, "checkout", "-q", "e2e/t104-branch-inc")
            _replace_in_file(wt / KOTLIN_PROBE_REL, '= "kotlin_branch_inc_v1"', '= "kotlin_branch_inc_v2"')
            inc_b2 = wt_client.compile(timeout=240)
            self.assert_cli_ok(inc_b2, "4a branch-inc second round-trip compile")
            self.assertIs(inc_b2.is_compile_success, True)
            self.assertIs(inc_b2.data.get("runResult", {}).get("isGradleCompile"), False)
            _run_git(wt, "checkout", "--", KOTLIN_PROBE_REL)

            # === Sub-scenario 4b: Branch B requires Gradle fallback (app/build.gradle modified) ===
            _run_git(wt, "checkout", "-q", "e2e/t104-dirty-main")
            _run_git(wt, "stash", "apply")
            dirty_refresh = wt_client.compile(timeout=240)
            self.assert_cli_ok(dirty_refresh, "4b refresh dirty main before fallback branch")
            self.assertIs(dirty_refresh.data.get("runResult", {}).get("isGradleCompile"), False)
            save_main2 = wt_client.cache("save", timeout=300)
            self.assert_cli_ok(save_main2, "4b re-save dirty main snapshot")
            snap_main2_id = save_main2.data.get("snapshotId")
            if isinstance(snap_main2_id, str) and snap_main2_id not in snap_ids:
                snap_ids.append(snap_main2_id)
            _run_git(wt, "checkout", "--", JAVA_PROBE_REL)

            _run_git(wt, "checkout", "-q", "-b", "e2e/t104-branch-fb")
            extra_branches.append("e2e/t104-branch-fb")
            _replace_in_file(wt / JAVA_PROBE_REL, 'return "java_v1";', 'return "java_branch_fb";')
            build_gradle = wt / APP_BUILD_GRADLE_REL
            build_gradle.write_text(
                build_gradle.read_text(encoding="utf-8") + "\n// t104 branch-fb gradle change\n",
                encoding="utf-8",
            )
            _run_git(wt, "add", JAVA_PROBE_REL, APP_BUILD_GRADLE_REL)
            _run_git(wt, "commit", "-q", "-m", "t104 fallback branch commit")

            fb_b1 = wt_client.compile(
                timeout=600,
                env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL},
            )
            self.assert_cli_ok(fb_b1, "4b branch-fb first compile (Gradle fallback)")
            self.assertIs(fb_b1.is_compile_success, True)
            self.assertIs(fb_b1.data.get("runResult", {}).get("isGradleCompile"), True)

            # Switch back to main (clean working tree) -> auto-recovers dirty-main snapshot without Gradle,
            # and recompiles clean java_v1 without leaking dirty v2 or branch-fb.
            _run_git(wt, "checkout", "-q", "e2e/t104-dirty-main")
            auto_main_clean = wt_client.compile(timeout=240)
            self.assert_cli_ok(auto_main_clean, "4b return to clean main auto-recovery")
            self.assertIs(auto_main_clean.is_compile_success, True)
            self.assertIs(auto_main_clean.data.get("runResult", {}).get("isGradleCompile"), False)
            _, auto_clean_bytes = _read_compiled_class_bytes(wt, "E2eJavaProbe.class")
            self.assertIn(b"java_v1", auto_clean_bytes)
            self.assertNotIn(b"java_dirty_main_v2", auto_clean_bytes)
            self.assertNotIn(b"java_branch_fb", auto_clean_bytes)

            # Pop dirty stash on main and compile incrementally.
            _run_git(wt, "stash", "pop")
            auto_main_dirty = wt_client.compile(timeout=240)
            self.assert_cli_ok(auto_main_dirty, "4b compile dirty main after stash pop")
            self.assertIs(auto_main_dirty.is_compile_success, True)
            self.assertIs(auto_main_dirty.data.get("runResult", {}).get("isGradleCompile"), False)
            _, auto_dirty_bytes = _read_compiled_class_bytes(wt, "E2eJavaProbe.class")
            self.assertIn(b"java_dirty_main_v2", auto_dirty_bytes)
            _run_git(wt, "checkout", "--", JAVA_PROBE_REL)

            # Return to branch-fb WITHOUT a saved snapshot for branch-fb -> MUST fall back to Gradle!
            _run_git(wt, "checkout", "-q", "e2e/t104-branch-fb")
            fb_b2_unsaved = wt_client.compile(
                timeout=600,
                env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL},
            )
            self.assert_cli_ok(fb_b2_unsaved, "4b return to unsaved branch-fb must fallback to Gradle")
            self.assertIs(fb_b2_unsaved.is_compile_success, True)
            self.assertIs(fb_b2_unsaved.data.get("runResult", {}).get("isGradleCompile"), True)

            # Now save branch-fb snapshot, switch back to main (auto-recover), then back to branch-fb (auto-recover!).
            save_fb = wt_client.cache("save", timeout=300)
            self.assert_cli_ok(save_fb, "4b save branch-fb snapshot")
            snap_fb_id = save_fb.data.get("snapshotId")
            self.assertTrue(isinstance(snap_fb_id, str) and snap_fb_id.startswith("snap_"))
            snap_ids.append(snap_fb_id)

            _run_git(wt, "checkout", "-q", "e2e/t104-dirty-main")
            roundtrip_main = wt_client.compile(timeout=240)
            self.assert_cli_ok(roundtrip_main, "4b bidirectional return to main")
            self.assertIs(roundtrip_main.is_compile_success, True)
            self.assertIs(roundtrip_main.data.get("runResult", {}).get("isGradleCompile"), False)

            _run_git(wt, "checkout", "-q", "e2e/t104-branch-fb")
            _replace_in_file(wt / KOTLIN_PROBE_REL, '= "kotlin_v1"', '= "kotlin_branch_fb_recovered"')
            roundtrip_fb = wt_client.compile(timeout=240)
            self.assert_cli_ok(roundtrip_fb, "4b bidirectional return to saved branch-fb auto-recovers")
            self.assertIs(roundtrip_fb.is_compile_success, True)
            self.assertIs(roundtrip_fb.data.get("runResult", {}).get("isGradleCompile"), False)
            _, fb_kt_bytes = _read_compiled_class_bytes(wt, "E2eKotlinProbe.class")
            self.assertIn(b"kotlin_branch_fb_recovered", fb_kt_bytes)
        finally:
            if wt_client is not None:
                for sid in snap_ids:
                    wt_client.cache("drop", sid, timeout=60)
            self._remove_linked_worktrees(wt_parent, created)
            for branch in extra_branches:
                _run_git(self.workspace.project_dir, "branch", "-D", branch, check=False)

    def test_05_named_snapshots_detached_head_and_quota_eviction(self) -> None:
        """T1-05: Protected named snapshots, per-project quota LRU eviction, quotaExceeded, and detached HEAD restore."""
        wt_parent = Path(tempfile.mkdtemp(prefix="jugg_e2e_t105_"))
        created: List[Tuple[Path, str]] = []
        extra_branches: List[str] = []
        iso_worker = self.create_worker(name="t105_quota_detached")
        try:
            wt = self._create_linked_worktree(wt_parent, "wt_t105", "e2e/t105-b1")
            created.append((wt, "e2e/t105-b1"))
            wt_client = self._seed_worktree_from_baseline(iso_worker, wt, label="t105")

            # Lower per-project snapshot limit to 2 via real jugg settings.
            set_quota = wt_client.settings("set", "maxCacheSnapshotsPerProject", "2", "--confirm", "true", timeout=60)
            self.assert_cli_ok(set_quota, "set maxCacheSnapshotsPerProject=2")

            # Slot 1: default (unprotected) snapshot on branch e2e/t105-b1.
            s1 = wt_client.cache("save", timeout=300)
            self.assert_cli_ok(s1, "save default snapshot on b1")
            s1_id = s1.data.get("snapshotId")
            self.assertTrue(isinstance(s1_id, str) and s1_id.startswith("snap_"))

            # Slot 2: named (protected) snapshot.
            s2 = wt_client.cache("save", "--name", "keep-protected", timeout=300)
            self.assert_cli_ok(s2, "save protected named snapshot")
            s2_id = s2.data.get("snapshotId")
            self.assertTrue(isinstance(s2_id, str) and s2_id.startswith("snap_"))

            # Switch to branch e2e/t105-b2 with a distinct commit, save default snapshot -> evicts s1, keeps s2.
            _run_git(wt, "checkout", "-q", "-b", "e2e/t105-b2")
            extra_branches.append("e2e/t105-b2")
            _replace_in_file(wt / KOTLIN_PROBE_REL, '= "kotlin_v1"', '= "kotlin_t105_b2"')
            _run_git(wt, "add", KOTLIN_PROBE_REL)
            _run_git(wt, "commit", "-q", "-m", "t105 b2 commit")
            self.assert_cli_ok(wt_client.compile(timeout=240), "compile on b2")

            s3 = wt_client.cache("save", timeout=300)
            self.assert_cli_ok(s3, "save default snapshot on b2 (evicts s1)")
            s3_id = s3.data.get("snapshotId")
            self.assertIn(s1_id, s3.data.get("evictedSnapshotIds", []), s3.stdout)

            listed = wt_client.cache("list", timeout=60)
            self.assert_cli_ok(listed, "cache list after LRU eviction")
            listed_ids = {item["id"]: item for item in listed.data.get("snapshots", [])}
            self.assertNotIn(s1_id, listed_ids)
            self.assertIn(s2_id, listed_ids)
            self.assertIs(listed_ids[s2_id].get("isProtected"), True, listed.stdout)
            self.assertIn(s3_id, listed_ids)

            # Save a second protected named snapshot -> evicts s3; now both slots (2/2) are protected.
            s4 = wt_client.cache("save", "--name", "keep-protected-2", timeout=300)
            self.assert_cli_ok(s4, "save second protected snapshot")
            s4_id = s4.data.get("snapshotId")
            self.assertIn(s3_id, s4.data.get("evictedSnapshotIds", []), s4.stdout)

            # A third snapshot must fail with quotaExceeded and preserve both protected snapshots.
            s5 = wt_client.cache("save", "--name", "over-quota", timeout=120)
            self.assertFalse(s5.ok, f"Expected quotaExceeded error, got: {s5.stdout}")
            self.assertEqual(s5.data.get("reason"), "quotaExceeded", s5.stdout)

            listed_after_quota = wt_client.cache("list", timeout=60)
            self.assert_cli_ok(listed_after_quota, "cache list after quotaExceeded")
            after_ids = {item["id"] for item in listed_after_quota.data.get("snapshots", [])}
            self.assertEqual(after_ids, {s2_id, s4_id})

            # Detached HEAD supports default save (keyed by HEAD commit) and default restore once a slot is free.
            drop_s4 = wt_client.cache("drop", s4_id, timeout=60)
            self.assert_cli_ok(drop_s4, "drop second protected snapshot to free a slot for detached save")

            _run_git(wt, "checkout", "-q", "--detach", "HEAD")
            detached_save = wt_client.cache("save", timeout=300)
            self.assert_cli_ok(detached_save, "default save on detached HEAD")
            detached_id = detached_save.data.get("snapshotId")
            self.assertTrue(isinstance(detached_id, str) and detached_id.startswith("snap_"), detached_save.stdout)

            # Wipe active cache and restore by default (matching detached HEAD) without --name.
            iso_worker.stop(timeout=30)
            shutil.rmtree(wt / "build/jugg/database/compile_context.db", ignore_errors=True)
            shutil.rmtree(wt / "build/jugg/database/deploy_history.db", ignore_errors=True)

            detached_restore = wt_client.cache("restore", timeout=300)
            self.assert_cli_ok(detached_restore, "default restore on detached HEAD")
            self.assertEqual(detached_restore.data.get("outcome"), "restored")

            # Also verify explicit --name restore continues to work while detached.
            iso_worker.stop(timeout=30)
            shutil.rmtree(wt / "build/jugg/database/compile_context.db", ignore_errors=True)
            shutil.rmtree(wt / "build/jugg/database/deploy_history.db", ignore_errors=True)

            named_restore = wt_client.cache("restore", "--name", "keep-protected", timeout=300)
            self.assert_cli_ok(named_restore, "explicit named restore on detached HEAD")
            self.assertEqual(named_restore.data.get("outcome"), "restored")

            post_restore_compile = wt_client.compile(timeout=240)
            self.assert_cli_ok(post_restore_compile, "incremental compile after detached named restore")
            self.assertIs(post_restore_compile.is_compile_success, True)
            self.assertIs(post_restore_compile.data.get("runResult", {}).get("isGradleCompile"), False)
        finally:
            self._remove_linked_worktrees(wt_parent, created)
            for branch in extra_branches:
                _run_git(self.workspace.project_dir, "branch", "-D", branch, check=False)

    def test_06_cache_rejection_and_no_side_effect_boundaries(self) -> None:
        """T1-06: Reject offline uncertified source, targetConflict without deleting target files, replace failed full-build marker, and reject damaged snapshot."""
        wt_parent = Path(tempfile.mkdtemp(prefix="jugg_e2e_t106_"))
        created: List[Tuple[Path, str]] = []
        iso_worker = self.create_worker(name="t106_boundaries")
        try:
            # --- Boundary A: Offline source with uncertified compile-only outputs -> sourceInvalid ---
            wt_offline_src = self._create_linked_worktree(wt_parent, "wt_offline_src", "e2e/t106-offline-src")
            created.append((wt_offline_src, "e2e/t106-offline-src"))
            wt_offline_dst = self._create_linked_worktree(wt_parent, "wt_offline_dst", "e2e/t106-offline-dst")
            created.append((wt_offline_dst, "e2e/t106-offline-dst"))

            client_src = self._seed_worktree_from_baseline(iso_worker, wt_offline_src, label="t106 offline src")
            _replace_in_file(wt_offline_src / JAVA_PROBE_REL, 'return "java_v1";', 'return "java_offline_pending";')
            self.assert_cli_ok(client_src.compile(timeout=240), "compile pending change in offline src")
            # Stop daemon so source becomes offline with uncertified pending compile-only output.
            iso_worker.stop(timeout=30)

            client_dst = JuggClient(iso_worker, project_dir=wt_offline_dst)
            offline_copy = client_dst.cache("copy", "--from", str(wt_offline_src), timeout=120)
            self.assertFalse(offline_copy.ok, f"Expected sourceInvalid, got: {offline_copy.stdout}")
            self.assertEqual(offline_copy.data.get("reason"), "sourceInvalid", offline_copy.stdout)

            # --- Boundary B: Unrecovered import journal -> targetConflict (preserves files); incomplete cache is replaceable ---
            wt_conflict = self._create_linked_worktree(wt_parent, "wt_conflict", "e2e/t106-conflict")
            created.append((wt_conflict, "e2e/t106-conflict"))
            history_dir_marker = wt_conflict / "build/jugg/database/project_infos.db/history_project_dir.txt"
            history_dir_marker.parent.mkdir(parents=True, exist_ok=True)
            history_dir_marker.write_text(str(wt_conflict.resolve()), encoding="utf-8")
            head_commit = _run_git(wt_conflict, "rev-parse", "HEAD").stdout.strip()
            partial_history = wt_conflict / "build/jugg/database/deploy_history.db/deploy_history.json"
            partial_history.parent.mkdir(parents=True, exist_ok=True)
            partial_history.write_text(
                json.dumps(
                    {
                        "fullCompileGitCommitHash": head_commit,
                        "subModulesFullCompileGitCommitHash": {},
                        "incDeployTimes": 0,
                        "changedFiles": {},
                        "version": 2,
                    }
                ),
                encoding="utf-8",
            )
            marker_file = wt_conflict / "build/jugg/database/compile_context.db/partial_marker.txt"
            marker_file.parent.mkdir(parents=True, exist_ok=True)
            marker_file.write_text("keep-me-intact\n", encoding="utf-8")
            tx_journal = wt_conflict / "build/jugg/.cache_import_tx.json"
            tx_journal.write_text("{corrupt-unrecovered-journal", encoding="utf-8")

            client_conflict = JuggClient(iso_worker, project_dir=wt_conflict)
            conflict_copy = client_conflict.cache("copy", "--from", str(self.workspace.project_dir), timeout=120)
            self.assertFalse(conflict_copy.ok, f"Expected targetConflict, got: {conflict_copy.stdout}")
            self.assertEqual(conflict_copy.data.get("reason"), "targetConflict", conflict_copy.stdout)
            self.assertTrue(tx_journal.is_file(), "targetConflict must preserve unrecovered import journal")
            self.assertTrue(partial_history.is_file(), "targetConflict must preserve partial deploy history")
            self.assertTrue(marker_file.is_file(), "targetConflict must not delete existing target state")
            self.assertEqual(marker_file.read_text(encoding="utf-8"), "keep-me-intact\n")
            tx_journal.unlink()

            # Once no unrecovered journal exists, incomplete derived cache is atomically replaceable via cache copy.
            replace_incomplete_copy = client_conflict.cache("copy", "--from", str(self.workspace.project_dir), timeout=300)
            self.assert_cli_ok(replace_incomplete_copy, "cache copy replaces incomplete target cache")
            self.assertEqual(replace_incomplete_copy.data.get("outcome"), "copied", replace_incomplete_copy.stdout)
            self.assertFalse(marker_file.exists(), "cache copy must replace previous partial compile_context.db")
            self.assertTrue((wt_conflict / "build/jugg/database/compile_context.db/complete_flag").is_file())

            # --- Boundary B2: Failed Gradle full-build marker is transactionally replaceable via cache copy ---
            iso_worker.stop(timeout=30)
            failed_flag = wt_conflict / "build/jugg/database/compile_context.db/last_full_compile_failed_flag"
            failed_flag.write_text("failed\n", encoding="utf-8")
            replace_failed_copy = client_conflict.cache("copy", "--from", str(self.workspace.project_dir), timeout=300)
            self.assert_cli_ok(replace_failed_copy, "cache copy replaces failed full-build marker")
            self.assertEqual(replace_failed_copy.data.get("outcome"), "copied", replace_failed_copy.stdout)
            self.assertFalse(failed_flag.exists(), "cache copy must clear last_full_compile_failed_flag")
            self.assertTrue((wt_conflict / "build/jugg/database/compile_context.db/complete_flag").is_file())
            status_after_replace = client_conflict.status(refresh_changes=False, timeout=120)
            self.assert_cli_ok(status_after_replace, "status after replacing failed full-build marker")
            self.assertIs(status_after_replace.data.get("hasBeenFullCompiled"), True)

            # --- Boundary C: Damaged snapshot fails restore cleanly without corrupting target ---
            wt_damaged = self._create_linked_worktree(wt_parent, "wt_damaged", "e2e/t106-damaged")
            created.append((wt_damaged, "e2e/t106-damaged"))
            client_damaged = self._seed_worktree_from_baseline(iso_worker, wt_damaged, label="t106 damaged")
            save_dmg = client_damaged.cache("save", timeout=300)
            self.assert_cli_ok(save_dmg, "save snapshot before corruption")
            dmg_snap_id = save_dmg.data.get("snapshotId")
            self.assertTrue(isinstance(dmg_snap_id, str) and dmg_snap_id.startswith("snap_"))

            # Corrupt a stored APK/classpath payload inside the isolated worker's cache-snapshots dir.
            snapshots_root = iso_worker.jugg_root_dir / "cache-snapshots"
            snap_dirs = [p for p in snapshots_root.rglob(dmg_snap_id) if p.is_dir()]
            self.assertEqual(len(snap_dirs), 1, f"Expected 1 snapshot dir for {dmg_snap_id}, found {snap_dirs}")
            apks = list(snap_dirs[0].rglob("*.apk"))
            self.assertTrue(apks, f"Expected stored APK under {snap_dirs[0]}")
            apks[0].unlink()

            # Existing active baseline in wt_damaged must survive a failed explicit restore intact.
            restore_dmg = client_damaged.cache("restore", timeout=120)
            self.assertFalse(restore_dmg.ok, f"Expected damaged snapshot restore to fail: {restore_dmg.stdout}")
            self.assertIn(restore_dmg.data.get("reason"), ("sourceInvalid", "incompatible"), restore_dmg.stdout)

            # Verify wt_damaged's original active cache was preserved and still compiles incrementally!
            _replace_in_file(wt_damaged / KOTLIN_PROBE_REL, '= "kotlin_v1"', '= "kotlin_survived_dmg_restore"')
            survived_compile = client_damaged.compile(timeout=240)
            self.assert_cli_ok(survived_compile, "active cache survives failed damaged restore")
            self.assertIs(survived_compile.is_compile_success, True)
            self.assertIs(survived_compile.data.get("runResult", {}).get("isGradleCompile"), False)
        finally:
            self._remove_linked_worktrees(wt_parent, created)

    def test_07_same_branch_multi_command_slots_targeted_restore_and_no_cli_auto_backup(self) -> None:
        """T1-07: Same-variant distinct compile commands keep separate default slots, no-arg restore targets current config, and CLI never auto-backs up."""
        wt_parent = Path(tempfile.mkdtemp(prefix="jugg_e2e_t107_"))
        created: List[Tuple[Path, str]] = []
        iso_worker = self.create_worker(name="t107_multi_cmd_slots")
        gradlew = "gradlew.bat" if sys.platform == "win32" else "./gradlew"
        try:
            wt = self._create_linked_worktree(wt_parent, "wt_t107", "e2e/t107-multi-cmd")
            created.append((wt, "e2e/t107-multi-cmd"))
            wt_client = JuggClient(iso_worker, project_dir=wt)

            # Invalid policy value must be rejected without mutating settings.
            bad_policy = wt_client.settings(
                "set", "cacheBackupOnCompileCommandChange", "always", "--confirm", "true", timeout=60
            )
            self.assertFalse(bad_policy.ok, f"Expected invalid policy to fail: {bad_policy.stdout}")

            # Even when IDE policy is set to auto, CLI/MCP compile must never create implicit backups.
            set_auto = wt_client.settings(
                "set", "cacheBackupOnCompileCommandChange", "auto", "--confirm", "true", timeout=60
            )
            self.assert_cli_ok(set_auto, "set cacheBackupOnCompileCommandChange=auto")

            rc_helper = CliRunConfigurationHelper(wt)
            cfg_env1 = rc_helper.default_config(
                module_name="app",
                variant="debug",
                compile_command=f"{gradlew} :app:assembleDebug -PjuggTag=env1",
                output_apk_name="build/app/outputs/apk/debug/*.apk",
                name="app debug env1",
            )
            cfg_env2 = rc_helper.default_config(
                module_name="app",
                variant="debug",
                compile_command=f"{gradlew} :app:assembleDebug -PjuggTag=env2",
                output_apk_name="build/app/outputs/apk/debug/*.apk",
                name="app debug env2",
            )
            rc_helper.save_and_select(cfg_env2)
            rc_helper.save_and_select(cfg_env1)

            # 1. Full compile env1, incremental edit, then save default snapshot S1.
            env1_full = wt_client.compile(timeout=600, env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL})
            self.assert_cli_ok(env1_full, "env1 full compile")
            self.assertIs(env1_full.data.get("runResult", {}).get("isGradleCompile"), True)

            _replace_in_file(wt / JAVA_PROBE_REL, 'return "java_v1";', 'return "java_t107_env1";')
            env1_inc = wt_client.compile(timeout=240)
            self.assert_cli_ok(env1_inc, "env1 incremental compile")
            self.assertIs(env1_inc.data.get("runResult", {}).get("isGradleCompile"), False)

            save_env1 = wt_client.cache("save", timeout=300)
            self.assert_cli_ok(save_env1, "save env1 snapshot")
            s1_id = save_env1.data.get("snapshotId")
            self.assertTrue(isinstance(s1_id, str) and s1_id.startswith("snap_"), save_env1.stdout)

            # Revert Java edit, switch to env2, and verify CLI compile does NOT implicitly save another snapshot.
            _run_git(wt, "checkout", "--", JAVA_PROBE_REL)
            rc_helper.save_and_select(cfg_env2)
            env2_full = wt_client.compile(timeout=600, env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL})
            self.assert_cli_ok(env2_full, "env2 full compile")
            self.assertIs(env2_full.data.get("runResult", {}).get("isGradleCompile"), True)

            listed_before_env2_save = wt_client.cache("list", timeout=60)
            self.assert_cli_ok(listed_before_env2_save, "cache list after CLI switch to env2")
            self.assertEqual(
                listed_before_env2_save.data.get("count"),
                1,
                f"CLI compile must not auto-backup even when policy=auto: {listed_before_env2_save.stdout}",
            )

            # 2. Save env2 default snapshot S2 -> must occupy a separate default slot from S1.
            _replace_in_file(wt / KOTLIN_PROBE_REL, '= "kotlin_v1"', '= "kotlin_t107_env2"')
            env2_inc = wt_client.compile(timeout=240)
            self.assert_cli_ok(env2_inc, "env2 incremental compile")
            self.assertIs(env2_inc.data.get("runResult", {}).get("isGradleCompile"), False)

            save_env2 = wt_client.cache("save", timeout=300)
            self.assert_cli_ok(save_env2, "save env2 snapshot")
            s2_id = save_env2.data.get("snapshotId")
            self.assertTrue(isinstance(s2_id, str) and s2_id.startswith("snap_"), save_env2.stdout)
            self.assertNotEqual(s1_id, s2_id)

            listed_both = wt_client.cache("list", timeout=60)
            self.assert_cli_ok(listed_both, "cache list with env1 and env2")
            self.assertEqual(listed_both.data.get("count"), 2, listed_both.stdout)

            # 3. Select env1 again and call no-argument restore -> must choose S1 (not newer S2).
            _run_git(wt, "checkout", "--", KOTLIN_PROBE_REL)
            rc_helper.save_and_select(cfg_env1)
            restored = wt_client.cache("restore", timeout=300)
            self.assert_cli_ok(restored, "no-arg restore for selected env1")
            self.assertEqual(restored.data.get("snapshotId"), s1_id, restored.stdout)

            _replace_in_file(wt / JAVA_PROBE_REL, 'return "java_v1";', 'return "java_t107_env1_after_restore";')
            env1_after = wt_client.compile(timeout=240)
            self.assert_cli_ok(env1_after, "incremental compile after targeted restore")
            self.assertIs(env1_after.data.get("runResult", {}).get("isGradleCompile"), False)
            _, java_bytes = _read_compiled_class_bytes(wt, "E2eJavaProbe.class")
            self.assertIn(b"java_t107_env1_after_restore", java_bytes)
        finally:
            self._remove_linked_worktrees(wt_parent, created)

    def test_08_multi_flavor_roundtrip_auto_recovery_and_isolation(self) -> None:
        """T1-08: Multi-flavor (freeDebug <-> proDebug) cache snapshots auto-recover on compile without Gradle or leakage."""
        ws = self.create_demo_workspace()
        ws.append_text("gradle.properties", "\njuggFlavorFixture=true\n")
        ws.commit("Enable product flavor fixture for T1-08")

        iso_worker = self.create_worker(name="t108_multi_flavor")
        client = JuggClient(iso_worker, project_dir=ws.project_dir)
        gradlew = "gradlew.bat" if sys.platform == "win32" else "./gradlew"
        rc_helper = CliRunConfigurationHelper(ws.project_dir)
        cfg_free = rc_helper.default_config(
            module_name="app",
            variant="freeDebug",
            compile_command=f"{gradlew} :app:assembleFreeDebug",
            output_apk_name="build/app/outputs/apk/free/debug/*.apk",
            name="app freeDebug",
        )
        cfg_pro = rc_helper.default_config(
            module_name="app",
            variant="proDebug",
            compile_command=f"{gradlew} :app:assembleProDebug",
            output_apk_name="build/app/outputs/apk/pro/debug/*.apk",
            name="app proDebug",
        )
        rc_helper.save_and_select(cfg_pro)
        rc_helper.save_and_select(cfg_free)

        # 1. Build freeDebug baseline, apply incremental Java edit, and save freeDebug snapshot.
        free_full = client.compile(timeout=600, env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL})
        self.assert_cli_ok(free_full, "T1-08 freeDebug full compile")
        self.assertIs(free_full.data.get("runResult", {}).get("isGradleCompile"), True)

        ws.replace_text(JAVA_PROBE_REL, 'return "java_v1";', 'return "java_free_t108";')
        free_inc = client.compile(timeout=240)
        self.assert_cli_ok(free_inc, "T1-08 freeDebug incremental compile")
        self.assertIs(free_inc.data.get("runResult", {}).get("isGradleCompile"), False)

        save_free = client.cache("save", timeout=300)
        self.assert_cli_ok(save_free, "T1-08 save freeDebug snapshot")
        self.assertEqual(save_free.data.get("variant"), "freeDebug", save_free.stdout)

        # 2. Switch to proDebug, full compile, apply flavor resource + Kotlin edit, and save proDebug snapshot.
        ws.restore_sources()
        rc_helper.save_and_select(cfg_pro)
        pro_full = client.compile(timeout=600, env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL})
        self.assert_cli_ok(pro_full, "T1-08 proDebug full compile")
        self.assertIs(pro_full.data.get("runResult", {}).get("isGradleCompile"), True)

        ws.replace_text(KOTLIN_PROBE_REL, '= "kotlin_v1"', '= "kotlin_pro_t108"')
        ws.replace_text(PRO_STRINGS_XML_REL, ">pro_flavor_string_v1<", ">pro_flavor_t108<")
        pro_inc = client.compile(timeout=240)
        self.assert_cli_ok(pro_inc, "T1-08 proDebug incremental compile")
        self.assertIs(pro_inc.data.get("runResult", {}).get("isGradleCompile"), False)

        save_pro = client.cache("save", timeout=300)
        self.assert_cli_ok(save_pro, "T1-08 save proDebug snapshot")
        self.assertEqual(save_pro.data.get("variant"), "proDebug", save_pro.stdout)

        # 3. Switch back to freeDebug without manual restore -> auto-recovers and compiles incrementally.
        ws.restore_sources()
        rc_helper.save_and_select(cfg_free)
        ws.replace_text(KOTLIN_PROBE_REL, '= "kotlin_v1"', '= "kotlin_free_recovered"')
        free_recovered = client.compile(timeout=240)
        self.assert_cli_ok(free_recovered, "T1-08 return to freeDebug auto-recovery")
        self.assertIs(free_recovered.is_compile_success, True)
        self.assertIs(free_recovered.data.get("runResult", {}).get("isGradleCompile"), False)
        _, kt_free_bytes = _read_compiled_class_bytes(ws.project_dir, "E2eKotlinProbe.class")
        self.assertIn(b"kotlin_free_recovered", kt_free_bytes)
        self.assertNotIn(b"kotlin_pro_t108", kt_free_bytes)

        # 4. Switch back to proDebug without manual restore -> auto-recovers and compiles incrementally.
        ws.restore_sources()
        rc_helper.save_and_select(cfg_pro)
        ws.replace_text(JAVA_PROBE_REL, 'return "java_v1";', 'return "java_pro_recovered";')
        pro_recovered = client.compile(timeout=240)
        self.assert_cli_ok(pro_recovered, "T1-08 return to proDebug auto-recovery")
        self.assertIs(pro_recovered.is_compile_success, True)
        self.assertIs(pro_recovered.data.get("runResult", {}).get("isGradleCompile"), False)
        _, java_pro_bytes = _read_compiled_class_bytes(ws.project_dir, "E2eJavaProbe.class")
        self.assertIn(b"java_pro_recovered", java_pro_bytes)
        self.assertNotIn(b"java_free_t108", java_pro_bytes)
