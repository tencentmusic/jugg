# Refresh and Clear CompileContextDb apkInfosCache Across Cross-Runtime Handoff

## Goal

Fix `CompileContextDb` (`M3-02`, P1) so `apkInfosCache` stays coherent with persisted `apks.json` across `IDEA <-> Standalone` cross-runtime handoffs, variant switches, deletions, and invalidations. Previously, stale or `null` `apkInfosCache` caused `getDeployedData()` to drop previously deployed `Res`, `Asset`, and `NativeLib` files (or attribute them to stale APK paths) and caused `updateDeployedData()` to write primary base APK overlays to `deployed/res_<hash>/` instead of `deployed/res/`.

## Scope

- `main/src/main/java/com/sickworm/intellij/jugg/deploy/CompileContextDb.kt`
- `main/src/test/java/com/sickworm/intellij/jugg/deploy/CompileContextDbDeployedDataTest.kt`
- `docs/task/2026-12/compile-context-db-apk-infos-cache-refresh.md`

## Root Cause & Approach

### Root Cause
1. `CompileContextDb.apkInfosCache` was only populated at construction time, in `saveCompileContext()`, and in `updateApkInfos()`.
2. `getCompileBuildPathInfoFromDb()` deserialized `apks.json` into a local variable without refreshing `apkInfosCache`, and invalidated `complete_flag` on errors without clearing `apkInfosCache`.
3. `deleteCompileContext()` deleted `complete_flag` and `dbDir` without clearing `apkInfosCache`.
4. During `IDEA <-> Standalone` handoff (`JuggManager.recoverAfterRuntimeOwnerChange()` / `StandaloneProjectServices.recoverAfterOwnerChange()`), the long-lived `CompileContextDb` instance retained a `null` or stale `apkInfosCache`, causing `getDeployedData()` to skip or misattribute Res/Asset/NativeLib files and `getDeployResDirName()` to route primary base APK overlays to `deployed/res_<hash>/`.

### Minimal Fix
- Initialize `@Volatile private var apkInfosCache: List<ApkInfo>? = null` lazily instead of holding a stale construction-time snapshot.
- Clear `apkInfosCache = null` in `deleteCompileContext()`, in `getCompileBuildPathInfoFromDb()` when `!hasBeenFullCompiled` or when invalidating `complete_flag`, and in `getDeployedData()` when `!hasBeenFullCompiled`.
- Update `apkInfosCache = apkInfos` in `getCompileBuildPathInfoFromDb()` before returning `CompileContextInfo`.
- Lazily reload `apkInfosCache` from `apks.json` (when `hasBeenFullCompiled` and `apkInfoFile.exists()`) via `getOrLoadApkInfos()` in both `getDeployedData()` and `getDeployResDirName()`.

## TDD Verification

### Red (before production fix)
Command:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :main:test --tests 'com.sickworm.intellij.jugg.deploy.CompileContextDbDeployedDataTest' --no-daemon
```
Result: `7 tests completed, 6 failed`:
- `cross-runtime recovery refreshes apkInfosCache for deployed data and primary APK storage dir` FAILED (`java.util.NoSuchElementException`)
- `cross-runtime variant switch refreshes stale apkInfosCache during recovery` FAILED (`java.util.NoSuchElementException`)
- `deleteCompileContext clears apkInfosCache so subsequent handoff reloads new context` FAILED (`java.util.NoSuchElementException`)
- `direct getDeployedData lazily loads apkInfosCache written by another runtime` FAILED (`java.util.NoSuchElementException`)
- `invalidated compile context clears stale apkInfosCache` FAILED (`java.util.NoSuchElementException`)
- `updateDeployedData writes primary APK overlays to deployed res dir after cross-runtime context save` FAILED (`java.lang.AssertionError: Expected primary APK resource in deployed/res/, not res_<hash>`)

### Green (after production fix)
Commands:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :main:test --tests 'com.sickworm.intellij.jugg.deploy.CompileContextDbDeployedDataTest' --no-daemon

JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :main:test \
  --tests 'com.sickworm.intellij.jugg.deploy.CompileContextDbDeployedDataTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.CompileContextDbApkInfoUpdateTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.CompileContextDbFullBuildInfoTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.DeployHistoryManagerFullBuildInfoTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.ApkInfoSerializerTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.FullBuildInfoSerializerTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.DeployFileManagerRecoverTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.DeployFileManagerProjectWriteTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.DeployDataPlannerTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.DeployFileStateTrackerTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.DeployFilePathExtTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.DeployHistoryDbCrcCacheTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.nativesandbox.NativeLibraryDeltaTest' \
  :main:compileKotlin :idea:compileKotlin :cmd_line:compileKotlin --no-daemon
```
Result:
- `CompileContextDbDeployedDataTest`: `7/7` passed (`BUILD SUCCESSFUL`).
- Broader targeted `:main:test` regression run: `68` tests total (`67` passed, `1` skipped in `DeployHistoryDbCrcCacheTest`, `0` failed).
- Cross-module compilation (`:main:compileKotlin`, `:idea:compileKotlin`, `:cmd_line:compileKotlin`): `BUILD SUCCESSFUL`.

## Remaining Work

None.
