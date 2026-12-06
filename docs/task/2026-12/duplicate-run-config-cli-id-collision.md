# Duplicate Run Configuration `cliRunConfigurationId` Collision Fix

## Goal

Prevent duplicating a Jugg run configuration in Android Studio / IDEA (or copying `.idea/runConfigurations/*.xml` files) from cloning an existing `cliRunConfigurationId` onto the copy, overwriting the original `<id>.json` profile in `CliRunConfigurationStore`, and breaking Active Build Variant switching.

## Scope

- `idea/src/ide_entry/java/com/sickworm/intellij/jugg/ide/JuggRunConfiguration.kt`
- `idea/src/main/java/com/sickworm/intellij/jugg/project/runtime/IdeaCliRunConfigurationManager.kt`
- `idea/src/test/java/com/sickworm/intellij/jugg/project/runtime/IdeaCliRunConfigurationFlowTest.kt`
- Explicitly out of scope: `IdeaCliRunConfigurationManager.updateAfterSuccessfulGradleBuild` updating `store.loadCurrent()` (intended design verified by `IdeaCliRunConfigurationFlowTest.successful gradle build updates actual task and apk output of current configuration`).

## Root Cause & Approach

### Root Cause
1. `JuggRunConfiguration` inherits `RunConfigurationBase<JuggRunConfigurationOptions>` without clearing `cliRunConfigurationId` in `onConfigurationCopied()` or `onNewConfigurationCreated()`. When a user clicks **Copy Configuration** in IDEA's Run/Debug Configurations dialog (`RunConfigurable.MyCopyAction`), IntelliJ clones `JuggRunConfigurationOptions` verbatim (including `cliRunConfigurationId`) and calls `onConfigurationCopied()`, leaving the duplicate pointing to the original's UUID.
2. `IdeaCliRunConfigurationManager` (`toCliConfiguration`, `importConfigurations`, `reconcileActiveBuildVariants`) accepted any valid UUID in `options.cliRunConfigurationId` without checking whether another Jugg `RunnerAndConfigurationSettings` already owned it. Saving the duplicate overwrote `<originalId>.json` in `CliRunConfigurationStore`, leaked the original's stored `knownIdentity` to custom duplicates, and caused Active Build Variant reconciliation to fail (`stableIdTargets.size > 1` and `configurations.singleOrNull { it.id == activeId } == null`).

### Approach
1. **Clear ID on copy/new creation (`JuggRunConfiguration.kt`)**: Override `RunConfigurationBase.onConfigurationCopied()` and `onNewConfigurationCreated()` (from `ConfigurationCreationListener`) to set `state?.cliRunConfigurationId = null`. Keep `clone()` intact so IntelliJ's `BaseRCSettingsConfigurable.isModified()` snapshot comparison (`JDOMUtil.areElementsEqual`) does not falsely flag unmodified configurations as modified.
2. **Deduplicate colliding IDs across `RunManager` (`IdeaCliRunConfigurationManager.kt`)**: Add `deduplicateConfigurationIds(...)` invoked by `importConfigurations`, `reconcileActiveBuildVariants`, and single-configuration sync (`toCliConfiguration` from `onRunConfigurationChanged`, `onRunConfigurationSelected`, and `selectedConfiguration`). When multiple distinct Jugg configurations share a UUID, preserve the original owner (ranked by deterministic generated `stableId` match, persisted `CliRunConfigurationStore` match on command/name/output APK, and non-triggering tie-breaker), assign a fresh unused UUID to each duplicate, and resolve reassigned duplicates with `knownIdentity = null`. This also handles hot-updated runtimes before IDE restart and manually copied `.idea/runConfigurations/*.xml` files.

## TDD Verification

### Phase A — RED (before production fix)
Command:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :idea:test --tests 'com.sickworm.intellij.jugg.project.runtime.IdeaCliRunConfigurationFlowTest' --no-daemon
```
Observed failure (36 tests completed, 4 failed):
- `copied configuration with duplicate cli id gets a fresh id without overwriting original profile` FAILED (`AssertionError: Values should be different` at `IdeaCliRunConfigurationFlowTest.kt:775`)
- `active variant reconciliation deduplicates cloned cli id and switches to original generated target` FAILED (`AssertionError: Values should be different` at `IdeaCliRunConfigurationFlowTest.kt:820`)
- `copied custom configuration with duplicate cli id does not inherit original stored identity` FAILED (`AssertionError: Values should be different` at `IdeaCliRunConfigurationFlowTest.kt:854`)
- `copied jugg run configuration clears cli id on copy callback while clone preserves snapshot state` FAILED (`AssertionError: expected null, but was:<UUID>` at `IdeaCliRunConfigurationFlowTest.kt:875`)

### Phase B — GREEN (after production fix)
Command:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :idea:test \
    --tests 'com.sickworm.intellij.jugg.project.runtime.IdeaCliRunConfigurationFlowTest' \
    --tests 'com.sickworm.intellij.jugg.manager.JuggManagerRunConfigurationSyncTest' \
    --tests 'com.sickworm.intellij.jugg.loader.JuggHotUpdateClassLoaderArchitectureTest' \
    :main:test --tests 'com.sickworm.intellij.jugg.project.runtime.CliRunConfigurationTest' \
    :idea:compileKotlin :main:compileKotlin --no-daemon
```
Result: **BUILD SUCCESSFUL** with zero warnings:
- `IdeaCliRunConfigurationFlowTest`: 37 passed, 0 failed
- `JuggManagerRunConfigurationSyncTest`: 5 passed, 0 failed
- `JuggHotUpdateClassLoaderArchitectureTest`: 3 passed, 0 failed
- `CliRunConfigurationTest`: 17 passed, 0 failed

## Remaining Work

None. All regression tests and module compile checks pass.
