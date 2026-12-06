"""Tests for selected Runtime metadata in the version command."""

import contextlib
import io
import os
import shutil
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

SCRIPTS_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "scripts")
sys.path.insert(0, SCRIPTS_DIR)
sys.path.insert(0, os.path.join(SCRIPTS_DIR, "py"))

import jugglib
from cmd import cmd_version


class VersionCommandTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self._original_env = {
            key: os.environ.get(key)
            for key in ("JUGG_CACHE_DIR", "JUGG_PORT_CACHE", "JUGG_STANDALONE_LAUNCH_LOCK")
        }
        os.environ["JUGG_CACHE_DIR"] = os.path.join(self.tmp, "cache")
        os.environ["JUGG_PORT_CACHE"] = os.path.join(self.tmp, "cache", "port")
        os.environ["JUGG_STANDALONE_LAUNCH_LOCK"] = os.path.join(self.tmp, "standalone.launch.lock")

    def tearDown(self):
        jugglib.reset_runtime_selection()
        jugglib.set_project_dir_override("")
        jugglib.set_runtime_type_override("")
        jugglib.json_mode = False
        for key, value in self._original_env.items():
            if value is None:
                os.environ.pop(key, None)
            else:
                os.environ[key] = value
        shutil.rmtree(self.tmp, ignore_errors=True)

    @staticmethod
    def _version_response(runtime_type: str, capabilities: list) -> dict:
        return {
            "result": {
                "structuredContent": {
                    "status": "OK",
                    "data": {
                        "pluginVersion": "4.0.10",
                        "runtimeType": runtime_type,
                        "runtimeVersion": "4.0.10",
                        "capabilities": capabilities,
                    },
                }
            }
        }

    def test_plain_output_includes_runtime_metadata(self):
        structured = {
            "status": "OK",
            "data": {
                "pluginVersion": "3.2.2",
                "runtimeType": "standalone",
                "runtimeVersion": "3.2.2",
                "capabilities": ["version", "list-projects", "status"],
            },
        }
        output = io.StringIO()

        with patch.object(cmd_version.jugglib, "resolve_version_port", return_value=12321), \
             patch.object(cmd_version.jugglib, "raw_call", return_value={"result": {"structuredContent": structured}}), \
             contextlib.redirect_stdout(output):
            cmd_version.cmd_version([])

        text = output.getvalue()
        self.assertIn("runtime type: standalone", text)
        self.assertIn("runtime version: 3.2.2", text)
        self.assertIn("capabilities: version, list-projects, status", text)

    def test_version_from_multi_project_parent_dir_connects_to_running_idea(self):
        parent_dir = os.path.join(self.tmp, "workspace")
        app_a = os.path.join(parent_dir, "app_a")
        app_b = os.path.join(parent_dir, "app_b")
        other_app = os.path.join(self.tmp, "other_app")
        os.makedirs(app_a)
        os.makedirs(app_b)
        os.makedirs(other_app)
        Path(app_a, "settings.gradle").write_text("")
        Path(app_b, "settings.gradle.kts").write_text("")

        idea_ep = jugglib.RuntimeEndpoint(12320, "idea", [other_app], capabilities=("version", "instrument"))
        stdout = io.StringIO()
        stderr = io.StringIO()

        with patch.object(jugglib, "candidate_project_dir", return_value=parent_dir), \
             patch.object(jugglib, "discover_runtime_endpoints", return_value=[idea_ep]), \
             patch.object(jugglib, "launch_standalone", side_effect=AssertionError("must not launch standalone")), \
             patch.object(jugglib, "raw_call", return_value=self._version_response("idea", ["version", "instrument"])) as mock_call, \
             contextlib.redirect_stdout(stdout), \
             contextlib.redirect_stderr(stderr):
            cmd_version.cmd_version([])

        mock_call.assert_called_once_with(12320, "version", {})
        self.assertIn("runtime type: idea", stdout.getvalue())
        self.assertEqual("", stderr.getvalue())

    def test_version_from_non_project_dir_with_idea_runtime_connects_to_running_idea(self):
        non_project_dir = os.path.join(self.tmp, "home")
        other_app = os.path.join(self.tmp, "other_app")
        os.makedirs(non_project_dir)
        os.makedirs(other_app)
        jugglib.set_runtime_type_override("idea")

        idea_ep = jugglib.RuntimeEndpoint(12320, "idea", [other_app], capabilities=("version", "instrument"))
        stdout = io.StringIO()
        stderr = io.StringIO()

        with patch.object(jugglib, "candidate_project_dir", return_value=non_project_dir), \
             patch.object(jugglib, "discover_runtime_endpoints", return_value=[idea_ep]), \
             patch.object(jugglib, "launch_standalone", side_effect=AssertionError("must not launch standalone")), \
             patch.object(jugglib, "raw_call", return_value=self._version_response("idea", ["version", "instrument"])) as mock_call, \
             contextlib.redirect_stdout(stdout), \
             contextlib.redirect_stderr(stderr):
            cmd_version.cmd_version([])

        mock_call.assert_called_once_with(12320, "version", {})
        self.assertIn("runtime type: idea", stdout.getvalue())
        self.assertEqual("", stderr.getvalue())

    def test_version_from_non_project_dir_starts_zero_project_standalone_without_polluting_cwd(self):
        non_project_dir = os.path.join(self.tmp, "home")
        os.makedirs(non_project_dir)
        launcher = Path(self.tmp, "jugg-standalone")
        launcher.write_text("#!/bin/sh\n")

        class RunningProcess:
            def poll(self):
                return None

        standalone_ep = jugglib.RuntimeEndpoint(12324, "standalone", [], capabilities=("version", "status"))
        stdout = io.StringIO()
        stderr = io.StringIO()

        with patch.object(jugglib, "candidate_project_dir", return_value=non_project_dir), \
             patch.object(jugglib, "_standalone_launcher_path", return_value=launcher), \
             patch.object(jugglib, "discover_runtime_endpoints", side_effect=[[], [], [standalone_ep]]), \
             patch.object(jugglib.subprocess, "Popen", return_value=RunningProcess()) as mock_popen, \
             patch.object(jugglib, "raw_call", return_value=self._version_response("standalone", ["version", "status"])) as mock_call, \
             contextlib.redirect_stdout(stdout), \
             contextlib.redirect_stderr(stderr):
            cmd_version.cmd_version([])

        launched_cmd = mock_popen.call_args[0][0]
        self.assertNotIn("--project-dir", launched_cmd)
        self.assertNotIn(non_project_dir, launched_cmd)
        self.assertFalse((Path(non_project_dir) / "build").exists())
        self.assertTrue((Path(os.environ["JUGG_CACHE_DIR"]) / "standalone_startup.0.log").is_file())
        mock_call.assert_called_once_with(12324, "version", {})
        self.assertIn("runtime type: standalone", stdout.getvalue())

    def test_version_inside_unowned_gradle_project_uses_standalone_instead_of_unrelated_idea(self):
        my_app = os.path.join(self.tmp, "my_app")
        other_app = os.path.join(self.tmp, "other_app")
        os.makedirs(my_app)
        os.makedirs(other_app)
        Path(my_app, "settings.gradle.kts").write_text("")

        idea_ep = jugglib.RuntimeEndpoint(12320, "idea", [other_app], capabilities=("version", "instrument"))
        standalone_ep = jugglib.RuntimeEndpoint(12324, "standalone", [], capabilities=("version", "status"))

        class RunningProcess:
            def poll(self):
                return None

        launch = jugglib.StandaloneLaunch(RunningProcess(), Path(self.tmp, "cache", "standalone_startup.0.log"))
        stdout = io.StringIO()
        stderr = io.StringIO()

        with patch.object(jugglib, "candidate_project_dir", return_value=my_app), \
             patch.object(jugglib, "discover_runtime_endpoints", side_effect=[[idea_ep], [idea_ep], [idea_ep, standalone_ep]]), \
             patch.object(jugglib, "launch_standalone", return_value=launch) as mock_launch, \
             patch.object(jugglib, "raw_call", return_value=self._version_response("standalone", ["version", "status"])) as mock_call, \
             contextlib.redirect_stdout(stdout), \
             contextlib.redirect_stderr(stderr):
            cmd_version.cmd_version([])

        mock_launch.assert_called_once_with("")
        mock_call.assert_called_once_with(12324, "version", {})
        self.assertIn("runtime type: standalone", stdout.getvalue())
        self.assertFalse((Path(my_app) / "build").exists())


if __name__ == "__main__":
    unittest.main()
