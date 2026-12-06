# Standalone Startup Logger Lifecycle & Bootstrap Fix (FIX-05)

## Goal

Fix P0 lifecycle and path-collision bugs (`M1-03`, `M5-02`, `SEAM-05`) in standalone daemon startup logging, failure reporting, shutdown-hook classloading, and CLI log path handling so startup failures are reliably preserved and never corrupt project compile logs or legacy log symlinks.

## Scope

- `main/src/main/java/com/sickworm/intellij/jugg/logger/FileLogger.kt`
- `cmd_line/src/main/java/com/sickworm/intellij/jugg/cmdline/standalone/JuggDaemon.kt`
- `cmd_line/standalone_bootstrap/src/main/java/com/sickworm/intellij/jugg/bootstrap/StandaloneBootstrap.java`
- `docs/skills/jugg-android-dev-loop/scripts/py/jugg_paths.py`
- `docs/skills/jugg-android-dev-loop/scripts/py/jugglib.py`
- Regression tests in:
  - `main/src/test/java/com/sickworm/intellij/jugg/logger/FileLoggerTest.kt`
  - `cmd_line/src/test/java/com/sickworm/intellij/jugg/cmdline/standalone/StandaloneRuntimeTest.kt`
  - `cmd_line/standalone_bootstrap/src/test/java/com/sickworm/intellij/jugg/bootstrap/StandaloneBootstrapTest.java`
  - `docs/skills/jugg-android-dev-loop/scripts/py/test_jugg_paths.py`
  - `docs/skills/jugg-android-dev-loop/tests/test_jugglib.py`

## Root Cause & Approach

1. **JUL logger name collision and `compile_latest.log` hijack (`FileLogger.kt`)**:
   - `FileLogger.createStartupLogger(dir)` used `Logger.getLogger(dir.absolutePath)` and updated `compile_latest.log` / `compile_latest-1.log`.
   - When `StandaloneProjectServices` called `JuggLogger.register(logKey, standaloneCliLogDir)`, `FileLogger(logDir)` looked up the same JUL singleton, closed and removed `standalone_startup.0.log`'s handler, routed `System.out`/`System.err` into `compile_*.0.log`, clobbered `compile_latest-1.log`, and permanently silenced `System.out`/`System.err` on project close/unregister.
   - **Fix**: Give `createStartupLogger(dir)` a distinct JUL logger name (`"${dir.absolutePath}#startup"`) and set `manageLatestLinks = false` so startup logging never collides with project loggers or mutates `compile_latest*.log` links / compile log retention.

2. **Lost startup exceptions, leaked stdio/leases, and shutdown hook cleanup (`JuggDaemon.kt`)**:
   - `JuggDaemon.start()` leaked `JuggProcessLease` and partially initialized resources on failure.
   - `runStandaloneDaemon()` disposed `startupLogger` in `finally` before uncaught exceptions were recorded, never restored `System.out`/`System.err`, and left its shutdown hook registered on failure/normal exit.
   - **Fix**: Close `JuggDaemon` on `start()` failure (with independent `runCatching` cleanup steps and guaranteed `stoppedLatch.countDown()` in `close()`). In `runStandaloneDaemon()`, resolve canonical project dir for `JuggPathManager`, catch and log uncaught `Throwable` to `startupLogger.logger` with explicit handler flush before disposal, close `daemon`, unregister (or await if JVM shutdown is already in progress) the shutdown hook, and restore original `System.out`/`System.err` before disposing `startupLogger`.

3. **Premature `URLClassLoader.close()` before shutdown hooks (`StandaloneBootstrap.java`)**:
   - `StandaloneBootstrap.launch()` used `try (URLClassLoader loader = ...)`, closing `loader` immediately when `JuggDaemonKt.main` threw or exited, causing JVM shutdown hooks loaded by `loader` to fail with `NoClassDefFoundError` / `ClassNotFoundException`.
   - **Fix**: Keep the runtime `URLClassLoader` open in `launch()` until JVM exit (while restoring the thread context class loader in `finally` and keeping `verify()` closing its temporary `URLClassLoader`).

