"""Tests for subcommand argument parsing and local CLI control commands."""

import contextlib
import io
import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

# Ensure modules are importable
sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "scripts", "py"))


class StopCommandTest(unittest.TestCase):

    def setUp(self):
        from cmd import cmd_stop
        self.command = cmd_stop
        self.original_runtime_type = cmd_stop.jugglib.runtime_type_override
        self.original_json_mode = cmd_stop.jugglib.json_mode

    def tearDown(self):
        self.command.jugglib.runtime_type_override = self.original_runtime_type
        self.command.jugglib.json_mode = self.original_json_mode

    def test_invokes_launcher_without_resolving_runtime(self):
        with tempfile.TemporaryDirectory() as temp:
            launcher = Path(temp, "jugg-standalone")
            launcher.touch()
            completed = subprocess.CompletedProcess([], 0, "Stopped all Jugg standalone runtimes.\n", "")
            output = io.StringIO()

            with patch.object(self.command.jugglib, "_standalone_launcher_path", return_value=launcher), \
                 patch.object(self.command.jugglib, "resolve_port", side_effect=AssertionError("must not resolve Runtime")), \
                 patch.object(self.command.subprocess, "run", return_value=completed) as run, \
                 contextlib.redirect_stdout(output):
                self.command.cmd_stop([])

            self.assertEqual([str(launcher), "--stop-all"], run.call_args[0][0])
            self.assertIn("Stopped all Jugg standalone runtimes.", output.getvalue())

    def test_windows_batch_launcher_uses_cmd_s_outer_quoting(self):
        with tempfile.TemporaryDirectory() as temp:
            launcher_dir = Path(temp) / "Program Files (x86)" / "Jugg & Tools"
            launcher_dir.mkdir(parents=True)
            launcher = launcher_dir / "jugg-standalone.bat"
            launcher.write_text("@echo off\n")
            completed = subprocess.CompletedProcess([], 0, "Stopped all Jugg standalone runtimes.\n", "")
            output = io.StringIO()

            with patch.object(self.command.jugglib, "_standalone_launcher_path", return_value=launcher), \
                 patch.object(self.command.jugglib.sys, "platform", "win32"), \
                 patch.object(self.command.subprocess, "run", return_value=completed) as run, \
                 contextlib.redirect_stdout(output):
                self.command.cmd_stop([])

            command = run.call_args[0][0]
            self.assertIsInstance(command, str)
            self.assertEqual(f'cmd /d /s /c ""{launcher}" --stop-all"', command)
            self.assertFalse(run.call_args[1].get("shell", False))

    def test_windows_batch_launcher_quotes_unspaced_metacharacters(self):
        with tempfile.TemporaryDirectory() as temp:
            launcher_dir = Path(temp) / "A&B"
            launcher_dir.mkdir(parents=True)
            launcher = launcher_dir / "jugg-standalone.cmd"
            launcher.write_text("@echo off\n")
            completed = subprocess.CompletedProcess([], 0, "Stopped all Jugg standalone runtimes.\n", "")
            output = io.StringIO()

            with patch.object(self.command.jugglib, "_standalone_launcher_path", return_value=launcher), \
                 patch.object(self.command.jugglib.sys, "platform", "win32"), \
                 patch.object(self.command.subprocess, "run", return_value=completed) as run, \
                 contextlib.redirect_stdout(output):
                self.command.cmd_stop([])

            command = run.call_args[0][0]
            self.assertIsInstance(command, str)
            self.assertEqual(f'cmd /d /s /c ""{launcher}" --stop-all"', command)
            self.assertFalse(run.call_args[1].get("shell", False))

    def test_rejects_idea_runtime(self):
        self.command.jugglib.runtime_type_override = "idea"
        error = io.StringIO()

        with contextlib.redirect_stderr(error), self.assertRaises(SystemExit) as raised:
            self.command.cmd_stop([])

        self.assertEqual(1, raised.exception.code)
        self.assertIn("only available for the standalone Runtime", error.getvalue())

    def test_launcher_failure_is_reported(self):
        with tempfile.TemporaryDirectory() as temp:
            launcher = Path(temp, "jugg-standalone")
            launcher.touch()
            completed = subprocess.CompletedProcess([], 7, "", "Unable to stop runtime.\n")
            error = io.StringIO()

            with patch.object(self.command.jugglib, "_standalone_launcher_path", return_value=launcher), \
                 patch.object(self.command.subprocess, "run", return_value=completed), \
                 contextlib.redirect_stderr(error), self.assertRaises(SystemExit) as raised:
                self.command.cmd_stop([])

            self.assertEqual(1, raised.exception.code)
            self.assertIn("Unable to stop runtime.", error.getvalue())

    def test_json_failure_prefers_bootstrap_error_over_launcher_output(self):
        with tempfile.TemporaryDirectory() as temp:
            launcher = Path(temp, "jugg-standalone")
            launcher.touch()
            completed = subprocess.CompletedProcess(
                [],
                1,
                "Jugg standalone max open files: 65536\n",
                "IllegalStateException: Failed to stop standalone Runtime processes: [123]\n",
            )
            output = io.StringIO()
            self.command.jugglib.json_mode = True

            with patch.object(self.command.jugglib, "_standalone_launcher_path", return_value=launcher), \
                 patch.object(self.command.subprocess, "run", return_value=completed), \
                 contextlib.redirect_stdout(output), self.assertRaises(SystemExit):
                self.command.cmd_stop([])

            result = json.loads(output.getvalue())
            self.assertEqual("ERROR", result["status"])
            self.assertIn("Failed to stop standalone Runtime processes", result["message"])
            self.assertNotIn("max open files", result["message"])


