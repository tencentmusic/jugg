# Track Applied Custom Config State Separately From Lazy Store Loads

## Goal

Fix `ProjectCustomConfigManager` (`M1-08` / `FIX-13`) so that:

1. Lazy reads (`config`, `hasEmbeddedApks()`, `fillApkInfosWithEmbeddedApks()`) can reload cached custom-config snapshots without causing subsequent `refresh()` calls to skip `apply()` for collaborators.
2. `updateDefaultConfig()` always reloads and applies changed default custom-config contents even when `default_custom_config.json` retains the same `lastModified()` timestamp tick and file length.

## Scope

- `main/src/main/java/com/sickworm/intellij/jugg/project/runtime/ProjectCustomConfigManager.kt`
- `main/src/test/java/com/sickworm/intellij/jugg/project/runtime/ProjectCustomConfigurationFlowTest.kt`
- `docs/task/2026-12/custom-config-manager-apply-tracking.md`

## Root Cause & Approach

### Root Cause

1. `ProjectCustomConfigManager.refreshInternal()` relied on `ProjectCustomConfigStore.isConfigChanged()`, which compared the store's load `cacheKey` against the current filesystem key. Any lazy read (`manager.config` in `StandaloneProjectServices.reportRunFailure()` or `manager.hasEmbeddedApks()` in `initCompile()`) reloaded `store.configCache` and updated `store.cacheKey` without invoking `apply()`. The next `refresh()` then observed `isConfigChanged() == false` and skipped pushing the updated rules to `juggServer`, `fileChangesHandler`, `deployHistoryManager`, `compileContextManager`, and `customCompilerManager`.
2. `ProjectCustomConfigStore.updateDefaultConfig()` overwrote `default_custom_config.json` without invalidating or advancing the cache key. When two writes landed within the same filesystem timestamp tick (1-second or 1-millisecond `lastModified()` granularity), `getCacheKey()` remained unchanged, causing `refreshInternal()` to skip both reload and `apply()`.

### Minimal Fix

- Track `appliedCacheKey: String?` in `ProjectCustomConfigManager` independently of `ProjectCustomConfigStore.cacheKey`. Compare `appliedCacheKey` against `store.currentCacheKey()` in `refreshInternal()`, load the snapshot via `store.loadSnapshot()`, apply it, and update `appliedCacheKey` only after `apply()` succeeds (resetting `appliedCacheKey = null` and calling `store.invalidate()` on exception so retries still execute).
- Track a monotonic `defaultConfigWriteVersion` counter in `ProjectCustomConfigStore`, incremented whenever `updateDefaultConfig()` writes modified content, and include `lastModified`, `length`, and `defaultConfigWriteVersion` in `getCacheKey()` (also reusing a single `Gson` instance inside the store).

## TDD Verification

### Phase A — RED (before production change)

Command:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :main:test --tests 'com.sickworm.intellij.jugg.project.runtime.ProjectCustomConfigurationFlowTest' --no-daemon
```

Result: **6 tests completed, 3 failed**:
- `refresh still applies updated config after lazy config read` — `java.lang.AssertionError` (`manager.refresh()` returned `false` after `manager.config` advanced `store.cacheKey`)
- `refresh still applies updated config after hasEmbeddedApks read` — `java.lang.AssertionError` (`manager.refresh()` returned `false` after `manager.hasEmbeddedApks()` advanced `store.cacheKey`)
- `updateDefaultConfig applies replacement within the same timestamp tick` — `java.lang.AssertionError: Expected updateDefaultConfig to apply even when lastModified is unchanged`

### Phase B — GREEN (after production fix)

1. Runtime & custom-config tests:
   ```bash
   JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
     ./gradlew :main:test \
     --tests 'com.sickworm.intellij.jugg.project.runtime.*Test' \
     --tests 'com.sickworm.intellij.jugg.project.CustomConfigManagerTest' --no-daemon
   ```
   Result: **102 tests completed, 0 failed** (`ProjectCustomConfigurationFlowTest`: 6/6 passed; `CustomConfigManagerTest`: 2/2 passed; adjacent `project.runtime.*Test`: 94/94 passed).

2. Cross-module compilation and IDEA consumer test:
   ```bash
   JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
     ./gradlew :main:compileKotlin :idea:compileKotlin :cmd_line:compileKotlin \
     :idea:test --tests 'com.sickworm.intellij.jugg.ide.ui.CheckUpdateHandlerTest' --no-daemon
   ```
   Result: **BUILD SUCCESSFUL** (`CheckUpdateHandlerTest`: 1/1 passed).

## Remaining Work

None. No documentation changes in `docs/ai/` or `docs/wiki/` are required because this restores the existing `ProjectCustomConfigManager` contract without changing public APIs or user-facing behavior.
