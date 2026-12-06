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

## Pre-merge review follow-up

- **Caught defect**: `resolveIdeJavaHome(isWindows)` only checked whether `bin/java` (or `bin/java.exe`) existed before unconditionally overwriting `ProcessBuilder.environment()["JAVA_HOME"]`. On IntelliJ IDEA's default non-SDK JBR or a custom non-SDK JBR (which provides `bin/java` without `bin/javac` / `jdk.compiler`), this overwrote a valid inherited JDK 11+ `JAVA_HOME` / `PATH` and caused `StandaloneRuntimeInstaller.validateEnvironment()` (`Runtime.version().feature() >= 11 && ToolProvider.getSystemJavaCompiler() != null`) to fail.
- **Minimal fix**: Guard `resolveIdeJavaHome(isWindows)` with `Runtime.version().feature() >= 11`, `ToolProvider.getSystemJavaCompiler() != null`, and executable `bin/java[.exe]` + `bin/javac[.exe]`; otherwise return `null` so the inherited environment (`JAVA_HOME` / `PATH`) is preserved.
- **Red (before follow-up fix)**:
  - Command:
    ```bash
    JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
      ./gradlew :idea:test --tests 'com.sickworm.intellij.jugg.ide.logic.StandaloneBundleInstallServiceTest' --no-daemon
    ```
  - Result: `10 tests completed, 2 failed`
    - `install preserves inherited JAVA_HOME when ide java home lacks javac`: failed with `Standalone Bundle installer exited with 1: A complete JDK 11+ is required to install Jugg standalone`
    - `install preserves inherited JAVA_HOME when ide jvm lacks system java compiler`: failed with `ComparisonFailure: expected:<.../Home[/.]> but was:<.../Home[]>` (overwrote inherited `JAVA_HOME` despite `--limit-modules java.base,java.compiler,jdk.unsupported`)
- **Green (after follow-up fix)**:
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
  - Result: `BUILD SUCCESSFUL` (`StandaloneBundleInstallServiceTest` 10/10, `StandaloneEmbeddedBundleTest` 2/2, `MarketplaceCompatibilityArchitectureTest` 1/1, `StandaloneRuntimeInstallerTest` 6/6, plus `:idea:compileKotlin`, `:idea:compileTestKotlin`, `:cmd_line:compileKotlin`).

## Remaining Work

None.