class TapBuildParamsTest(unittest.TestCase):

    def setUp(self):
        from cmd.cmd_tap import build_params
        self.build = build_params

    def test_text_selector(self):
        result = self.build(["--text", "Login"])
        self.assertEqual(result["action"], "tap")
        self.assertEqual(result["text"], "Login")

    def test_coordinate_mode(self):
        for unit in ("dp", "px"):
            with self.subTest(unit=unit):
                result = self.build(["--x", "540", "--y", "960", "--unit", unit])
                self.assertEqual(result["action"], "tap")
                self.assertEqual(result["x"], 540.0)
                self.assertEqual(result["y"], 960.0)
                self.assertEqual(result["unit"], unit)

    def test_coordinate_mode_without_unit_fails(self):
        error = io.StringIO()
        with contextlib.redirect_stderr(error), self.assertRaises(SystemExit) as raised:
            self.build(["--x", "540", "--y", "960"])
        self.assertEqual(1, raised.exception.code)
        self.assertIn("Absolute coordinates require --unit dp or px", error.getvalue())

    def test_coordinate_mode_invalid_unit_fails(self):
        error = io.StringIO()
        with contextlib.redirect_stderr(error), self.assertRaises(SystemExit) as raised:
            self.build(["--x", "540", "--y", "960", "--unit", "sp"])
        self.assertEqual(1, raised.exception.code)
        self.assertIn("Absolute coordinates require --unit dp or px", error.getvalue())

    def test_unit_without_absolute_coords_fails(self):
        for args in (
            ["--text", "Login", "--unit", "dp"],
            ["--xPercent", "50", "--yPercent", "80", "--unit", "px"],
        ):
            with self.subTest(args=args):
                error = io.StringIO()
                with contextlib.redirect_stderr(error), self.assertRaises(SystemExit) as raised:
                    self.build(args)
                self.assertEqual(1, raised.exception.code)
                self.assertIn("--unit requires absolute --x and --y coordinates", error.getvalue())

    def test_percent_mode(self):
        result = self.build(["--xPercent", "50", "--yPercent", "80"])
        self.assertEqual(result["xPercent"], 50.0)
        self.assertEqual(result["yPercent"], 80.0)

    def test_swipe_without_end_coords_fails(self):
        error = io.StringIO()
        with contextlib.redirect_stderr(error), self.assertRaises(SystemExit) as raised:
            self.build(["--x", "540", "--y", "960", "--unit", "px", "--action", "swipe"])
        self.assertEqual(1, raised.exception.code)
        self.assertIn("swipe requires --endX and --endY", error.getvalue())

    def test_swipe_with_full_coords(self):
        result = self.build([
            "--x", "540", "--y", "960", "--unit", "px",
            "--endX", "540", "--endY", "200",
            "--action", "swipe",
        ])
        self.assertEqual(result["action"], "swipe")
        self.assertEqual(result["x"], 540.0)
        self.assertEqual(result["y"], 960.0)
        self.assertEqual(result["unit"], "px")
        self.assertEqual(result["endX"], 540.0)
        self.assertEqual(result["endY"], 200.0)

    def test_no_selector_fails(self):
        with self.assertRaises(SystemExit):
            self.build([])

    def test_missing_x_value_fails(self):
        with self.assertRaises(SystemExit):
            self.build(["--x"])


class ViewLocateBuildParamsTest(unittest.TestCase):

    def setUp(self):
        from cmd.cmd_view_locate import build_params
        self.build = build_params

    def test_no_selector_fails(self):
        with self.assertRaises(SystemExit):
            self.build([])

    def test_missing_text_value_fails(self):
        with self.assertRaises(SystemExit):
            self.build(["--text"])

    def test_text_selector(self):
        result = self.build(["--text", "Avatar"])
        self.assertEqual(result["target"]["text"], "Avatar")

    def test_id_selector(self):
        result = self.build(["--resourceId", "btn_login"])
        self.assertEqual(result["target"]["resourceId"], "btn_login")

    def test_combined_selector_and_budget(self):
        result = self.build([
            "--text", "Avatar",
            "--resourceId", "avatar",
            "--className", "com.example.AvatarView",
            "--visibleOnly", "false",
            "--maxResults", "3",
        ])
        self.assertEqual(result["target"]["text"], "Avatar")
        self.assertEqual(result["target"]["resourceId"], "avatar")
        self.assertEqual(result["target"]["className"], "com.example.AvatarView")
        self.assertFalse(result["visibleOnly"])
        self.assertEqual(result["maxResults"], 3)

    def test_invalid_max_results_fails(self):
        with self.assertRaises(SystemExit):
            self.build(["--text", "Avatar", "--maxResults", "101"])


