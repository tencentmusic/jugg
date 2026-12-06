from __future__ import annotations

import importlib.util
import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from hook_common import (
    discover_available_projects,
    mark_session_write_seen,
    project_cwds_for_files,
    resolve_project_cwd,
    resolve_workspace_roots,
    session_write_needs_verification,
    state_file_path,
)

_EDIT_SPEC = importlib.util.spec_from_file_location(
    "jugg_edit", Path(__file__).resolve().parents[1] / "edit.py"
)
_EDIT = importlib.util.module_from_spec(_EDIT_SPEC)
assert _EDIT_SPEC.loader is not None
_EDIT_SPEC.loader.exec_module(_EDIT)


def _complete_flag(directory: Path) -> None:
    path = directory / "build" / "jugg" / "database" / "compile_context.db" / "complete_flag"
    path.parent.mkdir(parents=True)
    path.write_text("", encoding="utf-8")


class HookProjectDiscoveryTest(unittest.TestCase):
    def test_stop_matches_full_session_path_against_relative_status_path(self):
        with tempfile.TemporaryDirectory() as temporary:
            project = Path(temporary)
            file_path = project / "wemusic" / "ConfigInfo.kt"
            state = {
                "sessionWriteSeen": True,
                "sessionWriteFiles": [str(file_path)],
                "lastWriteTimeMs": 2_000,
            }
            structured = {
                "data": {
                    "files": ["wemusic/ConfigInfo.kt"],
                    "lastCompileTime": "1970-01-01 00:00:00",
                }
            }
            self.assertTrue(session_write_needs_verification(state, structured, str(project)))

    def test_needs_verification_returns_false_when_session_files_are_only_outside_project(self):
        with tempfile.TemporaryDirectory() as project_dir, tempfile.TemporaryDirectory() as outside_dir:
            outside_file = Path(outside_dir) / "Scratch.kt"
            state = {
                "sessionWriteSeen": True,
                "sessionWriteFiles": [str(outside_file)],
                "lastWriteTimeMs": 2_000,
            }
            structured_with_pending = {
                "data": {
                    "files": ["app/src/main/java/Existing.kt"],
                    "lastCompileTime": "1970-01-01 00:00:00",
                }
            }
            structured_without_files = {
                "data": {
                    "files": [],
                    "lastCompileTime": "1970-01-01 00:00:00",
                }
            }
            self.assertFalse(
                session_write_needs_verification(state, structured_with_pending, project_dir)
            )
            self.assertFalse(
                session_write_needs_verification(state, structured_without_files, project_dir)
            )

    def test_needs_verification_returns_false_when_in_project_session_file_is_not_pending(self):
        with tempfile.TemporaryDirectory() as project_dir:
            recorded_file = Path(project_dir) / "scratch" / "Tmp.kt"
            state = {
                "sessionWriteSeen": True,
                "sessionWriteFiles": [str(recorded_file)],
                "lastWriteTimeMs": 2_000,
            }
            structured = {
                "data": {
                    "files": ["app/src/main/java/Old.kt"],
                    "lastCompileTime": "1970-01-01 00:00:00",
                }
            }
            self.assertFalse(session_write_needs_verification(state, structured, project_dir))

    def test_needs_verification_supports_legacy_session_write_file_names(self):
        with tempfile.TemporaryDirectory() as project_dir:
            state = {
                "sessionWriteSeen": True,
                "sessionWriteFileNames": ["HookEdit.kt"],
                "lastWriteTimeMs": 2_000,
            }
            mismatch = {
                "data": {
                    "files": ["app/src/main/java/Other.kt"],
                    "lastCompileTime": "1970-01-01 00:00:00",
                }
            }
            match = {
                "data": {
                    "files": ["app/src/main/java/HookEdit.kt"],
                    "lastCompileTime": "1970-01-01 00:00:00",
                }
            }
            self.assertFalse(session_write_needs_verification(state, mismatch, project_dir))
            self.assertTrue(session_write_needs_verification(state, match, project_dir))

    def test_antigravity_path_accepts_json_encoded_tool_arguments(self):
        payload = {
            "toolCall": {
                "name": "replace_file_content",
                "args": '{"TargetFile":"/repo/app/src/main/java/Foo.kt","replacement":"\\n"}',
            }
        }
        self.assertEqual(
            "/repo/app/src/main/java/Foo.kt", _EDIT._antigravity_file_path(payload)
        )

    def test_available_root_prunes_nested_projects(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            nested = root / "android"
            _complete_flag(root)
            _complete_flag(nested)
            self.assertEqual([str(root.resolve())], discover_available_projects([str(root)]))

    def test_unavailable_root_searches_two_visible_levels(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            first = root / "group"
            second = first / "android"
            too_deep = second / "feature"
            hidden = root / ".hidden" / "android"
            _complete_flag(second)
            _complete_flag(too_deep)
            _complete_flag(hidden)
            self.assertEqual([str(second.resolve())], discover_available_projects([str(root)]))

    def test_file_matching_uses_longest_project_path(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            parent = root / "android"
            child = parent / "feature"
            file_path = child / "src" / "Foo.kt"
            file_path.parent.mkdir(parents=True)
            file_path.write_text("", encoding="utf-8")
            matched, unmatched = project_cwds_for_files(
                [str(file_path)], [str(parent), str(child)]
            )
            self.assertEqual([str(child.resolve())], matched)
            self.assertEqual([], unmatched)

    def test_edit_hook_cursor_resolves_relative_file_against_workspace_root_when_cwd_unrelated(self):
        script = Path(__file__).resolve().parents[1] / "edit.py"
        session_id = "s-cursor-relative-workspace"
        with tempfile.TemporaryDirectory() as home, \
                tempfile.TemporaryDirectory() as unrelated_cwd, \
                tempfile.TemporaryDirectory() as project_dir:
            project = Path(project_dir)
            (project / "settings.gradle").write_text("", encoding="utf-8")
            _complete_flag(project)
            relative_path = "app/src/main/java/MainActivity.kt"
            source = project / relative_path
            source.parent.mkdir(parents=True)
            source.write_text("class MainActivity", encoding="utf-8")

            payload = {
                "session_id": session_id,
                "cursor_version": "0.50.0",
                "hook_event_name": "afterFileEdit",
                "file_path": relative_path,
                "workspace_roots": [str(project)],
            }
            env = {**os.environ, "HOME": home, "USERPROFILE": home}
            result = subprocess.run(
                [sys.executable, str(script), "--client", "cursor"],
                input=json.dumps(payload),
                capture_output=True,
                text=True,
                cwd=unrelated_cwd,
                env=env,
                check=False,
            )
            cursor_state_cwd = str((Path(home) / ".cursor").resolve())
            state_path = state_file_path(Path(home), cursor_state_cwd, session_id)
            state = json.loads(state_path.read_text(encoding="utf-8"))

            self.assertEqual(0, result.returncode)
            self.assertEqual([str(project.resolve())], state.get("projectCwds"))
            self.assertEqual([], state.get("unmatchedFiles"))
            self.assertEqual([str(source.resolve())], state.get("sessionWriteFiles"))

            matching_status = {
                "data": {
                    "files": [relative_path],
                    "lastCompileTime": "1970-01-01 00:00:00",
                }
            }
            other_status = {
                "data": {
                    "files": ["app/src/main/java/Other.kt"],
                    "lastCompileTime": "1970-01-01 00:00:00",
                }
            }
            self.assertTrue(session_write_needs_verification(state, matching_status, str(project)))
            self.assertFalse(session_write_needs_verification(state, other_status, str(project)))

    def test_edit_hook_cursor_resolves_relative_file_against_remembered_project_cwd_without_workspace_roots(self):
        script = Path(__file__).resolve().parents[1] / "edit.py"
        session_id = "s-cursor-relative-project-cwd"
        with tempfile.TemporaryDirectory() as home, \
                tempfile.TemporaryDirectory() as unrelated_cwd, \
                tempfile.TemporaryDirectory() as project_dir:
            project = Path(project_dir)
            _complete_flag(project)
            relative_path = "app/src/main/java/MainActivity.kt"
            source = project / relative_path
            source.parent.mkdir(parents=True)
            source.write_text("class MainActivity", encoding="utf-8")

            cursor_state_cwd = str((Path(home) / ".cursor").resolve())
            state_path = state_file_path(Path(home), cursor_state_cwd, session_id)
            state_path.parent.mkdir(parents=True, exist_ok=True)
            state_path.write_text(
                json.dumps({"projectCwd": str(project.resolve())}),
                encoding="utf-8",
            )

            payload = {
                "session_id": session_id,
                "cursor_version": "0.50.0",
                "hook_event_name": "afterFileEdit",
                "file_path": relative_path,
            }
            env = {**os.environ, "HOME": home, "USERPROFILE": home}
            result = subprocess.run(
                [sys.executable, str(script), "--client", "cursor"],
                input=json.dumps(payload),
                capture_output=True,
                text=True,
                cwd=unrelated_cwd,
                env=env,
                check=False,
            )
            state = json.loads(state_path.read_text(encoding="utf-8"))

            self.assertEqual(0, result.returncode)
            self.assertEqual([str(project.resolve())], state.get("projectCwds"))
            self.assertEqual([], state.get("unmatchedFiles"))
            self.assertEqual([str(source.resolve())], state.get("sessionWriteFiles"))

    def test_edit_hook_cursor_multi_root_resolves_relative_file_to_existing_root(self):
        script = Path(__file__).resolve().parents[1] / "edit.py"
        session_id = "s-cursor-multi-root-relative"
        with tempfile.TemporaryDirectory() as home, \
                tempfile.TemporaryDirectory() as unrelated_cwd, \
                tempfile.TemporaryDirectory() as root_dir:
            root = Path(root_dir)
            project_a = root / "android-a"
            project_b = root / "android-b"
            for project in (project_a, project_b):
                project.mkdir(parents=True)
                (project / "settings.gradle").write_text("", encoding="utf-8")
                _complete_flag(project)
            relative_path = "feature/src/main/java/FeatureActivity.kt"
            source_b = project_b / relative_path
            source_b.parent.mkdir(parents=True)
            source_b.write_text("class FeatureActivity", encoding="utf-8")

            payload = {
                "session_id": session_id,
                "cursor_version": "0.50.0",
                "hook_event_name": "afterFileEdit",
                "file_path": relative_path,
                "workspace_roots": [str(project_a), str(project_b)],
            }
            env = {**os.environ, "HOME": home, "USERPROFILE": home}
            result = subprocess.run(
                [sys.executable, str(script), "--client", "cursor"],
                input=json.dumps(payload),
                capture_output=True,
                text=True,
                cwd=unrelated_cwd,
                env=env,
                check=False,
            )
            cursor_state_cwd = str((Path(home) / ".cursor").resolve())
            state_path = state_file_path(Path(home), cursor_state_cwd, session_id)
            state = json.loads(state_path.read_text(encoding="utf-8"))

            self.assertEqual(0, result.returncode)
            self.assertEqual([str(project_b.resolve())], state.get("projectCwds"))
            self.assertEqual([], state.get("unmatchedFiles"))
            self.assertEqual([str(source_b.resolve())], state.get("sessionWriteFiles"))

    def test_edit_hook_non_cursor_resolves_relative_file_against_payload_cwd_when_process_cwd_unrelated(self):
        script = Path(__file__).resolve().parents[1] / "edit.py"
        session_id = "s-claude-relative-payload-cwd"
        with tempfile.TemporaryDirectory() as home, \
                tempfile.TemporaryDirectory() as unrelated_cwd, \
                tempfile.TemporaryDirectory() as project_dir:
            project = Path(project_dir)
            _complete_flag(project)
            relative_path = "app/src/main/java/NewActivity.kt"

            payload = {
                "session_id": session_id,
                "cwd": str(project),
                "tool_name": "Edit",
                "tool_input": {
                    "file_path": relative_path,
                    "old_string": "a",
                    "new_string": "b",
                },
            }
            env = {**os.environ, "HOME": home, "USERPROFILE": home}
            result = subprocess.run(
                [sys.executable, str(script), "--client", "claude"],
                input=json.dumps(payload),
                capture_output=True,
                text=True,
                cwd=unrelated_cwd,
                env=env,
                check=False,
            )
            state_path = state_file_path(Path(home), str(Path(unrelated_cwd).resolve()), session_id)
            state = json.loads(state_path.read_text(encoding="utf-8"))

            self.assertEqual(0, result.returncode)
            self.assertEqual([str(project.resolve())], state.get("projectCwds"))
            self.assertEqual([], state.get("unmatchedFiles"))
            self.assertEqual([str((project / relative_path).resolve())], state.get("sessionWriteFiles"))

    def test_project_cwds_and_mark_session_write_seen_resolve_relative_paths_against_base_cwds(self):
        with tempfile.TemporaryDirectory() as unrelated_dir, \
                tempfile.TemporaryDirectory() as workspace_dir:
            unrelated = Path(unrelated_dir)
            workspace = Path(workspace_dir)
            nested_project = workspace / "android"
            nested_project.mkdir(parents=True)

            # Even if an unrelated process cwd contains a same-named file, base_cwds must take precedence.
            unrelated_shadow = unrelated / "app/src/main/java/MainActivity.kt"
            unrelated_shadow.parent.mkdir(parents=True)
            unrelated_shadow.write_text("shadow", encoding="utf-8")

            existing_rel = "app/src/main/java/MainActivity.kt"
            existing_file = nested_project / existing_rel
            existing_file.parent.mkdir(parents=True)
            existing_file.write_text("class MainActivity", encoding="utf-8")

            missing_rel = "android/app/src/main/java/PendingCreate.kt"
            missing_file = workspace / missing_rel

            with mock.patch("hook_common.os.getcwd", return_value=str(unrelated)):
                matched, unmatched = project_cwds_for_files(
                    [existing_rel, missing_rel],
                    [str(nested_project)],
                    base_cwds=[str(workspace), str(nested_project)],
                )
                self.assertEqual([str(nested_project.resolve())], matched)
                self.assertEqual([], unmatched)

                explicit_state = {}
                mark_session_write_seen(
                    explicit_state,
                    [existing_rel, missing_rel],
                    base_cwds=[str(workspace), str(nested_project)],
                )
                self.assertEqual(
                    [str(existing_file.resolve()), str(missing_file.resolve())],
                    explicit_state.get("sessionWriteFiles"),
                )

                state_from_workspace = {"projectCwd": str(nested_project)}
                mark_session_write_seen(state_from_workspace, [existing_rel])
                self.assertEqual(
                    [str(existing_file.resolve())],
                    state_from_workspace.get("sessionWriteFiles"),
                )

    def test_workspace_and_project_cwd_resolution_ignore_nonexistent_workspace_roots(self):
        with tempfile.TemporaryDirectory() as parent_dir, \
                tempfile.TemporaryDirectory() as real_cwd, \
                tempfile.TemporaryDirectory() as gradle_dir:
            parent = Path(parent_dir)
            (parent / "settings.gradle").write_text("", encoding="utf-8")
            missing_under_parent = parent / "fake-workspace"
            missing_under_tmp = Path(tempfile.gettempdir()) / f"jugg-missing-workspace-{os.getpid()}"
            self.assertFalse(missing_under_parent.exists())
            self.assertFalse(missing_under_tmp.exists())

            roots = resolve_workspace_roots(
                {"workspaceRoots": [str(missing_under_tmp)]},
                {"workspace_roots": [str(missing_under_parent)]},
                real_cwd,
            )
            self.assertEqual([str(Path(real_cwd).resolve())], roots)

            resolved_cwd = resolve_project_cwd(
                {},
                {"workspace_roots": [str(missing_under_parent), str(missing_under_tmp)]},
                real_cwd,
            )
            self.assertEqual(str(Path(real_cwd).resolve()), resolved_cwd)

            # A real workspace file (e.g. .code-workspace) still resolves to its parent directory.
            workspace_file = Path(real_cwd) / "demo.code-workspace"
            workspace_file.write_text("{}", encoding="utf-8")
            self.assertEqual(
                [str(Path(real_cwd).resolve())],
                resolve_workspace_roots({}, {"workspace": str(workspace_file)}, real_cwd),
            )

            # A pending new file inside an existing Gradle source dir still resolves its project root.
            gradle_project = Path(gradle_dir)
            (gradle_project / "settings.gradle").write_text("", encoding="utf-8")
            src_dir = gradle_project / "app" / "src" / "main" / "java"
            src_dir.mkdir(parents=True)
            pending_file = src_dir / "PendingNewFile.kt"
            self.assertEqual(
                str(gradle_project.resolve()),
                resolve_project_cwd(
                    {},
                    {
                        "workspace_roots": [str(missing_under_tmp)],
                        "file_path": str(pending_file),
                    },
                    real_cwd,
                ),
            )

    def test_edit_hook_cursor_ignores_nonexistent_workspace_root_and_preserves_cwd(self):
        script = Path(__file__).resolve().parents[1] / "edit.py"
        missing_workspace = Path(tempfile.gettempdir()) / f"jugg-fake-cursor-ws-{os.getpid()}"
        self.assertFalse(missing_workspace.exists())
        relative_path = "app/src/main/java/com/example/myapplication/HookEdit.kt"

        with tempfile.TemporaryDirectory() as home, tempfile.TemporaryDirectory() as cwd:
            session_id = "s-cursor-missing-ws-relative"
            payload = {
                "session_id": session_id,
                "hook_event_name": "afterFileEdit",
                "file_path": relative_path,
                "edits": [{"old_string": "old", "new_string": "new"}],
                "workspace_roots": [str(missing_workspace)],
            }
            env = {**os.environ, "HOME": home, "USERPROFILE": home}
            result = subprocess.run(
                [sys.executable, str(script), "--client", "cursor"],
                input=json.dumps(payload),
                capture_output=True,
                text=True,
                cwd=cwd,
                env=env,
                check=False,
            )
            state_path = state_file_path(Path(home), str(Path(cwd).resolve()), session_id)
            state = json.loads(state_path.read_text(encoding="utf-8"))
            expected_cwd = str(Path(cwd).resolve())
            expected_file = str((Path(cwd) / relative_path).resolve(strict=False))

            self.assertEqual(0, result.returncode)
            self.assertEqual(expected_cwd, state.get("projectCwd"))
            self.assertEqual([expected_cwd], state.get("workspaceRoots"))
            self.assertEqual([expected_file], state.get("sessionWriteFiles"))

        with tempfile.TemporaryDirectory() as home, tempfile.TemporaryDirectory() as project_dir:
            project = Path(project_dir)
            _complete_flag(project)
            source = project / relative_path
            source.parent.mkdir(parents=True)
            source.write_text("class HookEdit", encoding="utf-8")
            session_id = "s-cursor-missing-ws-absolute"
            payload = {
                "session_id": session_id,
                "hook_event_name": "afterFileEdit",
                "file_path": str(source),
                "edits": [{"old_string": "old", "new_string": "new"}],
                "workspace_roots": [str(missing_workspace)],
            }
            env = {**os.environ, "HOME": home, "USERPROFILE": home}
            result = subprocess.run(
                [sys.executable, str(script), "--client", "cursor"],
                input=json.dumps(payload),
                capture_output=True,
                text=True,
                cwd=project_dir,
                env=env,
                check=False,
            )
            state_path = state_file_path(Path(home), str(project.resolve()), session_id)
            state = json.loads(state_path.read_text(encoding="utf-8"))

            self.assertEqual(0, result.returncode)
            self.assertEqual([str(project.resolve())], state.get("workspaceRoots"))
            self.assertEqual([str(project.resolve())], state.get("projectCwds"))
            self.assertEqual([str(source.resolve())], state.get("sessionWriteFiles"))

    def test_edit_hook_non_cursor_ignores_nonexistent_workspace_root_and_uses_cwd(self):
        script = Path(__file__).resolve().parents[1] / "edit.py"
        missing_workspace = Path(tempfile.gettempdir()) / f"jugg-fake-claude-ws-{os.getpid()}"
        self.assertFalse(missing_workspace.exists())
        relative_path = "app/src/main/java/HookEdit.kt"

        with tempfile.TemporaryDirectory() as home, tempfile.TemporaryDirectory() as project_dir:
            project = Path(project_dir)
            _complete_flag(project)
            session_id = "s-claude-missing-ws-relative"
            payload = {
                "session_id": session_id,
                "workspace_roots": [str(missing_workspace)],
                "tool_name": "Edit",
                "tool_input": {
                    "file_path": relative_path,
                    "old_string": "a",
                    "new_string": "b",
                },
            }
            env = {**os.environ, "HOME": home, "USERPROFILE": home}
            result = subprocess.run(
                [sys.executable, str(script), "--client", "claude"],
                input=json.dumps(payload),
                capture_output=True,
                text=True,
                cwd=project_dir,
                env=env,
                check=False,
            )
            state_path = state_file_path(Path(home), str(project.resolve()), session_id)
            state = json.loads(state_path.read_text(encoding="utf-8"))
            expected_file = str((project / relative_path).resolve(strict=False))

            self.assertEqual(0, result.returncode)
            self.assertEqual([str(project.resolve())], state.get("workspaceRoots"))
            self.assertEqual([str(project.resolve())], state.get("projectCwds"))
            self.assertEqual([expected_file], state.get("sessionWriteFiles"))


if __name__ == "__main__":
    unittest.main()
