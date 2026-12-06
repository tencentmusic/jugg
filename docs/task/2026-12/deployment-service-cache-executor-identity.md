# Fix JuggDeploymentService Cache Thrashing on Direct Overlay Deploys (`SEAM-09`)

## Goal

Eliminate redundant `memoryCache` eviction and double APK parsing during Direct Overlay recovery checks in both IDEA and Standalone hosts while preserving cached-APK existence validation (`Files.notExists`) and executor-scoped runtime object rebuilding in `loadEntry()`.

## Scope

- `main/src/main/java/com/sickworm/intellij/jugg/deploy/run/JuggDeploymentService.kt`
- `cmd_line/src/main/java/com/sickworm/intellij/jugg/cmdline/standalone/StandaloneDeployEnvironment.kt`
- `cmd_line/src/main/java/com/sickworm/intellij/jugg/cmdline/standalone/StandaloneProjectServices.kt`
- `main/src/test/java/com/sickworm/intellij/jugg/deploy/run/JuggDeploymentServiceTest.kt`
- `cmd_line/src/test/java/com/sickworm/intellij/jugg/cmdline/standalone/StandaloneRuntimeTest.kt`

## Root Cause & Approach

### Root Cause
1. `JuggDeploymentService.loadCachedOverlayId()` delegated to `loadEntry(..., defaultApplyChangesExecutor, ...)`, which identity-checks `it.applyChangesExecutor === applyChangesExecutor` on `memoryCache[key]`.
2. In IDEA, `JuggManager` passes the `AsDeployerCompat` facade as `defaultApplyChangesExecutor`, whereas `JuggDeployer` calls `storeEntry()` and `loadEntry()` with the concrete compat instance bound to `JuggInstallSession` (`QuailAsDeployerCompat`, `ChipmunkAsDeployerCompat`, etc.).
3. In Standalone, `StandaloneProjectServices` created one `StandaloneApplyChangesExecutor()` for `JuggDeploymentService` while `StandaloneDeployEnvironment` created a second `StandaloneApplyChangesExecutor()` for `JuggInstallSession`.
4. As a result, every Direct Overlay recovery check (`DirectOverlayStateChecker.checkRecover()` -> `loadCachedOverlayId()`) missed `memoryCache`, parsed all base APKs from disk via `defaultApplyChangesExecutor`, and evicted the active session executor's entry—forcing `JuggDeployer.optimisticSwap()` to parse all base APKs a second time milliseconds later.

### Approach
1. Implement `JuggDeploymentService.loadCachedOverlayId()` directly without invoking `loadEntry()` / `parseApks()` or mutating `memoryCache`:
   - Refresh `memoryCache` state when `deploy_cache.db` generation changes.
   - On a `memoryCache[key]` hit (regardless of `applyChangesExecutor`), verify all cached APK files still exist on disk (`Files.notExists` -> return `null`) and return `CachedOverlayId(sha, isBaseInstall)`.
   - On a cold cache miss, read metadata directly from `deploymentCacheStore.load()` (which already enforces `Files.notExists` by throwing `FileNotFoundException` -> return `null`) and return `CachedOverlayId(sha, isBaseInstall)`.
   - Keep `JuggDeploymentService`'s constructor signature compatible and preserve `it.applyChangesExecutor === applyChangesExecutor` inside `loadEntry()` so executor-specific raw cache objects still rebuild cleanly on executor change.
2. Allow `StandaloneDeployEnvironment` to accept an optional `applyChangesExecutor` parameter (defaulting to `StandaloneApplyChangesExecutor()`) and share a single `StandaloneApplyChangesExecutor` instance in `StandaloneProjectServices` between `JuggDeploymentService` and `StandaloneDeployEnvironment`.

## TDD Verification

### Phase A — RED (before production edits)
- Command:
  ```bash
  JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
    ./gradlew :main:test --tests 'com.sickworm.intellij.jugg.deploy.run.JuggDeploymentServiceTest' \
    :cmd_line:test --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRuntimeTest.standalone project services share one apply changes executor with deploy environment' \
    --continue --no-daemon
  ```
- Failures confirmed:
  - `JuggDeploymentServiceTest > loadCachedOverlayId reuses memory cache across executors without reparsing or evicting` failed with `NeverWantedButInvoked: iApplyChangesExecutor.parseApks(...)` at `JuggDeploymentService.kt:110`.
  - `JuggDeploymentServiceTest > loadCachedOverlayId reads disk metadata without parsing APKs or evicting session cache` failed with `NeverWantedButInvoked: iApplyChangesExecutor.parseApks(...)` at `JuggDeploymentService.kt:110`.
  - `StandaloneRuntimeTest > standalone project services share one apply changes executor with deploy environment` failed with `AssertionError: expected:<1> but was:<2>`.

### Phase B — GREEN (after production edits)
- Commands:
  ```bash
  JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
    ./gradlew :main:test --tests 'com.sickworm.intellij.jugg.deploy.run.JuggDeploymentServiceTest' \
    --tests 'com.sickworm.intellij.jugg.deploy.cache.JuggDeploymentCacheStoreTest' \
    :cmd_line:test --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRuntimeTest' \
    :idea:test --tests 'com.sickworm.intellij.jugg.deploy.run.applychanges.JuggDeployerInstallTest' \
    :main:compileKotlin :idea:compileKotlin :cmd_line:compileKotlin --no-daemon

  JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
    ./gradlew :main:test --tests 'com.sickworm.intellij.jugg.deploy.direct.DirectOverlayStateCheckerTest' --no-daemon
  ```
- Results:
  - `JuggDeploymentServiceTest`: 5 passed, 0 failed.
  - `JuggDeploymentCacheStoreTest`: 4 passed, 0 failed.
  - `StandaloneRuntimeTest`: 19 passed, 0 failed.
  - `JuggDeployerInstallTest`: 26 passed, 0 failed.
  - `DirectOverlayStateCheckerTest`: 18 passed, 0 failed.
  - `:main:compileKotlin`, `:idea:compileKotlin`, `:cmd_line:compileKotlin`: BUILD SUCCESSFUL.

## Remaining Work

None.