class ViewInspectBuildParamsTest(unittest.TestCase):

    def setUp(self):
        from cmd.cmd_view_inspect import build_params
        self.build = build_params

    def test_no_selector_fails(self):
        with self.assertRaises(SystemExit):
            self.build([])

    def test_missing_text_value_fails(self):
        with self.assertRaises(SystemExit):
            self.build(["--text"])

    def test_no_expression_fails(self):
        with self.assertRaises(SystemExit):
            self.build(["--text", "Label"])

    def test_text_with_expressions(self):
        result = self.build(["--text", "Label", "getTextSize()", "isEnabled()"])
        self.assertEqual(result["target"]["text"], "Label")
        self.assertIn("getTextSize()", result["expressions"])
        self.assertIn("isEnabled()", result["expressions"])


class LayoutDumpBuildParamsTest(unittest.TestCase):

    def setUp(self):
        from cmd.cmd_layout_dump import build_params
        self.build = build_params

    def test_no_flags(self):
        result = self.build([])
        self.assertEqual(result, {})

    def test_modes(self):
        for mode in ("interaction", "ui"):
            self.assertEqual(self.build(["--mode", mode]), {"mode": mode})

    def test_invalid_mode_fails(self):
        with self.assertRaises(SystemExit):
            self.build(["--mode", "unknown"])

    def test_missing_mode_fails(self):
        with self.assertRaises(SystemExit):
            self.build(["--mode"])

    def test_root_flag(self):
        result = self.build(["--rootLayout", "my_root_id"])
        self.assertEqual(result["rootLayout"], "my_root_id")

    def test_include_gone(self):
        result = self.build(["--includeGone"])
        self.assertTrue(result["includeGone"])

    def test_all_windows(self):
        result = self.build(["--allWindows"])
        self.assertTrue(result["allWindows"])


