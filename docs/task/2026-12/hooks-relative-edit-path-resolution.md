# Fix Relative Edit Path Resolution in Agent Hooks (`M8-10`)

## Goal

Ensure `hook_common.py` and `edit.py` resolve relative edited file paths against the session's workspace and project roots (`project_cwd`, `available_projects`, `workspace_roots`) instead of `os.getcwd()`, so Cursor (whose hook process CWD is outside the Android project, e.g. `~/.cursor`) and other clients with unrelated process CWDs accurately match `projectCwds` and record canonical `sessionWriteFiles` for Stop/Command Gate verification.

## Scope

- `docs/skills/hooks/hook_common.py`
- `docs/skills/hooks/edit.py`
- `docs/skills/hooks/tests/test_hook_projects.py`
- `docs/task/2026-12/hooks-relative-edit-path-resolution.md`

## Root Cause & Approach

### Root Cause
In `hook_common.py`, `project_cwds_for_files()` and `mark_session_write_seen()` both resolved relative paths using `canonical_path(path, os.getcwd())`. In Cursor (and any client where the hook process CWD differs from the workspace root), `afterFileEdit` payloads send workspace-relative `file_path` values while `os.getcwd()` is an unrelated directory (such as `~/.cursor` or `$HOME`). As a result:
- `project_cwds_for_files()` resolved relative paths under `os.getcwd()`, leaving `state["projectCwds"]` empty and putting bogus paths into `state["unmatchedFiles"]`.
- `mark_session_write_seen()` stored bogus paths in `state["sessionWriteFiles"]`, breaking file-level verification matching in `session_write_needs_verification()`.
- Additionally, `edit.py` passed `cwd` instead of `project_cwd` to `resolve_workspace_roots()`, missing the remembered `state["projectCwd"]` when a subsequent Cursor edit payload omitted `workspace_roots`.

### Minimal Fix
1. In `docs/skills/hooks/hook_common.py`:
   - Add `_normalize_base_cwds()` and `_resolve_file_path(value, base_cwds=None)`: leave absolute paths untouched; for relative paths, resolve against the first deduplicated candidate in `base_cwds` where the file exists on disk, falling back to the first non-empty candidate in `base_cwds`, and only falling back to `os.getcwd()` when no `base_cwds` candidates are supplied.
   - Add optional `base_cwds: list[str] | None = None` to `project_cwds_for_files()` and `mark_session_write_seen()` (backward-compatible defaults). When `base_cwds` is omitted in `mark_session_write_seen()`, derive fallback candidates from `state` (`projectCwd`, `projectCwds`, `availableProjects`, `workspaceRoots`) before falling back to `os.getcwd()`.
2. In `docs/skills/hooks/edit.py`:
   - Pass `project_cwd` to `resolve_workspace_roots(state, payload, project_cwd)` so Cursor's remembered `projectCwd` is preserved and `~/.cursor` is not scanned as a workspace root.
   - Construct ordered `base_cwds` prioritizing `project_cwd` when resolved differently from `cwd` (`[project_cwd, *available_projects, *workspace_roots]`), otherwise `[*workspace_roots, *available_projects, project_cwd]`, and pass `base_cwds` to both `project_cwds_for_files()` and `mark_session_write_seen()`.

## TDD Verification

### Red (Before Production Fix)
Command:
```bash
python3 -m unittest docs/skills/hooks/tests/test_hook_projects.py -v
```
Result: `Ran 10 tests in 0.975s — FAILED (failures=4, errors=1)`:
- All 4 `edit.py` subprocess regression tests (Cursor workspace root, Cursor remembered `projectCwd`, Cursor multi-root workspace, and Claude `payload["cwd"]` with unrelated process CWD) failed with `AssertionError: Lists differ: ['<project>'] != []` because `state["projectCwds"]` remained empty when relative paths were resolved against `os.getcwd()`.
- Direct helper test failed with `TypeError: project_cwds_for_files() got an unexpected keyword argument 'base_cwds'`.

