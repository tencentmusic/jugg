# Align MCP `wait-logs` and `deploy` Per-Device Deploy Timestamp Keys

## Goal

Fix per-device `LastDeployTimestampRegistry` key mismatches when `--serial` is omitted in MCP `wait-logs` or `deploy` calls (`FIX-42` / `M7-05`), eliminating false `NO_DEPLOY_BASELINE` errors and stale log/crash baselines.

## Scope

- `main/src/main/java/com/sickworm/intellij/jugg/ai/mcp/actions/WaitLogsMcpToolAction.kt`
- `main/src/main/java/com/sickworm/intellij/jugg/ai/mcp/actions/CompileJobManager.kt`
- `main/src/test/java/com/sickworm/intellij/jugg/ai/mcp/actions/WaitLogsMcpToolActionTest.kt`
- `main/src/test/java/com/sickworm/intellij/jugg/ai/mcp/actions/CompileAndDeployMcpToolActionTest.kt`

Out of scope: `CompileJobManager.triggerForceGradleCompile` (pre-existing `main` behavior; `gradle-build` is outside the documented deploy/restart baseline contract).

## Root Cause & Approach

1. **`WaitLogsMcpToolAction` queried raw `targetDeviceSerial` instead of resolved `adb.serial`**:
   - After resolving a single online device via `resolveMcpSingleDevice`, `WaitLogsMcpToolAction` called `timestampRegistry.getTimestamp(runtime.projectDir, targetDeviceSerial)`.
   - When `serial` was omitted (`null`), `LastDeployTimestampRegistry.getTimestamp` checked only `(projectDir, null)`, ignoring any per-device baseline written by an earlier `deploy --serial <dev>` or `restart --serial <dev>`. This caused either a false `NO_DEPLOY_BASELINE` error (when no project-level entry existed) or a stale log baseline (when an older project-level entry existed).
   - **Fix**: Query `timestampRegistry.getTimestamp(runtime.projectDir, adb.serial)`, which checks `(projectDir, adb.serial)` first and preserves legacy fallback to `(projectDir, null)`.

2. **`CompileJobManager.triggerJuggCompile` omitted per-device keys on no-serial deploy**:
   - On successful deploy (`!isSkipDeploy && result.status == "success"`), `CompileJobManager` only wrote `LastDeployTimestampRegistry.INSTANCE.recordNow(projectDir, targetDeviceSerial)`.
   - Unlike `RestartAppMcpToolAction`, a no-serial `deploy` updated only `(projectDir, null)` and left pre-existing `(projectDir, <serial>)` keys stale. Subsequent `wait-logs` calls targeting that device hit the stale per-device key first and replayed pre-deploy logs/crashes.
   - **Fix**: Mirror `RestartAppMcpToolAction` in `CompileJobManager.recordDeployTimestamp`: record `(projectDir, normalizedSerial)` and, when `normalizedSerial == null`, also record `(projectDir, device.serialNumber)` for each device returned by `runCatching { runtime.deployTargetManager.getTargetDevices(null) }.getOrDefault(emptyList())` (skipping blank/null serials and keeping explicit-serial isolation unchanged).

## TDD Verification

### Phase A — RED (before production fix)

Command:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :main:test \
  --tests 'com.sickworm.intellij.jugg.ai.mcp.actions.WaitLogsMcpToolActionTest' \
  --tests 'com.sickworm.intellij.jugg.ai.mcp.actions.CompileAndDeployMcpToolActionTest' \
  --no-daemon
```

Result: `49 tests completed, 3 failed` (only the 3 new regression tests failed):
- `WaitLogsMcpToolActionTest.testOmittedSerialUsesResolvedDeviceDeployBaselineWhenProjectBaselineAbsent`: `org.junit.ComparisonFailure: expected:<[OK]> but was:<[ERROR]>` (false `NO_DEPLOY_BASELINE`)
- `WaitLogsMcpToolActionTest.testOmittedSerialPrefersResolvedDeviceBaselineOverProjectBaseline`: `org.junit.ComparisonFailure: expected:<04-19 [10:15]:00.000> but was:<04-19 [09:00]:00.000>`
- `CompileAndDeployMcpToolActionTest.testDeployWithoutSerialUpdatesResolvedDeviceDeployTimestamps`: `java.lang.AssertionError: Values should be different. Actual: 01-01 00:00:00.000`

### Phase B — GREEN (after minimal fix)

Command:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :main:test --tests 'com.sickworm.intellij.jugg.ai.mcp.*' \
  :idea:test --tests 'com.sickworm.intellij.jugg.ai.mcp.*' \
  :main:compileKotlin :idea:compileKotlin :cmd_line:compileKotlin --no-daemon
```

Result: `BUILD SUCCESSFUL`
- `:main:test` (`com.sickworm.intellij.jugg.ai.mcp.*`, 38 test classes): **446 passed, 0 failed** (including `WaitLogsMcpToolActionTest` 23/23, `CompileAndDeployMcpToolActionTest` 26/26, `CompileJobDeviceSerialTest` 2/2, `RestartAppMcpToolActionTest` 6/6, `LastDeployTimestampRegistryTest` 2/2).
- `:idea:test` (`com.sickworm.intellij.jugg.ai.mcp.*`, 2 test classes): **14 passed, 0 failed** (`IdeaMcpRuntimeTest` 2/2, `McpLocalServerTest` 12/12).
- Cross-module compile checks (`:main:compileKotlin`, `:idea:compileKotlin`, `:cmd_line:compileKotlin`): **PASSED**.

## Remaining Work

None.
