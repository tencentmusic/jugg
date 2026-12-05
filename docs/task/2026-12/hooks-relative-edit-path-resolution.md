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

## Remaining Work

- Coordinate a single `CLI_VERSION` / `SKILL.md` version bump when consolidating the parallel M8 hook/CLI fixes into `develop/4.0` so bundled hook auto-updates roll out cleanly without cross-PR merge conflicts.
