# Fix Stale `TapBuildParamsTest` Unit Tests for Mandatory `--unit dp|px`

## Goal

Restore `docs/skills/jugg-android-dev-loop/tests/test_cmd.py` to 100% green after `develop/4.0` commit `b32b9fdd7` (`[feature][cli] require explicit units for absolute tap coordinates`) made `--unit dp|px` mandatory for absolute coordinate tap and swipe calls in `cmd_tap.py`, and add direct unit coverage for the `--unit` validation contract in `TapBuildParamsTest`.

## Scope

- `docs/skills/jugg-android-dev-loop/tests/test_cmd.py`
- No production CLI script changes (`cmd_tap.py` already enforces the documented `--unit dp|px` contract in `docs/ai/08_cli_tools_list.md`).

## Root Cause & Approach

### Root Cause

Commit `b32b9fdd7` updated `docs/skills/jugg-android-dev-loop/scripts/py/cmd/cmd_tap.py` so absolute coordinate mode (`--x` / `--y`) requires `--unit dp` or `--unit px` and rejects `--unit` for non-absolute modes (`--text` or `--xPercent` / `--yPercent`). That commit updated `test_jugglib.py` round-trip tests, but left two tests in `TapBuildParamsTest` (`test_coordinate_mode` and `test_swipe_with_full_coords`) omitting `--unit`, causing 2 live `SystemExit: 1` errors in `test_cmd.py`.

### Approach

Update `TapBuildParamsTest` in `docs/skills/jugg-android-dev-loop/tests/test_cmd.py`:

1. Update `test_coordinate_mode` to verify both `--unit dp` and `--unit px` build expected MCP `tap` params including `"unit"`.
2. Update `test_swipe_with_full_coords` to supply `--unit px` and assert `"x"`, `"y"`, `"unit"`, `"endX"`, and `"endY"`.
3. Update `test_swipe_without_end_coords_fails` to supply `--unit px` and verify exit code `1` with the missing end-coordinates error on stderr.
4. Add direct negative unit tests verifying:
   - Missing `--unit` with `--x` / `--y` exits with code `1` and stderr `"Absolute coordinates require --unit dp or px"`.
   - Invalid `--unit` (`sp`) with `--x` / `--y` exits with code `1` and stderr `"Absolute coordinates require --unit dp or px"`.
   - Passing `--unit` with non-absolute modes (`--text`, `--xPercent` / `--yPercent`) exits with code `1` and stderr `"--unit requires absolute --x and --y coordinates"`.

## TDD Verification

### Red (before fix)

- Command: `python3 -m unittest docs/skills/jugg-android-dev-loop/tests/test_cmd.py -v`
- Result: `Ran 38 tests in 0.086s` — `FAILED (errors=2)`:
  - `TapBuildParamsTest.test_coordinate_mode`: `SystemExit: 1` (`Absolute coordinates require --unit dp or px`)
  - `TapBuildParamsTest.test_swipe_with_full_coords`: `SystemExit: 1` (`Absolute coordinates require --unit dp or px`)

### Green (after fix)

- Command: `python3 -m unittest docs/skills/jugg-android-dev-loop/tests/test_cmd.py -v`
- Result: `Ran 41 tests in 0.038s` — `OK` (41/41 passing).
- Adjacent CLI suite: `python3 -m unittest docs/skills/jugg-android-dev-loop/tests/test_cmd.py docs/skills/jugg-android-dev-loop/tests/test_cmd_settings.py docs/skills/jugg-android-dev-loop/tests/test_cmd_status.py docs/skills/jugg-android-dev-loop/tests/test_cmd_version.py docs/skills/jugg-android-dev-loop/tests/test_jugglib.py` -> `Ran 152 tests in 1.126s` — `OK`.
- Script unit suite: `python3 -m unittest discover -s docs/skills/jugg-android-dev-loop/scripts/py -p 'test_*.py'` -> `Ran 35 tests in 0.025s` — `OK`.

## Remaining Work

None.
