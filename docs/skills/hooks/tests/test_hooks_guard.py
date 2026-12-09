"""Tests for stop-hook stateful guard behavior."""

from __future__ import annotations

import hashlib
import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SESSION_WRITE_FILE_NAMES_KEY = "sessionWriteFileNames"


def _write_fake_jugg_cli(
    home: str,
    total: int,
    files: list[str] | None = None,
    last_compile_time: str = "",
    enabled_android_test: bool = False,
    expected_cwd: str | None = None,
    expected_args: list[str] | None = None,
    expected_caller: str | None = None,
) -> None:
    jugg_bin = Path(home) / ".jugg" / "bin"
    jugg_bin.mkdir(parents=True, exist_ok=True)
    jugg_cli = jugg_bin / "jugg.py"
    files_json = json.dumps(files or [])
    enabled_android_test_python = "True" if enabled_android_test else "False"
    cwd_assertion = ""
    if expected_cwd:
        cwd_assertion = (
            "import os, sys\n"
            f"if os.getcwd() != {expected_cwd!r}:\n"
            "    print('wrong cwd: ' + os.getcwd(), file=sys.stderr)\n"
            "    sys.exit(7)\n"
        )
    args_assertion = ""
    if expected_args is not None:
        args_assertion = (
            "import sys\n"
            f"if sys.argv[1:] != {expected_args!r}:\n"
            "    print('wrong args: ' + repr(sys.argv[1:]), file=sys.stderr)\n"
            "    sys.exit(8)\n"
        )
    caller_assertion = ""
    if expected_caller is not None:
        caller_assertion = (
            "import os, sys\n"
            f"if os.environ.get('JUGG_CALLER') != {expected_caller!r}:\n"
            "    print('wrong caller: ' + repr(os.environ.get('JUGG_CALLER')), file=sys.stderr)\n"
            "    sys.exit(9)\n"
        )
    jugg_cli.write_text(
        "#!/usr/bin/env python3\n"
        "import json\n"
        f"{cwd_assertion}"
        f"{args_assertion}"
        f"{caller_assertion}"
        "payload = {\n"
        "    'status': 'OK',\n"
        "    'data': {\n"
        "        'hasDevice': True,\n"
        "        'needFallback': False,\n"
        "        'hasBeenFullCompiled': True,\n"
        f"        'enabledAndroidTest': {enabled_android_test_python},\n"
        f"        'pendingModifiedFiles': {{'total': {total}}},\n"
        f"        'files': {files_json},\n"
        f"        'lastCompileTime': {last_compile_time!r},\n"
        "    },\n"
        "}\n"
        "print(json.dumps(payload))\n",
        encoding="utf-8",
    )
    jugg_cli.chmod(0o755)


def _state_file(home: str, cwd: str, session_id: str) -> Path:
    resolved_cwd = str(Path(cwd).resolve())
    digest = hashlib.sha1(f"{resolved_cwd}\n{session_id}".encode("utf-8")).hexdigest()
    return Path(home) / ".jugg" / "skills" / "hooks" / ".state" / f"{digest}.json"


def _hook_env(home: str) -> dict[str, str]:
    return {**os.environ, "HOME": home, "USERPROFILE": home}


