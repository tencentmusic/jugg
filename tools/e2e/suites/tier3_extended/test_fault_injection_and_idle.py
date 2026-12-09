"""Tier 3 E2E suite: daemon idle auto-shutdown, keepalive, and fault-injection recovery."""

from __future__ import annotations

import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import time
from typing import Any, Optional, Sequence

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
from tools.e2e.harness.worker import _is_pid_alive

NO_DEVICE_SERIAL = "nonexistent-e2e-serial-000"

E2E_KOTLIN_PROBE_REL = (
    "app/src/main/java/com/sickworm/jugg/demo/testcase/e2e/E2eKotlinProbe.kt"
)
E2E_KOTLIN_PROBE_DEX_REL = (
    "build/jugg/build/staging/classes/com/sickworm/jugg/demo/testcase/e2e/E2eKotlinProbe.dex"
)


def _cleanup_proc(
    proc: Optional[subprocess.Popen],
    timeout_s: float = 30.0,
) -> tuple[Optional[int], str, str]:
    """Wait for a spawned subprocess to exit, force-killing on timeout to avoid orphans."""
    if proc is None:
        return None, "", ""
    try:
        stdout, stderr = proc.communicate(timeout=timeout_s)
        return proc.returncode, stdout or "", stderr or ""
    except subprocess.TimeoutExpired:
        proc.kill()
        stdout, stderr = proc.communicate(timeout=10.0)
        return proc.returncode, stdout or "", stderr or ""


def _parse_json_output(stdout: str) -> Optional[dict[str, Any]]:
    text = stdout.strip()
    if not text:
        return None
    try:
        parsed = json.loads(text)
    except ValueError:
        return None
    return parsed if isinstance(parsed, dict) else None


def _force_kill_pid(pid: int) -> None:
    """Abruptly terminate a process without running JVM shutdown hooks."""
    if pid <= 0 or pid == os.getpid():
        raise ValueError(f"Refusing to force-kill invalid PID: {pid}")
    if sys.platform == "win32":
        import ctypes

        process_terminate = 0x0001
        handle = ctypes.windll.kernel32.OpenProcess(process_terminate, False, pid)
        if handle:
            try:
                ctypes.windll.kernel32.TerminateProcess(handle, 1)
            finally:
                ctypes.windll.kernel32.CloseHandle(handle)
        else:
            subprocess.run(
                ["taskkill", "/PID", str(pid), "/F", "/T"],
                capture_output=True,
                text=True,
            )
        return
    os.kill(pid, signal.SIGKILL)


def _wait_until(
    predicate: Any,
    *,
    timeout_s: float,
    interval_s: float = 0.2,
) -> bool:
    """Poll ``predicate()`` until it returns truthy or ``timeout_s`` elapses."""
    deadline = time.monotonic() + timeout_s
    while True:
        if predicate():
            return True
        if time.monotonic() >= deadline:
            return False
        time.sleep(interval_s)


def _remove_if_exists(path: Path) -> None:
    """Delete a file if present (Python 3.7 compatible)."""
    if path.exists():
        path.unlink()


