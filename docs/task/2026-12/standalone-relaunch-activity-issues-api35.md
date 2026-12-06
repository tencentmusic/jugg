# Task Plan: Fix `StandaloneDeployEnvironment.hasRelaunchActivityIssues()` on Android 15+

## Goal

Stop the standalone runtime from unconditionally reporting pre-Meerkat Android 15 relaunch activity issues (`adb.api >= 35`), avoiding unnecessary cold restarts and the 5-second Compose resource transform-cache stall + double restart on Android 15+ devices.

## Scope

- `cmd_line/src/main/java/com/sickworm/intellij/jugg/cmdline/standalone/StandaloneDeployEnvironment.kt`
- `cmd_line/src/test/java/com/sickworm/intellij/jugg/cmdline/standalone/StandaloneRuntimeTest.kt`

## Root Cause & Approach

- **Root cause**: `StandaloneDeployEnvironment.hasRelaunchActivityIssues(adb, logger)` returned `adb.api >= 35`. However, the relaunch activity workaround in `JuggDeployOrchestrator` and `ComposeResourceRestartHelper` applies only when **both** the device is Android 15+ (`api >= 35`) **and** the deployer is below Android Studio Meerkat (`IdeaPlatformApi.kt:158-161`). The standalone runtime bundles the Quail 1 deployer (`deploy_compat/standalone_deployer`), which is five major versions newer than Meerkat, and `StandalonePlatformApi.isHasRelaunchActivityIssues()` already returns `false`. Returning `true` on API 35+ forced cold app restarts on every first deploy or full resource deploy and added a 5-second `ComposeResourceRestartHelper.waitUntilTransformCacheReady()` stall plus a second cold restart on first non-direct Compose resource overlays.
- **Minimal fix**: Change `StandaloneDeployEnvironment.hasRelaunchActivityIssues()` to return `false`, matching `StandalonePlatformApi` and the embedded Quail 1 deployer contract without introducing process-global `PlatformApi` coupling.

## TDD Verification

- **RED (before production fix)**:
  - Command:
    ```bash
    JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
      ./gradlew :cmd_line:test \
      --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRuntimeTest.standalone deploy environment reports no relaunch activity issues on Android 15 and newer' \
      --no-daemon
    ```
  - Result: **FAILED** (`1 test completed, 1 failed`) — `java.lang.AssertionError: Expected Quail standalone deployer not to report pre-Meerkat relaunch activity issues on API 35` at `StandaloneRuntimeTest.kt:466`.

- **GREEN (after production fix)**:
  - Command:
    ```bash
    JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
      ./gradlew :cmd_line:test \
      --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRuntimeTest' \
      :cmd_line:compileKotlin :idea:compileKotlin --no-daemon
    ```
  - Result: **PASSED** (`19 tests completed, 0 failed, 0 skipped`; `:cmd_line:compileKotlin` and `:idea:compileKotlin` succeeded).

## Remaining Work

None.
