"""IDE E2E Suite 3: Global Jugg Directory Migration (MIG-01 & MIG-04).

Runs inside a completely isolated temporary ``HOME`` directory (never touches real host
``~/.jugg``, ``~/.juggdir``, or ``~/.jugg-instances``):
- Negative: Rejects migration to a non-empty destination directory without corrupting ``.juggdir``.
- MIG-01: Migrates global Jugg root (with active IDEA + Standalone daemon) to an empty directory
  containing spaces and Chinese characters, verifies pre-restart intactness, stops old daemon,
  restarts isolated Android Studio, asserts new root active, old root cleaned up, settings
  preserved, and both IDEA + Standalone incrementally deploy (isGradleCompile=False) to device.
- MIG-04: Performs a second migration to another empty directory (with spaces + Chinese) while a
  Standalone daemon is active on the first migrated root, verifying restart cleanup stops the old
  daemon, removes the first migrated root, and preserves settings + incremental deploy functionality.
"""

from __future__ import annotations

import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import time
import unittest
from typing import Any, List, Optional, Set, Tuple

from tools.e2e.harness import (
    AdbDevice,
    DeviceManager,
    ProjectWorkspace,
)
from tools.e2e.harness.worker import _is_pid_alive, _probe_lease_file
from tools.e2e.suites.tier2_device_core._helpers import (
    APP_PACKAGE,
    launch_probe_and_read_snapshot,
)
from tools.e2e.ide.ide_harness import (
    IdeE2eConfig,
    IsolatedStudioInstance,
    get_ide_e2e_config,
    pin_workspace_gradle_jdk17,
    write_idea_jugg_run_config,
)

KOTLIN_PROBE_REL = "app/src/main/java/com/sickworm/jugg/demo/testcase/e2e/E2eKotlinProbe.kt"
JAVA_PROBE_REL = "app/src/main/java/com/sickworm/jugg/demo/testcase/e2e/E2eJavaProbe.java"

_PREPARE_MIGRATION_JAVA = """\
import com.sickworm.intellij.jugg.project.runtime.JuggGlobalDirectoryMigration;
import com.sickworm.intellij.jugg.project.runtime.JuggGlobalPathManager;
import java.io.File;

public class PrepareMigrationHelper {
    public static void main(String[] args) {
        if (args.length < 1) {
            throw new IllegalArgumentException("Expected destination directory argument");
        }
        File target = new File(args[0]);
        File root = JuggGlobalPathManager.INSTANCE.getRootDir();
        File userHome = new File(System.getProperty("user.home"));
        new JuggGlobalDirectoryMigration(root, userHome).prepare(target);
    }
}
"""


def _snapshot_file(path: Path) -> Tuple[bool, Optional[int], Optional[bytes]]:
    if not path.exists():
        return False, None, None
    stat_res = path.stat()
    return True, stat_res.st_mtime_ns, path.read_bytes()


def _find_host_lease_contamination(
    host_lease_dir: Path,
    *,
    forbidden_roots: Tuple[str, ...],
    forbidden_pids: Set[int],
) -> List[str]:
    """Return descriptions of any host ``~/.jugg-instances`` lease referencing test roots or PIDs."""
    if not host_lease_dir.is_dir():
        return []
    hits: List[str] = []
    for lock_file in sorted(host_lease_dir.glob("*.lock")):
        info = _probe_lease_file(lock_file)
        if info is None:
            continue
        lease_root = str(info.get("root") or "")
        lease_pid = info.get("pid")
        if any(root and root in lease_root for root in forbidden_roots):
            hits.append(f"lease {lock_file.name} references isolated root {lease_root!r}")
        elif isinstance(lease_pid, int) and lease_pid in forbidden_pids:
            hits.append(f"lease {lock_file.name} belongs to test PID {lease_pid}")
    return hits