class RemoteCommandBuildParamsTest(unittest.TestCase):

    def setUp(self):
        from cmd.cmd_remote_command import build_params
        self.build = build_params

    def test_missing_command_or_reason_fails(self):
        with self.assertRaises(SystemExit):
            self.build([])
        with self.assertRaises(SystemExit):
            self.build(["--command", "ls -la"])
        with self.assertRaises(SystemExit):
            self.build(["--reason", "inspect workspace"])

    def test_command_and_reason(self):
        result = self.build(["--command", "git status", "--reason", "investigating build"])
        self.assertEqual(result, {"command": "git status", "reason": "investigating build"})

    def test_cmd_alias_confirm_and_timeout(self):
        result = self.build([
            "--cmd", "ls -la",
            "--reason", "inspect outputs",
            "--confirm", "true",
            "--timeoutSeconds", "45",
        ])
        self.assertEqual(result, {
            "command": "ls -la",
            "reason": "inspect outputs",
            "confirm": True,
            "timeoutSeconds": 45,
        })

    def test_invalid_confirm_or_timeout_fails(self):
        with self.assertRaises(SystemExit):
            self.build(["--command", "pwd", "--reason", "check", "--confirm", "yes"])
        with self.assertRaises(SystemExit):
            self.build(["--command", "pwd", "--reason", "check", "--timeoutSeconds", "abc"])

    def test_confirmation_required_output_and_exit_code(self):
        import io
        from unittest import mock
        import jugglib
        from cmd.cmd_remote_command import cmd_remote_command

        response = {
            "result": {
                "structuredContent": {
                    "status": "ERROR",
                    "errorCode": "CONFIRMATION_REQUIRED",
                    "message": "remote-command requires explicit user authorization",
                    "data": {
                        "target": "dev@10.0.0.2:22",
                        "remoteProjectPath": "/workspace/demo",
                        "command": "git status",
                        "reason": "inspect",
                        "confirmation": {
                            "title": "Confirm remote command execution",
                            "message": "Approval required",
                            "confirmLabel": "Run remote command",
                            "cancelLabel": "Cancel",
                        },
                    },
                    "artifacts": [],
                }
            }
        }
        stderr_buf = io.StringIO()
        with mock.patch.object(jugglib, "json_mode", False), \
             mock.patch.object(jugglib, "resolve_project_dir", return_value="/tmp/demo"), \
             mock.patch.object(jugglib, "resolve_port", return_value=12320), \
             mock.patch.object(jugglib, "raw_call", return_value=response), \
             mock.patch("sys.stderr", stderr_buf):
            with self.assertRaises(SystemExit) as ctx:
                cmd_remote_command(["--command", "git status", "--reason", "inspect"])
        self.assertEqual(ctx.exception.code, 1)
        err_text = stderr_buf.getvalue()
        self.assertIn("Confirm remote command execution", err_text)
        self.assertIn("dev@10.0.0.2:22", err_text)
        self.assertIn("--confirm true", err_text)

    def test_json_mode_ok_and_error_exit_codes(self):
        import io
        import json
        from unittest import mock
        import jugglib
        from cmd.cmd_remote_command import cmd_remote_command

        ok_resp = {
            "result": {
                "structuredContent": {
                    "status": "OK",
                    "message": "remote-command executed successfully (exit code 0).",
                    "data": {"exitCode": 0, "target": "dev@10.0.0.2:22", "remoteProjectPath": "/workspace/demo"},
                    "artifacts": [],
                }
            }
        }
        stdout_buf = io.StringIO()
        with mock.patch.object(jugglib, "json_mode", True), \
             mock.patch.object(jugglib, "resolve_project_dir", return_value="/tmp/demo"), \
             mock.patch.object(jugglib, "resolve_port", return_value=12320), \
             mock.patch.object(jugglib, "raw_call", return_value=ok_resp), \
             mock.patch("sys.stdout", stdout_buf):
            cmd_remote_command(["--command", "pwd", "--reason", "check", "--confirm", "true"])
        parsed = json.loads(stdout_buf.getvalue())
        self.assertEqual(parsed["status"], "OK")
        self.assertEqual(parsed["data"]["exitCode"], 0)

        err_resp = {
            "result": {
                "structuredContent": {
                    "status": "ERROR",
                    "errorCode": "CONFIRMATION_REQUIRED",
                    "message": "approval needed",
                    "data": {},
                    "artifacts": [],
                }
            }
        }
        stdout_buf = io.StringIO()
        with mock.patch.object(jugglib, "json_mode", True), \
             mock.patch.object(jugglib, "resolve_project_dir", return_value="/tmp/demo"), \
             mock.patch.object(jugglib, "resolve_port", return_value=12320), \
             mock.patch.object(jugglib, "raw_call", return_value=err_resp), \
             mock.patch("sys.stdout", stdout_buf):
            with self.assertRaises(SystemExit) as ctx:
                cmd_remote_command(["--command", "pwd", "--reason", "check"])
        self.assertEqual(ctx.exception.code, 1)
        self.assertEqual(json.loads(stdout_buf.getvalue())["errorCode"], "CONFIRMATION_REQUIRED")

    def test_http_timeout_exceeds_command_timeout_for_default_and_custom_values(self):
        import io
        from unittest import mock
        import jugglib
        from cmd.cmd_remote_command import cmd_remote_command

        ok_resp = {
            "result": {
                "structuredContent": {
                    "status": "OK",
                    "message": "remote-command executed successfully (exit code 0).",
                    "data": {"exitCode": 0},
                    "artifacts": [],
                }
            }
        }
        with mock.patch.object(jugglib, "json_mode", True), \
             mock.patch.object(jugglib, "resolve_project_dir", return_value="/tmp/demo"), \
             mock.patch.object(jugglib, "resolve_port", return_value=12320), \
             mock.patch.object(jugglib, "raw_call", return_value=ok_resp) as mock_raw, \
             mock.patch("sys.stdout", io.StringIO()):
            cmd_remote_command(["--command", "pwd", "--reason", "check", "--confirm", "true"])
            self.assertEqual(mock_raw.call_args[1]["timeout"], 180)

            cmd_remote_command([
                "--command", "sleep 200",
                "--reason", "long check",
                "--confirm", "true",
                "--timeout-seconds", "300",
            ])
            self.assertEqual(mock_raw.call_args[1]["timeout"], 360)

        # Also verify raw_call propagates timeout to http_post for both registered and unregistered standalone projects.
        jugglib.reset_runtime_selection()
        jugglib._selected_project_dir = "/tmp/demo"
        jugglib._selected_project_registered = False
        with mock.patch.object(jugglib, "http_post", return_value=ok_resp) as mock_post:
            jugglib.raw_call(12320, "remote-command", {"projectDir": "/tmp/demo"}, timeout=360)
            self.assertEqual(mock_post.call_args[1]["timeout"], 360)
            jugglib.raw_call(12320, "remote-command", {"projectDir": "/tmp/demo"}, timeout=360)
            self.assertEqual(mock_post.call_args[1]["timeout"], 360)
        jugglib.reset_runtime_selection()


