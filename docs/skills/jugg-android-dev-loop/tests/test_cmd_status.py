"""Tests for cmd_status argument forwarding and output formatting."""

from __future__ import annotations

import io
import os
import sys
import unittest
from contextlib import redirect_stdout
from unittest.mock import patch

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "scripts", "py"))

from cmd import cmd_status
from cmd.cmd_status import _print_status


class TestStatusCommandParams(unittest.TestCase):
    """cmd_status should forward optional status arguments."""

    def _run_status(self, args: list[str]) -> dict:
        structured = {"status": "OK", "data": {"pendingModifiedFiles": {"total": 0}}}
        with \
            patch.object(cmd_status.jugglib, "resolve_project_dir", return_value="/proj"), \
            patch.object(cmd_status.jugglib, "resolve_port", return_value=12320), \
            patch.object(cmd_status.jugglib, "raw_call", return_value={"result": {"structuredContent": structured}}) as raw_call, \
            patch.object(cmd_status, "_print_status"):
            cmd_status.cmd_status(args)
        return raw_call.call_args[0][2]

    def test_status_does_not_send_refresh_changes_by_default(self):
        params = self._run_status([])

        self.assertEqual({"projectDir": "/proj"}, params)

    def test_status_sends_refresh_changes_when_true(self):
        params = self._run_status(["--refresh-changes", "true"])

        self.assertEqual({"projectDir": "/proj", "refreshChanges": True}, params)

    def test_status_sends_full_info_when_true(self):
        params = self._run_status(["--full-info", "true"])

        self.assertEqual({"projectDir": "/proj", "fullInfo": True}, params)


class CmdStatusPrintTest(unittest.TestCase):
    def test_print_status_includes_last_modified_fields(self):
        structured = {
            "data": {
                "hasDevice": True,
                "needFallback": False,
                "stateMessage": "ready",
                "pendingModifiedFiles": {"total": 1, "Java": 1},
                "files": ["/tmp/A.java"],
                "detail": "",
                "lastFileModifiedTime": "2026-04-25 10:30:00",
                "lastCompileTime": "2026-04-25 10:29:00",
            }
        }
        buf = io.StringIO()
        with redirect_stdout(buf):
            _print_status(structured)
        output = buf.getvalue()
        self.assertIn("lastFileModifiedTime: 2026-04-25 10:30:00", output)
        self.assertIn("lastCompileTime: 2026-04-25 10:29:00", output)


if __name__ == "__main__":
    unittest.main()
