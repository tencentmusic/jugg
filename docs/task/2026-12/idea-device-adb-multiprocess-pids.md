# Fix `IdeaDeviceAdb.getPids()` to Query Multi-Process DDMLib Clients

## Goal

Restore `main`-branch parity for `IdeaDeviceAdb.getPids(packageName)` so IDEA Apply Changes (`JuggDeployer.optimisticSwap()`) targets all JDWP client processes belonging to a multi-process Android app (including secondary processes such as `:remote` / `:service`), without falling back to `adb shell pidof <packageName>`.

## Scope

- `idea/src/main/java/com/sickworm/intellij/jugg/deploy/IdeaDeviceAdb.kt`
- `idea/src/test/java/com/sickworm/intellij/jugg/deploy/IdeaDeviceAdbTest.kt`
- `docs/task/2026-12/idea-device-adb-multiprocess-pids.md`

Explicitly out of scope:
- `StandaloneDeviceAdb` / `IDeviceAdb.getPids()` default implementation. `StandaloneDeviceManager` initializes ddmlib with `AndroidDebugBridge.initIfNeeded(false)` (`clientSupport = false`), so `device.clients` is always empty in Standalone and `StandaloneDeviceAdb` must remain on the default `pidof` implementation.

## Root Cause & Approach

- On `main`, `JuggDeployer.optimisticSwap()` queried `IdeaDeviceAdbClient.getPids(packageName)`, which checks `IDevice.Feature.REAL_PKG_NAME` and reads `device.clients.filter { packageName == it.clientData.packageName }.map { it.clientData.pid }`.
- When `JuggDeployer` was shared into `:main` (commit `4bd5562d9`), `adbClient.getPids(packageName)` was replaced by `deviceAdb.getPids(packageName)` and `IDeviceAdb` added a default `execAdbShellCmd("pidof $packageName")` implementation.
- `IdeaDeviceAdb` already holds `private val adbClient = IdeaDeviceAdbClient(juggDevice, loggerWrapper)` and calls `adbClient.getPids(packageName)` in `getArch()`, but omitted overriding `getPids(packageName)`. On Android toybox, `pidof <packageName>` matches only the exact main process name, dropping secondary processes (`:remote`, `:service`, etc.), returning non-debuggable PIDs, and incurring an extra synchronized `adb shell` round-trip.
- Minimal fix: override `getPids(packageName: String): List<Int>` in `IdeaDeviceAdb` to delegate directly to `adbClient.getPids(packageName)`.

## TDD Verification

### Red (before production fix)

Command:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :idea:test --tests 'com.sickworm.intellij.jugg.deploy.IdeaDeviceAdbTest' --no-daemon
```

Observed failures (13 tests completed, 2 failed):
- `getPids returns all matching multiprocess ddmlib client pids without running pidof`:
  `java.lang.AssertionError: expected:<[101, 102]> but was:<[101]>`
- `getPids throws IllegalStateException when device does not support REAL_PKG_NAME`:
  `java.lang.AssertionError: Expected an exception of class java.lang.IllegalStateException to be thrown, but was completed successfully.`

### Green (after production fix)

Command:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :idea:compileKotlin :idea:test \
  --tests 'com.sickworm.intellij.jugg.deploy.IdeaDeviceAdbTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.run.DeployCompatArchitectureTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.run.DeployApiBoundaryConverterTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.run.LaunchContextFactoryTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.run.JuggDeployerHelperDeployTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.run.JuggDeployerHelperRecoverTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.run.DeployRetryHandlerTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.run.AdbLogWrapperTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.run.applychanges.JuggDeployerInstallTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.hotreload.DirectAppSandboxDeployTransportTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.direct.DirectOverlaySwapTransportTest' \
  --no-daemon
```

Result:
- `BUILD SUCCESSFUL`: 140 tests across 11 test classes passed (0 failed, 0 skipped), including all 13 tests in `IdeaDeviceAdbTest`, and `:idea:compileKotlin` succeeded.

## Remaining Work

None. Both `docs/ai/03_deploy_core.md` and `docs/ai/04_engineering_compat.md` already document that IDEA PID resolution uses `IdeaDeviceAdbClient` / DDMLib rather than `pidof`.
