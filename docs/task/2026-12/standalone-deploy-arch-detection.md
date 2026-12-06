# Standalone `deployArch` Detection Fallback

## Goal

Fix `StandaloneDeviceManager.StandaloneDeviceOperations.deployArch(packageName)` (`M4-02`, P1) so standalone deployments accurately detect 32-bit and 64-bit target application architectures even though the standalone ADB bridge disables ddmlib JDWP client tracking.

## Scope

- `deploy_compat/standalone_deployer/src/main/java/com/sickworm/intellij/jugg/deploy/run/StandaloneDeviceManager.kt`
- `deploy_compat/standalone_deployer/src/test/java/com/sickworm/intellij/jugg/deploy/run/StandaloneDeviceOperationsTest.kt`

## Root Cause & Approach

### Root Cause
`StandaloneDeviceManager.acquireBridge()` initializes ddmlib with `AndroidDebugBridge.initIfNeeded(false)` to avoid conflicting with Android Studio for JDWP client monitoring. Under `ddmlib:31.3.2`, `sClientSupport = false` leaves `device.clients` unconditionally empty. Because `StandaloneDeviceOperations.deployArch(packageName)` previously relied solely on `adbClient.getArch(adbClient.getPids(packageName))` (which iterates `device.clients`), it always returned `Deploy.Arch.ARCH_UNKNOWN` on real devices.

As a result:
1. `JuggJvmtiAgentManager.setupAgent()` passed `"ARCH_UNKNOWN"` to `jugg_agent_setup.sh`, which selects 32-bit `jugg_jvmti_agent_alt.so` only for `"ARCH_32_BIT"` and therefore pushed the 64-bit JVMTI agent to every 32-bit app in standalone mode.
2. `JuggDeployer.optimisticSwap()` passed `ARCH_UNKNOWN` to `AppAbiResolver`, which only maps ARM ABIs and therefore defaulted 32-bit `x86` emulators to `ARCH_64_BIT`.

### Approach
Keep `AndroidDebugBridge.initIfNeeded(false)` and preserve the existing `device.clients` fast path when client info is available. When `clientArch` is `ARCH_UNKNOWN` (and `packageName` is non-blank), fall back to inspecting `dumpsys package <packageName>`:
1. Parse `primaryCpuAbi=([^\s]+)`.
2. Map `armeabi*`, `x86`, `mips` to `Deploy.Arch.ARCH_32_BIT` and `arm64*`, `x86_64`, `riscv64`, `mips64` to `Deploy.Arch.ARCH_64_BIT`.
3. When `primaryCpuAbi=null` (installed app without native libraries), map the device's primary ABI from `device.abis.firstOrNull { it.isNotBlank() }` (falling back to `device.getProperty("ro.product.cpu.abi")`).
4. When `packageName` is blank, `primaryCpuAbi=` is absent (package not installed), or shell execution fails, return `Deploy.Arch.ARCH_UNKNOWN`.

## TDD Verification

### Red (before production fix)
- Command:
  ```bash
  JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
    ./gradlew :deploy_compat:standalone_deployer:test \
    --tests 'com.sickworm.intellij.jugg.deploy.run.StandaloneDeviceOperationsTest' --no-daemon
  ```
- Failure (6 tests completed, 2 failed):
  - `deployArch resolves 32-bit and 64-bit primaryCpuAbi from dumpsys package when ddmlib clients are empty`:
    `java.lang.AssertionError: Unexpected arch for primaryCpuAbi=armeabi-v7a expected:<ARCH_32_BIT> but was:<ARCH_UNKNOWN>`
  - `deployArch uses device primary ABI when installed package reports primaryCpuAbi=null`:
    `java.lang.AssertionError: expected:<ARCH_32_BIT> but was:<ARCH_UNKNOWN>`

### Green (after production fix)
- Targeted unit test command:
  ```bash
  JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
    ./gradlew :deploy_compat:standalone_deployer:test \
    --tests 'com.sickworm.intellij.jugg.deploy.run.StandaloneDeviceOperationsTest' --no-daemon
  ```
  Result: `BUILD SUCCESSFUL` (6/6 passed).
- Module test suite & cross-module compilation check:
  ```bash
  JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
    ./gradlew :deploy_compat:standalone_deployer:test :cmd_line:compileKotlin :cmd_line:compileTestKotlin :idea:compileKotlin --no-daemon
  ```
  Result: `BUILD SUCCESSFUL` (20 passed, 1 skipped real-device flow test, 0 failures; including Java 11 classfile verification in `StandaloneDeployerArchitectureTest`).

## Remaining Work

None. Real-device standalone smoke verification can be performed separately if needed.
