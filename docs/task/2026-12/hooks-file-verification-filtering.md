# Fix agent hooks file-level verification filtering and legacy state compatibility

## Goal

Restore accurate file-level verification filtering in Jugg agent hooks (`command.py`, `stop.py`, `start.py`, `hook_common.py`) across all supported agent clients, prevent out-of-project edits from triggering false `COMMAND GATE` / `STOP GATE` blocks, retain backward compatibility with pre-upgrade `sessionWriteFileNames` state files, and bring the hook unit test suite back to 100% green.

## Scope

- `docs/skills/hooks/hook_common.py`
- `docs/skills/hooks/command.py`
- `docs/skills/hooks/stop.py`
- `docs/skills/hooks/start.py`
- `docs/skills/hooks/tests/test_hook_projects.py`
- `docs/skills/hooks/tests/test_hook_reminders.py`
- `docs/skills/hooks/tests/test_hooks_guard.py`

## Root Cause & Approach

Commits `783607545` and `d5c7dd5b9` migrated session write tracking from basenames (`sessionWriteFileNames`) to canonical file paths (`sessionWriteFiles`), introducing three regressions plus 11 stale test assertions:

1. **Non-Antigravity `command.py` disabled file filtering**: `_evaluate_gradle_target` set `verification_project = target_project_cwd if (client == "antigravity" or used_fallback) else None`, passing `project_dir=None` for Claude, Codex, Cursor, Gemini, and CodeBuddy inside a project and bypassing `sessionWriteFiles` matching completely.
   - **Fix**: Pass `target_project_cwd` unconditionally to `session_write_needs_verification`.
2. **Out-of-project edits inverted into verification blocks**: In `hook_common.py::session_write_needs_verification`, when `sessionWriteFiles` contained only paths outside `project_dir`, `relevant_files` was empty, so `if relevant_files and status_paths:` skipped filtering and fell through to the timestamp comparison, falsely returning `True`. Additionally, `stop.py` printed all `pending_statuses` in its `STOP GATE` summary rather than only projects requiring verification.
   - **Fix**: When `sessionWriteFiles` contains valid recorded paths and none are under `project_dir`, return `False` unless `status` explicitly reports one of those recorded paths (handling subdirectory CWD). Filter `stop.py` summary entries to `verifiable_statuses`.
3. **Dropped backward compatibility for legacy `sessionWriteFileNames`**: Pre-upgrade `.state/*.json` files were no longer read by `has_session_write_seen` / `session_write_needs_verification` or cleared by `start.py::TURN_STATE_KEYS`.
   - **Fix**: Keep `SESSION_WRITE_FILE_NAMES_KEY` fallback reading when `sessionWriteFiles` is absent/empty, and include it in `start.py::TURN_STATE_KEYS` for clean turn rollover. Align the 11 stale `test_edit_hook_records_*` assertions in `test_hook_reminders.py` to assert full resolved paths under `sessionWriteFiles`.

## TDD Verification

### Red (before production fix)

- Full existing hook suite:
  ```bash
  python3 -m unittest discover -s docs/skills/hooks/tests -v
  ```
  Result: `Ran 96 tests — FAILED (failures=14)` (3 behavioral failures in `command.py`/`stop.py`/`start.py` + 11 stale `sessionWriteFileNames` assertions).
- Targeted new regression tests:
  ```bash
  PYTHONPATH=docs/skills/hooks/tests python3 -m unittest -v \
    test_hook_projects \
    test_hook_reminders.HookReminderDecisionTest.test_command_hook_allows_non_antigravity_when_pending_file_does_not_match_recorded_write_path \
    test_hook_reminders.HookReminderDecisionTest.test_command_hook_allows_when_recorded_write_is_outside_project \
    test_hooks_guard.StopHookGuardTest.test_stop_hook_allows_when_recorded_write_is_outside_project \
    test_hooks_guard.StopHookGuardTest.test_stop_hook_allows_when_in_project_recorded_write_path_is_not_pending \
    test_hooks_guard.StopHookGuardTest.test_stop_hook_summary_excludes_projects_without_matching_session_writes
  ```
  Result: `Ran 13 tests — FAILED (failures=10)` confirming all five non-Antigravity clients blocked in `command.py`, out-of-project writes fell through in `hook_common.py` / `command.py` / `stop.py`, legacy `sessionWriteFileNames` was ignored, and `stop.py` summary included unrelated pending projects.

### Green (after production fix)

- Python 3.7 static compatibility check:
  ```bash
  python3 tools/check_python_compat.py --target agent_hooks
  ```
  Result: exit code `0` (static AST/annotation checks passed; `python3.7` runtime not installed locally).
- Full hook test suite:
  ```bash
  python3 -m unittest discover -s docs/skills/hooks/tests -v
  ```
  Result: `Ran 104 tests in 51.382s — OK`.

## Remaining Work

- Per `docs/ai/08_cli_tools_list.md` §3.7, increment `CLI_VERSION` in `cmd_version.py` and `version`/`date` in `docs/skills/jugg-android-dev-loop/SKILL.md` once when integrating the M8 hook/CLI fix batch for release, so installed clients refresh the updated hook scripts without creating merge conflicts across parallel fix PRs.
