# Fix Cache Save Rejection After Passive Git HEAD Refresh

**Purpose**: Prevent `jugg cache save` / `jugg cache copy` from failing with `sourceInvalid` (`Uncommitted incremental outputs have no complete live input record. Finish deployment first.`) after a passive background Git HEAD refresh in an idle runtime overwrites `runtime.owner.json`.
**Decision**: Add an optional `claimRuntimeOwner: Boolean = isProjectWrite` parameter to `TaskRunnerManager.runTaskSafe` (matching `runBackgroundSafe`) and pass `claimRuntimeOwner = false` in `GitFileChangesDetector`'s debounced `"Checking changed files"` task.
**Impact**: Idle runtimes (such as a background `standalone` daemon or an inactive IDE window) still acquire the project write lock and block their own incremental compile while refreshing in-memory file changes on Git HEAD movement, but no longer hijack `runtime.owner.json` or force the active runtime to reset its live uncommitted compile record.

## Trigger Conditions

All of the following conditions occur together:
1. The same Android project or Git worktree is watched by **two Jugg runtimes at the same time** — for example, Android Studio (`idea`) actively working on the project alongside a background `standalone` CLI daemon that previously loaded the same project.
2. After a full Gradle build (`deploy_history.json` has `incDeployTimes == 0`), the active runtime executes one or more **compile-only incremental builds without deploying**, leaving an uncommitted pending log (`build/jugg/database/deploy_history.db/logs/.deploy_1.log.tmp`) on disk while holding the complete live input record in memory (`ownsPendingCompileLog == true`, `compiledSinceLastDeployPaths` populated).
3. While the active runtime stays alive, **Git HEAD moves** (e.g. `git commit`, `git rebase`, `git checkout`) together with >= 2 file change events within 1 s. The idle runtime's file watcher triggers `GitFileChangesDetector.onSourceFileChanged` -> debounced `"checkGitFileChanges"` -> `taskRunnerManager.runTaskSafe("Checking changed files", ...)`.
4. Because `runTaskSafe` had no `claimRuntimeOwner` flag and always claimed `runtime.owner.json` whenever `isProjectWrite == true`, the idle runtime silently overwrites `runtime.owner.json` (e.g. `idea` -> `standalone`), even though no user command targeted this project on the idle runtime.
5. On the next request to the active runtime (e.g. `status` or `compile`), `JuggManager.recoverAfterRuntimeOwnerChange()` observes a spurious ownership switch (`standalone -> idea`), calls `deployHistoryManager.invalidateCache()` (setting `ownsPendingCompileLog = false`), and re-initializes `DeployFileManager` (clearing `compiledSinceLastDeployPaths`).
6. Any subsequent compile-only run sees `.deploy_1.log.tmp` already present on disk, so `DeployHistoryDb.beforeIncrementalCompile` intentionally keeps `ownsPendingCompileLog = false` (guarding against unknown cross-process classpath writes). Calling `jugg cache save` (or `cache copy`) then fails deterministically in `CompileCacheCopier.resolveSourceForcedRecompilePaths` with:
   `Uncommitted incremental outputs have no complete live input record. Finish deployment first.` (`reason: "sourceInvalid"`).

## Root Cause

1. Unlike `TaskRunnerManager.runBackgroundSafe` (which already supports `claimRuntimeOwner: Boolean = isProjectWrite`, used by `DeployFileManager#updateSourceFiles` / `#removeSourceFiles` with `claimRuntimeOwner = false`), `TaskRunnerManager.runTaskSafe` did not expose `claimRuntimeOwner` and unconditionally passed `claimRuntimeOwner = true` to `runCoordinatedProjectWriteTransaction` and `runInheritedProjectWriteTransaction`.
2. `GitFileChangesDetector` schedules its passive `"Checking changed files"` refresh via `taskRunnerManager.runTaskSafe(...)`. That task only reads Git/history metadata and updates the current process's in-memory pending file set; it writes no shared build/deploy outputs and must not claim runtime ownership.

## Changes

- `main/.../project/runtime/TaskRunnerManager.kt`: Add optional `claimRuntimeOwner: Boolean = isProjectWrite` to `runTaskSafe` and forward it through `executeTask`, `runTaskWriteLocked`, `runCoordinatedProjectWriteTransaction`, `runInheritedProjectWriteTransaction`, and `scheduleInitRetryIfNeeded`.
- `main/.../project/change/GitFileChangesDetector.kt`: Pass `claimRuntimeOwner = false` for the passive `"Checking changed files"` `runTaskSafe` call.
- `main/.../project/change/GitFileChangesDetectorTest.kt`: Add end-to-end L1 regression test `debouncedHeadRefreshDoesNotClaimRuntimeOwnershipFromActiveRuntime` using real `TaskRunnerManager` and `RuntimeOwnerStore` (verified failing before the fix with `idea` overwritten by `standalone`).
- `main/.../project/runtime/RuntimeOwnerSwitchTest.kt`: Add L1 tests covering `runTaskSafe(..., claimRuntimeOwner = false)` for both blocking (`isBlockIncrementalCompile = true`) and non-blocking (`isBlockIncrementalCompile = false`) project writes.
- `idea/.../GradleProjectInfoLocalFetchManagerTest.kt` & `JuggManagerRunConfigurationSyncTest.kt`: Update Mockito argument matchers for the new optional `runTaskSafe` parameter.

## Verification

- Failing-first repro (before production edit): `./gradlew :main:test --tests "com.sickworm.intellij.jugg.project.change.GitFileChangesDetectorTest.debouncedHeadRefreshDoesNotClaimRuntimeOwnershipFromActiveRuntime" --rerun-tasks` (FAILED with `ComparisonFailure`: expected `"idea"`, actual `"standalone"`).
- Targeted L1 tests (JDK 17, PASS):
  - `./gradlew :main:test --tests "com.sickworm.intellij.jugg.project.change.GitFileChangesDetectorTest" --tests "com.sickworm.intellij.jugg.project.runtime.RuntimeOwnerSwitchTest" --tests "com.sickworm.intellij.jugg.project.runtime.TaskRunnerManagerTest"`
- Targeted L2 / compile checks (JDK 17, PASS):
  - `./gradlew :cmd_line:compileKotlin :idea:compileKotlin :idea:test --tests "com.sickworm.intellij.jugg.manager.JuggManagerRunConfigurationSyncTest" --tests "com.sickworm.intellij.jugg.project.dependency.GradleProjectInfoLocalFetchManagerTest.waitForRemoteInitUpdate*" --tests "com.sickworm.intellij.jugg.project.dependency.GradleProjectInfoLocalFetchManagerTest.waitForCurrentUpdate*" --tests "com.sickworm.intellij.jugg.project.dependency.GradleProjectInfoLocalFetchManagerTest.missing project info*" --rerun-tasks`
- Fork Canary CI plugin build (`canary.yml`, PASS): https://github.com/qiushui95/jugg/actions/runs/52253996227