4. **CLI pre-creating legacy `{projectDir}/build/jugg/log/standlone_cli` before symlink (`jugg_paths.py`, `jugglib.py`)**:
   - `launch_standalone()` created a real directory at `{projectDir}/build/jugg/log/standlone_cli` and opened `standalone_startup.0.log` with `"w"` (non-append), diverging from `JuggPathManager.standaloneCliLogDir` on clean projects, risking Windows legacy symlink migration failure on open handles, and risking offset overwrites against `NoLockRotatingFileHandler` appends.
   - **Fix**: Add `standalone_project_log_dir(project_dir, root=None)` in `jugg_paths.py` matching `JuggPathManager.standaloneCliLogDir` (`<globalRoot>/log/<canonical_name>_<sha256_8>/standlone_cli`). Write `standalone_startup.0.log` there (truncated then opened in `"a"` append mode) and read `compile_latest.log` heartbeats from the global path first (with read-only fallback to the legacy path).

## TDD Verification

### Phase A — RED (Before Production Changes)

- `JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :main:test --tests 'com.sickworm.intellij.jugg.logger.FileLoggerTest' --no-daemon`
  - Failed (2/20): `Startup logger must not point compile_latest.log to standalone_startup.0.log` (`FileLoggerTest.kt:389`) and `Expected value to be true` on `startupLogger.logger !== secondCompile.logger` (`FileLoggerTest.kt:437`).
- `JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :cmd_line:test --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRuntimeTest.runStandaloneDaemon logs startup failure restores stdio and releases lease' :cmd_line:standalone_bootstrap:test --tests 'com.sickworm.intellij.jugg.bootstrap.StandaloneBootstrapTest.launchKeepsRuntimeClassLoaderOpenForShutdownHooksOnExit' --continue --no-daemon`
  - Failed (`StandaloneRuntimeTest`): `java.lang.AssertionError: System.out must be restored after daemon exit`.
  - Failed (`StandaloneBootstrapTest`): `java.lang.NoClassDefFoundError: com/sickworm/intellij/jugg/cmdline/standalone/ShutdownHookAction` / `ClassNotFoundException` from closed `URLClassLoader`.
- `python3 -m unittest docs/skills/jugg-android-dev-loop/tests/test_jugglib.py -v`
  - Failed (2/104): `launch.log_path` pointed to `{projectDir}/build/jugg/log/standlone_cli/standalone_startup.0.log` instead of global log dir; `_latest_standalone_runtime_log_line` returned `''`.

### Phase B — GREEN (After Production Changes)

- `JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :main:test --tests 'com.sickworm.intellij.jugg.logger.FileLoggerTest' :cmd_line:test --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRuntimeTest' :cmd_line:standalone_bootstrap:test --tests 'com.sickworm.intellij.jugg.bootstrap.StandaloneBootstrapTest' :cmd_line:compileKotlin :idea:compileKotlin --no-daemon`
  - Passed: `FileLoggerTest` 20/20, `StandaloneRuntimeTest` 19/19, `StandaloneBootstrapTest` 6/6, plus `:cmd_line:compileKotlin` and `:idea:compileKotlin` succeeded.
- `JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :main:test --tests 'com.sickworm.intellij.jugg.project.runtime.JuggPathManagerTest' :cmd_line:test --tests 'com.sickworm.intellij.jugg.cmdline.standalone.DaemonIdleTimerTest' --tests 'com.sickworm.intellij.jugg.cmdline.CmdLineDistributionArchitectureTest' --no-daemon`
  - Passed: all adjacent regression tests succeeded.
- `python3 -m unittest docs/skills/jugg-android-dev-loop/tests/test_jugglib.py -v`
  - Passed: 104/104.
- `python3 -m unittest discover -s docs/skills/jugg-android-dev-loop/scripts/py -p 'test_*.py' -v`
  - Passed: 36/36 (including `test_jugg_paths.py`).

## Remaining Work

- None. `CLI_VERSION` and `SKILL.md` are intentionally left untouched to avoid parallel PR merge conflicts; docs in `docs/ai/` can be updated after integration if needed.