class InstrumentBuildParamsTest(unittest.TestCase):

    def setUp(self):
        from cmd.cmd_instrument import build_params
        self.build = build_params

    def test_empty_args_fails(self):
        with self.assertRaises(SystemExit):
            self.build([])

    def test_source_class_method_runner(self):
        result = self.build([
            "--sourcePath", "library1/src/androidTest/kotlin/com/example/FooTest.kt",
            "--class", "com.example.FooTest",
            "--method", "bar",
            "--runner", "androidx.test.runner.AndroidJUnitRunner",
        ])
        self.assertEqual(result["sourcePath"], "library1/src/androidTest/kotlin/com/example/FooTest.kt")
        self.assertEqual(result["class"], "com.example.FooTest")
        self.assertEqual(result["method"], "bar")
        self.assertEqual(result["runner"], "androidx.test.runner.AndroidJUnitRunner")

    def test_package_and_regex_are_rejected(self):
        with self.assertRaises(SystemExit):
            self.build(["--package", "com.example.pkg"])
        with self.assertRaises(SystemExit):
            self.build(["--testsRegex", "Login.*"])

    def test_legacy_aliases_are_rejected(self):
        with self.assertRaises(SystemExit):
            self.build(["--sourcePath", "FooTest.kt", "--clazz", "com.example.FooTest"])
        with self.assertRaises(SystemExit):
            self.build(["--sourcePath", "FooTest.kt", "--instrumentationRunner", "Runner"])
        with self.assertRaises(SystemExit):
            self.build(["--sourcePath", "FooTest.kt", "-e", "size=large"])
        with self.assertRaises(SystemExit):
            self.build(["--sourcePath", "FooTest.kt", "--e", "size=large"])

    def test_extras_semicolon_pairs(self):
        result = self.build([
            "--sourcePath", "library1/src/androidTest/kotlin/com/example/FooTest.kt",
            "--extras", "size=medium;clearPackageData=true",
        ])
        self.assertEqual(result["extras"]["size"], "medium")
        self.assertEqual(result["extras"]["clearPackageData"], "true")

    def test_missing_extras_value_fails(self):
        with self.assertRaises(SystemExit):
            self.build(["--sourcePath", "FooTest.kt", "--extras"])


class WaitLogsBuildParamsTest(unittest.TestCase):

    def setUp(self):
        from cmd.cmd_wait_logs import build_params
        self.build = build_params

    def test_no_marker_fails(self):
        with self.assertRaises(SystemExit):
            self.build([])

    def test_marker(self):
        result = self.build(["--marker", "DONE"])
        self.assertEqual(result["marker"], "DONE")


class CleanReinstallCommandTest(unittest.TestCase):

    def setUp(self):
        from cmd import cmd_clean_reinstall
        self.command = cmd_clean_reinstall
        self.original_json_mode = cmd_clean_reinstall.jugglib.json_mode

    def tearDown(self):
        self.command.jugglib.json_mode = self.original_json_mode

    def test_polls_running_job_until_terminal_result_and_preserves_log_path(self):
        self.command.jugglib.json_mode = True
        calls = []
        responses = [
            {
                "result": {
                    "structuredContent": {
                        "status": "OK",
                        "message": "The task is still running.",
                        "data": {
                            "accepted": True,
                            "jobId": "job-reinstall-1",
                            "isFinal": False,
                            "status": "running",
                            "logPath": "/tmp/reinstall.log",
                        },
                        "artifacts": [],
                    }
                }
            },
            {
                "result": {
                    "structuredContent": {
                        "status": "OK",
                        "message": "get-compile-status executed successfully.",
                        "data": {
                            "jobId": "job-reinstall-1",
                            "status": "success",
                            "isCompileSuccess": True,
                            "isDeploySuccess": True,
                        },
                        "artifacts": [],
                    }
                }
            },
        ]

        def fake_raw_call(_port, tool, params):
            calls.append((tool, params))
            return responses.pop(0)

        stdout = io.StringIO()
        with patch.object(self.command.jugglib, "resolve_project_dir", return_value="/proj"), \
             patch.object(self.command.jugglib, "resolve_port", return_value=12320), \
             patch.object(self.command.jugglib, "wait_for_compile_idle"), \
             patch.object(self.command.jugglib, "raw_call", side_effect=fake_raw_call), \
             contextlib.redirect_stdout(stdout):
            self.command.cmd_clean_reinstall([])

        self.assertEqual(["clean-reinstall", "get-compile-status"], [tool for tool, _ in calls])
        self.assertEqual("job-reinstall-1", calls[1][1]["jobId"])
        payload = json.loads(stdout.getvalue())
        self.assertEqual("success", payload["data"]["status"])
        self.assertIs(True, payload["data"]["isDeploySuccess"])
        self.assertEqual("/tmp/reinstall.log", payload["data"]["logPath"])


