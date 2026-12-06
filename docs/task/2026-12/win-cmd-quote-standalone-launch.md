# Fix Windows `cmd /c` outer-quote stripping for standalone launch and `jugg stop`

## Goal

Prevent Windows `cmd.exe /c` quote-stripping failures when launching the standalone daemon (`launch_standalone`) or stopping standalone daemons (`jugg stop`) with launcher or project paths containing spaces or `cmd.exe` metacharacters (`&`, `(`, `)`, etc.).

## Scope

- `docs/skills/jugg-android-dev-loop/scripts/py/jugglib.py`
- `docs/skills/jugg-android-dev-loop/scripts/py/cmd/cmd_stop.py`
- `docs/skills/jugg-android-dev-loop/tests/test_jugglib.py`
- `docs/skills/jugg-android-dev-loop/tests/test_cmd.py`

## Root Cause & Approach

### Root Cause

Both `launch_standalone` (`jugglib.py`) and `cmd_stop` (`cmd_stop.py`) invoked Windows `.bat`/`.cmd` launchers as a list `["cmd", "/c", *command]`. On Windows, Python's `subprocess` formats list arguments with `subprocess.list2cmdline(...)`, yielding command lines such as:

```text
cmd /c "C:\Users\John Doe\.jugg\standalone\bin\jugg-standalone.bat" --project-dir "C:\Users\John Doe\My App"
```

Under `cmd.exe /c` (without `/s`), when the command string starts with `"` and contains more than two quote characters or special characters (`&<>()@^|`) between quotes, `cmd.exe` strips the first and last `"` characters, corrupting the command line and failing immediately. In addition, `subprocess.list2cmdline` does not quote arguments containing `cmd.exe` metacharacters (such as `&` or `()`) when no whitespace is present.

### Approach

- Add a shared `_standalone_launcher_command(launcher, args)` helper (and `_quote_windows_cmd_arg`) in `jugglib.py`.
- On Windows (`sys.platform == "win32"`) for `.bat`/`.cmd` launchers, quote each argument containing whitespace, quotes, or `cmd.exe` metacharacters while preserving MSVC backslash escaping before closing quotes, and return a single string `cmd /d /s /c "{inner}"`.
  - Passing a `str` (with `shell=False`) causes CPython on Windows to hand the string verbatim to `CreateProcess` without re-escaping.
  - `/d` disables `cmd.exe` AutoRun registry commands.
  - `/s` deterministically strips only the outermost outer quote pair, preserving all inner quoted arguments.
- Leave POSIX and non-batch Windows executables as argument lists unchanged.
- Reuse `_standalone_launcher_command` from both `launch_standalone` and `cmd_stop`.

## TDD Verification

### Red (before production fix)

Command:

```bash
python3 -m unittest \
  docs.skills.jugg-android-dev-loop.tests.test_jugglib.ResolvePortTest.test_launch_standalone_preserves_windows_quotes_for_spaced_and_meta_paths \
  docs.skills.jugg-android-dev-loop.tests.test_jugglib.ResolvePortTest.test_launch_standalone_quotes_windows_metacharacters_without_spaces \
  docs.skills.jugg-android-dev-loop.tests.test_cmd.StopCommandTest.test_windows_batch_launcher_uses_cmd_s_outer_quoting \
  docs.skills.jugg-android-dev-loop.tests.test_cmd.StopCommandTest.test_windows_batch_launcher_quotes_unspaced_metacharacters -v
```

Failure (4/4 failed):

```text
AssertionError: ['cmd', '/c', '.../Users/John Doe (Work)/.jugg/standalone/bin/jugg-standalone.bat', '--project-dir', '.../Users/John Doe/My App'] is not an instance of <class 'str'>
AssertionError: ['cmd', '/c', '.../A&B/jugg-standalone.cmd', '--project-dir', '.../work/R&D/App(1)'] is not an instance of <class 'str'>
AssertionError: ['cmd', '/c', '.../Program Files (x86)/Jugg & Tools/jugg-standalone.bat', '--stop-all'] is not an instance of <class 'str'>
AssertionError: ['cmd', '/c', '.../A&B/jugg-standalone.cmd', '--stop-all'] is not an instance of <class 'str'>
```

### Green (after production fix)

Commands & results:

- `python3 -m unittest docs/skills/jugg-android-dev-loop/tests/test_jugglib.py docs/skills/jugg-android-dev-loop/tests/test_cmd_settings.py docs/skills/jugg-android-dev-loop/tests/test_cmd_status.py docs/skills/jugg-android-dev-loop/tests/test_cmd_version.py docs.skills.jugg-android-dev-loop.tests.test_cmd.StopCommandTest` -> **Ran 120 tests, OK**
- `python3 -m unittest discover -s docs/skills/jugg-android-dev-loop/scripts/py -p 'test_*.py'` -> **Ran 35 tests, OK**
- `python3 tools/check_python_compat.py --target jugg_cli` -> **PASS** (static Python 3.7 AST check passed; local `python3.7` runtime not installed)

Note: In `docs/skills/jugg-android-dev-loop/tests/test_cmd.py`, all 6 `StopCommandTest` tests pass; the 2 `TapBuildParamsTest` errors (`Absolute coordinates require --unit dp or px`) are pre-existing on `75531fc86` and tracked separately.

## Remaining Work

- None for this bugfix. When merging the CLI/skills review batch into `develop/4.0`, bump `CLI_VERSION` in `cmd_version.py` and `SKILL.md` `version`/`date` once per `docs/ai/08_cli_tools_list.md` §3.7 to avoid merge conflicts across concurrent review PRs.
