"""Tests for cmd_export_apk argument parsing, MCP dispatch, and output formatting."""

from __future__ import annotations

import io
import json
import os
import sys
import unittest
from contextlib import redirect_stderr, redirect_stdout
from unittest.mock import patch

SCRIPTS_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "scripts")
sys.path.insert(0, SCRIPTS_DIR)
sys.path.insert(0, os.path.join(SCRIPTS_DIR, "py"))

import jugg
from cmd import cmd_export_apk


class TestExportApkCommand(unittest.TestCase):
    def setUp(self):
        cmd_export_apk.jugglib.json_mode = False
        cmd_export_apk.jugglib.spinner_enabled = False

    def test_omits_output_dir_by_default(self):
        structured = {
            "status": "OK",
            "message": "Exported 1 incremental APK(s).",
            "data": {
                "outputDir": "/proj/build/jugg/export_apk",
                "apkFiles": ["/proj/build/jugg/export_apk/jugg_inc_app-debug.apk"],
                "exportedCount": 1,
                "incrementalItemCount": 2,
            },
        }
        stdout = io.StringIO()
        with \
            patch.object(cmd_export_apk.jugglib, "resolve_project_dir", return_value="/proj"), \
            patch.object(cmd_export_apk.jugglib, "resolve_port", return_value=12320), \
            patch.object(
                cmd_export_apk.jugglib,
                "raw_call",
                return_value={"result": {"structuredContent": structured}},
            ) as raw_call, \
            redirect_stdout(stdout):
            cmd_export_apk.cmd_export_apk([])

        self.assertEqual(raw_call.call_args[0][:3], (12320, "export-apk", {"projectDir": "/proj"}))
        self.assertEqual(raw_call.call_args[1].get("timeout"), 300)
        self.assertIn("outputDir: /proj/build/jugg/export_apk", stdout.getvalue())
        self.assertIn("/proj/build/jugg/export_apk/jugg_inc_app-debug.apk", stdout.getvalue())

    def test_resolves_relative_output_dir_for_kebab_and_camel_flags(self):
        for args in (["--output-dir", "dist/apks"], ["--outputDir=dist/apks"]):
            params = cmd_export_apk.build_params(args)
            self.assertEqual(params, {"outputDir": os.path.abspath("dist/apks")})

    def test_rejects_invalid_and_duplicate_options(self):
        for bad_args in (
            ["--output-dir"],
            ["--output-dir="],
            ["--output-dir", "a", "--output-dir", "b"],
            ["--unknown"],
        ):
            stderr = io.StringIO()
            with redirect_stderr(stderr), self.assertRaises(SystemExit) as ctx:
                cmd_export_apk.build_params(bad_args)
            self.assertEqual(ctx.exception.code, 2)

    def test_json_mode_prints_structured_payload_and_exits_nonzero_on_error(self):
        cmd_export_apk.jugglib.json_mode = True
        structured = {
            "status": "ERROR",
            "errorCode": "NO_DEPLOY_BASELINE",
            "message": "No full build baseline.",
            "data": {"reason": "noBaseline"},
        }
        stdout = io.StringIO()
        with \
            patch.object(cmd_export_apk.jugglib, "resolve_project_dir", return_value="/proj"), \
            patch.object(cmd_export_apk.jugglib, "resolve_port", return_value=12320), \
            patch.object(
                cmd_export_apk.jugglib,
                "raw_call",
                return_value={"result": {"structuredContent": structured}},
            ), \
            redirect_stdout(stdout), \
            self.assertRaises(SystemExit) as ctx:
            cmd_export_apk.cmd_export_apk([])

        self.assertEqual(ctx.exception.code, 1)
        self.assertEqual(json.loads(stdout.getvalue()), structured)

    def test_jugg_cli_rejects_serial_and_if_compiling_for_export_apk(self):
        for argv in (
            ["jugg.py", "--serial", "emulator-5554", "export-apk"],
            ["jugg.py", "--if-compiling", "interrupt", "export-apk"],
        ):
            stderr = io.StringIO()
            with patch.object(sys, "argv", argv), redirect_stderr(stderr), self.assertRaises(SystemExit) as ctx:
                jugg.main()
            self.assertEqual(ctx.exception.code, 2)
            self.assertIn("does not accept --serial or --if-compiling", stderr.getvalue())


if __name__ == "__main__":
    unittest.main()
