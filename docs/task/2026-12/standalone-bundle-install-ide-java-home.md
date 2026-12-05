# Standalone Bundle Installer IDE `JAVA_HOME` Propagation

## Goal

Ensure `StandaloneBundleInstallService.install()` passes the IDE's own bundled JDK (`System.getProperty("java.home")`) as `JAVA_HOME` to the `install.sh` / `install.cmd` subprocess so installing or refreshing the Jugg standalone runtime succeeds on GUI-launched macOS/Windows Android Studio even when `JAVA_HOME` is unset, `java` is missing from `PATH`, or the environment's `JAVA_HOME` points to an incompatible JDK (such as JDK 8).

## Scope

- `idea/src/main/java/com/sickworm/intellij/jugg/ide/logic/StandaloneBundleInstallService.kt`
- `idea/src/test/java/com/sickworm/intellij/jugg/ide/logic/StandaloneBundleInstallServiceTest.kt`
- `docs/task/2026-12/standalone-bundle-install-ide-java-home.md`

## Root Cause & Approach

- **Root cause (`M6-05`, P1)**: `StandaloneBundleInstallService.install()` launched `sh <stageDir>/install.sh --managed-by=idea` (POSIX) or `cmd /c <stageDir>\install.cmd --managed-by=idea` (Windows) with a `ProcessBuilder` that only appended `JAVA_TOOL_OPTIONS` and inherited raw `System.getenv()`. Because both installer scripts resolve Java via `JAVA_HOME/bin/java[.exe]` and then `PATH` before failing with exit code `127`, GUI-launched Android Studio (where shell profiles are not loaded and `JAVA_HOME` is unset) failed with exit `127` or macOS `/usr/bin/java` stub failure, and environments with global JDK 8 `JAVA_HOME` failed with `UnsupportedClassVersionError`, even though the IDE's own bundled JBR 17+ (`System.getProperty("java.home")`) includes a complete JDK (`bin/java`, `bin/javac`, `jdk.compiler`).
- **Fix**: Resolve `System.getProperty("java.home")` in `StandaloneBundleInstallService.resolveIdeJavaHome(isWindows)` when non-blank and containing an executable `bin/java` (POSIX) or existing `bin/java.exe` (Windows), and set `environment()["JAVA_HOME"]` on the installer `ProcessBuilder`. Widen existing `install(bundle: File, pluginLibDir: File)` visibility from `private` to `internal` (matching `shouldInstallRuntime` and `installerFailureMessage`) so tests exercise the real installer subprocess path without adding test-only seams.

## TDD Verification

### Red (before fix)

- Command:
  ```bash
  JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
    ./gradlew :idea:test --tests 'com.sickworm.intellij.jugg.ide.logic.StandaloneBundleInstallServiceTest' --no-daemon
  ```
- Result: `8 tests completed, 2 failed`
  - `install propagates ide java home when JAVA_HOME is unset and java is not on PATH`: failed with `java.lang.IllegalStateException: Standalone Bundle installer exited with 127: jugg-standalone: Java was not found. Set JAVA_HOME or add java to PATH.`
  - `install overrides incompatible JAVA_HOME with ide java home`: failed with `java.lang.IllegalStateException: Standalone Bundle installer exited with 1: java.lang.UnsupportedClassVersionError: incompatible JDK 8`

### Green (after fix)

- Command:
  ```bash
  JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
    ./gradlew :idea:test \
      --tests 'com.sickworm.intellij.jugg.ide.logic.StandaloneBundleInstallServiceTest' \
      --tests 'com.sickworm.intellij.jugg.ide.logic.StandaloneEmbeddedBundleTest' \
      --tests 'com.sickworm.intellij.jugg.ide.logic.MarketplaceCompatibilityArchitectureTest' \
    :cmd_line:test \
      --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRuntimeInstallerTest' \
    :idea:compileKotlin :idea:compileTestKotlin :cmd_line:compileKotlin --no-daemon
  ```
- Result: `BUILD SUCCESSFUL`
  - `StandaloneBundleInstallServiceTest`: 8/8 passed
  - `StandaloneEmbeddedBundleTest`: 2/2 passed
  - `MarketplaceCompatibilityArchitectureTest`: 1/1 passed
  - `StandaloneRuntimeInstallerTest`: 6/6 passed
  - `:idea:compileKotlin`, `:idea:compileTestKotlin`, `:cmd_line:compileKotlin`: passed

## Remaining Work

None.