class TestDaemonIdleAndSettingsFaultE2e(E2eTestCase):
    """Fast Tier 3 tests covering daemon idle shutdown, keepalive, and settings fault handling."""

    def _create_worker_with_env(
        self,
        *,
        name: str,
        extra_env: Optional[dict[str, str]] = None,
    ) -> IsolatedWorker:
        worker = IsolatedWorker(
            ctx=self.e2e_ctx,
            name=name,
            extra_env=extra_env,
        )
        self._e2e_workers.append(worker)
        self.addCleanup(worker.close)
        return worker

    def test_01_daemon_idle_auto_shutdown_and_active_keepalive(self) -> None:
        """Verify active work prevents premature idle shutdown, then idle daemon exits and restarts."""
        worker = self._create_worker_with_env(
            name="idle_timeout",
            extra_env={
                "JUGG_DAEMON_IDLE_TIMEOUT_MS": "6000",
                "JUGG_DAEMON_IDLE_RECHECK_MS": "500",
            },
        )
        ws = self.create_minimal_workspace(
            name="idle_keepalive_project",
            with_gradlew=False,
            with_android_app=True,
        )
        client = self.create_client(worker, project_dir=ws.project_dir)

        start_marker = ws.base_dir / "delayed_build.started"
        done_marker = ws.base_dir / "delayed_build.done"
        delay_script = ws.base_dir / "delayed_build.py"
        delay_script.write_text(
            "import pathlib, sys, time\n"
            "pathlib.Path(sys.argv[1]).write_text('started', encoding='utf-8')\n"
            "time.sleep(10.0)\n"
            "pathlib.Path(sys.argv[2]).write_text('done', encoding='utf-8')\n"
            "raise SystemExit(1)\n",
            encoding="utf-8",
        )
        compile_cmd = f'"{sys.executable}" "{delay_script}" "{start_marker}" "{done_marker}"'
        CliRunConfigurationHelper(ws.project_dir).save_and_select(
            CliRunConfigurationHelper.default_config(compile_command=compile_cmd)
        )

        # Start daemon via `version` and confirm exactly one active lease PID.
        version_res = client.version(timeout=90)
        self.assert_cli_ok(version_res, "initial version to start idle-timeout daemon")
        pids_initial = worker.list_active_lease_pids()
        self.assertEqual(
            len(pids_initial),
            1,
            f"Expected exactly 1 active daemon lease PID after version, got {pids_initial}",
        )
        pid1 = pids_initial[0]

        bg_proc: Optional[subprocess.Popen] = None
        try:
            # Spawn a 10s compile job (exceeds the 6s idle timeout) and avoid sending any MCP
            # requests while it runs so only DaemonIdleTimer's active-job keepalive protects pid1.
            bg_proc = client.spawn(
                "compile",
                console="json",
                project_dir=ws.project_dir,
            )
            started_ok = _wait_until(start_marker.is_file, timeout_s=20.0, interval_s=0.1)
            self.assertTrue(
                started_ok,
                "Delayed compileCommand did not start within 20s",
            )
            active_start = time.monotonic()

            # Observe lease files directly (zero HTTP/MCP traffic) well past the 6s idle timeout.
            keepalive_target_s = 8.0
            while time.monotonic() - active_start < keepalive_target_s:
                current_pids = worker.list_active_lease_pids()
                self.assertEqual(
                    current_pids,
                    [pid1],
                    f"Daemon pid {pid1} exited prematurely during active compile "
                    f"(elapsed={time.monotonic() - active_start:.2f}s, pids={current_pids})",
                )
                self.assertIsNone(
                    bg_proc.poll(),
                    "Background compile subprocess exited before 10s delayed command finished",
                )
                time.sleep(0.3)

            rc, out, err = _cleanup_proc(bg_proc, timeout_s=30.0)
            bg_proc = None
            self.assertTrue(
                done_marker.is_file(),
                f"Expected delayed compileCommand to run to completion (rc={rc}, err={err!r})",
            )
            parsed = _parse_json_output(out)
            self.assertIsNotNone(
                parsed,
                f"Expected structured JSON response from daemon after active job "
                f"(rc={rc}, out={out!r}, err={err!r})",
            )
        finally:
            _cleanup_proc(bg_proc, timeout_s=15.0)

        # Once idle with no further MCP requests, pid1 must shut down automatically within 20s.
        exited = _wait_until(
            lambda: len(worker.list_active_lease_pids()) == 0 and not _is_pid_alive(pid1),
            timeout_s=20.0,
            interval_s=0.25,
        )
        self.assertTrue(
            exited,
            f"Expected daemon pid {pid1} to exit automatically after 6s idle timeout; "
            f"active_pids={worker.list_active_lease_pids()}, alive={_is_pid_alive(pid1)}",
        )

        # Calling `version` again must cleanly spawn a fresh daemon with a new PID.
        version_after = client.version(timeout=90)
        self.assert_cli_ok(version_after, "version after idle auto-shutdown")
        pids_after = worker.list_active_lease_pids()
        self.assertEqual(
            len(pids_after),
            1,
            f"Expected 1 fresh daemon lease PID after restart, got {pids_after}",
        )
        pid2 = pids_after[0]
        self.assertNotEqual(
            pid2,
            pid1,
            f"Expected a new daemon PID after idle shutdown, got same pid {pid2}",
        )

    def test_04_corrupted_settings_json_protected_and_recoverable(self) -> None:
        """Verify corrupted settings.json fails safely without silent overwrite and recovers once fixed."""
        worker = self.create_worker(name="corrupt_settings_json")
        client = self.create_client(worker)

        corrupted_content = '{"compileOnSave": BROKEN_JSON'
        worker.settings_file.parent.mkdir(parents=True, exist_ok=True)
        worker.settings_file.write_text(corrupted_content, encoding="utf-8")

        failed_set = client.settings("set", "compileOnSave", "true", timeout=90)
        self.assertNotEqual(
            failed_set.returncode,
            0,
            f"Expected `settings set` to fail on corrupted settings.json, got rc=0 stdout={failed_set.stdout!r}",
        )
        self.assertIsNotNone(
            failed_set.json_data,
            f"Expected structured JSON error payload on corrupted settings.json, "
            f"got stdout={failed_set.stdout!r}, stderr={failed_set.stderr!r}",
        )
        self.assertEqual(
            failed_set.status,
            "ERROR",
            f"Expected status == 'ERROR' on corrupted settings.json, got {failed_set.json_data}",
        )
        self.assertFalse(
            failed_set.ok,
            f"Expected error response on corrupted settings.json, got {failed_set.json_data}",
        )
        self.assertEqual(
            worker.settings_file.read_text(encoding="utf-8"),
            corrupted_content,
            "Corrupted settings.json was silently overwritten or wiped instead of being preserved",
        )

        # Replace with valid empty JSON object and confirm settings recovery succeeds cleanly.
        worker.settings_file.write_text("{}\n", encoding="utf-8")
        recovered_set = client.settings("set", "compileOnSave", "true", timeout=60)
        self.assert_cli_ok(recovered_set, "settings set compileOnSave true after fixing settings.json")
        self.assertIs(recovered_set.data.get("value"), True)

        get_res = client.settings("get", "compileOnSave", timeout=30)
        self.assert_cli_ok(get_res, "settings get compileOnSave after recovery")
        self.assertIs(get_res.data.get("value"), True)

        persisted = json.loads(worker.settings_file.read_text(encoding="utf-8"))
        self.assertIs(persisted.get("compileOnSave"), True)

    def test_05_cross_project_global_setting_invalidation(self) -> None:
        """Verify global backupClasspath revision invalidates each registered project lazily and once."""
        worker = self.create_worker(name="cross_project_invalidation")
        ws_a = self.create_minimal_workspace(
            name="invalidation_proj_a",
            with_gradlew=False,
            with_android_app=True,
        )
        ws_b = self.create_minimal_workspace(
            name="invalidation_proj_b",
            with_gradlew=False,
            with_android_app=True,
        )
        client_a = self.create_client(worker, project_dir=ws_a.project_dir)
        client_b = self.create_client(worker, project_dir=ws_b.project_dir)

        flag_a = ws_a.path("build/jugg/database/compile_context.db/complete_flag")
        flag_b = ws_b.path("build/jugg/database/compile_context.db/complete_flag")
        applied_a = ws_a.path("build/jugg/settings_applied.json")
        applied_b = ws_b.path("build/jugg/settings_applied.json")

        # Register both projects on the same isolated daemon first.
        self.assert_cli_ok(
            client_a.status(
                refresh_changes=False,
                serial=NO_DEVICE_SERIAL,
                env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL},
                timeout=90,
            ),
            "register Project A",
        )
        self.assert_cli_ok(
            client_b.status(
                refresh_changes=False,
                serial=NO_DEVICE_SERIAL,
                env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL},
                timeout=60,
            ),
            "register Project B",
        )

        # Seed complete_flag on both projects and confirm both exist before global setting change.
        flag_a.parent.mkdir(parents=True, exist_ok=True)
        flag_b.parent.mkdir(parents=True, exist_ok=True)
        flag_a.write_text("seeded_a\n", encoding="utf-8")
        flag_b.write_text("seeded_b\n", encoding="utf-8")
        self.assertTrue(flag_a.is_file())
        self.assertTrue(flag_b.is_file())

        # Enable isEnableBackupClasspath globally with explicit confirmation.
        set_res = client_a.settings(
            "set",
            "isEnableBackupClasspath",
            "true",
            "--confirm",
            "true",
            timeout=30,
        )
        self.assert_cli_ok(set_res, "settings set isEnableBackupClasspath true --confirm true")
        self.assertIs(set_res.data.get("value"), True)
        self.assertIs(set_res.data.get("changed"), True)

        # Accessing Project A invalidates Project A only; Project B stays untouched until accessed.
        self.assert_cli_ok(
            client_a.status(
                refresh_changes=False,
                serial=NO_DEVICE_SERIAL,
                env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL},
                timeout=60,
            ),
            "status on Project A after global setting change",
        )
        self.assertFalse(
            flag_a.exists(),
            f"Expected Project A complete_flag to be removed on status: {flag_a}",
        )
        self.assertTrue(
            applied_a.is_file(),
            f"Expected Project A settings_applied.json to be written: {applied_a}",
        )
        applied_a_json = json.loads(applied_a.read_text(encoding="utf-8"))
        self.assertGreaterEqual(int(applied_a_json.get("backupClasspathRevision", 0)), 1)

        self.assertTrue(
            flag_b.is_file(),
            f"Expected Project B complete_flag to remain until Project B is accessed: {flag_b}",
        )
        self.assertFalse(
            applied_b.exists(),
            f"Expected Project B settings_applied.json not to exist before Project B access: {applied_b}",
        )

        # Accessing Project B now invalidates Project B and records its applied revision.
        self.assert_cli_ok(
            client_b.status(
                refresh_changes=False,
                serial=NO_DEVICE_SERIAL,
                env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL},
                timeout=60,
            ),
            "status on Project B after global setting change",
        )
        self.assertFalse(
            flag_b.exists(),
            f"Expected Project B complete_flag to be removed on status: {flag_b}",
        )
        self.assertTrue(
            applied_b.is_file(),
            f"Expected Project B settings_applied.json to be written: {applied_b}",
        )
        applied_b_json = json.loads(applied_b.read_text(encoding="utf-8"))
        self.assertEqual(
            applied_b_json.get("backupClasspathRevision"),
            applied_a_json.get("backupClasspathRevision"),
        )

        # Re-creating complete_flag on Project A must NOT be invalidated a second time.
        flag_a.parent.mkdir(parents=True, exist_ok=True)
        flag_a.write_text("reseeded_a\n", encoding="utf-8")
        self.assert_cli_ok(
            client_a.status(
                refresh_changes=False,
                serial=NO_DEVICE_SERIAL,
                env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL},
                timeout=60,
            ),
            "repeat status on Project A should not re-invalidate",
        )
        self.assertTrue(
            flag_a.is_file(),
            f"Expected re-created Project A complete_flag to remain intact: {flag_a}",
        )


