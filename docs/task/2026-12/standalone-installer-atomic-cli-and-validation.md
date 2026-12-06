# Standalone Installer Atomic CLI Replacement and Bundle Validation (`FIX-28` / `M5-05`)

## Goal

Fix `StandaloneRuntimeInstaller` so bundle upgrades validate `releaseBuildId` / `toolingReleaseBuildId` and `cli/` entries before mutating any target directory, replace `~/.jugg/bin` safely without destructive pre-deletion, and write standalone launcher scripts atomically.

## Scope

- `cmd_line/src/main/java/com/sickworm/intellij/jugg/cmdline/standalone/StandaloneRuntimeInstaller.kt`
- `cmd_line/src/test/java/com/sickworm/intellij/jugg/cmdline/standalone/StandaloneRuntimeInstallerTest.kt`

## Root Cause & Approach

1. **Missing `releaseBuildId` / `toolingReleaseBuildId` and `cli/` validation in `validateBundle()`**:
   - `validateBundle()` checked JAR and bootstrap file names, symlinks, and hashes, but never validated `releaseBuildId` / `toolingReleaseBuildId` against path traversal (`../`, `/abs`, `.`) or shell/batch metacharacters before resolving `standalone/releases/<buildId>`, `standalone/bootstrap/<buildId>`, and interpolating paths into `jugg-standalone` / `jugg-standalone.cmd`.
   - `validateBundle()` also did not check `cli/` (`jugg.py`, `jugg`, `jugg.cmd`, and absence of symlinks), causing failed installs to publish JARs, bootstrap files, and release manifests before `installPythonCli()` rejected the bundle.
   - **Fix**: Added `validateBuildId()` (strict `[A-Za-z0-9._-]+`, rejecting `.`, `..`, trailing `.`, and running `validateFileName()`) for both `releaseBuildId` and `toolingReleaseBuildId`, added non-empty `jarFileNames` check, and added `validateCliDir()` (checking `cli/` directory, regular non-symlink `jugg.py`/`jugg`/`jugg.cmd`, and rejecting any symlinks under `cli/`) directly inside `validateBundle()`.
2. **Destructive non-atomic `~/.jugg/bin` replacement in `installPythonCli()`**:
   - `installPythonCli()` previously called `cliDir.deleteRecursively()` before `moveAtomically(stageDir, cliDir)` and only set executable bits / normalized `jugg.cmd` CRLF after moving. When replacement fails (such as a locked file under `~/.jugg/bin` on Windows during IDEA background refresh), `deleteRecursively()` deletes unlocked files before `moveAtomically()` fails, leaving `~/.jugg/bin` corrupted.
   - **Fix**: Stage and fully prepare (`jugg`/`jugg.py` executable bits and `jugg.cmd` CRLF) inside `stageDir` before touching `cliDir`, then swap via backup rename (`cliDir` -> `backupDir`, `stageDir` -> `cliDir`), rolling back `backupDir` -> `cliDir` if the swap fails and cleaning up `stageDir`/`backupDir` without following symlinks.
3. **Non-atomic in-place writes in `installLaunchers()`**:
   - `installLaunchers()` truncated and overwrote `jugg-standalone`, `jugg-standalone.cmd`, and `jugg-standalone.bat` in-place via `writeText()` and set executable bits afterward.
   - **Fix**: Added `writeTextAtomically()` (write temp file in target directory, set executable bit before move when requested, `moveAtomically()` into place, delete temp file in `finally`) and reused it across `installLaunchers()` and `writeAtomically()`.

## TDD Verification

### Red (before production fix)

Command:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :cmd_line:test --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRuntimeInstallerTest' --no-daemon
```

Result: `10 tests completed, 4 failed` (all 4 new regression tests failed for the expected root causes):
- `invalid releaseBuildId is rejected before mutating target directories`: `AssertionError: Expected invalid releaseBuildId to fail: ../escaped. Expected an exception of class java.lang.IllegalStateException to be thrown, but was completed successfully.`
- `bundle with missing or symlinked cli is rejected before mutating target directories`: `AssertionError: Expected value to be false.` (JAR was already published to `storageDir` before `cli/` validation)
- `failed python cli replacement preserves existing bin directory`: `FileNotFoundException: .../home/bin/jugg (No such file or directory)` (`cliDir.deleteRecursively()` wiped `~/.jugg/bin` before `moveAtomically` failed)
- `install replaces launcher scripts atomically without mutating previous inodes`: `AssertionError: Old inode for jugg-standalone was overwritten in-place`

### Green (after production fix)

Commands:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :cmd_line:test --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRuntimeInstallerTest' --tests 'com.sickworm.intellij.jugg.cmdline.CmdLineDistributionArchitectureTest' --no-daemon
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :idea:test --tests 'com.sickworm.intellij.jugg.ide.logic.StandaloneBundleInstallServiceTest' :cmd_line:compileKotlin :idea:compileKotlin --no-daemon
```

Result:
- `StandaloneRuntimeInstallerTest`: `10/10` passed (`0` skipped, `0` failed)
- `CmdLineDistributionArchitectureTest`: `3/3` passed (`0` skipped, `0` failed)
- `StandaloneBundleInstallServiceTest`: `6/6` passed (`0` skipped, `0` failed)
- `:cmd_line:compileKotlin` and `:idea:compileKotlin`: `BUILD SUCCESSFUL`

## Remaining Work

None.