class CacheCommandTest(unittest.TestCase):

    def setUp(self):
        from cmd import cmd_cache
        self.command = cmd_cache
        self.original_json_mode = cmd_cache.jugglib.json_mode

    def tearDown(self):
        self.command.jugglib.json_mode = self.original_json_mode

    def test_build_params_copy_resolves_absolute_source_path(self):
        with tempfile.TemporaryDirectory() as temp:
            params = self.command.build_params(["copy", "--from", temp])
            self.assertEqual("copy", params["action"])
            self.assertEqual(os.path.abspath(temp), params["sourceProjectDir"])

    def test_build_params_save_restore_list_drop(self):
        self.assertEqual({"action": "save"}, self.command.build_params(["save"]))
        self.assertEqual({"action": "save", "name": "before-rebase"}, self.command.build_params(["save", "--name", "before-rebase"]))
        self.assertEqual({"action": "restore"}, self.command.build_params(["restore"]))
        self.assertEqual({"action": "restore", "name": "before-rebase"}, self.command.build_params(["restore", "--name=before-rebase"]))
        self.assertEqual(
            {"action": "restore", "id": "snap_20261217120000_a1b2c3d4"},
            self.command.build_params(["restore", "--id", "snap_20261217120000_a1b2c3d4"]),
        )
        self.assertEqual(
            {"action": "restore", "id": "snap_20261217120000_a1b2c3d4"},
            self.command.build_params(["restore", "--id=snap_20261217120000_a1b2c3d4"]),
        )
        self.assertEqual({"action": "list"}, self.command.build_params(["list"]))
        self.assertEqual({"action": "list", "all": True}, self.command.build_params(["list", "--all"]))
        self.assertEqual(
            {"action": "drop", "id": "snap_20261217120000_a1b2c3d4"},
            self.command.build_params(["drop", "snap_20261217120000_a1b2c3d4"]),
        )

    def test_build_params_rejects_cross_action_and_missing_args(self):
        bad_invocations = [
            [],
            ["unknown"],
            ["copy"],
            ["copy", "--name", "foo"],
            ["save", "--from", "/tmp/a"],
            ["restore", "--all"],
            ["restore", "--name", "foo", "--id", "snap_20261217120000_a1b2c3d4"],
            ["restore", "--name", "--id"],
            ["restore", "--id"],
            ["restore", "--id", "--name", "foo"],
            ["list", "--name", "foo"],
            ["drop"],
            ["drop", "id1", "id2"],
        ]
        for argv in bad_invocations:
            err = io.StringIO()
            with contextlib.redirect_stderr(err), self.assertRaises(SystemExit) as raised:
                self.command.build_params(argv)
            self.assertEqual(2, raised.exception.code, f"expected exit 2 for {argv}")

    def test_cmd_cache_json_output_and_nonzero_on_error(self):
        self.command.jugglib.json_mode = True
        calls = []

        def fake_raw_call(port, tool, params, timeout=None):
            calls.append((port, tool, params, timeout))
            return {
                "result": {
                    "structuredContent": {
                        "status": "ERROR",
                        "message": "Source is busy",
                        "data": {"reason": "sourceBusy"},
                        "errorCode": "INTERNAL_ERROR",
                    }
                }
            }

        stdout = io.StringIO()
        with patch.object(self.command.jugglib, "resolve_project_dir", return_value="/proj/b"), \
             patch.object(self.command.jugglib, "resolve_port", return_value=12320), \
             patch.object(self.command.jugglib, "raw_call", side_effect=fake_raw_call), \
             contextlib.redirect_stdout(stdout), \
             self.assertRaises(SystemExit) as raised:
            self.command.cmd_cache(["copy", "--from", "/proj/a"])

        self.assertEqual(1, raised.exception.code)
        self.assertEqual(1, len(calls))
        self.assertEqual("cache", calls[0][1])
        self.assertEqual("copy", calls[0][2]["action"])
        self.assertEqual("/proj/b", calls[0][2]["projectDir"])
        self.assertEqual(300, calls[0][3])
        payload = json.loads(stdout.getvalue())
        self.assertEqual("sourceBusy", payload["data"]["reason"])

    def test_cmd_cache_copy_prints_run_config_migration_summary_in_text_mode(self):
        self.command.jugglib.json_mode = False

        def fake_raw_call(port, tool, params, timeout=None):
            return {
                "result": {
                    "structuredContent": {
                        "status": "OK",
                        "message": "Copied compilation cache (123ms).",
                        "data": {
                            "outcome": "copied",
                            "runConfigMigrationSummary": "Imported 1 Jugg run configuration from android (selected: jugg:app, Android test enabled).",
                        },
                    }
                }
            }

        stdout = io.StringIO()
        with patch.object(self.command.jugglib, "resolve_project_dir", return_value="/proj/b"), \
             patch.object(self.command.jugglib, "resolve_port", return_value=12320), \
             patch.object(self.command.jugglib, "raw_call", side_effect=fake_raw_call), \
             contextlib.redirect_stdout(stdout):
            self.command.cmd_cache(["copy", "--from", "/proj/a"])

        lines = stdout.getvalue().strip().splitlines()
        self.assertEqual(
            [
                "Imported 1 Jugg run configuration from android (selected: jugg:app, Android test enabled).",
                "Copied compilation cache (123ms).",
            ],
            lines,
        )

    def test_cmd_cache_save_prints_human_readable_evicted_labels_in_text_mode(self):
        self.command.jugglib.json_mode = False

        def fake_raw_call(port, tool, params, timeout=None):
            return {
                "result": {
                    "structuredContent": {
                        "status": "OK",
                        "message": "Saved snapshot snap_new (10 files, 2.0 MiB, 50ms). Removed oldest snapshot: main · :app:assembleProDebug.",
                        "data": {
                            "outcome": "saved",
                            "evictedSnapshotIds": ["snap_old"],
                            "evictedSnapshots": [
                                {"id": "snap_old", "label": "main · :app:assembleProDebug"},
                            ],
                            "remainingProjectSlots": 0,
                            "remainingTotalBytes": 5 * 1024 * 1024 * 1024,
                        },
                    }
                }
            }

        stdout = io.StringIO()
        with patch.object(self.command.jugglib, "resolve_project_dir", return_value="/proj/b"), \
             patch.object(self.command.jugglib, "resolve_port", return_value=12320), \
             patch.object(self.command.jugglib, "raw_call", side_effect=fake_raw_call), \
             contextlib.redirect_stdout(stdout):
            self.command.cmd_cache(["save"])

        output = stdout.getvalue()
        self.assertIn("evicted: snap_old (main · :app:assembleProDebug)", output)
        self.assertIn("remaining quota: 0 project slot(s), 5.00 GiB global", output)

    def test_jugg_py_rejects_serial_and_if_compiling_for_cache(self):
        script_path = Path(__file__).resolve().parent.parent / "scripts" / "jugg.py"
        for extra in (["--serial", "emulator-5554"], ["--if-compiling", "interrupt"]):
            completed = subprocess.run(
                [sys.executable, str(script_path), *extra, "cache", "list"],
                capture_output=True,
                text=True,
            )
            self.assertEqual(2, completed.returncode)
            self.assertIn("cache does not accept --serial or --if-compiling", completed.stderr)