## Pre-merge Review Follow-up

### Caught Defects

1. **Canonical path casing/symlink parity mismatch (`jugg_paths.py`)**:
   - `standalone_project_log_dir()` used `os.path.realpath(str(project_dir))`.
   - On macOS case-insensitive APFS, `os.path.realpath` preserves the caller's input casing (for example `/Users/.../ideaprojects/jugg/jugg_f2`), whereas Java `File.canonicalPath` resolves true on-disk casing via Darwin `F_GETPATH` (`/Users/.../IdeaProjects/jugg/jugg_f2`). This produced a different directory name and SHA-256 hash than `JuggPathManager.standaloneCliLogDir`, splitting startup logs across two directories.
   - On Windows Python 3.7, `os.path.realpath` aliases `os.path.abspath` without resolving symlinks/junctions, 8.3 short names, or true drive/directory casing.
2. **Windows symlink test portability (`test_jugg_paths.py`)**:
   - `test_standalone_project_log_dir_matches_canonical_project_hash` called `alias.symlink_to(project)` without catching `OSError` when Windows lacks symlink privileges / Developer Mode.

### Minimal Fix

- `docs/skills/jugg-android-dev-loop/scripts/py/jugg_paths.py`:
  - Added `_canonical_project_path()` (Python 3.7 compatible) using Darwin `fcntl.fcntl(fd, F_GETPATH=50, ...)` on macOS and Win32 `CreateFileW` + `GetFinalPathNameByHandleW` (stripping `\\?\` / `\\?\UNC\` and uppercasing drive letters, with `Path.resolve()` fallback) on Windows.
  - Walks up to the longest existing ancestor when leaf segments do not exist yet, then appends remaining normalized segments to match Java `File.canonicalPath`.
- `docs/skills/jugg-android-dev-loop/scripts/py/test_jugg_paths.py`:
  - Split symlink testing into `test_standalone_project_log_dir_follows_symlink` with `OSError` -> `skipTest` guard.
  - Added `test_standalone_project_log_dir_resolves_true_case_on_case_insensitive_fs` covering wrong-cased existing directories, non-existent leaf segments under wrong-cased ancestors, and wrong-cased symlinks.
- `docs/skills/jugg-android-dev-loop/tests/test_jugglib.py`:
  - Switched expected canonical path calculation in the two global log-dir tests from `os.path.realpath` to `Path(project_dir).resolve()` for Windows Python 3.7 8.3 temp-path parity.

### Red -> Green Verification

- **RED (before production fix)**:
  - `python3 -m unittest discover -s docs/skills/jugg-android-dev-loop/scripts/py -p 'test_jugg_paths.py' -v`
  - Failed (1/4): `test_standalone_project_log_dir_resolves_true_case_on_case_insensitive_fs` failed with `SubProject_5e94e9a4 != subproject_3140870b`.
- **GREEN (after production fix)**:
  - `python3 -m unittest discover -s docs/skills/jugg-android-dev-loop/scripts/py -p 'test_jugg_paths.py' -v` -> Passed (4/4).
  - `python3 -m unittest discover -s docs/skills/jugg-android-dev-loop/scripts/py -p 'test_*.py' -v` -> Passed (38/38).
  - `python3 -m unittest docs/skills/jugg-android-dev-loop/tests/test_jugglib.py` -> Passed (104/104).
  - `python3 -m unittest docs/skills/hooks/tests/test_hook_common_logging.py -v` -> Passed (13/13).
  - `python3 tools/check_python_compat.py --target jugg_cli` -> Passed (static Python 3.7 check clean; runtime skipped because `python3.7` binary is not installed locally).
  - Cross-verified with `jbr-17.0.12` Java `File.getCanonicalFile()` on macOS: exact `<name>_<sha256_8>` parity across mixed-case existing paths, wrong-cased symlinks, non-existent leaves, NFD/NFC Unicode (`caféapp` -> `CaféApp`), and `/Users/wormchen/ideaprojects/jugg/jugg_f2` vs `/Users/wormchen/IdeaProjects/jugg/jugg_f2` (`jugg_f2_3a8b9cf1`).