### Green (After Production Fix)
Commands:
```bash
python3 -m unittest docs/skills/hooks/tests/test_hook_projects.py docs/skills/hooks/tests/test_hook_common_logging.py -v
python3 tools/check_python_compat.py --target agent_hooks
python3 -m py_compile docs/skills/hooks/hook_common.py docs/skills/hooks/edit.py docs/skills/hooks/tests/test_hook_projects.py
```
Result:
- `test_hook_projects.py` + `test_hook_common_logging.py`: `Ran 23 tests in 0.940s — OK` (10/10 in `test_hook_projects.py`, 13/13 in `test_hook_common_logging.py`).
- Python 3.7 static compatibility check (`tools/check_python_compat.py --target agent_hooks`) and `py_compile`: exit code `0`.

## Pre-merge Review Follow-up

### Caught Defect
Pre-merge audit (including cross-PR compatibility with PR `#92`'s `test_edit_hook_records_cursor_edit_for_android_source`) caught that `_directory_from_path_value()` in `docs/skills/hooks/hook_common.py` treated any path where `path.is_dir()` is `False`—including nonexistent `workspace_roots` entries like `/tmp/android-demo` or `/tmp/fake-workspace`—as `path.parent` (e.g. `/tmp` / `/private/tmp`). Because `resolve_project_cwd()` also called `_find_project_root_from_path()` directly on `PROJECT_CWD_KEYS`, a nonexistent workspace root climbed to its parent directory (`/tmp` or an ancestor Gradle project), dropped the real `cwd`, recorded the parent directory in `workspaceRoots`, and resolved relative edit paths under that parent directory instead of `cwd`.

### Minimal Fix
- `docs/skills/hooks/hook_common.py`:
  - Restrict `_directory_from_path_value()` to existing directories (`path.is_dir()` -> `path.resolve()`) and existing files (`path.is_file()` -> `path.parent.resolve()`, e.g. `.code-workspace`), returning `None` for nonexistent paths or `OSError`.
  - In `resolve_project_cwd()`, validate `PROJECT_CWD_KEYS` via `_directory_from_path_value()` before calling `_find_project_root_from_path()`, while preserving `FILE_PATH_KEYS` resolution for pending new files whose parent directory already exists.
- `docs/skills/hooks/tests/test_hook_projects.py`:
  - Add 3 regression tests covering `resolve_workspace_roots()` / `resolve_project_cwd()`, Cursor `edit.py` (relative and absolute edits with nonexistent `workspace_roots`), and non-Cursor `edit.py` with nonexistent `workspace_roots`.

### Red -> Green Verification
- **Red (before fix)**: `python3 -m unittest docs/skills/hooks/tests/test_hook_projects.py -v` -> `Ran 13 tests — FAILED (failures=3)`: all 3 new regression tests failed because nonexistent `workspace_roots` climbed to the parent temp directory (`.../T`), overwriting `projectCwd` and prepending the parent dir to `workspaceRoots`.
- **Green (after fix)**:
  - `python3 -m unittest docs/skills/hooks/tests/test_hook_projects.py docs/skills/hooks/tests/test_hook_common_logging.py -v` -> `Ran 26 tests — OK` (13/13 in `test_hook_projects.py`, 13/13 in `test_hook_common_logging.py`).
  - `python3 tools/check_python_compat.py --target agent_hooks` + `python3 -m py_compile docs/skills/hooks/hook_common.py docs/skills/hooks/edit.py docs/skills/hooks/tests/test_hook_projects.py` -> exit code `0`.
  - Cross-PR verification against `origin/bugfix/hooks-file-verification-filtering` (`#92`): `test_edit_hook_records_cursor_edit_for_android_source` and all 30 edit/cursor/workspace tests in `#92`'s `test_hook_reminders.py` passed (`Ran 30 tests — OK`).

## Remaining Work

- Coordinate a single `CLI_VERSION` / `SKILL.md` version bump when consolidating the parallel M8 hook/CLI fixes into `develop/4.0` so bundled hook auto-updates roll out cleanly without cross-PR merge conflicts.
