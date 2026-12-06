# Request-Scoped Device Selection and Offline `ANDROID_SERIAL` Fix

## Goal

Fix request-scoped device deployment and standalone offline `ANDROID_SERIAL` handling (`M3-04`, `M5-08`, `M7-07`):

1. Prevent `StandaloneDeployTargetManager.getSelectedDevices()` from throwing an uncaught `IllegalStateException` when `ANDROID_SERIAL` points to an offline or missing serial, so `status`, `compile`, `restart`, UI/log inspection tools, error log dumps, and explicit `--serial <other-online-serial>` requests do not fail with HTTP 500.
2. Ensure `JuggDeployerHelper` and `DeployStateRecover` use the request-scoped `deployOptions.device` / `device` instead of 0-arg `deployStateManager.updateDeployState()` and `deployTargetManager.hasDevice`, so explicit `--serial` / MCP `serial` deployments succeed even when IDE toolbar selection is empty or `ANDROID_SERIAL` is offline.

## Scope

- `main/src/main/java/com/sickworm/intellij/jugg/deploy/IDeployTargetManager.kt`
- `cmd_line/src/main/java/com/sickworm/intellij/jugg/cmdline/standalone/StandaloneDeployTargetManager.kt`
- `cmd_line/src/main/java/com/sickworm/intellij/jugg/cmdline/standalone/StandaloneConfigurationRunner.kt`
- `main/src/main/java/com/sickworm/intellij/jugg/deploy/DeployStateManager.kt`
- `main/src/main/java/com/sickworm/intellij/jugg/ai/mcp/DeviceSelectionResolver.kt`
- `main/src/main/java/com/sickworm/intellij/jugg/ai/mcp/actions/RestartAppMcpToolAction.kt`
- `main/src/main/java/com/sickworm/intellij/jugg/ai/mcp/actions/GetStatusMcpToolAction.kt`
- `main/src/main/java/com/sickworm/intellij/jugg/deploy/run/JuggDeployerHelper.kt`
- `main/src/main/java/com/sickworm/intellij/jugg/deploy/run/flow/DeployStateRecover.kt`
- Targeted unit tests in `:cmd_line`, `:main`, and `:idea`.

## Root Cause & Approach

1. **Offline `ANDROID_SERIAL` threw uncaught `IllegalStateException` (`M5-08`, `M7-07`)**:
   - `StandaloneDeployTargetManager.getSelectedDevices()` threw `IllegalStateException("Selected device $selectedSerial is not online.")` whenever the daemon's inherited `ANDROID_SERIAL` was offline. Callers (`DeployStateManager.getNewDeployState()`, `GetStatusMcpToolAction`, `RestartAppMcpToolAction`, `DeviceSelectionResolver`, `JuggCompilerHelper`, `StandaloneConfigurationRunner`, and `dumpErrorLogs()`) did not catch it, causing HTTP 500 errors and breaking `compile` and `--serial` commands.
   - **Fix**: Return `emptyList()` (with debug logging) from `StandaloneDeployTargetManager.getSelectedDevices()` when `ANDROID_SERIAL` is offline, and expose `IDeployTargetManager.getSelectedDeviceUnavailableReason(): String? = null` so standalone callers (`DeviceSelectionResolver`, `RestartAppMcpToolAction`, `DeployStateManager`, `StandaloneConfigurationRunner`) preserve strict no-fallback behavior and surface `"Selected device <serial> is not online."`. Also guard `DeviceSelectionResolver`, `RestartAppMcpToolAction`, and `GetStatusMcpToolAction` against exceptions thrown by any `IDeployTargetManager` implementation so MCP actions always return structured responses instead of HTTP 500.