class StopHookGuardTest(unittest.TestCase):
    def test_stop_hook_requests_full_status_info(self):
        script = Path(__file__).resolve().parent.parent / "stop.py"
        session_id = "session-stop-full-info"
        payload = {"session": {"id": session_id}}
        with tempfile.TemporaryDirectory() as home, tempfile.TemporaryDirectory() as cwd:
            state_file = _state_file(home, cwd, session_id)
            state_file.parent.mkdir(parents=True, exist_ok=True)
            state_file.write_text(json.dumps({"sessionWriteSeen": True}), encoding="utf-8")
            _write_fake_jugg_cli(
                home,
                total=1,
                files=["/repo/app/src/main/java/com/example/HookStop.kt"],
                expected_args=[
                    "--console=json",
                    "status",
                    "--refresh-changes",
                    "true",
                    "--full-info",
                    "true",
                ],
                expected_caller="hook",
            )

            result = subprocess.run(
                [sys.executable, str(script)],
                input=json.dumps(payload),
                capture_output=True,
                text=True,
                cwd=cwd,
                env=_hook_env(home),
                check=False,
            )

        self.assertEqual(2, result.returncode)
        self.assertIn("STOP GATE", result.stderr)

    def test_stop_hook_skips_block_and_retry_when_disable_flag_present(self):
        script = Path(__file__).resolve().parent.parent / "stop.py"
        session_id = "session-stop-disable-block"
        payload = {"session": {"id": session_id}}
        with tempfile.TemporaryDirectory() as home, tempfile.TemporaryDirectory() as cwd:
            hooks_dir = Path(home) / ".jugg" / "skills" / "hooks"
            hooks_dir.mkdir(parents=True, exist_ok=True)
            (hooks_dir / "DISABLE_BLOCK").write_text("", encoding="utf-8")
            state_file = _state_file(home, cwd, session_id)
            state_file.parent.mkdir(parents=True, exist_ok=True)
            state_file.write_text(json.dumps({"sessionWriteSeen": True}), encoding="utf-8")
            _write_fake_jugg_cli(home, total=1)
            first = subprocess.run(
                [sys.executable, str(script)],
                input=json.dumps(payload),
                capture_output=True,
                text=True,
                cwd=cwd,
                env=_hook_env(home),
                check=False,
            )
            second = subprocess.run(
                [sys.executable, str(script)],
                input=json.dumps(payload),
                capture_output=True,
                text=True,
                cwd=cwd,
                env=_hook_env(home),
                check=False,
            )

        self.assertEqual(0, first.returncode)
        self.assertEqual(0, second.returncode)
        self.assertNotIn("stop gate", first.stderr.lower())
        self.assertNotIn("allowing session stop after a repeated stop attempt", second.stderr.lower())

    def test_stop_hook_blocks_first_and_allows_second_when_pending(self):
        script = Path(__file__).resolve().parent.parent / "stop.py"
        session_id = "session-stop-1"
        payload = {"session": {"id": session_id}}
        with tempfile.TemporaryDirectory() as home, tempfile.TemporaryDirectory() as cwd:
            state_file = _state_file(home, cwd, session_id)
            state_file.parent.mkdir(parents=True, exist_ok=True)
            state_file.write_text(json.dumps({"sessionWriteSeen": True}), encoding="utf-8")
            _write_fake_jugg_cli(
                home,
                total=2,
                files=[
                    "/repo/app/src/main/java/com/example/PendingOne.kt",
                    "/repo/app/src/main/java/com/example/PendingTwo.kt",
                ],
                enabled_android_test=True,
            )
            first = subprocess.run(
                [sys.executable, str(script)],
                input=json.dumps(payload),
                capture_output=True,
                text=True,
                cwd=cwd,
                env=_hook_env(home),
                check=False,
            )
            second = subprocess.run(
                [sys.executable, str(script)],
                input=json.dumps(payload),
                capture_output=True,
                text=True,
                cwd=cwd,
                env=_hook_env(home),
                check=False,
            )
            state = json.loads(_state_file(home, cwd, session_id).read_text(encoding="utf-8"))

        self.assertEqual(2, first.returncode)
        self.assertIn("STOP GATE", first.stderr)
        self.assertIn("Jugg dev loop skipped: <reason>", first.stderr)
        self.assertIn("Jugg status:", first.stderr)
        self.assertIn("enabledAndroidTest: true", first.stderr)
        self.assertIn("pendingModifiedFiles: PendingOne.kt, PendingTwo.kt", first.stderr)
        self.assertEqual(0, second.returncode)
        self.assertIn("allowing session stop after a repeated stop attempt", second.stderr)
        self.assertEqual(1, state.get("stopBlockCount"))

    def test_stop_hook_uses_state_project_cwd_when_hook_cwd_is_global(self):
        script = Path(__file__).resolve().parent.parent / "stop.py"
        session_id = "session-stop-global-cwd"
        payload = {"session": {"id": session_id}}
        with tempfile.TemporaryDirectory() as home, tempfile.TemporaryDirectory() as project_cwd:
            with tempfile.TemporaryDirectory() as hook_cwd:
                state_file = _state_file(home, hook_cwd, session_id)
                state_file.parent.mkdir(parents=True, exist_ok=True)
                state_file.write_text(
                    json.dumps({"sessionWriteSeen": True, "projectCwd": str(Path(project_cwd).resolve())}),
                    encoding="utf-8",
                )
                _write_fake_jugg_cli(home, total=1, expected_cwd=str(Path(project_cwd).resolve()))
                result = subprocess.run(
                    [sys.executable, str(script), "--client", "cursor"],
                    input=json.dumps(payload),
                    capture_output=True,
                    text=True,
                    cwd=hook_cwd,
                    env=_hook_env(home),
                    check=False,
                )

        response = json.loads(result.stdout)
        self.assertEqual(0, result.returncode)
        self.assertIn("followup_message", response)
        self.assertIn("STOP GATE", response["followup_message"])

    def test_stop_hook_uses_cursor_workspace_roots_when_project_cwd_is_absent(self):
        script = Path(__file__).resolve().parent.parent / "stop.py"
        session_id = "session-stop-workspace-roots"
        payload = {
            "session": {"id": session_id},
            "workspace_roots": [],
            "cwd": "",
        }
        with tempfile.TemporaryDirectory() as home, tempfile.TemporaryDirectory() as project_cwd:
            Path(project_cwd, "settings.gradle").write_text("", encoding="utf-8")
            payload["workspace_roots"] = [project_cwd]
            with tempfile.TemporaryDirectory() as hook_cwd:
                state_file = _state_file(home, hook_cwd, session_id)
                state_file.parent.mkdir(parents=True, exist_ok=True)
                state_file.write_text(json.dumps({"sessionWriteSeen": True}), encoding="utf-8")
                _write_fake_jugg_cli(home, total=1, expected_cwd=str(Path(project_cwd).resolve()))
                result = subprocess.run(
                    [sys.executable, str(script), "--client", "cursor"],
                    input=json.dumps(payload),
                    capture_output=True,
                    text=True,
                    cwd=hook_cwd,
                    env=_hook_env(home),
                    check=False,
                )
                state = json.loads(state_file.read_text(encoding="utf-8"))

        response = json.loads(result.stdout)
        self.assertEqual(0, result.returncode)
        self.assertIn("followup_message", response)
        self.assertEqual(str(Path(project_cwd).resolve()), state.get("projectCwd"))

    def test_stop_hook_ignores_state_project_cwd_for_non_cursor_clients(self):
        script = Path(__file__).resolve().parent.parent / "stop.py"
        session_id = "session-stop-non-cursor-cwd"
        payload = {"session": {"id": session_id}}
        with tempfile.TemporaryDirectory() as home, tempfile.TemporaryDirectory() as project_cwd:
            with tempfile.TemporaryDirectory() as hook_cwd:
                state_file = _state_file(home, hook_cwd, session_id)
                state_file.parent.mkdir(parents=True, exist_ok=True)
                state_file.write_text(
                    json.dumps({"sessionWriteSeen": True, "projectCwd": str(Path(project_cwd).resolve())}),
                    encoding="utf-8",
                )
                _write_fake_jugg_cli(home, total=1, expected_cwd=str(Path(hook_cwd).resolve()))
                result = subprocess.run(
                    [sys.executable, str(script), "--client", "claude"],
                    input=json.dumps(payload),
                    capture_output=True,
                    text=True,
                    cwd=hook_cwd,
                    env=_hook_env(home),
                    check=False,
                )

        self.assertEqual(2, result.returncode)
        self.assertIn("STOP GATE", result.stderr)

    def test_stop_hook_uses_codex_system_message_for_repeated_pending_warning(self):
        script = Path(__file__).resolve().parent.parent / "stop.py"
        session_id = "session-stop-codex"
        payload = {"session": {"id": session_id}}
        with tempfile.TemporaryDirectory() as home, tempfile.TemporaryDirectory() as cwd:
            state_file = _state_file(home, cwd, session_id)
            state_file.parent.mkdir(parents=True, exist_ok=True)
            state_file.write_text(
                json.dumps({"sessionWriteSeen": True, "stopBlockCount": 1}),
                encoding="utf-8",
            )
            _write_fake_jugg_cli(home, total=1)
            result = subprocess.run(
                [sys.executable, str(script), "--client", "codex"],
                input=json.dumps(payload),
                capture_output=True,
                text=True,
                cwd=cwd,
                env=_hook_env(home),
                check=False,
            )
            warning_payload = json.loads(result.stdout)

        self.assertEqual(0, result.returncode)
        self.assertEqual("", result.stderr)
        self.assertIn("systemMessage", warning_payload)
        self.assertIn("allowing session stop after a repeated stop attempt", warning_payload["systemMessage"])

    def test_stop_hook_uses_claude_system_message_for_repeated_pending_warning(self):
        script = Path(__file__).resolve().parent.parent / "stop.py"
        session_id = "session-stop-claude"
        payload = {"session": {"id": session_id}}
        with tempfile.TemporaryDirectory() as home, tempfile.TemporaryDirectory() as cwd:
            state_file = _state_file(home, cwd, session_id)
            state_file.parent.mkdir(parents=True, exist_ok=True)
            state_file.write_text(
                json.dumps({"sessionWriteSeen": True, "stopBlockCount": 1}),
                encoding="utf-8",
            )
            _write_fake_jugg_cli(home, total=1)
            result = subprocess.run(
                [sys.executable, str(script), "--client", "claude"],
                input=json.dumps(payload),
                capture_output=True,
                text=True,
                cwd=cwd,
                env=_hook_env(home),
                check=False,
            )
            warning_payload = json.loads(result.stdout)

        self.assertEqual(0, result.returncode)
        self.assertEqual("", result.stderr)
        self.assertIn("systemMessage", warning_payload)
        self.assertIn("allowing session stop after a repeated stop attempt", warning_payload["systemMessage"])

    def test_stop_hook_emits_codebuddy_stdout_json_on_first_block(self):
        script = Path(__file__).resolve().parent.parent / "stop.py"
        session_id = "session-stop-codebuddy"
        payload = {"session": {"id": session_id}, "client": "CLI"}
        with tempfile.TemporaryDirectory() as home, tempfile.TemporaryDirectory() as cwd:
            state_file = _state_file(home, cwd, session_id)
            state_file.parent.mkdir(parents=True, exist_ok=True)
            state_file.write_text(json.dumps({"sessionWriteSeen": True}), encoding="utf-8")
            _write_fake_jugg_cli(home, total=1, files=["/repo/app/src/main/java/com/example/HookStop.kt"])
            result = subprocess.run(
                [sys.executable, str(script), "--client", "codebuddy"],
                input=json.dumps(payload),
                capture_output=True,
                text=True,
                cwd=cwd,
                env=_hook_env(home),
                check=False,
            )
            response = json.loads(result.stdout)

        self.assertEqual(2, result.returncode)
        self.assertFalse(response["continue"])
        self.assertIn("stopReason", response)
        self.assertIn("STOP GATE", response["stopReason"])
        self.assertIn("HookStop.kt", response["stopReason"])
        self.assertEqual("", result.stderr)

    def test_stop_hook_emits_codebuddy_stderr_on_first_block_for_ide(self):
        script = Path(__file__).resolve().parent.parent / "stop.py"
        session_id = "session-stop-codebuddy-ide"
        payload = {"session": {"id": session_id}, "client": "CodeBuddyIDE"}
        with tempfile.TemporaryDirectory() as home, tempfile.TemporaryDirectory() as cwd:
            state_file = _state_file(home, cwd, session_id)
            state_file.parent.mkdir(parents=True, exist_ok=True)
            state_file.write_text(json.dumps({"sessionWriteSeen": True}), encoding="utf-8")
            _write_fake_jugg_cli(home, total=1, files=["/repo/app/src/main/java/com/example/HookStop.kt"])
            result = subprocess.run(
                [sys.executable, str(script), "--client", "codebuddy"],
                input=json.dumps(payload),
                capture_output=True,
                text=True,
                cwd=cwd,
                env=_hook_env(home),
                check=False,
            )

        self.assertEqual(2, result.returncode)
        self.assertIn("STOP GATE", result.stderr)

    def test_stop_hook_emits_codebuddy_system_message_on_repeated_stop(self):
        script = Path(__file__).resolve().parent.parent / "stop.py"
        session_id = "session-stop-codebuddy-repeat"
        payload = {"session": {"id": session_id}}
        with tempfile.TemporaryDirectory() as home, tempfile.TemporaryDirectory() as cwd:
            state_file = _state_file(home, cwd, session_id)
            state_file.parent.mkdir(parents=True, exist_ok=True)
            state_file.write_text(
                json.dumps({"sessionWriteSeen": True, "stopBlockCount": 1}),
                encoding="utf-8",
            )
            _write_fake_jugg_cli(home, total=1)
            result = subprocess.run(
                [sys.executable, str(script), "--client", "codebuddy"],
                input=json.dumps(payload),
                capture_output=True,
                text=True,
                cwd=cwd,
                env=_hook_env(home),
                check=False,
            )
            response = json.loads(result.stdout)

        self.assertEqual(0, result.returncode)
        self.assertEqual("", result.stderr)
        self.assertTrue(response["continue"])
        self.assertIn("systemMessage", response)
        self.assertIn("allowing session stop after a repeated stop attempt", response["systemMessage"])

    def test_stop_hook_uses_cursor_followup_for_first_block(self):
        script = Path(__file__).resolve().parent.parent / "stop.py"
        session_id = "session-stop-cursor"
        payload = {"session": {"id": session_id}}
        with tempfile.TemporaryDirectory() as home, tempfile.TemporaryDirectory() as cwd:
            state_file = _state_file(home, cwd, session_id)
            state_file.parent.mkdir(parents=True, exist_ok=True)
            state_file.write_text(json.dumps({"sessionWriteSeen": True}), encoding="utf-8")
            _write_fake_jugg_cli(home, total=1, files=["/repo/app/src/main/java/com/example/HookStop.kt"])
            result = subprocess.run(
                [sys.executable, str(script), "--client", "cursor"],
                input=json.dumps(payload),
                capture_output=True,
                text=True,
                cwd=cwd,
                env=_hook_env(home),
                check=False,
            )
            response = json.loads(result.stdout)

        self.assertEqual(0, result.returncode)
        self.assertEqual("", result.stderr)
        self.assertIn("followup_message", response)
        self.assertIn("STOP GATE", response["followup_message"])
        self.assertIn("HookStop.kt", response["followup_message"])

    def test_stop_hook_silently_allows_repeated_cursor_stop(self):
        script = Path(__file__).resolve().parent.parent / "stop.py"
        session_id = "session-stop-cursor-repeat"
        payload = {"session": {"id": session_id}}
        with tempfile.TemporaryDirectory() as home, tempfile.TemporaryDirectory() as cwd:
            state_file = _state_file(home, cwd, session_id)
            state_file.parent.mkdir(parents=True, exist_ok=True)
            state_file.write_text(json.dumps({"sessionWriteSeen": True, "stopBlockCount": 1}), encoding="utf-8")
            _write_fake_jugg_cli(home, total=1)
            result = subprocess.run(
                [sys.executable, str(script), "--client", "cursor"],
                input=json.dumps(payload),
                capture_output=True,
                text=True,
                cwd=cwd,
                env=_hook_env(home),
                check=False,
            )

        self.assertEqual(0, result.returncode)
        self.assertEqual("{}", result.stdout.strip())
        self.assertEqual("", result.stderr)

    def test_stop_hook_allows_pending_files_without_session_write(self):
        script = Path(__file__).resolve().parent.parent / "stop.py"
        session_id = "session-stop-pull"
        payload = {"session": {"id": session_id}}
        with tempfile.TemporaryDirectory() as home, tempfile.TemporaryDirectory() as cwd:
            _write_fake_jugg_cli(home, total=2)
            result = subprocess.run(
                [sys.executable, str(script)],
                input=json.dumps(payload),
                capture_output=True,
                text=True,
                cwd=cwd,
                env=_hook_env(home),
                check=False,
            )

        self.assertEqual(0, result.returncode)
        self.assertEqual("", result.stderr)

    def test_stop_hook_allows_pending_files_after_session_write_was_verified(self):
        script = Path(__file__).resolve().parent.parent / "stop.py"
        session_id = "session-stop-verified-pending"
        payload = {"session": {"id": session_id}}
        with tempfile.TemporaryDirectory() as home, tempfile.TemporaryDirectory() as cwd:
            state_file = _state_file(home, cwd, session_id)
            state_file.parent.mkdir(parents=True, exist_ok=True)
            state_file.write_text(
                json.dumps({"sessionWriteSeen": True, "lastWriteTimeMs": 1778668800000}),
                encoding="utf-8",
            )
            _write_fake_jugg_cli(home, total=1, last_compile_time="2026-05-13 19:15:03")
            result = subprocess.run(
                [sys.executable, str(script)],
                input=json.dumps(payload),
                capture_output=True,
                text=True,
                cwd=cwd,
                env=_hook_env(home),
                check=False,
            )

        self.assertEqual(0, result.returncode)
        self.assertEqual("", result.stderr)

    def test_stop_hook_resets_count_when_no_pending_files(self):
        script = Path(__file__).resolve().parent.parent / "stop.py"
        session_id = "session-stop-2"
        payload = {"session": {"id": session_id}}
        with tempfile.TemporaryDirectory() as home, tempfile.TemporaryDirectory() as cwd:
            state_file = _state_file(home, cwd, session_id)
            state_file.parent.mkdir(parents=True, exist_ok=True)
            state_file.write_text(json.dumps({"stopBlockCount": 1}), encoding="utf-8")
            _write_fake_jugg_cli(home, total=0)
            result = subprocess.run(
                [sys.executable, str(script)],
                input=json.dumps(payload),
                capture_output=True,
                text=True,
                cwd=cwd,
                env=_hook_env(home),
                check=False,
            )
            state = json.loads(state_file.read_text(encoding="utf-8"))

        self.assertEqual(0, result.returncode)
        self.assertEqual(0, state.get("stopBlockCount"))

    def test_stop_hook_first_block_includes_modified_file_names(self):
        script = Path(__file__).resolve().parent.parent / "stop.py"
        session_id = "session-stop-3"
        payload = {"session": {"id": session_id}}
        files = [
            "/repo/hook_benchmark_scratch/app/src/main/java/com/example/StopHookTrigger.kt",
            "/repo/hook_benchmark_scratch/app/src/main/java/com/example/Another.kt",
        ]
        with tempfile.TemporaryDirectory() as home, tempfile.TemporaryDirectory() as cwd:
            state_file = _state_file(home, cwd, session_id)
            state_file.parent.mkdir(parents=True, exist_ok=True)
            state_file.write_text(json.dumps({"sessionWriteSeen": True}), encoding="utf-8")
            _write_fake_jugg_cli(home, total=2, files=files)
            result = subprocess.run(
                [sys.executable, str(script)],
                input=json.dumps(payload),
                capture_output=True,
                text=True,
                cwd=cwd,
                env=_hook_env(home),
                check=False,
            )

        self.assertEqual(2, result.returncode)
        self.assertIn("pendingModifiedFiles: StopHookTrigger.kt, Another.kt", result.stderr)

    def test_stop_hook_allows_when_pending_file_name_does_not_match_recorded_write(self):
        script = Path(__file__).resolve().parent.parent / "stop.py"
        session_id = "session-stop-name-mismatch"
        payload = {"session": {"id": session_id}}
        with tempfile.TemporaryDirectory() as home, tempfile.TemporaryDirectory() as cwd:
            state_file = _state_file(home, cwd, session_id)
            state_file.parent.mkdir(parents=True, exist_ok=True)
            state_file.write_text(
                json.dumps(
                    {
                        "sessionWriteSeen": True,
                        SESSION_WRITE_FILE_NAMES_KEY: ["HookEdit.kt"],
                    }
                ),
                encoding="utf-8",
            )
            _write_fake_jugg_cli(home, total=1, files=["app/src/main/java/com/example/Another.kt"])
            result = subprocess.run(
                [sys.executable, str(script)],
                input=json.dumps(payload),
                capture_output=True,
                text=True,
                cwd=cwd,
                env=_hook_env(home),
                check=False,
            )

        self.assertEqual(0, result.returncode)
        self.assertEqual("", result.stderr)

    def test_stop_hook_blocks_when_pending_file_name_matches_recorded_write(self):
        script = Path(__file__).resolve().parent.parent / "stop.py"
        session_id = "session-stop-name-match"
        payload = {"session": {"id": session_id}}
        with tempfile.TemporaryDirectory() as home, tempfile.TemporaryDirectory() as cwd:
            state_file = _state_file(home, cwd, session_id)
            state_file.parent.mkdir(parents=True, exist_ok=True)
            state_file.write_text(
                json.dumps(
                    {
                        "sessionWriteSeen": True,
                        SESSION_WRITE_FILE_NAMES_KEY: ["HookEdit.kt"],
                    }
                ),
                encoding="utf-8",
            )
            _write_fake_jugg_cli(home, total=1, files=["/repo/app/src/main/java/com/example/HookEdit.kt"])
            result = subprocess.run(
                [sys.executable, str(script)],
                input=json.dumps(payload),
                capture_output=True,
                text=True,
                cwd=cwd,
                env=_hook_env(home),
                check=False,
            )

        self.assertEqual(2, result.returncode)
        self.assertIn("STOP GATE", result.stderr)

    def test_stop_hook_allows_when_recorded_write_is_outside_project(self):
        script = Path(__file__).resolve().parent.parent / "stop.py"
        session_id = "session-stop-outside-project"
        payload = {"session": {"id": session_id}}
        with tempfile.TemporaryDirectory() as home, tempfile.TemporaryDirectory() as project_dir:
            with tempfile.TemporaryDirectory() as outside_dir:
                outside_file = (Path(outside_dir) / "Outside.kt").resolve()
                state_file = _state_file(home, project_dir, session_id)
                state_file.parent.mkdir(parents=True, exist_ok=True)
                state_file.write_text(
                    json.dumps(
                        {
                            "sessionWriteSeen": True,
                            "sessionWriteFiles": [str(outside_file)],
                            "lastWriteTimeMs": 4102444800000,
                        }
                    ),
                    encoding="utf-8",
                )
                _write_fake_jugg_cli(
                    home,
                    total=1,
                    files=["app/src/main/java/com/example/Old.kt"],
                )
                result = subprocess.run(
                    [sys.executable, str(script), "--client", "claude"],
                    input=json.dumps(payload),
                    capture_output=True,
                    text=True,
                    cwd=project_dir,
                    env=_hook_env(home),
                    check=False,
                )

        self.assertEqual(0, result.returncode)
        self.assertEqual("", result.stderr)

    def test_stop_hook_allows_when_in_project_recorded_write_path_is_not_pending(self):
        script = Path(__file__).resolve().parent.parent / "stop.py"
        session_id = "session-stop-path-mismatch"
        payload = {"session": {"id": session_id}}
        with tempfile.TemporaryDirectory() as home, tempfile.TemporaryDirectory() as project_dir:
            recorded_file = (Path(project_dir) / "scratch" / "Tmp.kt").resolve()
            state_file = _state_file(home, project_dir, session_id)
            state_file.parent.mkdir(parents=True, exist_ok=True)
            state_file.write_text(
                json.dumps(
                    {
                        "sessionWriteSeen": True,
                        "sessionWriteFiles": [str(recorded_file)],
                        "lastWriteTimeMs": 4102444800000,
                    }
                ),
                encoding="utf-8",
            )
            _write_fake_jugg_cli(
                home,
                total=1,
                files=["app/src/main/java/com/example/Old.kt"],
            )
            result = subprocess.run(
                [sys.executable, str(script), "--client", "claude"],
                input=json.dumps(payload),
                capture_output=True,
                text=True,
                cwd=project_dir,
                env=_hook_env(home),
                check=False,
            )

        self.assertEqual(0, result.returncode)
        self.assertEqual("", result.stderr)

    def test_stop_hook_summary_excludes_projects_without_matching_session_writes(self):
        script = Path(__file__).resolve().parent.parent / "stop.py"
        session_id = "session-stop-multi-project-filter"
        payload = {"session": {"id": session_id}}
        with tempfile.TemporaryDirectory() as home, tempfile.TemporaryDirectory() as workspace:
            workspace_path = Path(workspace).resolve()
            project_a = workspace_path / "app_a"
            project_b = workspace_path / "app_b"
            project_a.mkdir()
            project_b.mkdir()
            edited_a = project_a / "src" / "EditedA.kt"
            jugg_bin = Path(home) / ".jugg" / "bin"
            jugg_bin.mkdir(parents=True, exist_ok=True)
            jugg_cli = jugg_bin / "jugg.py"
            jugg_cli.write_text(
                "#!/usr/bin/env python3\n"
                "import json, os\n"
                f"files = ['src/EditedA.kt'] if os.getcwd() == {str(project_a)!r} else ['src/UnrelatedB.kt']\n"
                "print(json.dumps({\n"
                "    'status': 'OK',\n"
                "    'data': {\n"
                "        'hasDevice': True,\n"
                "        'needFallback': False,\n"
                "        'hasBeenFullCompiled': True,\n"
                "        'pendingModifiedFiles': {'total': 1},\n"
                "        'files': files,\n"
                "        'lastCompileTime': '',\n"
                "    },\n"
                "}))\n",
                encoding="utf-8",
            )
            jugg_cli.chmod(0o755)
            state_file = _state_file(home, str(workspace_path), session_id)
            state_file.parent.mkdir(parents=True, exist_ok=True)
            state_file.write_text(
                json.dumps(
                    {
                        "sessionWriteSeen": True,
                        "projectCwds": [str(project_a), str(project_b)],
                        "sessionWriteFiles": [str(edited_a)],
                        "lastWriteTimeMs": 4102444800000,
                    }
                ),
                encoding="utf-8",
            )
            result = subprocess.run(
                [sys.executable, str(script), "--client", "claude"],
                input=json.dumps(payload),
                capture_output=True,
                text=True,
                cwd=str(workspace_path),
                env=_hook_env(home),
                check=False,
            )

        self.assertEqual(2, result.returncode)
        self.assertIn("STOP GATE", result.stderr)
        self.assertIn("EditedA.kt", result.stderr)
        self.assertNotIn("UnrelatedB.kt", result.stderr)




