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
