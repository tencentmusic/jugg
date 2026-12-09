# Standalone Runner Project-Switch Detection, Auto-Fallback, and `hasRun` Reset Parity

## Goal

Bring `StandaloneConfigurationRunner` into parity with IDEA's `JuggRunningTask` across three execution-lifecycle contracts (FIX-32 / `M5-13`):

1. Detect cross-project switches via `LastCompileProjectRegistry` before compilation and record the current project in `finally`, preventing multi-worktree standalone daemons from pushing overlays onto another project's APK.
2. Honor `JuggSettings.isAutoFallbackToGradleWhenDeployError` by retrying once via a forced Gradle compile and install when an incremental deploy fails with fallback-eligible errors.
3. Set `RunResult.isNeedResetHasRun = true` when no device is connected after a Gradle compile or when an `INSTALL` deployment fails without fallback, so the next run after connecting/recovering a device deploys directly instead of misclassifying itself as a repeat no-change run.

## Scope

- `cmd_line/src/main/java/com/sickworm/intellij/jugg/cmdline/standalone/StandaloneConfigurationRunner.kt`
- `cmd_line/src/main/java/com/sickworm/intellij/jugg/cmdline/standalone/StandaloneProjectServices.kt`
- `cmd_line/src/test/java/com/sickworm/intellij/jugg/cmdline/standalone/StandaloneRunReportingTest.kt`
- `cmd_line/src/test/java/com/sickworm/intellij/jugg/cmdline/standalone/StandaloneRuntimeTest.kt`

## Root Cause & Approach

### Root Cause
- `StandaloneConfigurationRunner.runChain()` called `services.onBuildStarted()` without querying or recording `LastCompileProjectRegistry.INSTANCE`, leaving `runningTaskStatusManager.isProjectSwitchedThisRun = false` when switching between projects in a shared standalone daemon.
- `StandaloneConfigurationRunner.deploy()` returned immediately on deploy failure without checking `JuggSettings.isAutoFallbackToGradleWhenDeployError` and `deployResults.all { it.isCanFallback }`, silently ignoring the shared setting exposed by `jugg settings`.
- `StandaloneConfigurationRunner.deploy()` left `RunResult.isNeedResetHasRun` at its default `false` both when `devices.isEmpty()` after a Gradle build (also hardcoding `"Stop deploying."` instead of `"Stop installing."`) and when a `DeployType.INSTALL` deployment failed.

### Minimal Fix
- Pass `LastCompileProjectRegistry.INSTANCE.detectSwitch(options.projectRootPath)` into `StandaloneProjectServices.onBuildStarted(isProjectSwitched)`, OR-ing it into `runningTaskStatusManager.isProjectSwitchedThisRun` so any prior runtime-owner-change switch flag is preserved, and call `LastCompileProjectRegistry.INSTANCE.record(options.projectRootPath)` in `finally`.
- Loop compile/deploy in `StandaloneConfigurationRunner.runCompileAndDeploy()` with a single-retry `allowFallback` guard: clear `compileResult` before each attempt (so a fallback exception never inherits an earlier incremental compile outcome), set `handler.isForceGradleCompile = true` when an uncanceled incremental deploy fails with `deployResults.all { it.isCanFallback }` and `JuggSettings.isAutoFallbackToGradleWhenDeployError`, and fall back to `handler.isForceGradleCompile` in the catch path.
- In `StandaloneConfigurationRunner.deploy()`, set `isNeedResetHasRun = compileResult.isGradleCompile` (and `"Stop installing."` / `"Stop deploying."`) on empty device list, and set `isNeedResetHasRun = !allSuccess && deployResults.any { it.deployType == JuggDeployData.DeployType.INSTALL }` on failed deploy without fallback.

## TDD Verification

### Red (before production fix)
Command:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :cmd_line:test --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRunReportingTest' --no-daemon
```
Observed failure: `17 tests completed, 7 failed` — all 7 new regression tests failed as expected:
- `cross-project run detects project switch before compile and records current project afterward` (`expected:<[true]> but was:<[null]>`)
- `unexpected compile failure still records current project in switch registry` (`expected:<true> but was:<null>`)
- `deploy error auto-falls back to gradle compile once when setting is enabled` (`AssertionError: hot reload failed`)
- `deploy error auto-fallback does not loop when fallback deploy also fails` (`expected:<[false, true]> but was:<[false]>`)
- `exception during fallback compile does not inherit previous incremental compile success` (`expected:<[false, true]> but was:<[false]>`)
- `no connected device resets hasRun only after gradle compile` (`expected:<true> but was:<false>`)
- `failed install deploy marks run to reset hasRun while failed hot reload and succeeded install do not` (`expected:<true> but was:<false>`)

### Green (after production fix)
Command:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :cmd_line:test \
  --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRunReportingTest' \
  --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRuntimeTest' \
  :cmd_line:compileKotlin :idea:compileKotlin --no-daemon
```
Result: `BUILD SUCCESSFUL` — `StandaloneRunReportingTest` 17/17 passed, `StandaloneRuntimeTest` 19/19 passed (36/36 total, 0 failures), `:cmd_line:compileKotlin` and `:idea:compileKotlin` succeeded.

## Remaining Work

None. No user-facing CLI flags or `docs/ai/` architecture boundaries changed; `docs/ai/98_code_map.md` already documents `LastCompileProjectRegistry` as shared runtime infrastructure.