class CursorImportedHooksTest(unittest.TestCase):
    def run_hook(self, home, cwd, script, client, payload):
        return subprocess.run(
            [sys.executable, str(Path(__file__).resolve().parent.parent / script), "--client", client],
            input=json.dumps(payload), capture_output=True, text=True, cwd=cwd,
            env={**_hook_env(home), "JUGG_HOOK_DEBUG_LOG": str(Path(home) / "hook.log")},
        )

    def test_imported_command_uses_cursor_json_without_native_hooks(self):
        with tempfile.TemporaryDirectory() as home:
            result = self.run_hook(home, home, "command.py", "claude", {
                "cursor_version": "3.20", "session_id": "imported",
                "tool_input": {"command": "echo test"},
            })
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual({}, json.loads(result.stdout))

    def test_native_edit_owns_state_when_both_channels_are_configured(self):
        with tempfile.TemporaryDirectory() as home:
            root = Path(home)
            cursor = root / ".cursor"
            cursor.mkdir()
            script = root / ".jugg/skills/hooks/edit.py"
            script.parent.mkdir(parents=True)
            script.touch()
            (cursor / "hooks.json").write_text(json.dumps({"hooks": {"afterFileEdit": [{
                "command": f'python3 "{script}" --client cursor', "matcher": "Write",
            }]}}))
            payload = {"cursor_version": "3.20", "session_id": "both", "tool_input": {"file_path": "/repo/App.kt"}}
            result = self.run_hook(home, home, "edit.py", "claude", payload)
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual({}, json.loads(result.stdout))
            self.assertFalse(list((script.parent / ".state").glob("*.json")))
            payload["file_path"] = "/repo/App.kt"
            native = self.run_hook(home, str(cursor), "edit.py", "cursor", payload)
            self.assertEqual(0, native.returncode, native.stderr)
            states = list((script.parent / ".state").glob("*.json"))
            self.assertEqual(1, len(states))
            self.assertTrue(json.loads(states[0].read_text())["sessionWriteSeen"])

    def test_imported_edit_records_android_write_without_native_hooks(self):
        with tempfile.TemporaryDirectory() as home:
            result = self.run_hook(home, home, "edit.py", "claude", {
                "cursor_version": "3.20", "session_id": "imported-edit",
                "tool_input": {"file_path": "/repo/App.kt"},
            })
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual({}, json.loads(result.stdout))
            states = list((Path(home) / ".jugg/skills/hooks/.state").glob("*.json"))
            self.assertEqual(1, len(states))
            self.assertTrue(json.loads(states[0].read_text())["sessionWriteSeen"])


    def test_imported_hooks_skip_only_the_matching_native_event(self):
        events = {"start.py": "beforeSubmitPrompt", "edit.py": "afterFileEdit",
                  "command.py": "beforeShellExecution", "stop.py": "stop"}
        for script_name, event in events.items():
            with self.subTest(script=script_name), tempfile.TemporaryDirectory() as home:
                root = Path(home)
                cursor = root / ".cursor"
                cursor.mkdir()
                script = root / ".jugg/skills/hooks" / script_name
                script.parent.mkdir(parents=True)
                script.touch()
                (cursor / "hooks.json").write_text(json.dumps({"hooks": {event: [{
                    "command": f'python3 "{script}" --client cursor', "matcher": "*",
                }]}}))
                state = _state_file(home, str(cursor), "owned-event")
                state.parent.mkdir()
                state.write_text(json.dumps({"sessionWriteSeen": True, "stopBlockCount": 1}))
                before = state.read_bytes()
                result = self.run_hook(home, home, script_name, "claude", {
                    "cursor_version": "3.20", "session_id": "owned-event",
                    "tool_input": {"file_path": "/repo/App.kt", "command": "./gradlew assemble"},
                })
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual({}, json.loads(result.stdout))
                self.assertEqual(before, state.read_bytes())
                self.assertEqual([state], list(state.parent.glob("*.json")))

    def test_invalid_or_unrelated_native_config_preserves_imported_edit(self):
        for config in ["{", '{"hooks": null}', '{"hooks":{"stop":[]}}',
                       '{"hooks":{"afterFileEdit":[{"command":"echo --client cursor"}]}}']:
            with self.subTest(config=config), tempfile.TemporaryDirectory() as home:
                cursor = Path(home) / ".cursor"
                cursor.mkdir()
                (cursor / "hooks.json").write_text(config)
                result = self.run_hook(home, home, "edit.py", "claude", {
                    "cursor_version": "3.20", "session_id": "fallback",
                    "tool_input": {"file_path": "/repo/App.kt"},
                })
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual({}, json.loads(result.stdout))
                state = _state_file(home, str(cursor), "fallback")
                self.assertTrue(json.loads(state.read_text())["sessionWriteSeen"])

    def test_imported_stop_resolves_project_and_reminds_only_once(self):
        with tempfile.TemporaryDirectory() as home, tempfile.TemporaryDirectory() as project:
            cursor = Path(home) / ".cursor"
            cursor.mkdir()
            Path(project, "settings.gradle").touch()
            _write_fake_jugg_cli(home, total=1, files=[project + "/App.kt"],
                                 expected_cwd=str(Path(project).resolve()))
            payload = {"cursor_version": "3.20", "session_id": "imported-stop",
                       "workspace_roots": [project], "tool_input": {"file_path": project + "/App.kt"}}
            edit = self.run_hook(home, home, "edit.py", "claude", payload)
            self.assertEqual(0, edit.returncode, edit.stderr)
            command_payload = {**payload, "tool_input": {"command": "./gradlew assembleDebug"}}
            denied = self.run_hook(home, home, "command.py", "claude", command_payload)
            self.assertEqual(0, denied.returncode, denied.stderr)
            self.assertEqual("deny", json.loads(denied.stdout)["permission"])
            allowed = self.run_hook(home, home, "command.py", "claude", command_payload)
            self.assertEqual("allow", json.loads(allowed.stdout)["permission"])
            first = self.run_hook(home, home, "stop.py", "claude", payload)
            self.assertEqual(0, first.returncode, first.stderr)
            self.assertIn("followup_message", json.loads(first.stdout))
            second = self.run_hook(home, home, "stop.py", "claude", payload)
            self.assertEqual({}, json.loads(second.stdout))
            start = self.run_hook(home, home, "start.py", "claude", payload)
            self.assertEqual({}, json.loads(start.stdout))
            state = _state_file(home, str(cursor), "imported-stop")
            self.assertNotIn("sessionWriteSeen", json.loads(state.read_text()))


if __name__ == "__main__":
    unittest.main()
