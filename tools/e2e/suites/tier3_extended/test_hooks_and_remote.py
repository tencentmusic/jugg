"""Tier 3 E2E suite: isolated agent hook lifecycle and remote-command MCP/CLI contracts."""

from __future__ import annotations

import hashlib
import json
import os
from pathlib import Path
import shutil
import stat
import subprocess
import sys
import tempfile
import time
from typing import Any, Optional

from tools.e2e.harness import (
    ArtifactCollector,
    CliRunConfigurationHelper,
    E2eTestCase,
    IsolatedWorker,
    JuggClient,
    ProjectWorkspace,
    get_runtime_context,
)

NO_DEVICE_SERIAL = "nonexistent-e2e-serial-000"
E2E_KOTLIN_PROBE_REL = "app/src/main/java/com/sickworm/jugg/demo/testcase/e2e/E2eKotlinProbe.kt"
REMOTE_SECRET_PASSWORD = "E2E_SSH_SECRET_PW_777"
COMPLETE_FLAG_REL = Path("build") / "jugg" / "database" / "compile_context.db" / "complete_flag"


def _stage_jugg_cli_into_worker(repo_root: Path, worker: IsolatedWorker) -> Path:
    """Copy docs/skills/jugg-android-dev-loop/scripts into <juggRootDir>/bin for hook resolution."""
    src_scripts = repo_root / "docs" / "skills" / "jugg-android-dev-loop" / "scripts"
    dest_bin = worker.jugg_root_dir / "bin"
    if dest_bin.exists():
        shutil.rmtree(str(dest_bin))
    shutil.copytree(str(src_scripts), str(dest_bin))
    jugg_py = dest_bin / "jugg.py"
    if sys.platform != "win32" and jugg_py.is_file():
        jugg_py.chmod(jugg_py.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)
    return jugg_py


def _prepare_isolated_hook_home(worker: IsolatedWorker) -> tuple[Path, Path]:
    """Create a temp HOME with .juggdir pointing at worker.jugg_root_dir and a hook debug log path."""
    isolated_home = Path(tempfile.mkdtemp(prefix="jugg-e2e-hook-home-")).resolve()
    # hook_common calls global_root(Path.home()), which resolves <home>/.juggdir before falling back
    # to <home>/.jugg; pointing it at worker.jugg_root_dir keeps hooks fully inside the worker root.
    (isolated_home / ".juggdir").write_text(
        f"juggdir:{worker.jugg_root_dir}\n",
        encoding="utf-8",
    )
    debug_log = isolated_home / "jugg-hook-debug.log"
    return isolated_home, debug_log


def _run_hook_script(
    repo_root: Path,
    script_name: str,
    payload: dict[str, Any],
    *,
    worker: IsolatedWorker,
    isolated_home: Path,
    debug_log: Path,
    cwd: Path,
    client: str = "claude",
    timeout: int = 60,
) -> subprocess.CompletedProcess:
    """Invoke one agent hook script with full HOME/JUGG_CONFIG/JUGG_ROOT_DIR isolation."""
    hook_script = repo_root / "docs" / "skills" / "hooks" / script_name
    env = worker.build_isolated_env(
        {
            "HOME": str(isolated_home),
            "USERPROFILE": str(isolated_home),
            "JUGG_CONFIG": str(worker.config_path),
            "JUGG_ROOT_DIR": str(worker.jugg_root_dir),
            "JUGG_HOOK_DEBUG_LOG": str(debug_log),
            "ANDROID_SERIAL": NO_DEVICE_SERIAL,
        }
    )
    return subprocess.run(
        [sys.executable, str(hook_script), "--client", client],
        input=json.dumps(payload, ensure_ascii=False),
        capture_output=True,
        text=True,
        cwd=str(cwd),
        env=env,
        timeout=timeout,
        check=False,
    )