2. **Deploy and recovery ignored request-scoped `device` (`M3-04`)**:
   - `JuggDeployerHelper.kt:132` called 0-arg `deployStateManager.updateDeployState()`, `JuggDeployerHelper.kt:259` checked `deployTargetManager.hasDevice` (`getSelectedDevices().isNotEmpty()`), and `DeployStateRecover.kt:222` called 0-arg `deployStateManager.updateDeployState()`.
   - **Fix**: Call `deployStateManager.updateDeployState(deployOptions.device)` in `JuggDeployerHelper.deploy()`, check `!device.isOnline` in `JuggDeployerHelper.deployIncrementalChanges()`, and call `deployStateManager.updateDeployState(device)` in `DeployStateRecover.waitingForDeployable()`.

## TDD Verification

### Red (before production fix)

1. `:cmd_line:test --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneDeployTargetManagerTest' --no-daemon`
   - Failed: `offline ANDROID_SERIAL returns empty selection without throwing and allows explicit serial` failed in child JVM with `ANDROID_SERIAL=offline-serial`: `java.lang.IllegalStateException: Selected device offline-serial is not online. at StandaloneDeployTargetManager.getSelectedDevices(StandaloneDeployTargetManager.kt:32)`.
2. `:main:test --tests 'com.sickworm.intellij.jugg.ai.mcp.DeviceSelectionResolverTest' --tests 'com.sickworm.intellij.jugg.ai.mcp.actions.RestartAppMcpToolActionTest' --tests 'com.sickworm.intellij.jugg.ai.mcp.actions.GetStatusMcpToolActionTest' --no-daemon`
   - Failed (3/35): uncaught `java.lang.IllegalStateException: Selected device dev-offline is not online.` at `DeviceSelectionResolver.kt:21`, `RestartAppMcpToolAction.kt:42`, and `GetStatusMcpToolAction.kt:173`.
3. `:idea:test --tests 'com.sickworm.intellij.jugg.deploy.run.JuggDeployerHelperDeployTest.deploy should use request-scoped device when selected devices are empty' --tests 'com.sickworm.intellij.jugg.deploy.run.JuggDeployerHelperDeployTest.deploy should fail when request-scoped device is offline even if another device is selected' --tests 'com.sickworm.intellij.jugg.deploy.run.JuggDeployerHelperRecoverTest.tryDryDeploy should update request-scoped device state while waiting for deployable' --no-daemon`
   - Failed (3/3): `IllegalStateException` at `JuggDeployerHelper.kt:132` and `DeployStateRecover.kt:222`, and offline device bypassing line 259 because `deployTargetManager.hasDevice` was `true`.

### Green (after production fix)

- `./gradlew :cmd_line:test --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneDeployTargetManagerTest' --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRunReportingTest' --no-daemon` -> 12/12 passed.
- `./gradlew :main:test --tests 'com.sickworm.intellij.jugg.ai.mcp.DeviceSelectionResolverTest' --tests 'com.sickworm.intellij.jugg.ai.mcp.actions.DeviceSerialActionTest' --tests 'com.sickworm.intellij.jugg.ai.mcp.actions.GetStatusMcpToolActionTest' --tests 'com.sickworm.intellij.jugg.ai.mcp.actions.RestartAppMcpToolActionTest' --tests 'com.sickworm.intellij.jugg.deploy.DeployStateManagerTest' --no-daemon` -> 42/42 passed.
- `./gradlew :idea:test --tests 'com.sickworm.intellij.jugg.deploy.run.JuggDeployerHelperDeployTest' --tests 'com.sickworm.intellij.jugg.deploy.run.JuggDeployerHelperRecoverTest' --tests 'com.sickworm.intellij.jugg.deploy.run.DeployRetryHandlerTest' --tests 'com.sickworm.intellij.jugg.deploy.run.JuggDeployerHelperDeployFlowTest' --no-daemon` -> 99/99 passed.
- `./gradlew :main:compileKotlin :idea:compileKotlin :cmd_line:compileKotlin --no-daemon` -> `BUILD SUCCESSFUL`.

## Remaining Work

None. Real multi-device manual E2E verification (`ANDROID_SERIAL=offline` + `--serial <online>` and IDEA empty toolbar + MCP `serial`) remains part of release E2E testing when two physical/emulator devices are attached.
