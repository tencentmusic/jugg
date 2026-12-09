# Restore `isOnline` Filtering in MCP Device Selection and Explicit-Serial Device Lookup

## Goal

Restore `isOnline` filtering for MCP device resolution (`DeviceSelectionResolver`) and enforce `isOnline` matching for explicit `--serial` queries in `DeviceListMcpToolAction` (FIX-41 / `M7-04`), preventing offline or unauthorized Android devices in IDEA from causing false `MULTIPLE_DEVICE` / `NO_DEVICE` selection failures or reporting `OK` for offline serials.

## Scope

- Production code:
  - `main/src/main/java/com/sickworm/intellij/jugg/ai/mcp/DeviceSelectionResolver.kt`
  - `main/src/main/java/com/sickworm/intellij/jugg/ai/mcp/actions/DeviceListMcpToolAction.kt`
- Regression tests:
  - `main/src/test/java/com/sickworm/intellij/jugg/ai/mcp/DeviceSelectionResolverTest.kt`
  - `main/src/test/java/com/sickworm/intellij/jugg/ai/mcp/actions/DeviceSerialActionTest.kt`
- Existing MCP action test fixtures updated to stub `IDevice.isOnline = true` (previously defaulted to `false` on Mockito mocks):
  - `EvalViewMcpToolActionTest.kt`
  - `FigmaLayoutVerifyMcpToolActionTest.kt`
  - `LayoutDumpMcpToolActionTest.kt`
  - `LayoutVerifyMcpToolActionTest.kt`
  - `RecordMcpToolActionTest.kt`
  - `RuntimeObserveMcpToolActionTest.kt`
  - `TapMcpToolActionTest.kt`
  - `ViewLocateMcpToolActionTest.kt`
  - `WaitLogsMcpToolActionTest.kt`

## Root Cause & Approach

1. **`DeviceSelectionResolver.resolve`**: When `develop/4.0` removed `PlatformApi.toDeviceAdb`, it also dropped `.filter { ... }` on `deployTargetManager.getSelectedDevices()` and `deployTargetManager.getConnectedDevices()`. Because IDEA's `DeployTargetManager` returns raw ddmlib devices including `OFFLINE` / `UNAUTHORIZED` entries, having an offline device alongside an online device triggered false `MultipleDevices` errors or selected the offline device (causing `resolveMcpSingleDevice` to return `NO_DEVICE` instead of selecting the online device), and having only an offline device selected it instead of returning `NoDevice`.
   - **Fix**: Filter both `selectedDevices` and `connectedDevices` with `.filter { it.isOnline }`.
2. **`DeviceListMcpToolAction.deviceListAction`**: Filtered `getConnectedDevices()` only by `it.serialNumber == targetDeviceSerial` when `targetDeviceSerial != null`, omitting `&& it.isOnline`. As a result, `devices --serial <offline>` returned `OK` with `isOnline=false, isSelected=true` instead of `ERROR` / `NO_DEVICE` (diverging from `IDeployTargetManager.getTargetDevices(serial)` and `DeviceSelectionResolver`).
   - **Fix**: Keep the unfiltered connected device list (with accurate `isOnline` flags) when `targetDeviceSerial == null`, and require `it.serialNumber == targetDeviceSerial && it.isOnline` when `targetDeviceSerial != null`.
3. **Stale test mocks**: Nine existing MCP action test files mocked `IDevice` without stubbing `isOnline = true` (their `FakeDeviceAdb` already hardcoded `isOnline = true`). Stubbed `device.isOnline` cleanly in those 9 test fixtures.

## TDD Verification

### Red (before production fix)

Command:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :main:test \
  --tests 'com.sickworm.intellij.jugg.ai.mcp.DeviceSelectionResolverTest' \
  --tests 'com.sickworm.intellij.jugg.ai.mcp.actions.DeviceSerialActionTest' \
  --no-daemon
```

Observed failures (4 of 12 tests failed):
- `DeviceSelectionResolverTest.testOfflineConnectedDeviceDoesNotCauseMultipleDevices`: `AssertionError: Expected Selected(online), got MultipleDevices(messageDetail=Multiple devices are online (device-online, device-offline). Pass --serial to select one device.)`
- `DeviceSelectionResolverTest.testOfflineSelectedDeviceIsFilteredOutWhenOnlineDeviceExists`: `AssertionError` (returned the offline mock instead of the online mock)
- `DeviceSelectionResolverTest.testOnlyOfflineDeviceConnectedReturnsNoDevice`: `AssertionError: Expected NoDevice when only offline device is selected, got Selected(...)`
- `DeviceSerialActionTest.testDevicesReturnsNoDeviceForOfflineExplicitSerial`: `ComparisonFailure: expected:<[ERROR]> but was:<[OK]>`

### Green (after production fix and stale mock updates)

Commands & results:
- `JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :main:test --tests 'com.sickworm.intellij.jugg.ai.mcp.*' --no-daemon` -> **PASS** (38 suites, 448 tests, 0 failures)
- `JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :idea:test --tests 'com.sickworm.intellij.jugg.ai.mcp.*' --no-daemon` -> **PASS** (2 suites, 14 tests, 0 failures)
- `JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :cmd_line:test --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRuntimeTest' --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneDeployTargetManagerTest' --no-daemon` -> **PASS** (2 suites, 20 tests, 0 failures)
- `JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :main:compileKotlin :idea:compileKotlin :cmd_line:compileKotlin --no-daemon` -> **PASS**

## Remaining Work

None.