class TestAgentHooksIsolatedE2e(E2eTestCase):
    """Verify edit.py, command.py, and stop.py against real isolated Jugg CLI and daemon."""

    _shared_workspace: Optional[ProjectWorkspace] = None
    _shared_worker: Optional[IsolatedWorker] = None
    _shared_client: Optional[JuggClient] = None

    @classmethod
    def _ensure_shared_baseline(cls) -> tuple[ProjectWorkspace, IsolatedWorker, JuggClient]:
        """Lazily create one real no-device Gradle baseline shared by baseline hook tests."""
        if (
            cls._shared_workspace is not None
            and cls._shared_worker is not None
            and cls._shared_client is not None
        ):
            return cls._shared_workspace, cls._shared_worker, cls._shared_client

        ctx = get_runtime_context()
        ws = ProjectWorkspace.from_demo_project(
            repo_root=ctx.repo_root,
            keep_dir=ctx.keep_artifacts,
        )
        worker: Optional[IsolatedWorker] = None
        try:
            worker = IsolatedWorker(ctx=ctx, name="hooks_shared_baseline")
            _stage_jugg_cli_into_worker(ctx.repo_root, worker)
            client = JuggClient(
                worker,
                project_dir=ws.project_dir,
                default_serial=NO_DEVICE_SERIAL,
            )
            baseline = client.gradle_build(
                serial=NO_DEVICE_SERIAL,
                env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL},
                timeout=600,
            )
            if baseline.is_compile_success is not True:
                raise RuntimeError(
                    "Shared hook baseline gradle-build failed to compile: "
                    f"rc={baseline.returncode}, message={baseline.message!r}\n"
                    f"STDOUT:\n{baseline.stdout}\nSTDERR:\n{baseline.stderr}"
                )
            if not (ws.project_dir / COMPLETE_FLAG_REL).is_file():
                raise RuntimeError(
                    f"Expected persisted complete_flag after baseline gradle-build: {ws.project_dir / COMPLETE_FLAG_REL}"
                )
            cls._shared_workspace = ws
            cls._shared_worker = worker
            cls._shared_client = client
            return ws, worker, client
        except BaseException:
            try:
                ArtifactCollector(ctx.artifacts_dir).collect(
                    f"{cls.__module__}.{cls.__name__}._ensure_shared_baseline",
                    worker=worker,
                    project_dir=ws.project_dir,
                )
            except Exception:
                pass
            if worker is not None:
                worker.close()
            ws.close()
            raise

    @classmethod
    def tearDownClass(cls) -> None:
        try:
            if cls._shared_worker is not None:
                cls._shared_worker.close()
                cls._shared_worker = None
        finally:
            try:
                if cls._shared_workspace is not None:
                    cls._shared_workspace.close()
                    cls._shared_workspace = None
            finally:
                cls._shared_client = None
                super().tearDownClass()

    def _create_hook_fixture(
        self,
        worker: IsolatedWorker,
    ) -> tuple[Path, Path]:
        if not (worker.jugg_root_dir / "bin" / "jugg.py").is_file():
            _stage_jugg_cli_into_worker(self.e2e_ctx.repo_root, worker)
        isolated_home, debug_log = _prepare_isolated_hook_home(worker)
        self.addCleanup(shutil.rmtree, str(isolated_home), True)
        return isolated_home, debug_log

    def _read_debug_log(self, debug_log: Path) -> str:
        if not debug_log.is_file():
            return ""
        return debug_log.read_text(encoding="utf-8", errors="replace")

    def test_01_hooks_skip_when_no_baseline(self) -> None:
        """Hooks allow cleanly without spawning a standalone daemon when complete_flag is absent."""
        ws = self.create_demo_workspace()
        worker = self.create_worker(name="hooks_no_baseline")
        isolated_home, debug_log = self._create_hook_fixture(worker)
        session_id = "e2e-hook-no-baseline"
        edited_file = ws.path(E2E_KOTLIN_PROBE_REL)

        self.assertFalse(
            (ws.project_dir / COMPLETE_FLAG_REL).exists(),
            "Fresh workspace must not have complete_flag",
        )

        edit_res = _run_hook_script(
            self.e2e_ctx.repo_root,
            "edit.py",
            {
                "session_id": session_id,
                "tool_name": "Edit",
                "tool_input": {"file_path": str(edited_file)},
            },
            worker=worker,
            isolated_home=isolated_home,
            debug_log=debug_log,
            cwd=ws.project_dir,
        )
        self.assertEqual(edit_res.returncode, 0, f"edit.py failed: stderr={edit_res.stderr}")

        cmd_res = _run_hook_script(
            self.e2e_ctx.repo_root,
            "command.py",
            {
                "session_id": session_id,
                "tool_name": "Bash",
                "tool_input": {"command": "./gradlew :app:assembleDebug"},
            },
            worker=worker,
            isolated_home=isolated_home,
            debug_log=debug_log,
            cwd=ws.project_dir,
        )
        self.assertEqual(
            cmd_res.returncode,
            0,
            f"command.py should allow without baseline: rc={cmd_res.returncode}, stderr={cmd_res.stderr}",
        )
        self.assertEqual(cmd_res.stdout.strip(), "")
        self.assertEqual(cmd_res.stderr.strip(), "")

        stop_res = _run_hook_script(
            self.e2e_ctx.repo_root,
            "stop.py",
            {"session_id": session_id},
            worker=worker,
            isolated_home=isolated_home,
            debug_log=debug_log,
            cwd=ws.project_dir,
        )
        self.assertEqual(
            stop_res.returncode,
            0,
            f"stop.py should allow without baseline: rc={stop_res.returncode}, stderr={stop_res.stderr}",
        )
        self.assertEqual(stop_res.stdout.strip(), "")
        self.assertEqual(stop_res.stderr.strip(), "")

        debug_log_text = self._read_debug_log(debug_log)
        self.record_artifact_text("hook_no_baseline_debug.log", debug_log_text)
        self.assertIn(
            "session write recorded",
            debug_log_text,
            f"Expected edit.py to record session write in hook debug log:\n{debug_log_text}",
        )
        self.assertIn(
            "exit: project is not available to jugg",
            debug_log_text,
            f"Expected command.py no-baseline skip log in hook debug log:\n{debug_log_text}",
        )
        self.assertIn(
            "exit: allow stop because no Jugg project status was available",
            debug_log_text,
            f"Expected stop.py no-baseline allow log in hook debug log:\n{debug_log_text}",
        )
        self.assertNotIn(
            "unhandled exception",
            debug_log_text,
            f"Unexpected unhandled exception in hook debug log:\n{debug_log_text}",
        )
        self.assertNotIn(
            "jugg cli not found",
            debug_log_text,
            f"Hook could not locate staged jugg.py in hook debug log:\n{debug_log_text}",
        )

        self.assertEqual(
            worker.list_active_lease_pids(),
            [],
            f"Hooks must not spawn a daemon when no baseline exists; log:\n{debug_log_text}",
        )

    def test_02_hooks_local_baseline_edit_command_block_and_stop_lifecycle(self) -> None:
        """Hooks block raw Gradle and stop while edited file is pending, then allow after compile."""
        ws, worker, client = self._ensure_shared_baseline()
        self._e2e_workers.append(worker)
        self._e2e_workspaces.append(ws)
        isolated_home, debug_log = self._create_hook_fixture(worker)
        session_id = "e2e-hook-local-lifecycle"

        # Ensure lastWriteTimeMs crosses Jugg status's 1-second lastCompileTime boundary.
        time.sleep(1.1)

        try:
            edited_file = ws.replace_text(
                E2E_KOTLIN_PROBE_REL,
                'fun getValue(): String = "kotlin_v1"',
                'fun getValue(): String = "kotlin_hook_e2e_v2"',
            )

            edit_res = _run_hook_script(
                self.e2e_ctx.repo_root,
                "edit.py",
                {
                    "session_id": session_id,
                    "tool_name": "Edit",
                    "tool_input": {"file_path": str(edited_file)},
                },
                worker=worker,
                isolated_home=isolated_home,
                debug_log=debug_log,
                cwd=ws.project_dir,
            )
            self.assertEqual(edit_res.returncode, 0, f"edit.py failed: stderr={edit_res.stderr}")

            cmd_res = _run_hook_script(
                self.e2e_ctx.repo_root,
                "command.py",
                {
                    "session_id": session_id,
                    "tool_name": "Bash",
                    "tool_input": {"command": "./gradlew :app:assembleDebug"},
                },
                worker=worker,
                isolated_home=isolated_home,
                debug_log=debug_log,
                cwd=ws.project_dir,
            )
            self.record_artifact_text("hook_local_debug.log", self._read_debug_log(debug_log))
            self.assertEqual(
                cmd_res.returncode,
                2,
                f"Expected command.py to block raw Gradle: rc={cmd_res.returncode}, "
                f"stdout={cmd_res.stdout!r}, stderr={cmd_res.stderr!r}\n"
                f"debug_log:\n{self._read_debug_log(debug_log)}",
            )
            self.assertIn("COMMAND GATE:", cmd_res.stderr)
            self.assertIn("jugg-android-dev-loop", cmd_res.stderr)

            stop_blocked = _run_hook_script(
                self.e2e_ctx.repo_root,
                "stop.py",
                {"session_id": session_id},
                worker=worker,
                isolated_home=isolated_home,
                debug_log=debug_log,
                cwd=ws.project_dir,
            )
            self.record_artifact_text("hook_local_debug.log", self._read_debug_log(debug_log))
            self.assertEqual(
                stop_blocked.returncode,
                2,
                f"Expected stop.py to block while edit is pending: rc={stop_blocked.returncode}, "
                f"stdout={stop_blocked.stdout!r}, stderr={stop_blocked.stderr!r}\n"
                f"debug_log:\n{self._read_debug_log(debug_log)}",
            )
            self.assertIn("STOP GATE:", stop_blocked.stderr)
            self.assertIn("jugg-android-dev-loop", stop_blocked.stderr)

            # Verify the pending edit incrementally via Jugg compile so no pending changes remain.
            compile_res = client.compile(timeout=240)
            self.assert_cli_ok(compile_res, "incremental compile to clear pending hook state")
            self.assertIs(compile_res.is_compile_success, True)

            post_status = client.status(refresh_changes=True, full_info=True, timeout=60)
            self.assert_cli_ok(post_status, "post-compile status")
            self.assertEqual(
                post_status.data.get("pendingModifiedFiles", {}).get("total"),
                0,
                f"Expected zero pending files after compile: {post_status.json_data}",
            )

            stop_allowed = _run_hook_script(
                self.e2e_ctx.repo_root,
                "stop.py",
                {"session_id": session_id},
                worker=worker,
                isolated_home=isolated_home,
                debug_log=debug_log,
                cwd=ws.project_dir,
            )
            debug_log_text = self._read_debug_log(debug_log)
            self.record_artifact_text("hook_local_debug.log", debug_log_text)
            self.assertEqual(
                stop_allowed.returncode,
                0,
                f"Expected stop.py to allow after compile: rc={stop_allowed.returncode}, stderr={stop_allowed.stderr!r}",
            )
            # Empty stdout and stderr confirm clean allow (not claude's JSON systemMessage
            # retry warning emitted on stdout for repeated stop attempts).
            self.assertEqual(
                stop_allowed.stdout.strip(),
                "",
                f"Expected empty stdout on clean stop allow (no retry systemMessage), "
                f"got stdout={stop_allowed.stdout!r}",
            )
            self.assertEqual(
                stop_allowed.stderr.strip(),
                "",
                f"Expected clean stop allow without retry warning, got stderr={stop_allowed.stderr!r}",
            )
            self.assertIn(
                "exit: allow stop because session writes have no pending changes requiring verification",
                debug_log_text,
                f"Expected clean stop allow reason in hook debug log:\n{debug_log_text}",
            )
            self.assertNotIn(
                "allow stop after repeated block",
                debug_log_text,
                f"Unexpected repeated-block fallback in hook debug log:\n{debug_log_text}",
            )
        finally:
            try:
                ws.restore_sources()
            except Exception:
                pass
            try:
                client.status(refresh_changes=True, timeout=60)
                client.compile(timeout=240)
            except Exception:
                pass

    def test_03_hooks_remote_baseline_blocks_raw_gradle_without_prior_edit(self) -> None:
        """Remote baseline blocks raw Gradle immediately without requiring a prior edit.py event."""
        ws, worker, client = self._ensure_shared_baseline()
        self._e2e_workers.append(worker)
        self._e2e_workspaces.append(ws)
        isolated_home, debug_log = self._create_hook_fixture(worker)
        session_id = "e2e-hook-remote-baseline-fresh"

        run_cfg = CliRunConfigurationHelper(ws.project_dir)
        original_cfg = run_cfg.load_current()
        try:
            run_cfg.configure_remote_ssh(
                host="127.0.0.1",
                user="e2euser",
                port=1,
                password=REMOTE_SECRET_PASSWORD,
                remote_sync_path="/tmp/jugg-e2e-remote",
                sync_mode="rsync_simple",
                enabled=True,
            )

            status = client.status(refresh_changes=True, full_info=True, timeout=60)
            self.assert_cli_ok(status, "remote baseline status")
            self.assertIs(status.data.get("hasBeenFullCompiled"), True)
            self.assertEqual(status.data.get("executionType"), "remote")

            cmd_res = _run_hook_script(
                self.e2e_ctx.repo_root,
                "command.py",
                {
                    "session_id": session_id,
                    "tool_name": "Bash",
                    "tool_input": {"command": "./gradlew :app:assembleDebug"},
                },
                worker=worker,
                isolated_home=isolated_home,
                debug_log=debug_log,
                cwd=ws.project_dir,
            )
            self.record_artifact_text("hook_remote_debug.log", self._read_debug_log(debug_log))
            self.assertEqual(
                cmd_res.returncode,
                2,
                f"Expected remote baseline to block raw Gradle without edit.py: "
                f"rc={cmd_res.returncode}, stdout={cmd_res.stdout!r}, stderr={cmd_res.stderr!r}\n"
                f"debug_log:\n{self._read_debug_log(debug_log)}",
            )
            self.assertIn("COMMAND GATE:", cmd_res.stderr)
            self.assertIn("executionType: remote", cmd_res.stderr)
            self.assertNotIn(REMOTE_SECRET_PASSWORD, cmd_res.stdout)
            self.assertNotIn(REMOTE_SECRET_PASSWORD, cmd_res.stderr)
        finally:
            try:
                if original_cfg is not None:
                    run_cfg.save_and_select(original_cfg)
                else:
                    run_cfg.save_and_select(CliRunConfigurationHelper.default_config())
            except Exception:
                pass

    def test_04_parent_workspace_nested_project_hooks_and_out_of_project_negative(self) -> None:
        """Verify nested-project relative edits, parent command/stop gates (#89/#91/#92), and out-of-project allow."""
        ws, worker, client = self._ensure_shared_baseline()
        self._e2e_workers.append(worker)
        self._e2e_workspaces.append(ws)
        isolated_home, debug_log = self._create_hook_fixture(worker)

        parent_workspace = ws.base_dir.resolve()
        child_project = ws.project_dir.resolve()
        self.assertFalse(
            (parent_workspace / "settings.gradle").exists(),
            f"Parent workspace must not be a Gradle project itself: {parent_workspace}",
        )
        self.assertTrue(
            (child_project / COMPLETE_FLAG_REL).is_file(),
            f"Nested child project must have complete_flag baseline: {child_project / COMPLETE_FLAG_REL}",
        )

        # Create a real external Kotlin file completely outside both parent_workspace and child_project.
        external_dir = Path(tempfile.mkdtemp(prefix="jugg-e2e-outside-proj-")).resolve()
        self.addCleanup(shutil.rmtree, str(external_dir), True)
        external_kt = external_dir / "OutsideProject.kt"
        external_kt.write_text("package outside\n\nclass OutsideProject\n", encoding="utf-8")

        def _hook_state_file(state_cwd: Path, session_id: str) -> Path:
            scope = f"{state_cwd.resolve()}\n{session_id}"
            digest = hashlib.sha1(scope.encode("utf-8")).hexdigest()
            return worker.jugg_root_dir / "skills" / "hooks" / ".state" / f"{digest}.json"

        # Relative path from parent_workspace into the nested child Android project.
        rel_from_parent = f"{child_project.name}/{E2E_KOTLIN_PROBE_REL}"

        # Ensure lastWriteTimeMs crosses Jugg status's 1-second lastCompileTime boundary.
        time.sleep(1.1)

        try:
            edited_file = ws.replace_text(
                E2E_KOTLIN_PROBE_REL,
                'fun getValue(): String = "kotlin_v1"',
                'fun getValue(): String = "kotlin_nested_parent_hook_v2"',
            ).resolve()

            # Ensure Jugg daemon sees the modified Kotlin file in the nested project.
            dirty_status = client.status(refresh_changes=True, full_info=True, timeout=60)
            self.assert_cli_ok(dirty_status, "nested project dirty status")
            self.assertGreaterEqual(
                dirty_status.data.get("pendingModifiedFiles", {}).get("total", 0),
                1,
                f"Expected pending edit in nested project before hook checks: {dirty_status.json_data}",
            )

            # --- Part A: Antigravity client from parent workspace with relative path ---
            agy_session = "e2e-agy-nested-parent"
            agy_base = {
                "conversationId": agy_session,
                "cwd": str(parent_workspace),
                "workspacePaths": [str(parent_workspace)],
            }
            agy_edit = _run_hook_script(
                self.e2e_ctx.repo_root,
                "edit.py",
                {
                    **agy_base,
                    "toolCall": {
                        "name": "replace_file_content",
                        "args": {"TargetFile": rel_from_parent},
                    },
                },
                worker=worker,
                isolated_home=isolated_home,
                debug_log=debug_log,
                cwd=isolated_home,
                client="antigravity",
            )
            self.assertEqual(agy_edit.returncode, 0, f"antigravity edit.py failed: {agy_edit.stderr}")
            self.assertEqual(json.loads(agy_edit.stdout).get("decision"), "allow")

            agy_state_path = _hook_state_file(parent_workspace, agy_session)
            self.assertTrue(agy_state_path.is_file(), f"Missing antigravity hook state: {agy_state_path}")
            agy_state = json.loads(agy_state_path.read_text(encoding="utf-8"))
            self.assertIn(
                str(edited_file),
                agy_state.get("sessionWriteFiles", []),
                f"Antigravity relative path must resolve against workspace root: {agy_state}",
            )
            self.assertIn(
                str(child_project),
                agy_state.get("projectCwds", []),
                f"Antigravity edit must bind nested child project: {agy_state}",
            )

            agy_cmd = _run_hook_script(
                self.e2e_ctx.repo_root,
                "command.py",
                {
                    **agy_base,
                    "toolCall": {
                        "name": "run_command",
                        "args": {
                            "CommandLine": f"cd {child_project.name} && ./gradlew :app:assembleDebug"
                        },
                    },
                },
                worker=worker,
                isolated_home=isolated_home,
                debug_log=debug_log,
                cwd=isolated_home,
                client="antigravity",
            )
            self.assertEqual(agy_cmd.returncode, 0, f"antigravity command.py failed: {agy_cmd.stderr}")
            agy_cmd_json = json.loads(agy_cmd.stdout)
            self.assertEqual(
                agy_cmd_json.get("decision"),
                "deny",
                f"Expected antigravity command.py to block parent->child raw Gradle: {agy_cmd_json}\n"
                f"debug_log:\n{self._read_debug_log(debug_log)}",
            )
            self.assertIn("COMMAND GATE:", agy_cmd_json.get("reason", ""))

            agy_stop = _run_hook_script(
                self.e2e_ctx.repo_root,
                "stop.py",
                {**agy_base, "terminationReason": "model_stop"},
                worker=worker,
                isolated_home=isolated_home,
                debug_log=debug_log,
                cwd=isolated_home,
                client="antigravity",
            )
            self.assertEqual(agy_stop.returncode, 0, f"antigravity stop.py failed: {agy_stop.stderr}")
            agy_stop_json = json.loads(agy_stop.stdout)
            self.assertEqual(
                agy_stop_json.get("decision"),
                "continue",
                f"Expected antigravity stop.py to block with continue decision: {agy_stop_json}\n"
                f"debug_log:\n{self._read_debug_log(debug_log)}",
            )
            self.assertIn("STOP GATE:", agy_stop_json.get("reason", ""))

            # --- Part B: Non-Antigravity client (claude) from parent workspace with relative path ---
            claude_session = "e2e-claude-nested-parent"
            claude_edit = _run_hook_script(
                self.e2e_ctx.repo_root,
                "edit.py",
                {
                    "session_id": claude_session,
                    "tool_name": "Edit",
                    "tool_input": {"file_path": rel_from_parent},
                },
                worker=worker,
                isolated_home=isolated_home,
                debug_log=debug_log,
                cwd=parent_workspace,
                client="claude",
            )
            self.assertEqual(claude_edit.returncode, 0, f"claude edit.py failed: {claude_edit.stderr}")

            claude_state_path = _hook_state_file(parent_workspace, claude_session)
            self.assertTrue(claude_state_path.is_file(), f"Missing claude hook state: {claude_state_path}")
            claude_state = json.loads(claude_state_path.read_text(encoding="utf-8"))
            self.assertIn(
                str(edited_file),
                claude_state.get("sessionWriteFiles", []),
                f"Claude relative path must resolve against parent workspace root: {claude_state}",
            )
            self.assertIn(
                str(child_project),
                claude_state.get("projectCwds", []),
                f"Claude edit must bind nested child project: {claude_state}",
            )

            claude_cmd = _run_hook_script(
                self.e2e_ctx.repo_root,
                "command.py",
                {
                    "session_id": claude_session,
                    "tool_name": "Bash",
                    "tool_input": {
                        "command": f"cd {child_project.name} && ./gradlew :app:assembleDebug"
                    },
                },
                worker=worker,
                isolated_home=isolated_home,
                debug_log=debug_log,
                cwd=parent_workspace,
                client="claude",
            )
            self.assertEqual(
                claude_cmd.returncode,
                2,
                f"Expected claude command.py to block parent->child raw Gradle (no #89 bypass): "
                f"rc={claude_cmd.returncode}, stderr={claude_cmd.stderr!r}\n"
                f"debug_log:\n{self._read_debug_log(debug_log)}",
            )
            self.assertIn("COMMAND GATE:", claude_cmd.stderr)

            claude_stop = _run_hook_script(
                self.e2e_ctx.repo_root,
                "stop.py",
                {"session_id": claude_session},
                worker=worker,
                isolated_home=isolated_home,
                debug_log=debug_log,
                cwd=parent_workspace,
                client="claude",
            )
            self.assertEqual(
                claude_stop.returncode,
                2,
                f"Expected claude stop.py to block pending nested edit: "
                f"rc={claude_stop.returncode}, stderr={claude_stop.stderr!r}\n"
                f"debug_log:\n{self._read_debug_log(debug_log)}",
            )
            self.assertIn("STOP GATE:", claude_stop.stderr)

            # --- Part C (Negative #92): Out-of-project edit on non-Antigravity client must NOT block ---
            # Even while child_project STILL has pending E2eKotlinProbe.kt changes in Jugg status,
            # a separate non-Antigravity session that only edited an external file outside the project
            # must be allowed cleanly by both command.py and stop.py (from both child and parent cwds).
            external_kt_resolved = str(external_kt.resolve())
            for label, hook_cwd, gradle_cmd in (
                ("child_project_cwd", child_project, "./gradlew :app:assembleDebug"),
                ("parent_workspace_cwd", parent_workspace, f"cd {child_project.name} && ./gradlew :app:assembleDebug"),
            ):
                with self.subTest(out_of_project=label):
                    log_offset = len(self._read_debug_log(debug_log))
                    out_session = f"e2e-claude-out-of-project-{label}"
                    out_edit = _run_hook_script(
                        self.e2e_ctx.repo_root,
                        "edit.py",
                        {
                            "session_id": out_session,
                            "tool_name": "Edit",
                            "tool_input": {"file_path": str(external_kt)},
                        },
                        worker=worker,
                        isolated_home=isolated_home,
                        debug_log=debug_log,
                        cwd=hook_cwd,
                        client="claude",
                    )
                    self.assertEqual(out_edit.returncode, 0, f"out-of-project edit.py failed: {out_edit.stderr}")

                    out_state_path = _hook_state_file(hook_cwd, out_session)
                    self.assertTrue(
                        out_state_path.is_file(),
                        f"Missing out-of-project claude hook state ({label}): {out_state_path}",
                    )
                    out_state = json.loads(out_state_path.read_text(encoding="utf-8"))
                    self.assertIn(
                        external_kt_resolved,
                        out_state.get("sessionWriteFiles", []),
                        f"Expected external file in sessionWriteFiles ({label}): {out_state}",
                    )
                    self.assertEqual(
                        out_state.get("projectCwds"),
                        [],
                        f"Out-of-project edit ({label}) must leave projectCwds empty: {out_state}",
                    )

                    out_cmd = _run_hook_script(
                        self.e2e_ctx.repo_root,
                        "command.py",
                        {
                            "session_id": out_session,
                            "tool_name": "Bash",
                            "tool_input": {"command": gradle_cmd},
                        },
                        worker=worker,
                        isolated_home=isolated_home,
                        debug_log=debug_log,
                        cwd=hook_cwd,
                        client="claude",
                    )
                    cmd_delta_log = self._read_debug_log(debug_log)[log_offset:]
                    self.assertEqual(
                        out_cmd.returncode,
                        0,
                        f"Out-of-project edit ({label}) must NOT trigger command.py block: "
                        f"rc={out_cmd.returncode}, stderr={out_cmd.stderr!r}\n"
                        f"delta_log:\n{cmd_delta_log}",
                    )
                    self.assertNotIn("COMMAND GATE:", out_cmd.stderr)
                    self.assertIn(
                        "exit: allow raw gradle command because session writes were already covered by Jugg verification",
                        cmd_delta_log,
                        f"Expected command.py to allow via #92 file-level verification filter ({label}):\n"
                        f"{cmd_delta_log}",
                    )
                    self.assertNotIn(
                        "project is not available to jugg",
                        cmd_delta_log,
                        f"command.py must not short-circuit as unavailable project ({label}):\n{cmd_delta_log}",
                    )

                    stop_log_offset = len(self._read_debug_log(debug_log))
                    out_stop = _run_hook_script(
                        self.e2e_ctx.repo_root,
                        "stop.py",
                        {"session_id": out_session},
                        worker=worker,
                        isolated_home=isolated_home,
                        debug_log=debug_log,
                        cwd=hook_cwd,
                        client="claude",
                    )
                    stop_delta_log = self._read_debug_log(debug_log)[stop_log_offset:]
                    self.assertEqual(
                        out_stop.returncode,
                        0,
                        f"Out-of-project edit ({label}) must NOT trigger stop.py block: "
                        f"rc={out_stop.returncode}, stderr={out_stop.stderr!r}\n"
                        f"delta_log:\n{stop_delta_log}",
                    )
                    self.assertEqual(out_stop.stdout.strip(), "")
                    self.assertEqual(out_stop.stderr.strip(), "")
                    self.assertIn(
                        "exit: allow stop because session writes have no pending changes requiring verification",
                        stop_delta_log,
                        f"Expected stop.py to allow via #92 file-level verification filter ({label}):\n"
                        f"{stop_delta_log}",
                    )
                    self.assertNotIn(
                        "no Jugg project status was available",
                        stop_delta_log,
                        f"stop.py must not short-circuit on missing status ({label}):\n{stop_delta_log}",
                    )
                    self.assertNotIn(
                        "allow stop after repeated block",
                        stop_delta_log,
                        f"stop.py must not fall back to repeated-block allow ({label}):\n{stop_delta_log}",
                    )

            self.record_artifact_text("hook_nested_parent_debug.log", self._read_debug_log(debug_log))
        finally:
            try:
                ws.restore_sources()
            except Exception:
                pass
            try:
                client.status(refresh_changes=True, timeout=60)
                client.compile(timeout=240)
            except Exception:
                pass


