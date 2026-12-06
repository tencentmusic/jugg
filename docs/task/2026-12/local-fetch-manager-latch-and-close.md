# Local Fetch Manager Latch Release and Close Unblocking

## Goal

Fix two P1 concurrency and lifecycle defects in `GradleProjectInfoLocalFetchManager` (`M1-06` and `M5-12`):

1. Prevent `runUpdateIfNeeded()` from permanently latching `isUpdating = true`, `isRebuildingMissingProjectInfo = true`, and an unreleased `CountDownLatch(1)` when `TaskRunnerManager` skips or fails before running `action.run()` (disposed before submission, disposed after queueing, or lock acquisition failure before action start).
2. Prevent `runUpdateIfNeeded()` from holding `GradleProjectInfoLocalFetchManager`'s monitor across `taskRunnerManager.runTaskSafe(...)`, which blocks `close()` from calling `cmdExecutor.release()` under Standalone's synchronous `ImmediateHostTaskExecutor`.

## Scope

- Production code:
  - `main/src/main/java/com/sickworm/intellij/jugg/project/dependency/GradleProjectInfoLocalFetchManager.kt`
  - `main/src/main/java/com/sickworm/intellij/jugg/project/runtime/TaskRunnerManager.kt`
- Tests:
  - `idea/src/test/java/com/sickworm/intellij/jugg/project/dependency/GradleProjectInfoLocalFetchManagerTest.kt`
  - `main/src/test/java/com/sickworm/intellij/jugg/project/info/ProjectModelFlowTest.kt`
  - `main/src/test/java/com/sickworm/intellij/jugg/project/runtime/TaskRunnerManagerTest.kt`
  - Updated Mockito argument matchers for `TaskRunnerManager.runTaskSafe`'s new optional `onFinished` parameter in `idea/src/test/java/com/sickworm/intellij/jugg/manager/JuggManagerRunConfigurationSyncTest.kt` and `main/src/test/java/com/sickworm/intellij/jugg/project/change/GitFileChangesDetectorTest.kt`
- Explicitly out of scope:
  - `StandaloneProjectServices.ImmediateHostTaskExecutor` remains synchronous because `GitFileChangesDetector` relies on synchronous completion before compile reads changed files.

## Root Cause & Approach

### Root Cause

1. **`M1-06` (permanent latch & waiter deadlock):** `GradleProjectInfoLocalFetchManager.runUpdateIfNeeded()` sets `isUpdating = true`, `isRebuildingMissingProjectInfo = !isProjectInfoAvailable`, and `updateCompletion = CountDownLatch(1)` before invoking `taskRunnerManager.runTaskSafe(...)`. In `TaskRunnerManager`, `runTaskSafe` returns silently if `disposed` is true at submission or execution time, and `executeTask` catches and swallows `Throwable` thrown during lock acquisition (`withInheritedLock` / `withProjectLock`) before `action.run()`. In all of those cases `processUpdates(completion)` never ran, leaving waiters (`waitForCurrentUpdate()` / `waitForRemoteInitUpdate()`) deadlocked, `JuggCompilerHelper` spinning forever on `isRebuildingMissingProjectInfo`, and future refreshes permanently blocked.
2. **`M5-12` (`close()` blocked during synchronous local fetch):** `runUpdateIfNeeded()` was annotated `@Synchronized`, holding `this` across `taskRunnerManager.runTaskSafe(...)`. Under Standalone's synchronous `ImmediateHostTaskExecutor`, `cmdExecutor.invoke(...)` ran `./gradlew ... --dry-run` inline while holding the monitor, blocking `close()` at `synchronized(this)` before it could invoke `cmdExecutor.release()`.

### Approach

1. Add an optional `onFinished: Runnable? = null` callback to `TaskRunnerManager.runTaskSafe(...)` invoked at most once on every exit path: already disposed, submit exception, disposed before `executeTask`, lock failure before `action.run()`, or normal/failed action completion.
2. Remove `@Synchronized` from `GradleProjectInfoLocalFetchManager.runUpdateIfNeeded(...)`; synchronize only the state check/transition and call `taskRunnerManager.runTaskSafe(..., onFinished = Runnable { finishUpdates(completion) })` outside the monitor.
3. Guard `finishUpdates(completion)` with `if (updateCompletion === completion)` so a stale completion callback cannot clobber a subsequent refresh, check `isClosed` inside `processUpdates`, and check `isClosed` + call `cmdExecutor.prepareForInvoke()` atomically under `synchronized(this)` right before `cmdExecutor.invoke(...)` so a concurrent `close()` cannot miss an in-flight process launch.

## TDD Verification

### Red (before production fix)

Command:

```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :main:test --tests 'com.sickworm.intellij.jugg.project.info.ProjectModelFlowTest' \
  :idea:test --tests 'com.sickworm.intellij.jugg.project.dependency.GradleProjectInfoLocalFetchManagerTest' \
  --no-daemon --continue
```

Observed failures (4/4 new regression tests failed for expected root causes):

- `ProjectModelFlowTest.localFetch_releasesWaitersAndUpdatingStateWhenLockAcquisitionFails` — `AssertionError` at `ProjectModelFlowTest.kt:129` (`isRebuildingMissingProjectInfo` remained `true` after `InterruptedException` in `withProjectLock`).
- `GradleProjectInfoLocalFetchManagerTest.disposed task runner does not latch rebuilding state or block waiters` — `AssertionError: Expected value to be false.` at `GradleProjectInfoLocalFetchManagerTest.kt:337`.
- `GradleProjectInfoLocalFetchManagerTest.task runner disposed after queueing does not latch rebuilding state or block waiters` — `AssertionError: Expected value to be false.` at `GradleProjectInfoLocalFetchManagerTest.kt:395`.
- `GradleProjectInfoLocalFetchManagerTest.close interrupts synchronous local fetch without blocking on update lock` — `AssertionError: close() blocked on runUpdateIfNeeded monitor` at `GradleProjectInfoLocalFetchManagerTest.kt:491`.

### Green (after production fix)

Command:

```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :main:test \
    --tests 'com.sickworm.intellij.jugg.project.info.ProjectModelFlowTest' \
    --tests 'com.sickworm.intellij.jugg.project.runtime.TaskRunnerManagerTest' \
    --tests 'com.sickworm.intellij.jugg.project.change.GitFileChangesDetectorTest' \
    --tests 'com.sickworm.intellij.jugg.project.runtime.GlobalResourceLockArchitectureTest' \
  :idea:test \
    --tests 'com.sickworm.intellij.jugg.project.dependency.GradleProjectInfoLocalFetchManagerTest' \
    --tests 'com.sickworm.intellij.jugg.manager.JuggManagerRunConfigurationSyncTest' \
  :cmd_line:test \
    --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRuntimeTest' \
  :main:compileKotlin :main:compileTestKotlin \
  :idea:compileKotlin :idea:compileTestKotlin \
  :cmd_line:compileKotlin :cmd_line:compileTestKotlin \
  --no-daemon
```

Result: `BUILD SUCCESSFUL` — 72/72 targeted tests passed (`ProjectModelFlowTest` 2/2, `TaskRunnerManagerTest` 24/24, `GitFileChangesDetectorTest` 13/13, `GlobalResourceLockArchitectureTest` 1/1, `GradleProjectInfoLocalFetchManagerTest` 9/9, `JuggManagerRunConfigurationSyncTest` 5/5, `StandaloneRuntimeTest` 18/18) and all main/test Kotlin sources compiled cleanly across `:main`, `:idea`, and `:cmd_line`.

## Remaining Work

None.
