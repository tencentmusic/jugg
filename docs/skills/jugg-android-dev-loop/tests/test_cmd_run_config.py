"""Unit tests for jugg run-config CLI parsing, credential safety, and formatting."""
from __future__ import annotations

import contextlib
import io
import json
import os
import sys
import tempfile
import unittest
from unittest.mock import patch

SCRIPTS_DIR = os.path.join(os.path.dirname(__file__), "..", "scripts")
sys.path.insert(0, os.path.join(SCRIPTS_DIR, "py"))
sys.path.insert(0, SCRIPTS_DIR)

import jugg
import jugglib
from cmd.cmd_run_config import build_params, cmd_run_config


class RunConfigCommandTest(unittest.TestCase):
    def test_default_action_is_list_and_read_actions(self):
        self.assertEqual({"action": "list"}, build_params([]))
        self.assertEqual({"action": "list"}, build_params(["list"]))
        self.assertEqual({"action": "fields"}, build_params(["fields"]))
        self.assertEqual({"action": "get"}, build_params(["get"]))
        self.assertEqual({"action": "get", "target": "app debug"}, build_params(["get", "--target", "app debug"]))
        self.assertEqual({"action": "select", "target": "app debug"}, build_params(["select", "app debug"]))
        self.assertEqual({"action": "delete", "target": "app remote"}, build_params(["delete", "app remote"]))

    def test_single_field_set_and_batch_set_with_camel_case_aliases(self):
        self.assertEqual(
            {
                "action": "set",
                "target": "app debug",
                "config": {"isRemoteCompile": "false"},
                "saveAsDefault": True,
            },
            build_params(["set", "isRemoteCompile", "false", "--target", "app debug", "--saveAsDefault"]),
        )
        self.assertEqual(
            {
                "action": "set",
                "config": {"isRemoteCompile": "true", "remoteSshIp": "10.0.0.1", "remoteSshPort": "22"},
                "unset": ["remoteSyncExcludePatterns"],
                "fromDefaultRemote": True,
            },
            build_params([
                "set",
                "--fromDefaultRemote",
                "--set", "isRemoteCompile=true",
                "--set", "remoteSshIp=10.0.0.1",
                "--set=remoteSshPort=22",
                "--unset", "remoteSyncExcludePatterns",
            ]),
        )

    def test_rejects_bare_key_value_and_mixing_single_with_batch(self):
        invalid_cases = (
            ["set", "isRemoteCompile=true"],
            ["set", "isRemoteCompile", "true", "--set", "remoteSshIp=10.0.0.1"],
            ["set"],
            ["select"],
            ["delete"],
            ["create"],
            ["list", "extra"],
        )
        for args in invalid_cases:
            with self.subTest(args=args), contextlib.redirect_stderr(io.StringIO()):
                with self.assertRaises(SystemExit) as raised:
                    build_params(args)
                self.assertEqual(2, raised.exception.code)

    def test_rejects_plaintext_password_on_cli_and_supports_safe_sources(self):
        for args in (
            ["set", "remoteSshPassword", "secret123"],
            ["set", "--set", "remoteSshPassword=secret123"],
            ["set", "--json", '{"remoteSshPassword": "secret123"}'],
        ):
            with self.subTest(args=args), contextlib.redirect_stderr(io.StringIO()) as err:
                with self.assertRaises(SystemExit) as raised:
                    build_params(args)
                self.assertEqual(2, raised.exception.code)
                self.assertIn("Plaintext remoteSshPassword is not allowed", err.getvalue())

        # Empty password via set or --unset is allowed
        self.assertEqual(
            {"action": "set", "config": {"remoteSshPassword": ""}},
            build_params(["set", "remoteSshPassword", ""]),
        )
        self.assertEqual(
            {"action": "set", "config": {"remoteSshPassword": "~/.ssh/id_ed25519"}},
            build_params(["set", "--ssh-key", "~/.ssh/id_ed25519"]),
        )
        with patch.dict(os.environ, {"JUGG_TEST_PWD": "env-secret"}, clear=False):
            self.assertEqual(
                {"action": "set", "config": {"remoteSshPassword": "env-secret"}},
                build_params(["set", "--password-env", "JUGG_TEST_PWD"]),
            )
        with patch.object(sys, "stdin", io.StringIO("stdin-secret\n")):
            self.assertEqual(
                {"action": "set", "config": {"remoteSshPassword": "stdin-secret"}},
                build_params(["set", "--password-stdin"]),
            )

    def test_password_prompt_rejects_non_tty_and_mutually_exclusive_credentials(self):
        fake_non_tty = io.StringIO("")
        with patch.object(sys, "stdin", fake_non_tty), contextlib.redirect_stderr(io.StringIO()) as err:
            with self.assertRaises(SystemExit) as raised:
                build_params(["set", "--password-prompt"])
            self.assertEqual(2, raised.exception.code)
            self.assertIn("TTY", err.getvalue())

        with contextlib.redirect_stderr(io.StringIO()):
            with self.assertRaises(SystemExit) as raised:
                build_params(["set", "--ssh-key", "~/.ssh/id_rsa", "--password-stdin"])
            self.assertEqual(2, raised.exception.code)

    def test_validates_positional_errors_before_prompting_password(self):
        with patch("cmd.cmd_run_config._read_password_from_prompt", side_effect=AssertionError("must not prompt")), \
                contextlib.redirect_stderr(io.StringIO()):
            for args in (
                ["create", "--password-prompt"],
                ["set", "remoteSshIp", "10.0.0.1", "--password-prompt"],
            ):
                with self.subTest(args=args):
                    with self.assertRaises(SystemExit) as raised:
                        build_params(args)
                    self.assertEqual(2, raised.exception.code)

    def test_file_import_supports_copy_config_and_precedence(self):
        copy_payload = {
            "user": "builder",
            "password": "file-password",
            "ip": "10.8.8.8",
            "port": "2222",
            "ssh_login_cmd": "ssh builder@10.8.8.8 -p 2222",
        }
        with tempfile.NamedTemporaryFile("w", suffix=".json", delete=False, encoding="utf-8") as tmp:
            json.dump(copy_payload, tmp)
            tmp_path = tmp.name
        try:
            params = build_params([
                "create", "app remote",
                "--from", "app debug",
                "--select",
                "--file", tmp_path,
                "--json", '{"remoteSshIp": "10.8.8.9"}',
                "--set", "isRemoteCompile=true",
            ])
        finally:
            os.unlink(tmp_path)

        self.assertEqual("create", params["action"])
        self.assertEqual("app remote", params["name"])
        self.assertEqual("app debug", params["from"])
        self.assertTrue(params["select"])
        self.assertEqual(
            {
                "remoteSshUser": "builder",
                "remoteSshPassword": "file-password",
                "remoteSshIp": "10.8.8.9",
                "remoteSshPort": 2222,
                "isRemoteCompile": "true",
            },
            params["config"],
        )

    def test_rejects_serial_and_if_compiling_global_flags(self):
        for argv in (
            ["jugg", "--serial", "emu-5554", "run-config", "list"],
            ["jugg", "--if-compiling", "interrupt", "run-config", "get"],
        ):
            with self.subTest(argv=argv), patch.object(sys, "argv", argv), \
                    contextlib.redirect_stderr(io.StringIO()) as err:
                with self.assertRaises(SystemExit) as raised:
                    jugg.main()
                self.assertEqual(2, raised.exception.code)
                self.assertIn("run-config does not accept --serial or --if-compiling", err.getvalue())

    def test_cmd_run_config_json_output_and_error_exit(self):
        ok_resp = {
            "status": "OK",
            "message": "run-config list executed successfully.",
            "data": {"currentId": "u1", "items": [{"id": "u1", "name": "app debug", "isCurrent": True}]},
        }
        with patch.object(jugglib, "resolve_project_dir", return_value="/proj"), \
                patch.object(jugglib, "resolve_port", return_value=12320), \
                patch.object(jugglib, "raw_call", return_value={"result": {"structuredContent": ok_resp}}) as call, \
                patch.object(jugglib, "json_mode", True), \
                contextlib.redirect_stdout(io.StringIO()) as out:
            cmd_run_config([])
        call.assert_called_once_with(12320, "run-config", {"projectDir": "/proj", "action": "list"})
        self.assertEqual(ok_resp, json.loads(out.getvalue()))

        err_resp = {
            "status": "ERROR",
            "errorCode": "INVALID_PARAMS",
            "message": "Invalid value at remoteSshPort (expected port 0..65535).",
            "data": {"fieldPath": "remoteSshPort"},
        }
        with patch.object(jugglib, "resolve_project_dir", return_value="/proj"), \
                patch.object(jugglib, "resolve_port", return_value=12320), \
                patch.object(jugglib, "raw_call", return_value={"result": {"structuredContent": err_resp}}), \
                patch.object(jugglib, "json_mode", False), \
                contextlib.redirect_stderr(io.StringIO()) as err:
            with self.assertRaises(SystemExit) as raised:
                cmd_run_config(["set", "remoteSshPort", "99999"])
        self.assertEqual(1, raised.exception.code)
        self.assertIn("remoteSshPort", err.getvalue())


if __name__ == "__main__":
    unittest.main()