class TestBaselineFaultRecoveryE2e(E2eTestCase):
    """Tier 3 fault-recovery tests sharing one no-device demo baseline."""

    workspace: ProjectWorkspace
    worker: IsolatedWorker
    client: JuggClient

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
            cls.worker = IsolatedWorker(ctx=ctx, name="tier3_fault_recovery")
            cls.client = JuggClient(
                cls.worker,
                project_dir=cls.workspace.project_dir,
                default_serial=NO_DEVICE_SERIAL,
            )
            baseline_res = cls.client.gradle_build(
                serial=NO_DEVICE_SERIAL,
                env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL},
                timeout=600,
            )
            if baseline_res.is_compile_success is not True:
                raise RuntimeError(
                    "Baseline gradle-build did not compile APK in setUpClass: "
                    f"rc={baseline_res.returncode}, message={baseline_res.message!r}\n"
                    f"STDOUT:\n{baseline_res.stdout}\nSTDERR:\n{baseline_res.stderr}"
                )
        except BaseException:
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

    def _assert_incremental_compile_ok(
        self,
        result: CliResult,
        *,
        expected_filenames: Sequence[str] = (),
        context: str = "",
    ) -> None:
        self.assert_cli_ok(result, context)
        self.assertIs(
            result.is_compile_success,
            True,
            f"{context}: expected isCompileSuccess=True, got {result.json_data}",
        )
        self.assertNotIn(
            "Gradle build completed",
            result.message,
            f"{context}: unexpected fallback to full Gradle build: {result.json_data}",
        )
        run_result = result.data.get("runResult")
        if isinstance(run_result, dict):
            self.assertIs(
                run_result.get("isGradleCompile"),
                False,
                f"{context}: expected isGradleCompile=False: {result.json_data}",
            )
        for fname in expected_filenames:
            self.assertIn(
                fname,
                result.message,
                f"{context}: expected {fname!r} in message {result.message!r}",
            )

    def test_02_corrupted_constref_sqlite_does_not_abort_incremental_compile(self) -> None:
        """Verify corrupted constref SQLite files self-heal or degrade without aborting incremental compile."""
        stop_res = self.worker.stop(timeout=30)
        self.assertEqual(stop_res.returncode, 0, f"stop before corrupting constref DBs failed: {stop_res.stderr}")
        self.assertEqual(self.worker.list_active_lease_pids(), [])

        const_ref_dir = self.worker.jugg_root_dir / "const_ref"
        const_ref_dir.mkdir(parents=True, exist_ok=True)
        garbage = b"NOT_A_VALID_SQLITE_FILE_CORRUPT_DATA"
        for db_name in ("const_ref_shared.db", "repo_fingerprint.db"):
            db_path = const_ref_dir / db_name
            for sidecar_suffix in ("-wal", "-shm", "-journal"):
                _remove_if_exists(const_ref_dir / f"{db_name}{sidecar_suffix}")
            db_path.write_bytes(garbage)

        marker = "kotlin_corrupt_constref_ok"
        try:
            self.workspace.replace_text(
                E2E_KOTLIN_PROBE_REL,
                'fun getValue(): String = "kotlin_v1"',
                f'fun getValue(): String = "{marker}"',
            )
            status_res = self.client.status(
                refresh_changes=True,
                serial=NO_DEVICE_SERIAL,
                env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL},
                timeout=120,
            )
            self.assert_cli_ok(status_res, "status after corrupting constref SQLite files")
            self.assertIs(status_res.data.get("hasBeenFullCompiled"), True)

            compile_res = self.client.compile(
                env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL},
                timeout=180,
            )
            self._assert_incremental_compile_ok(
                compile_res,
                expected_filenames=("E2eKotlinProbe.kt",),
                context="incremental compile with corrupted constref SQLite DBs",
            )

            probe_dex = self.workspace.path(E2E_KOTLIN_PROBE_DEX_REL)
            self.assertTrue(
                probe_dex.is_file(),
                f"Expected incrementally compiled DEX to be staged at {probe_dex}",
            )
            self.assertIn(
                marker.encode("utf-8"),
                probe_dex.read_bytes(),
                f"Expected updated string {marker!r} inside {probe_dex}",
            )

            # Verify constref SQLite corruption was actually exercised: either const_ref_shared.db
            # self-healed to a valid SQLite header or daemon/compile logs recorded a malformed/corrupt/fallback diagnostic.
            shared_db_path = const_ref_dir / "const_ref_shared.db"
            header_bytes = shared_db_path.read_bytes()[:16] if shared_db_path.is_file() else b""
            self_healed = header_bytes == b"SQLite format 3\x00"

            log_files: list[Path] = []
            for log_root in (
                self.worker.jugg_root_dir / "log",
                self.workspace.project_dir / "build" / "jugg" / "log",
            ):
                if log_root.is_dir():
                    log_files.extend(p for p in log_root.rglob("*.log") if p.is_file())
            has_constref_diag = False
            for log_file in log_files:
                content = log_file.read_text(encoding="utf-8", errors="replace")
                lower = content.lower()
                if ("ConstRefCacheDatabase" in content or "ConstRefEngine" in content) and any(
                    keyword in lower for keyword in ("malformed", "corrupt", "fallback", "recreate db")
                ):
                    has_constref_diag = True
                    break
            self.assertTrue(
                self_healed or has_constref_diag,
                f"Expected const_ref_shared.db to self-heal (header={header_bytes!r}) or "
                f"ConstRefCacheDatabase/ConstRefEngine malformed/corrupt/fallback diagnostic in logs "
                f"(inspected {[str(p) for p in log_files]})",
            )
        finally:
            self.workspace.restore_sources()

    def test_03_killed_lock_holder_recovers_cleanly(self) -> None:
        """Verify abruptly killing the daemon with SIGKILL leaves stale leases that recover cleanly."""
        status_before = self.client.status(
            refresh_changes=True,
            serial=NO_DEVICE_SERIAL,
            env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL},
            timeout=120,
        )
        self.assert_cli_ok(status_before, "status before SIGKILL")
        self.assertIs(status_before.data.get("hasBeenFullCompiled"), True)

        pids_before = self.worker.list_active_lease_pids()
        self.assertEqual(
            len(pids_before),
            1,
            f"Expected exactly 1 active daemon PID before SIGKILL, got {pids_before}",
        )
        pid1 = pids_before[0]
        stale_lock_files = sorted(self.worker.process_lease_dir.glob("*.lock"))
        self.assertTrue(
            bool(stale_lock_files),
            f"Expected at least one lease .lock file in {self.worker.process_lease_dir}",
        )

        # Kill the daemon abruptly without shutdown hooks, leaving its lease file on disk.
        _force_kill_pid(pid1)
        dead = _wait_until(lambda: not _is_pid_alive(pid1), timeout_s=10.0, interval_s=0.1)
        self.assertTrue(dead, f"Expected daemon pid {pid1} to die after SIGKILL")
        self.assertEqual(
            self.worker.list_active_lease_pids(),
            [],
            "Expected zero active leases immediately after SIGKILL",
        )
        self.assertTrue(
            any(lock_file.is_file() for lock_file in stale_lock_files),
            "Expected SIGKILL to leave the stale lease file on disk without running shutdown hooks",
        )

        # Subsequent status and incremental compile must recover automatically with a fresh daemon.
        marker = "kotlin_after_sigkill_ok"
        try:
            self.workspace.replace_text(
                E2E_KOTLIN_PROBE_REL,
                'fun getValue(): String = "kotlin_v1"',
                f'fun getValue(): String = "{marker}"',
            )
            status_after = self.client.status(
                refresh_changes=True,
                serial=NO_DEVICE_SERIAL,
                env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL},
                timeout=120,
            )
            self.assert_cli_ok(status_after, "status after SIGKILL recovery")
            self.assertIs(status_after.data.get("hasBeenFullCompiled"), True)

            pids_after = self.worker.list_active_lease_pids()
            self.assertEqual(
                len(pids_after),
                1,
                f"Expected 1 fresh daemon PID after SIGKILL recovery, got {pids_after}",
            )
            pid2 = pids_after[0]
            self.assertNotEqual(
                pid2,
                pid1,
                f"Expected fresh daemon PID after SIGKILL recovery, got same pid {pid2}",
            )

            compile_res = self.client.compile(
                env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL},
                timeout=180,
            )
            self._assert_incremental_compile_ok(
                compile_res,
                expected_filenames=("E2eKotlinProbe.kt",),
                context="incremental compile after SIGKILL recovery",
            )

            probe_dex = self.workspace.path(E2E_KOTLIN_PROBE_DEX_REL)
            self.assertTrue(
                probe_dex.is_file(),
                f"Expected incrementally compiled DEX to be staged at {probe_dex}",
            )
            self.assertIn(
                marker.encode("utf-8"),
                probe_dex.read_bytes(),
                f"Expected updated string {marker!r} inside {probe_dex}",
            )
        finally:
            self.workspace.restore_sources()
