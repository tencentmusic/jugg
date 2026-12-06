# CLI `jugg version` Outside Project Resolution (`M8-05`)

## Goal

Fix `jugg version` when run outside a single Android/Gradle project (such as `$HOME`, `/tmp`, or a multi-project parent directory) so it never fails on ambiguous child projects or `--runtime idea`, never passes a non-project working directory to `launch_standalone()`, and never creates `<cwd>/build/jugg/`, while preserving per-project runtime capability fidelity when run inside a real Android project.

## Scope

- `docs/skills/jugg-android-dev-loop/scripts/py/jugglib.py`
- `docs/skills/jugg-android-dev-loop/scripts/py/cmd/cmd_version.py`
- `docs/skills/jugg-android-dev-loop/tests/test_cmd_version.py`
- `docs/skills/jugg-android-dev-loop/tests/test_jugglib.py`

## Root Cause & Approach

### Root Cause
`cmd_version.py` called `jugglib.resolve_port()`, which assumes the current working directory maps to an initialized project:
1. In a multi-project parent directory (e.g., `~/IdeaProjects`), `_resolve_child_project_for_parent_dir()` exits with code `1` (`ERROR: Multiple Android/Gradle projects found`).
2. In a non-project directory with `--runtime idea`, `resolve_port()` exits with code `1` (`ERROR: No IDEA Runtime owns project '<cwd>'`) even when an IDEA Runtime is running.
3. In a non-project directory with no matching Runtime, `resolve_port()` invokes `launch_standalone(display_project_dir)`, passing `--project-dir <cwd>` and creating `<cwd>/build/jugg/log/standlone_cli/standalone_startup.0.log`.

### Approach
- Add `resolve_version_port()` (with helpers `_resolve_version_target_project()`, `_select_any_matching_runtime()`, `_select_version_runtime()`) in `jugglib.py`, and route `cmd_version()` through it.
- Resolve a target project only when `--project-dir` is explicit, an upward `settings.gradle(.kts)` exists, an active endpoint directly owns `display_project_dir`, or there is a unique child project in active endpoints or on disk (never failing on multiple children).
- When a target project is resolved, preserve `resolve_port()`'s project-aware runtime choice (owning IDEA → owning/reused standalone → zero-project standalone launch) so `jugg version` accurately reports the capabilities that project commands will use.
- When outside a single project (`target_project is None`), select any running Runtime matching `--runtime` (preferring IDEA), fail cleanly with `ERROR: No IDEA Runtime is available.` if `--runtime idea` has no IDEA endpoint, and otherwise launch a zero-project standalone daemon via `launch_standalone("")` (logging to `_cache_dir() / "standalone_startup.0.log"`).

## TDD Verification

### Red (before production fix)
Command:
```bash
python3 -m unittest docs/skills/jugg-android-dev-loop/tests/test_cmd_version.py -v
```
Result: **5 run, 2 FAIL, 2 ERROR**:
- `test_version_from_multi_project_parent_dir_connects_to_running_idea`: `SystemExit: 1` via `_fail_ambiguous_child_projects` (`jugglib.py:377`)
- `test_version_from_non_project_dir_with_idea_runtime_connects_to_running_idea`: `SystemExit: 1` (`ERROR: No IDEA Runtime owns project`) (`jugglib.py:820`)
- `test_version_from_non_project_dir_starts_zero_project_standalone_without_polluting_cwd`: `AssertionError: '--project-dir' unexpectedly found in ['.../jugg-standalone', '--project-dir', '.../home']`
- `test_version_inside_unowned_gradle_project_uses_standalone_instead_of_unrelated_idea`: `AssertionError: Expected: launch_standalone('') Actual: launch_standalone('.../my_app')`

### Green (after production fix)
Commands:
```bash
python3 -m unittest docs/skills/jugg-android-dev-loop/tests/test_cmd_version.py docs/skills/jugg-android-dev-loop/tests/test_jugglib.py docs/skills/jugg-android-dev-loop/tests/test_cmd_settings.py docs/skills/jugg-android-dev-loop/tests/test_cmd_status.py -v
python3 -m unittest discover -s docs/skills/jugg-android-dev-loop/scripts/py -p 'test_*.py' -v
python3 tools/check_python_compat.py --target jugg_cli
```
Result:
- `120 tests OK` across `test_cmd_version.py`, `test_jugglib.py`, `test_cmd_settings.py`, `test_cmd_status.py`
- `35 tests OK` across `docs/skills/jugg-android-dev-loop/scripts/py/test_*.py`
- `tools/check_python_compat.py --target jugg_cli` passed (Python 3.7 AST check)

## Remaining Work

- Coordinate the `CLI_VERSION` and `docs/skills/jugg-android-dev-loop/SKILL.md` version/date bump during integration of the batch of `develop/4.0` CLI fixes to avoid version-line merge conflicts across concurrent PRs.