class InstallSkillsCommandTest(unittest.TestCase):

    def setUp(self):
        from cmd import cmd_install_skills
        self.command = cmd_install_skills

    def test_parse_args_accepts_agents_and_dot_agents_alias(self):
        self.assertEqual(
            ["--install-skills", "--agent", "agents"],
            self.command._parse_args(["--agents", "agents"]),
        )
        self.assertEqual(
            ["--install-skills", "--agent", "agents"],
            self.command._parse_args(["--agents", ".agents"]),
        )
        self.assertEqual(
            ["--install-skills", "--agent", "claude", "--agent", "agents"],
            self.command._parse_args(["--agents", "claude,.agents,agents"]),
        )

    def test_parse_args_rejects_unknown_agent(self):
        error = io.StringIO()
        with contextlib.redirect_stderr(error), self.assertRaises(SystemExit) as raised:
            self.command._parse_args(["--agents", "unknown-agent"])
        self.assertEqual(2, raised.exception.code)
        self.assertIn("agents", error.getvalue())


class ExecCommandTest(unittest.TestCase):

    def setUp(self):
        from cmd import cmd_exec
        self.build = cmd_exec.build_params

    def test_build_params_preserves_raw_code_and_parses_options(self):
        result = self.build([
            "--code", 'val s = "--not-a-flag"; s',
            "--lang", "kotlin",
            "--import", "android.view.View,android.widget.TextView",
            "--thread", "background",
            "--allow-write",
            "--depth", "3",
            "--timeout-ms", "8000",
        ])
        self.assertEqual(result, {
            "code": 'val s = "--not-a-flag"; s',
            "lang": "kotlin",
            "imports": ["android.view.View", "android.widget.TextView"],
            "thread": "background",
            "allowWrite": True,
            "depth": 3,
            "timeoutMs": 8000,
        })

    def test_build_params_reads_file_and_rejects_conflicting_sources(self):
        with tempfile.TemporaryDirectory() as tmp:
            snippet_file = Path(tmp) / "probe.kt"
            snippet_file.write_text("ctx.topActivity?.javaClass?.name", encoding="utf-8")
            result = self.build(["--file", str(snippet_file), "--allow-write=false"])
            self.assertEqual(result, {
                "code": "ctx.topActivity?.javaClass?.name",
                "allowWrite": False,
            })
        with self.assertRaises(SystemExit):
            self.build(["--code", "1", "--file", "/tmp/other.kt"])
        with self.assertRaises(SystemExit):
            self.build([])

    def test_cmd_exec_prints_diagnostics_stack_trace_and_mutated_flag_on_error(self):
        from unittest import mock
        import jugglib
        from cmd.cmd_exec import cmd_exec

        error_resp = {
            "result": {
                "structuredContent": {
                    "status": "ERROR",
                    "message": "exec runtime failed: IllegalStateException: boom",
                    "data": {
                        "stage": "execute",
                        "diagnostics": ["line 2: unresolved reference"],
                        "errorType": "java.lang.IllegalStateException",
                        "stackTrace": "java.lang.IllegalStateException: boom\n\tat JuggProbe_1.run(JuggProbe_1.kt:2)",
                        "processMutated": True,
                        "targetDevices": [{"serial": "emu-5554", "name": "Pixel", "api": 34}],
                    },
                    "artifacts": [],
                }
            }
        }
        stderr_buf = io.StringIO()
        with mock.patch.object(jugglib, "json_mode", False), \
             mock.patch.object(jugglib, "resolve_project_dir", autospec=True, return_value="/tmp/demo"), \
             mock.patch.object(jugglib, "resolve_port", autospec=True, return_value=12320), \
             mock.patch.object(jugglib, "raw_call", autospec=True, return_value=error_resp), \
             mock.patch("sys.stderr", stderr_buf):
            with self.assertRaises(SystemExit) as raised:
                cmd_exec(["--code", "1"])
        self.assertEqual(1, raised.exception.code)
        err_text = stderr_buf.getvalue()
        self.assertIn("stage: execute", err_text)
        self.assertIn("line 2: unresolved reference", err_text)
        self.assertIn("errorType: java.lang.IllegalStateException", err_text)
        self.assertIn("stackTrace:", err_text)
        self.assertIn("processMutated: true", err_text)

    def test_build_params_supports_breakpoint_snapshot_code_poll_list_and_clear(self):
        snap = self.build([
            "--at", "com.example.PayVm#submit",
            "--vars", "amount,currency",
            "--vars", "userId",
            "--max-hits", "15",
            "--depth", "3",
        ])
        self.assertEqual(snap, {
            "at": "com.example.PayVm#submit",
            "vars": ["amount", "currency", "userId"],
            "maxHits": 15,
            "depth": 3,
        })

        bp_code = self.build([
            "--at", "MainActivity.kt:42",
            "--code", 'val s = "--not-a-flag"; ctx.local("id")',
            "--lang", "kotlin",
            "--allow-write",
            "--maxHits", "5",
        ])
        self.assertEqual(bp_code, {
            "at": "MainActivity.kt:42",
            "code": 'val s = "--not-a-flag"; ctx.local("id")',
            "lang": "kotlin",
            "allowWrite": True,
            "maxHits": 5,
        })

        self.assertEqual(self.build(["--poll", "p_1"]), {"poll": "p_1"})
        self.assertEqual(self.build(["--list"]), {"list": True})
        self.assertEqual(self.build(["--clear"]), {"clear": "all"})
        self.assertEqual(self.build(["--clear", "p_2"]), {"clear": "p_2"})
        self.assertEqual(self.build(["--clear=p_3"]), {"clear": "p_3"})

    def test_build_params_rejects_invalid_breakpoint_combinations(self):
        invalid_cases = [
            ["--at", "com.example.Foo#bar", "--poll", "p_1"],
            ["--list", "--clear"],
            ["--poll", "p_1", "--code", "1"],
            ["--at", "com.example.Foo#bar", "--thread", "main"],
            ["--at", "com.example.Foo#bar", "--timeout-ms", "1000"],
            ["--at", "com.example.Foo#bar", "--vars", "x", "--code", "ctx.self"],
            ["--at", "com.example.Foo#bar", "--vars", "", "--code", "ctx.self"],
            ["--at", "com.example.Foo#bar", "--vars", ""],
            ["--at", "com.example.Foo#bar", "--vars="],
            ["--at", "com.example.Foo#bar", "--allow-write"],
            ["--at", "com.example.Foo#bar", "--allow-write=false"],
            ["--clear", ""],
            ["--clear="],
            ["--clear", "--import="],
            ["--code", "1", "--import", ""],
            ["--code", "1", "--import="],
            ["--at", "com.example.Foo#bar", "--vars", "--list"],
            ["--at", "--list"],
            ["--poll", "--clear"],
            ["--poll", "p_1", "--depth", "2"],
            ["--list", "--depth", "2"],
            ["--clear", "all", "--allow-write=false"],
            ["--code", "1", "--vars", "x"],
            ["--code", "1", "--max-hits", "5"],
        ]
        for args in invalid_cases:
            with self.subTest(args=args), contextlib.redirect_stderr(io.StringIO()):
                with self.assertRaises(SystemExit):
                    self.build(args)


if __name__ == "__main__":
    unittest.main()
