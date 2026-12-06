# Clean reinstall and multi-APK retry on uninstalled apps in Standalone

## Goal

Prevent Standalone deployment recovery and `INSTALL_FAILED_INVALID_APK` multi-APK retries from crashing when a target package is not installed on the device, and ensure `deployHistoryManager.isCleanAndReinstall` is not left permanently wedged after settings-triggered clean reinstalls.

## Scope

- `main/src/main/java/com/sickworm/intellij/jugg/deploy/run/flow/DeployStateRecover.kt`
- `cmd_line/src/main/java/com/sickworm/intellij/jugg/cmdline/standalone/StandaloneDeployEnvironment.kt`
- `idea/src/test/java/com/sickworm/intellij/jugg/deploy/run/JuggDeployerHelperRecoverTest.kt`
- `idea/src/test/java/com/sickworm/intellij/jugg/deploy/run/JuggDeployerHelperDeployTest.kt`
- `cmd_line/src/test/java/com/sickworm/intellij/jugg/cmdline/standalone/StandaloneRuntimeTest.kt`

## Root Cause & Approach

1. **Unchecked `clearAppData` for history-triggered clean reinstall (`M3-05`)**:
   - `DeployStateRecover.recoverDeployState()` guarded `clearAppData` with `clearInstalledAppData()` (`isAppInstalled(device) == false` check) only when `isCleanReinstall == true`, whereas the `else if (isCleanAndReinstall)` branch (entered when `deployHistoryManager.isCleanAndReinstall == true` and `isCleanReinstall == false`) called `environment.clearAppData()` unconditionally.
   - On Standalone with an uninstalled app, `pm clear` failed and threw `IllegalStateException`, aborting recovery before reinstall completed and leaving `isCleanAndReinstall` stuck at `true`.
   - **Fix**: Collapse both branches into `if (isCleanAndReinstall) { clearInstalledAppData(device, progress) }`.

2. **Absent-package throws in Standalone `clearAppData` and `uninstall` (`M5-10`)**:
   - `StandaloneDeployEnvironment.clearAppData()` and `uninstall()` threw `IllegalStateException` whenever `pm clear` / `pm uninstall` did not output `"Success"`, unlike `IdeaDeployEnvironment`.
   - Absent packages produce `"Failed"` (`pm clear`) or `"Failure [DELETE_FAILED_INTERNAL_ERROR]"` / `"Failure [not installed for ...]"` / `"Failure [Unknown package: ...]"` (`pm uninstall`), breaking clean reinstall on uninstalled apps and aborting `JuggDeployerHelper.tryRetryInstall()` across multi-APK sets when one package is absent.
   - **Fix**: In `StandaloneDeployEnvironment.checkPackageCommand()`, retain the zero-overhead `"Success"` fast path; when output matches a known absent-package failure (`Failed`, `DELETE_FAILED_INTERNAL_ERROR`, `not installed`, `Unknown package`), verify via `pm path <packageName>` that the package is genuinely absent (blank output) and return cleanly with a debug log. Real errors (installed-package failures, `SecurityException`, `DELETE_FAILED_USER_RESTRICTED`, empty adb response, non-blank `pm path` errors, and offline/IO exceptions) continue to fail loudly.

## TDD Verification

### Red (before production edits)

1. `DeployStateRecover` & `JuggDeployerHelper` recovery flow:
   ```bash
   JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :idea:test \
     --tests 'com.sickworm.intellij.jugg.deploy.run.JuggDeployerHelperRecoverTest.recoverDeployState should skip clearAppData when history requires clean reinstall and app is not installed' \
     --tests 'com.sickworm.intellij.jugg.deploy.run.JuggDeployerHelperDeployTest.history clean reinstall skips clearAppData and clears flag when app is not installed' \
     --no-daemon
   ```
   - `JuggDeployerHelperRecoverTest`: failed with `java.lang.IllegalStateException: Standalone clear app data failed for com.example.app: Failed` at `DeployStateRecover.kt:56`.
   - `JuggDeployerHelperDeployTest`: failed with `java.lang.AssertionError: Standalone clear app data failed for com.example.app: Failed` at `JuggDeployerHelperDeployTest.kt:811`.

2. `StandaloneDeployEnvironment` absent-package tolerance:
   ```bash
   JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :cmd_line:test \
     --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRuntimeTest.standalone deploy environment tolerates absent package during clearAppData and uninstall' \
     --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRuntimeTest.standalone deploy environment throws on real errors during clearAppData and uninstall' \
     --no-daemon
   ```
   - `StandaloneRuntimeTest`: failed with `java.lang.IllegalStateException: Standalone clear app data failed for com.example.missing: Failed` at `StandaloneDeployEnvironment.kt:60`.

### Green (after production edits)

1. Targeted `:idea` deploy recovery/deploy/retry suites:
   ```bash
   JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :idea:test \
     --tests 'com.sickworm.intellij.jugg.deploy.run.JuggDeployerHelperRecoverTest' \
     --tests 'com.sickworm.intellij.jugg.deploy.run.JuggDeployerHelperDeployTest' \
     --tests 'com.sickworm.intellij.jugg.deploy.run.DeployRetryHandlerTest' \
     --no-daemon
   ```
   - Passed: `JuggDeployerHelperRecoverTest` (16/16), `JuggDeployerHelperDeployTest` (20/20), `DeployRetryHandlerTest` (20/20).

2. Targeted `:cmd_line` standalone suites and cross-module compile checks:
   ```bash
   JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :cmd_line:test \
     --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRuntimeTest' \
     --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneDeployTargetManagerTest' \
     --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRunReportingTest' \
     :main:compileKotlin :idea:compileKotlin :cmd_line:compileKotlin \
     --no-daemon
   ```
   - Passed: `StandaloneRuntimeTest` (20/20), `StandaloneDeployTargetManagerTest` (2/2), `StandaloneRunReportingTest` (9/9); `:main`, `:idea`, `:cmd_line` compile cleanly.

3. Adjacent `:main` clean-reinstall and settings-effects tests:
   ```bash
   JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :main:test \
     --tests 'com.sickworm.intellij.jugg.ai.mcp.actions.CleanReinstallApkMcpToolActionTest' \
     --tests 'com.sickworm.intellij.jugg.ide.bean.JuggSettingsEffectsFlowTest' \
     --no-daemon
   ```
   - Passed: `CleanReinstallApkMcpToolActionTest` (2/2), `JuggSettingsEffectsFlowTest` (3/3).

## Remaining Work

None. No user-facing Wiki or `docs/ai/` architectural contract changes are required.
