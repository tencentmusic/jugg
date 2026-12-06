# Antigravity COMMAND GATE Bypass in Single-Nested-Project Workspaces (FIX-44 / M8-03)

## Goal

Ensure `docs/skills/hooks/command.py` enforces `COMMAND GATE` in workspaces containing a single nested Android project after `jugglib` unique-child auto-resolution (`f8dd41fae`) made `jugg status` succeed from the parent workspace directory.

## Scope

- `docs/skills/hooks/command.py`
- `docs/skills/hooks/tests/test_hook_reminders.py`
- `docs/task/2026-12/antigravity-command-gate-nested-project.md`

## Root Cause & Approach

### Root Cause

1. In a parent workspace `/ws` (without Gradle or Jugg baseline markers) containing a single nested Android project `/ws/app`, `edit.py` records `state["projectCwds"] = ["/ws/app"]` and `state["sessionWriteFiles"] = ["/ws/app/src/.../HookEdit.kt"]`.
2. When `command.py` intercepts `cd app && ./gradlew ...` from `/ws`, `project_cwd` is `/ws` and `command.py` previously called `read_status_snapshot(home, "/ws")` unconditionally first.
3. Because `jugglib._resolve_child_project_for_parent_dir` auto-resolves the unique child project `/ws/app`, `read_status_snapshot(home, "/ws")` succeeds with `status == "OK"`, causing `command.py` to skip `_candidate_project_cwds` and build `targets = [("/ws", structured, False)]`.
4. `_evaluate_gradle_target` then checks `"/ws" in state["projectCwds"]` (`["/ws/app"]`), which evaluates to `False` for Antigravity and silently allows the raw Gradle command (bypassing `COMMAND GATE`). Additionally, relative file paths in `status.data.files` would be resolved against `/ws` instead of `/ws/app` during `session_write_needs_verification`.

### Minimal Fix

- Add `_canonical_dir`, `_is_direct_project_cwd`, `_project_cwd_in_recorded_projects`, and `_resolve_status_targets` in `docs/skills/hooks/command.py`.
- When `state["projectCwds"]` has recorded candidate projects, `project_cwd` is not among them, and `project_cwd` does not itself carry Gradle (`PROJECT_ROOT_MARKERS`) or Jugg baseline (`COMPLETE_FLAG_RELATIVE_PATH`) markers, query `_candidate_project_cwds` first and fall back to `read_status_snapshot(home, project_cwd)` only if no candidate returns a snapshot.
- Preserve direct querying of `project_cwd` when `project_cwd` is itself a Gradle/Jugg project (protecting unedited sibling projects in multi-project workspaces) or when no session writes were recorded (preserving remote-compile blocking without writes).

## TDD Verification

### Red (before production fix)

Command:
```bash
python3 -m unittest \
  docs.skills.hooks.tests.test_hook_reminders.HookReminderDecisionTest.test_command_hook_blocks_nested_project_when_parent_workspace_auto_resolves \
  docs.skills.hooks.tests.test_hook_reminders.HookReminderDecisionTest.test_command_hook_allows_unedited_sibling_project_in_antigravity_workspace -v
```

Observed failure:
```text
FAIL: test_command_hook_blocks_nested_project_when_parent_workspace_auto_resolves
AssertionError: 'deny' != 'allow'
Ran 2 tests in 3.334s — FAILED (failures=1)
```

### Green (after production fix)

1. Targeted regression suite (7 tests — new + adjacent nested/Antigravity/remote command hook tests):
   ```bash
   python3 -m unittest \
     docs.skills.hooks.tests.test_hook_reminders.HookReminderDecisionTest.test_command_hook_blocks_nested_project_when_parent_workspace_auto_resolves \
     docs.skills.hooks.tests.test_hook_reminders.HookReminderDecisionTest.test_command_hook_allows_unedited_sibling_project_in_antigravity_workspace \
     docs.skills.hooks.tests.test_hook_reminders.HookReminderDecisionTest.test_command_hook_blocks_nested_project_from_parent_workspace_for_all_clients \
     docs.skills.hooks.tests.test_hook_reminders.HookReminderDecisionTest.test_command_hook_filters_to_mentioned_nested_project \
     docs.skills.hooks.tests.test_hook_reminders.HookReminderDecisionTest.test_antigravity_stop_checks_android_project_edited_from_parent_workspace \
     docs.skills.hooks.tests.test_hook_reminders.HookReminderDecisionTest.test_command_hook_denies_antigravity_raw_gradle_in_workspace \
     docs.skills.hooks.tests.test_hook_reminders.HookReminderDecisionTest.test_command_hook_blocks_once_for_remote_compile_without_session_write -v
   ```
   Result: `Ran 7 tests in 9.656s — OK`.

2. All `test_command_hook_*` tests in `test_hook_reminders.py`:
   ```bash
   python3 -m unittest -k test_command_hook docs/skills/hooks/tests/test_hook_reminders.py -v
   ```
   Result: 28/29 PASS; the single remaining failure (`test_command_hook_allows_when_pending_file_name_does_not_match_recorded_write`) is the pre-existing out-of-scope `M8-04` issue.

3. Adjacent hook test suites & Python 3.7 compatibility check:
   - `python3 -m unittest docs/skills/hooks/tests/test_hook_projects.py docs/skills/hooks/tests/test_hook_common_logging.py -v` -> `Ran 18 tests — OK`
   - `python3 -m unittest docs.skills.hooks.tests.test_hooks_guard.CursorImportedHooksTest -v` -> `Ran 6 tests — OK`
   - `python3 tools/check_python_compat.py --target agent_hooks` -> static Python 3.7+ check passed (exit 0)
   - `python3 -m py_compile docs/skills/hooks/command.py docs/skills/hooks/tests/test_hook_reminders.py` -> exit 0

## Remaining Work

- Bump `CLI_VERSION` (`cmd_version.py`) and `SKILL.md` frontmatter version/date when integrating the M8 batch into the release branch (deferred here to keep this PR conflict-free with parallel M8 fixes).
