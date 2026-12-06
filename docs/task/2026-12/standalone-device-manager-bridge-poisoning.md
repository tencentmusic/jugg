# Fix StandaloneDeviceManager Shared ADB Bridge Poisoning

## Goal

Prevent `StandaloneDeviceManager.acquireBridge()` from permanently poisoning the shared ddmlib `AndroidDebugBridge` connection when waiting for `hasInitialDeviceList()` times out, is interrupted, or throws an exception.

## Scope

- `deploy_compat/standalone_deployer/src/main/java/com/sickworm/intellij/jugg/deploy/run/StandaloneDeviceManager.kt`
- `deploy_compat/standalone_deployer/src/test/java/com/sickworm/intellij/jugg/deploy/run/StandaloneDeviceOperationsTest.kt`

## Root Cause & Approach

### Root Cause (`M4-01`, P1)

In `StandaloneDeviceManager.Companion.acquireBridge()`, the newly created `(bridge to path)` pair was published to the static `connection` field immediately after `AndroidDebugBridge.createBridge(path, false)` returned, before polling `bridge.hasInitialDeviceList()` and before incrementing `referenceCount`.

Because `AndroidDebugBridge.createBridge()` starts device monitoring asynchronously and returns a non-null bridge while `hasInitialDeviceList()` is still `false`, any timeout (`IllegalStateException`), thread interruption (`InterruptedException`), or readiness exception aborted `StandaloneDeviceManager` construction before returning an instance or registering `close()`. As a result:

1. `connection` remained permanently populated with the unready bridge and failed `adbFile`, while `referenceCount` stayed `0`.
2. Because `releaseBridge()` is private and only called from `close()`, no caller could clear `connection`.
3. Every subsequent `StandaloneDeviceManager(validAdbFile)` call in the standalone daemon reused the poisoned `(bridge, badAdb)` and ignored the valid SDK's `adbFile`.
4. `InterruptedException` left the thread's interrupt flag cleared and leaked the unclosed ddmlib bridge/monitor threads.

### Approach

1. Keep the newly created `(bridge to path)` in a local variable and track `val createdHere = connection == null` without writing to `connection` until readiness succeeds.
2. Use monotonic `System.nanoTime() - deadline < 0` in the `hasInitialDeviceList()` wait loop.
3. Wrap the readiness wait and check in `try / catch (failure: Throwable)`:
   - When `createdHere`, call `AndroidDebugBridge.disconnectBridge()` and `AndroidDebugBridge.terminate()` independently via `runCatching`, attaching any cleanup errors with `failure.addSuppressed(...)` so the original failure is preserved.
   - If `failure is InterruptedException`, restore `Thread.currentThread().interrupt()` after cleanup (so `disconnectBridge()` is not aborted by a pending interrupt flag while calling `Process.waitFor(...)` in ddmlib).
   - Rethrow `failure` without modifying `connection` or `referenceCount`.
4. Publish `connection = current` (when `createdHere`) and increment `referenceCount++` only after `bridge.hasInitialDeviceList()` succeeds.

## TDD Verification

### Phase A — RED (Before Production Fix)

Command:

```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :deploy_compat:standalone_deployer:test \
  --tests 'com.sickworm.intellij.jugg.deploy.run.StandaloneDeviceOperationsTest' --no-daemon
```

Observed failure (4 of 5 tests failed):
- `interrupted initial device list wait cleans up failed bridge and lets next SDK connect` failed with `java.lang.AssertionError: Expected thread interrupt status to be restored` at `StandaloneDeviceOperationsTest.kt:78` and left `connection` permanently poisoned with `unreadyBridge`.
- Because `connection` remained poisoned across the JVM with `referenceCount == 0`, all three subsequent tests (`readiness failure cleans up failed bridge instead of poisoning subsequent SDK`, `shared adb executable comes from the SDK that successfully opened the bridge`, and `interrupted wait on an already shared bridge does not terminate active bridge`) failed with `java.lang.IllegalStateException: ADB initial device list did not become ready within 10 seconds.` at `StandaloneDeviceManager.kt:121`.

### Phase B — GREEN (After Production Fix)

Commands:

```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :deploy_compat:standalone_deployer:test \
  --tests 'com.sickworm.intellij.jugg.deploy.run.StandaloneDeviceOperationsTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.run.StandaloneDeployerArchitectureTest' --no-daemon

JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :cmd_line:test \
  --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneDeployTargetManagerTest' \
  :deploy_compat:standalone_deployer:compileKotlin :cmd_line:compileKotlin --no-daemon
```