class TestIdeGlobalMigration(unittest.TestCase):
    """Isolated HOME E2E suite for MIG-01 and MIG-04 global directory migration."""

    config: IdeE2eConfig
    device: AdbDevice
    device_manager: Optional[DeviceManager] = None
    workspace: Optional[ProjectWorkspace] = None
    studio: Optional[IsolatedStudioInstance] = None
    migration_temp_dir: Optional[Path] = None
    isolated_home: Path
    real_home: Path
    real_juggdir_before: Tuple[bool, Optional[int], Optional[bytes]]
    real_jugg_settings_before: Tuple[bool, Optional[int], Optional[bytes]]
    tracked_test_pids: Set[int]
    tracked_isolated_roots: List[str]

    @classmethod
    def setUpClass(cls) -> None:
        super().setUpClass()
        cls.config = get_ide_e2e_config()
        cls.real_home = Path.home().resolve()
        cls.real_juggdir_before = _snapshot_file(cls.real_home / ".juggdir")
        cls.real_jugg_settings_before = _snapshot_file(cls.real_home / ".jugg" / "settings.json")
        cls.tracked_test_pids = set()
        cls.tracked_isolated_roots = []
        cls.device_manager = DeviceManager()
        cls.workspace = None
        cls.studio = None
        cls.migration_temp_dir = None

        try:
            if cls.config.serial:
                cls.device = cls.device_manager.ensure_online_device(
                    preferred_serial=cls.config.serial
                )
            else:
                cls.device = cls.device_manager.ensure_online_device(allow_physical=False)
            cls.device.wake_and_unlock()
            cls.device.uninstall(APP_PACKAGE)

            cls.migration_temp_dir = Path(
                tempfile.mkdtemp(prefix="jugg-ide-e2e-mig-")
            ).resolve()
            cls.isolated_home = cls.migration_temp_dir / "isolated_home"
            cls.isolated_home.mkdir(parents=True, exist_ok=True)
            cls.tracked_isolated_roots.append(str(cls.isolated_home))

            cls.workspace = ProjectWorkspace.from_demo_project(
                repo_root=cls.config.repo_root,
                keep_dir=cls.config.keep_artifacts,
            )
            pin_workspace_gradle_jdk17(cls.workspace)
            write_idea_jugg_run_config(
                cls.workspace.project_dir,
                name="jugg_e2e_mig_app",
                compile_command="./gradlew :app:assembleDebug",
                output_apk_name="build/app/outputs/apk/debug/*.apk",
            )

            # Launch isolated Android Studio WITHOUT -Djugg.root.dir so JuggGlobalPathManager
            # resolves via <isolated_home>/.juggdir and <isolated_home>/.jugg!
            cls.studio = IsolatedStudioInstance(
                config=cls.config,
                plugin_zip=cls.config.require_plugin_zip(),
                name="suite3_migration",
                use_explicit_jugg_root=False,
                isolated_home=cls.isolated_home,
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
            if cls.studio.process is not None:
                cls.tracked_test_pids.add(cls.studio.process.pid)
            cls.tracked_test_pids.update(cls.studio.active_lease_pids())
            cls.studio.client.sync_event("SUCCEEDED")
        except BaseException:
            cls._cleanup_all(collect_label="suite3_setUpClass_failure")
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
                try:
                    if cls.device_manager is not None:
                        cls.device_manager.stop_started_emulators()
                finally:
                    if (
                        not cls.config.keep_artifacts
                        and cls.migration_temp_dir is not None
                        and cls.migration_temp_dir.exists()
                    ):
                        shutil.rmtree(str(cls.migration_temp_dir), ignore_errors=True)

    @classmethod
    def _check_host_zero_contamination(cls) -> None:
        real_juggdir_after = _snapshot_file(cls.real_home / ".juggdir")
        if real_juggdir_after != cls.real_juggdir_before:
            raise AssertionError(
                "CRITICAL ISOLATION VIOLATION: real user ~/.juggdir was modified during migration E2E!"
            )
        real_jugg_settings_after = _snapshot_file(cls.real_home / ".jugg" / "settings.json")
        if real_jugg_settings_after != cls.real_jugg_settings_before:
            raise AssertionError(
                "CRITICAL ISOLATION VIOLATION: real user ~/.jugg/settings.json was created or modified "
                "during migration E2E!"
            )
        lease_hits = _find_host_lease_contamination(
            cls.real_home / ".jugg-instances",
            forbidden_roots=tuple(cls.tracked_isolated_roots),
            forbidden_pids=cls.tracked_test_pids,
        )
        if lease_hits:
            raise AssertionError(
                "CRITICAL ISOLATION VIOLATION: real user ~/.jugg-instances contaminated: "
                + "; ".join(lease_hits)
            )

    @classmethod
    def tearDownClass(cls) -> None:
        try:
            cls._cleanup_all()
        finally:
            cls._check_host_zero_contamination()
            super().tearDownClass()

    def _run_prepare_migration(self, destination: Path) -> subprocess.CompletedProcess:
        """Execute production ``JuggGlobalDirectoryMigration.prepare(destination)`` using plugin JARs."""
        assert self.studio is not None
        assert self.migration_temp_dir is not None
        java_bin = self.studio.jbr_java or Path(shutil.which("java") or "java")
        helper_src = self.migration_temp_dir / "PrepareMigrationHelper.java"
        helper_src.write_text(_PREPARE_MIGRATION_JAVA, encoding="utf-8")

        plugin_lib_glob = str(self.studio.ide_plugins_dir / "jugg" / "lib" / "*")
        env = os.environ.copy()
        for k in ("JUGG_ROOT_DIR", "JUGG_CONFIG", "JUGG_MCP_PORT_RANGE", "JAVA_TOOL_OPTIONS"):
            env.pop(k, None)
        env["HOME"] = str(self.isolated_home)
        env["JUGG_PROCESS_LEASE_DIR"] = str(self.studio.process_lease_dir)

        cmd = [
            str(java_bin),
            f"-Duser.home={self.isolated_home}",
            f"-Djugg.process.lease.dir={self.studio.process_lease_dir}",
            "-cp",
            plugin_lib_glob,
            str(helper_src),
            str(destination),
        ]
        return subprocess.run(
            cmd,
            env=env,
            capture_output=True,
            text=True,
            timeout=120,
            check=False,
        )

    def _query_ide_global_paths(self) -> Tuple[Path, Path, Path]:
        """Return ``(rootDir, configuredRootDir, currentUserHome)`` from the running IDE JVM."""
        assert self.studio is not None
        fqcn = "com.sickworm.intellij.jugg.project.runtime.JuggGlobalPathManager"
        root_dir = Path(
            str(
                self.studio.client.invoke(
                    fqcn, "getRootDir", [], include_project_dir=False, edt=False
                ).raise_for_error("JuggGlobalPathManager.getRootDir")
            )
        ).resolve()
        configured = Path(
            str(
                self.studio.client.invoke(
                    fqcn, "getConfiguredRootDir", [], include_project_dir=False, edt=False
                ).raise_for_error("JuggGlobalPathManager.getConfiguredRootDir")
            )
        ).resolve()
        user_home = Path(
            str(
                self.studio.client.invoke(
                    fqcn, "getCurrentUserHome", [], include_project_dir=False, edt=False
                ).raise_for_error("JuggGlobalPathManager.getCurrentUserHome")
            )
        ).resolve()
        return root_dir, configured, user_home

    def _wait_for_cleanup_complete(
        self,
        *,
        old_root: Path,
        new_root: Path,
        timeout: float = 90.0,
    ) -> None:
        """Wait until ``JuggManager.init() -> cleanupPreviousRoot()`` removes marker and old root."""
        marker = new_root / ".migration.properties"
        deadline = time.monotonic() + float(timeout)
        while time.monotonic() < deadline:
            if not marker.exists() and not old_root.exists():
                return
            time.sleep(0.5)
        raise TimeoutError(
            f"Timed out after {timeout:.0f}s waiting for migration cleanup "
            f"(marker_exists={marker.exists()}, old_root_exists={old_root.exists()})"
        )

    def _assert_incremental_deploy_ok(self, res: Any, label: str) -> None:
        self.assertTrue(
            res.ok,
            f"{label}: expected CLI deploy ok, got rc={res.returncode}, json={res.json_data}",
        )
        self.assertIs(res.is_compile_success, True, f"{label}: isCompileSuccess!=True: {res.json_data}")
        self.assertIs(res.is_deploy_success, True, f"{label}: isDeploySuccess!=True: {res.json_data}")
        run_result = res.data.get("runResult")
        self.assertIsInstance(run_result, dict, f"{label}: missing runResult: {res.json_data}")
        self.assertIs(
            run_result.get("isGradleCompile"),
            False,
            f"{label}: expected incremental deploy (isGradleCompile=False), got {res.json_data}",
        )

    def test_01_mig01_and_mig04_non_empty_reject_unicode_space_migrate_and_second_migrate(self) -> None:
        """MIG-01 & MIG-04: Reject non-empty dir -> migrate to space+Chinese dir -> second migrate."""
        assert self.studio is not None
        assert self.workspace is not None
        assert self.migration_temp_dir is not None

        # 0. Verify initial isolated HOME and rootDir before any migration.
        initial_root, initial_configured, ide_home = self._query_ide_global_paths()
        self.assertEqual(ide_home, self.isolated_home.resolve())
        expected_initial_root = (self.isolated_home / ".jugg").resolve()
        self.assertEqual(initial_root, expected_initial_root)
        self.assertEqual(initial_configured, expected_initial_root)
        self.__class__._check_host_zero_contamination()

        # Install embedded Standalone Bundle into initial_root and start active Standalone daemon.
        self.studio.client.invoke(
            "com.sickworm.intellij.jugg.ide.logic.StandaloneBundleInstallService",
            "install",
            [],
            include_project_dir=False,
            edt=False,
            timeout=180.0,
        ).raise_for_error("StandaloneBundleInstallService.install before migration")

        launcher_0 = initial_root / "standalone" / "bin" / "jugg-standalone"
        self.assertTrue(launcher_0.is_file(), f"Missing initial standalone launcher {launcher_0}")

        # Persist a custom setting to verify settings survive both migrations.
        self.studio.client.panel_update_setting("GRADLE_COMPILE_NO_DAEMON", False)
        self.assertIs(
            self.studio.client.panel_snapshot().get("settings", {}).get("gradleCompileNoDaemon"),
            False,
        )

        # Establish Gradle baseline via IDEA and spin up an active Standalone daemon on initial_root.
        cli_idea_0 = self.studio.make_cli_client(
            project_dir=self.workspace.project_dir,
            default_serial=self.device.serial,
            jugg_root_dir=initial_root,
            runtime="idea",
            launcher=launcher_0,
        )
        base_res = cli_idea_0.gradle_build(timeout=360)
        self.assertTrue(base_res.ok, f"MIG-01 initial baseline failed: {base_res.json_data}")

        cli_sa_0 = self.studio.make_cli_client(
            project_dir=self.workspace.project_dir,
            default_serial=self.device.serial,
            jugg_root_dir=initial_root,
            runtime="standalone",
            launcher=launcher_0,
        )
        sa0_status = cli_sa_0.status(timeout=90)
        self.assertTrue(sa0_status.ok, f"MIG-01 initial standalone daemon start failed: {sa0_status.json_data}")
        sa0_pids = self.studio.active_lease_pids("standalone")
        self.assertTrue(sa0_pids, "Expected active standalone daemon PID before MIG-01")
        self.__class__.tracked_test_pids.update(sa0_pids)

        # --- Negative case: Migration to a non-empty directory MUST fail cleanly ---
        non_empty_target = self.migration_temp_dir / "non_empty_target"
        non_empty_target.mkdir(parents=True, exist_ok=True)
        blocker_file = non_empty_target / "blocker.txt"
        blocker_file.write_text("do not overwrite", encoding="utf-8")

        neg_proc = self._run_prepare_migration(non_empty_target)
        self.assertNotEqual(
            neg_proc.returncode,
            0,
            f"MIG-01 negative: migrating to non-empty dir must fail, stdout={neg_proc.stdout!r}",
        )
        self.assertIn(
            "empty destination directory",
            (neg_proc.stderr + "\n" + neg_proc.stdout).lower(),
            f"MIG-01 negative: expected empty directory rejection message, got {neg_proc.stderr!r}",
        )
        iso_juggdir = self.isolated_home / ".juggdir"
        self.assertFalse(
            iso_juggdir.exists(),
            "MIG-01 negative: failed migration must NOT write isolated .juggdir locator",
        )
        self.assertEqual(blocker_file.read_text(encoding="utf-8"), "do not overwrite")
        self.__class__._check_host_zero_contamination()

        # --- MIG-01: Migrate to an empty directory with spaces and Chinese characters ---
        target_1 = (self.migration_temp_dir / "迁移 目标 目录 1" / "jugg 全局根 1").resolve()
        target_1.mkdir(parents=True, exist_ok=True)
        self.__class__.tracked_isolated_roots.append(str(target_1))

        mig1_proc = self._run_prepare_migration(target_1)
        self.assertEqual(
            mig1_proc.returncode,
            0,
            f"MIG-01 prepare failed (rc={mig1_proc.returncode}):\n"
            f"STDOUT:\n{mig1_proc.stdout}\nSTDERR:\n{mig1_proc.stderr}",
        )

        # Pre-restart assertions: old root intact, locator points to target_1, running AS still on old root.
        self.assertTrue(initial_root.is_dir(), "MIG-01 pre-restart: old root must remain intact")
        self.assertTrue((target_1 / ".migration.properties").is_file())
        self.assertTrue(iso_juggdir.is_file())
        self.assertIn(str(target_1), iso_juggdir.read_text(encoding="utf-8"))
        root_before_restart, configured_before_restart, _ = self._query_ide_global_paths()
        self.assertEqual(root_before_restart, initial_root)
        self.assertEqual(configured_before_restart, target_1)

        # Stop old standalone daemon via JuggProcessLease.stopStandaloneProcesses (same as restartAfterDirectoryMigration).
        self.studio.client.invoke(
            "com.sickworm.intellij.jugg.project.runtime.JuggProcessLease",
            "stopStandaloneProcesses",
            [str(initial_root)],
            include_project_dir=False,
            edt=False,
            timeout=30.0,
        ).raise_for_error("JuggProcessLease.stopStandaloneProcesses(initial_root)")
        for pid in sa0_pids:
            self.assertFalse(
                _is_pid_alive(pid),
                f"MIG-01: old standalone daemon PID {pid} should be stopped before restart",
            )

        # Restart isolated Android Studio -> JuggManager.init() adopts target_1 and runs cleanupPreviousRoot().
        self.studio.stop(timeout=45.0)
        self.studio.jugg_root_dir = target_1
        self.studio.start(
            self.workspace.project_dir,
            wait_e2e=True,
            wait_mcp=True,
            wait_device=True,
            device_serial=self.device.serial,
            timeout=240.0,
        )
        if self.studio.process is not None:
            self.__class__.tracked_test_pids.add(self.studio.process.pid)
        self.__class__.tracked_test_pids.update(self.studio.active_lease_pids())

        root_after_mig1, configured_after_mig1, _ = self._query_ide_global_paths()
        self.assertEqual(
            root_after_mig1,
            target_1,
            f"MIG-01 post-restart: expected active rootDir={target_1}, got {root_after_mig1}",
        )
        self.assertEqual(configured_after_mig1, target_1)
        self._wait_for_cleanup_complete(old_root=initial_root, new_root=target_1, timeout=90.0)
        self.__class__._check_host_zero_contamination()

        # Verify persisted setting survived MIG-01.
        settings_1 = json.loads((target_1 / "settings.json").read_text(encoding="utf-8"))
        self.assertIs(settings_1.get("isGradleCompileNoDaemon"), False)

        # Verify BOTH IDEA and Standalone incrementally deploy (isGradleCompile=False) using target_1.
        launcher_1 = target_1 / "standalone" / "bin" / "jugg-standalone"
        self.assertTrue(launcher_1.is_file(), f"MIG-01: missing repaired launcher {launcher_1}")

        cli_idea_1 = self.studio.make_cli_client(
            project_dir=self.workspace.project_dir,
            default_serial=self.device.serial,
            jugg_root_dir=target_1,
            runtime="idea",
            launcher=launcher_1,
        )
        self.workspace.replace_text(
            KOTLIN_PROBE_REL,
            'fun getValue(): String = "kotlin_v1"',
            'fun getValue(): String = "kotlin_mig1_idea"',
        )
        dep_idea_1 = cli_idea_1.deploy(timeout=180)
        self._assert_incremental_deploy_ok(dep_idea_1, "MIG-01 IDEA incremental deploy")
        self.assertEqual(launch_probe_and_read_snapshot(self.device).get("kotlin"), "kotlin_mig1_idea")

        cli_sa_1 = self.studio.make_cli_client(
            project_dir=self.workspace.project_dir,
            default_serial=self.device.serial,
            jugg_root_dir=target_1,
            runtime="standalone",
            launcher=launcher_1,
        )
        self.workspace.replace_text(
            JAVA_PROBE_REL,
            'return "java_v1";',
            'return "java_mig1_standalone";',
        )
        dep_sa_1 = cli_sa_1.deploy(timeout=180)
        self._assert_incremental_deploy_ok(dep_sa_1, "MIG-01 Standalone incremental deploy")
        self.assertEqual(
            launch_probe_and_read_snapshot(self.device).get("java"),
            "java_mig1_standalone",
        )
        sa1_pids = self.studio.active_lease_pids("standalone")
        self.assertTrue(sa1_pids, "Expected active standalone daemon on target_1 before MIG-04")
        self.__class__.tracked_test_pids.update(sa1_pids)

        # --- MIG-04: Second migration to another empty dir (leaving sa1 alive so cleanupPreviousRoot stops it!) ---
        target_2 = (self.migration_temp_dir / "二次迁移 目标 2" / "jugg 第二根").resolve()
        target_2.mkdir(parents=True, exist_ok=True)
        self.__class__.tracked_isolated_roots.append(str(target_2))

        mig2_proc = self._run_prepare_migration(target_2)
        self.assertEqual(
            mig2_proc.returncode,
            0,
            f"MIG-04 second prepare failed (rc={mig2_proc.returncode}):\n"
            f"STDOUT:\n{mig2_proc.stdout}\nSTDERR:\n{mig2_proc.stderr}",
        )
        self.assertIn(str(target_2), iso_juggdir.read_text(encoding="utf-8"))

        # Restart isolated Android Studio WITHOUT manually stopping sa1:
        # JuggManager.init() -> cleanupPreviousRoot() must stop sa1 and remove target_1!
        self.studio.stop(timeout=45.0)
        self.studio.jugg_root_dir = target_2
        self.studio.start(
            self.workspace.project_dir,
            wait_e2e=True,
            wait_mcp=True,
            wait_device=True,
            device_serial=self.device.serial,
            timeout=240.0,
        )
        if self.studio.process is not None:
            self.__class__.tracked_test_pids.add(self.studio.process.pid)
        self.__class__.tracked_test_pids.update(self.studio.active_lease_pids())

        root_after_mig2, configured_after_mig2, _ = self._query_ide_global_paths()
        self.assertEqual(root_after_mig2, target_2)
        self.assertEqual(configured_after_mig2, target_2)
        self._wait_for_cleanup_complete(old_root=target_1, new_root=target_2, timeout=90.0)

        for pid in sa1_pids:
            self.assertFalse(
                _is_pid_alive(pid),
                f"MIG-04: cleanupPreviousRoot() should have stopped standalone PID {pid} on target_1",
            )
        self.__class__._check_host_zero_contamination()

        # Verify persisted settings and incremental deploy still work on target_2 (both IDE and Standalone).
        settings_2 = json.loads((target_2 / "settings.json").read_text(encoding="utf-8"))
        self.assertIs(settings_2.get("isGradleCompileNoDaemon"), False)

        launcher_2 = target_2 / "standalone" / "bin" / "jugg-standalone"
        self.assertTrue(launcher_2.is_file(), f"MIG-04: missing repaired launcher {launcher_2}")

        cli_idea_2 = self.studio.make_cli_client(
            project_dir=self.workspace.project_dir,
            default_serial=self.device.serial,
            jugg_root_dir=target_2,
            runtime="idea",
            launcher=launcher_2,
        )
        self.workspace.replace_text(
            KOTLIN_PROBE_REL,
            'fun getValue(): String = "kotlin_mig1_idea"',
            'fun getValue(): String = "kotlin_mig4_idea"',
        )
        dep_idea_2 = cli_idea_2.deploy(timeout=180)
        self._assert_incremental_deploy_ok(dep_idea_2, "MIG-04 IDEA incremental deploy")
        self.assertEqual(launch_probe_and_read_snapshot(self.device).get("kotlin"), "kotlin_mig4_idea")

        cli_sa_2 = self.studio.make_cli_client(
            project_dir=self.workspace.project_dir,
            default_serial=self.device.serial,
            jugg_root_dir=target_2,
            runtime="standalone",
            launcher=launcher_2,
        )
        self.workspace.replace_text(
            JAVA_PROBE_REL,
            'return "java_mig1_standalone";',
            'return "java_mig4_standalone";',
        )
        dep_sa_2 = cli_sa_2.deploy(timeout=180)
        self._assert_incremental_deploy_ok(dep_sa_2, "MIG-04 Standalone incremental deploy")
        self.assertEqual(
            launch_probe_and_read_snapshot(self.device).get("java"),
            "java_mig4_standalone",
        )