class TestRemoteCommandE2e(E2eTestCase):
    """Verify remote-command validation, confirmation gate, unreachable handling, and redaction."""

    def _assert_no_secret_leak(
        self,
        *,
        secret: str,
        stdout: str,
        stderr: str,
        json_data: Optional[dict[str, Any]],
        worker: Optional[IsolatedWorker] = None,
        project_dir: Optional[Path] = None,
    ) -> None:
        self.assertNotIn(secret, stdout, "SSH password leaked into stdout")
        self.assertNotIn(secret, stderr, "SSH password leaked into stderr")
        if json_data is not None:
            self.assertNotIn(
                secret,
                json.dumps(json_data, ensure_ascii=False),
                "SSH password leaked into structured JSON response",
            )
        log_files: list[Path] = []
        if worker is not None and (worker.jugg_root_dir / "log").is_dir():
            log_files.extend(p for p in (worker.jugg_root_dir / "log").rglob("*.log") if p.is_file())
        if project_dir is not None and (project_dir / "build" / "jugg" / "log").is_dir():
            log_files.extend(
                p for p in (project_dir / "build" / "jugg" / "log").rglob("*.log") if p.is_file()
            )
        for log_file in log_files:
            content = log_file.read_text(encoding="utf-8", errors="replace")
            self.assertNotIn(
                secret,
                content,
                f"SSH password leaked into log file: {log_file}",
            )

    def test_01_remote_command_rejected_on_local_project(self) -> None:
        """Local project configuration rejects remote-command cleanly before confirmation."""
        ws = self.create_minimal_workspace(name="remote_cmd_local", with_android_app=True)
        worker = self.create_worker(name="remote_cmd_local")
        client = self.create_client(worker, project_dir=ws.project_dir, default_serial=NO_DEVICE_SERIAL)

        run_cfg = CliRunConfigurationHelper(ws.project_dir)
        run_cfg.save_and_select(CliRunConfigurationHelper.default_config())

        res = client.remote_command("echo hi", "e2e check", timeout=60)
        self.assertFalse(res.ok, f"Expected local remote-command to fail: {res.stdout}")
        self.assertNotEqual(res.returncode, 0)
        self.assertEqual(res.status, "ERROR")
        self.assertNotEqual(
            res.error_code,
            "CONFIRMATION_REQUIRED",
            f"Local project must fail before confirmation: {res.json_data}",
        )
        self.assertIn("not remote compile", res.message.lower())

    def test_02_remote_command_requires_confirm_and_redacts_password(self) -> None:
        """Remote command without --confirm or with --confirm false returns CONFIRMATION_REQUIRED without leaking secrets."""
        ws = self.create_minimal_workspace(name="remote_cmd_confirm", with_android_app=True)
        worker = self.create_worker(name="remote_cmd_confirm")
        client = self.create_client(worker, project_dir=ws.project_dir, default_serial=NO_DEVICE_SERIAL)

        run_cfg = CliRunConfigurationHelper(ws.project_dir)
        run_cfg.configure_remote_ssh(
            host="127.0.0.1",
            user="e2euser",
            port=1,
            password=REMOTE_SECRET_PASSWORD,
            remote_sync_path="/tmp/jugg-e2e-remote",
            sync_mode="rsync_simple",
            enabled=True,
        )

        for label, confirm_arg in (("omitted", None), ("false", False)):
            with self.subTest(confirm=label):
                res = client.remote_command(
                    "echo hi",
                    "e2e check",
                    confirm=confirm_arg,
                    timeout=60,
                )
                self.assertFalse(res.ok, f"Expected confirmation failure ({label}): {res.stdout}")
                self.assertNotEqual(res.returncode, 0)
                self.assertEqual(res.status, "ERROR")
                self.assertEqual(
                    res.error_code,
                    "CONFIRMATION_REQUIRED",
                    f"Expected CONFIRMATION_REQUIRED ({label}), got {res.json_data}",
                )
                self.assertEqual(res.data.get("target"), "e2euser@127.0.0.1:1")
                self.assertIsInstance(res.data.get("confirmation"), dict)
                self._assert_no_secret_leak(
                    secret=REMOTE_SECRET_PASSWORD,
                    stdout=res.stdout,
                    stderr=res.stderr,
                    json_data=res.json_data,
                    worker=worker,
                    project_dir=ws.project_dir,
                )

    def test_03_remote_command_unreachable_ssh_fails_terminally_without_secret_leak(self) -> None:
        """Confirmed remote-command to unreachable 127.0.0.1:1 fails terminally with no secret leak."""
        ws = self.create_minimal_workspace(name="remote_cmd_unreachable", with_android_app=True)
        worker = self.create_worker(name="remote_cmd_unreachable")
        client = self.create_client(worker, project_dir=ws.project_dir, default_serial=NO_DEVICE_SERIAL)

        run_cfg = CliRunConfigurationHelper(ws.project_dir)
        run_cfg.configure_remote_ssh(
            host="127.0.0.1",
            user="e2euser",
            port=1,
            password=REMOTE_SECRET_PASSWORD,
            remote_sync_path="/tmp/jugg-e2e-remote",
            sync_mode="rsync_simple",
            enabled=True,
        )

        res = client.remote_command(
            "echo hi",
            "e2e check",
            confirm=True,
            timeout_seconds=15,
            timeout=60,
        )
        self.assertFalse(res.ok, f"Expected unreachable SSH command to fail: {res.stdout}")
        self.assertNotEqual(res.returncode, 0)
        self.assertEqual(res.status, "ERROR")
        self.assertNotEqual(
            res.error_code,
            "CONFIRMATION_REQUIRED",
            f"Confirmed call should attempt SSH and fail terminally: {res.json_data}",
        )
        self.assertEqual(res.data.get("target"), "e2euser@127.0.0.1:1")
        self._assert_no_secret_leak(
            secret=REMOTE_SECRET_PASSWORD,
            stdout=res.stdout,
            stderr=res.stderr,
            json_data=res.json_data,
            worker=worker,
            project_dir=ws.project_dir,
        )

    def test_04_remote_command_real_ssh_target(self) -> None:
        """Execute echo probe against a configured real SSH target when JUGG_E2E_SSH_HOST is set."""
        ssh_host = os.environ.get("JUGG_E2E_SSH_HOST", "").strip()
        if not ssh_host:
            self.skipTest("Remote SSH test target not configured (set JUGG_E2E_SSH_HOST)")

        ssh_user = os.environ.get("JUGG_E2E_SSH_USER", "").strip() or os.environ.get("USER", "root")
        ssh_port = int(os.environ.get("JUGG_E2E_SSH_PORT", "22").strip() or "22")
        ssh_password = os.environ.get("JUGG_E2E_SSH_PASSWORD", "")
        remote_sync_path = os.environ.get("JUGG_E2E_SSH_REMOTE_PATH", "/tmp").strip() or "/tmp"

        ws = self.create_minimal_workspace(name="remote_cmd_real_ssh", with_android_app=True)
        worker = self.create_worker(name="remote_cmd_real_ssh")
        client = self.create_client(worker, project_dir=ws.project_dir, default_serial=NO_DEVICE_SERIAL)

        run_cfg = CliRunConfigurationHelper(ws.project_dir)
        run_cfg.configure_remote_ssh(
            host=ssh_host,
            user=ssh_user,
            port=ssh_port,
            password=ssh_password,
            remote_sync_path=remote_sync_path,
            sync_mode="rsync_simple",
            enabled=True,
        )

        res = client.remote_command(
            "echo JUGG_E2E_REMOTE_OK",
            "e2e real ssh verification",
            confirm=True,
            timeout_seconds=30,
            timeout=90,
        )
        self.assert_cli_ok(res, "real SSH remote-command")
        self.assertEqual(res.data.get("exitCode"), 0)
        detail = str(res.data.get("detail") or "")
        self.assertIn("JUGG_E2E_REMOTE_OK", detail + "\n" + res.stdout)
        if ssh_password:
            self._assert_no_secret_leak(
                secret=ssh_password,
                stdout=res.stdout,
                stderr=res.stderr,
                json_data=res.json_data,
                worker=worker,
                project_dir=ws.project_dir,
            )