Observed result:
- `StandaloneDeviceOperationsTest`: 5/5 passed (0 failed, 0 skipped; 0.81s total).
- `StandaloneDeployerArchitectureTest`: 5/5 passed (0 failed, 0 skipped; Java 11 bytecode compatibility verified).
- `StandaloneDeployTargetManagerTest`: 2/2 passed (0 failed, 0 skipped).
- `:deploy_compat:standalone_deployer:compileKotlin` and `:cmd_line:compileKotlin`: `BUILD SUCCESSFUL`.

## Pre-merge review follow-up

### Caught Defect

In the failure cleanup branch of `StandaloneDeviceManager.Companion.acquireBridge()`, calling 0-arg `AndroidDebugBridge.disconnectBridge()` delegates in `ddmlib:31.3.2` (`javap -c` verified on `ddmlib-31.3.2.jar`) to `disconnectBridge(Long.MAX_VALUE, MILLISECONDS)` -> `stop(...)` -> `stopAdb(Long.MAX_VALUE, MILLISECONDS)`, which runs `<adb> kill-server` and waits unboundedly (`Process.waitFor(Long.MAX_VALUE, MILLISECONDS)`). Under an initial readiness timeout or cancellation/interruption, that can kill an external shared ADB host server (for example Android Studio's active debug/ADB session) or block indefinitely while holding `StandaloneDeviceManager.Companion`'s `@Synchronized` lock if `adb` is hung.

### Minimal Fix

Bytecode verification of `ddmlib:31.3.2` `AndroidDebugBridge.terminate()` confirms that `terminate()` alone stops `mDeviceMonitor` (bounded 5-second `Thread.join` per monitor thread), closes `mIDeviceManager`, quits `MonitorThread`, and clears `sInitialized = false`, `sThis = null`, and `sLastKnownGoodAddress = null` without executing `adb kill-server`. A subsequent `acquireBridge()` call runs `initIfNeeded(false)` -> `init(false)` -> `createBridge(path, false)` cleanly.

- Removed `AndroidDebugBridge.disconnectBridge()` from the `acquireBridge()` failure catch block, retaining `runCatching { AndroidDebugBridge.terminate() }` with cleanup errors suppressed on the original throwable and restoring `Thread.currentThread().interrupt()` afterward so `terminate()` joins ddmlib threads without an early `InterruptedException`.
- Updated `StandaloneDeviceOperationsTest` to assert that failed/interrupted `acquireBridge()` cleanup never calls `disconnectBridge()` (0-arg or bounded overload), calls `terminate()` once with the interrupt flag cleared during teardown, restores the interrupt flag afterward, and allows the next SDK to connect.

### Follow-up TDD Verification

- **Phase A — RED**:
  - Command: `JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :deploy_compat:standalone_deployer:test --tests 'com.sickworm.intellij.jugg.deploy.run.StandaloneDeviceOperationsTest' --no-daemon`
  - Result: 2/5 failed (`NeverWantedButInvoked` at `StandaloneDeviceOperationsTest.kt:91` and `:122` because `acquireBridge()` still invoked `AndroidDebugBridge.disconnectBridge()`).
- **Phase B — GREEN**:
  - Commands:
    - `JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :deploy_compat:standalone_deployer:test --tests 'com.sickworm.intellij.jugg.deploy.run.StandaloneDeviceOperationsTest' --tests 'com.sickworm.intellij.jugg.deploy.run.StandaloneDeployerArchitectureTest' --no-daemon`
    - `JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :cmd_line:test --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneDeployTargetManagerTest' :deploy_compat:standalone_deployer:compileKotlin :cmd_line:compileKotlin :idea:compileKotlin --no-daemon`
  - Result: `StandaloneDeviceOperationsTest` 5/5 passed, `StandaloneDeployerArchitectureTest` 5/5 passed, `StandaloneDeployTargetManagerTest` 2/2 passed, and `:deploy_compat:standalone_deployer:compileKotlin`, `:cmd_line:compileKotlin`, `:idea:compileKotlin` all `BUILD SUCCESSFUL`.

## Remaining Work

None. No user-facing or durable architecture documentation changes are required.
