# Deployment Cache Lazy Initialization and Non-Claiming Reads

## Goal

Prevent `JuggDeploymentCacheStore` and `JuggDeploymentService` construction from blocking IDE project open on the shared project write lock, and ensure read-only deployment cache operations (`preInit`, `load`, `currentState`) do not steal `RuntimeOwnerStore` ownership from another active runtime (such as standalone).

## Scope

- `main/src/main/java/com/sickworm/intellij/jugg/project/runtime/TaskRunnerManager.kt`
- `main/src/main/java/com/sickworm/intellij/jugg/deploy/cache/JuggDeploymentCacheStore.kt`
- `main/src/main/java/com/sickworm/intellij/jugg/deploy/run/JuggDeploymentService.kt`
- `main/src/test/java/com/sickworm/intellij/jugg/deploy/cache/JuggDeploymentCacheStoreTest.kt`
- `main/src/test/java/com/sickworm/intellij/jugg/deploy/run/JuggDeploymentServiceTest.kt`
- `main/src/test/java/com/sickworm/intellij/jugg/project/runtime/RuntimeOwnerSwitchTest.kt`
- `idea/src/test/java/com/sickworm/intellij/jugg/manager/JuggManagerRunConfigurationSyncTest.kt`

## Root Cause & Approach

### Root cause
1. `JuggManager` constructs `JuggDeploymentCacheStore` and `JuggDeploymentService` synchronously during `ProjectManagerListener.projectOpened` -> `@Synchronized JuggInitializer.init`.
2. `JuggDeploymentCacheStore.init` eagerly executed `taskRunnerManager.runProjectWriteLocked("Load deployment cache") { loadFromFile() }`, and `JuggDeploymentService` eagerly initialized `memoryCacheGeneration = deploymentCacheStore.currentState().generation`.
3. `TaskRunnerManager.runProjectWriteLocked` always passed `claimRuntimeOwner = true`, blocking on `FileChannel.lock()` (`build/jugg/runtime.lock`) whenever another runtime held the lock and overwriting `runtime_owner.json` on read-only cache calls (`init`, `preInit`, `load`, `currentState`).

### Minimal fix
1. Added optional `claimRuntimeOwner: Boolean = true` parameter to `TaskRunnerManager.runProjectWriteLocked(...)` and forwarded it to `runCoordinatedProjectWriteTransaction(...)`.
2. Removed the eager `init` block from `JuggDeploymentCacheStore`, loaded from disk inside `preInit()` with `claimRuntimeOwner = false`, and passed `claimRuntimeOwner = false` for `load()` and `currentState()` while keeping `claimRuntimeOwner = true` for `store()`.
3. Made `JuggDeploymentService.memoryCacheGeneration` nullable (`String? = null`) so it initializes lazily on the first `refreshMemoryCacheState()` call instead of locking during construction, and cleared `memoryCacheGeneration` in `invalidateMemoryCache()`.
4. Updated the `TaskRunnerManager.runProjectWriteLocked` mock stub in `JuggManagerRunConfigurationSyncTest` to match the new optional parameter signature.

## TDD Verification

### Red (before production fix)
Command:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :main:test \
  --tests 'com.sickworm.intellij.jugg.deploy.cache.JuggDeploymentCacheStoreTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.run.JuggDeploymentServiceTest' \
  --no-daemon
```
Result: `11 tests completed, 4 failed`:
- `JuggDeploymentCacheStoreTest > constructing store does not block on held project write lock or claim runtime owner`: `java.lang.AssertionError: Constructing JuggDeploymentCacheStore should not block on project write lock`
- `JuggDeploymentCacheStoreTest > read-only cache operations preserve existing runtime owner`: `org.junit.ComparisonFailure: expected:<[standalone]> but was:<[idea]>`
- `JuggDeploymentServiceTest > constructing service does not block on held project write lock or claim runtime owner`: `java.lang.AssertionError: Constructing JuggDeploymentService should not block on project write lock`
- `JuggDeploymentServiceTest > read-only service operations preserve existing runtime owner and reload after cross-runtime write`: `org.junit.ComparisonFailure: expected:<[standalone]> but was:<[idea]>`

### Green (after production fix)
Commands:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :main:test \
  --tests 'com.sickworm.intellij.jugg.deploy.cache.JuggDeploymentCacheStoreTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.run.JuggDeploymentServiceTest' \
  --tests 'com.sickworm.intellij.jugg.project.runtime.TaskRunnerManagerTest' \
  --tests 'com.sickworm.intellij.jugg.project.runtime.RuntimeOwnerSwitchTest' \
  --tests 'com.sickworm.intellij.jugg.project.runtime.GlobalResourceLockArchitectureTest' \
  :main:compileKotlin :idea:compileKotlin :cmd_line:compileKotlin \
  :idea:compileTestKotlin :cmd_line:compileTestKotlin --no-daemon

JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :cmd_line:test \
  --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRuntimeTest' \
  --no-daemon

JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :idea:test \
  --tests 'com.sickworm.intellij.jugg.manager.JuggManagerRunConfigurationSyncTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.run.applychanges.JuggDeployerInstallTest' \
  --no-daemon
```
Result: All passed (`BUILD SUCCESSFUL`):
- `JuggDeploymentCacheStoreTest`: 6/6 passed
- `JuggDeploymentServiceTest`: 5/5 passed
- `TaskRunnerManagerTest`: 21/21 passed
- `RuntimeOwnerSwitchTest`: 5/5 passed
- `GlobalResourceLockArchitectureTest`: 1/1 passed
- `StandaloneRuntimeTest`: 18/18 passed
- `JuggManagerRunConfigurationSyncTest`: 5/5 passed
- `JuggDeployerInstallTest`: 26/26 passed
- Cross-module compile checks (`:main`, `:idea`, `:cmd_line` main & test Kotlin): passed

## Remaining Work

None.
