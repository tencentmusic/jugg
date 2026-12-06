# Task Plan: Hot-Update Manifest & Candidate Atomic Publication (`FIX-15` / `M1-10` + `SEAM-04`)

## Goal

Fix `JuggHotUpdateManager` manifest and bundle candidate publication bugs and preserve `StandaloneBundleInstallService` ownership/first-install invariants:

1. Do not clobber externally managed standalone runtimes (`managedBy = "external"`) or create orphan `standalone_load_manifest.json` files when standalone is not yet installed (`current == null`), and recover missing IDEA-managed tooling in `StandaloneBundleInstallService`.
2. Validate standalone `releaseBuildId` upfront and prepare both manifests before writing either file (with best-effort rollback of `load_manifest.json` if `standalone_load_manifest.json` fails to write), and do not overwrite IDEA `load_manifest.json` with an empty `jarFileNames` list on standalone-only updates.
3. Verify and move the new bundle candidate into place in `publishBundleCandidate` before deleting older candidate directories, and guard `activateReinstallCandidate` (and `validateBuildId`) against invalid/path-traversal build IDs.

## Scope

- `main/src/main/java/com/sickworm/intellij/jugg/server/JuggHotUpdateManager.kt`
- `idea/src/main/java/com/sickworm/intellij/jugg/ide/logic/StandaloneBundleInstallService.kt`
- `main/src/test/java/com/sickworm/intellij/jugg/server/JuggHotUpdateManagerTest.kt`
- `idea/src/test/java/com/sickworm/intellij/jugg/ide/logic/StandaloneBundleInstallServiceTest.kt`

## Root Cause & Approach

1. **Standalone manifest ownership & first-install blocking (`SEAM-04`)**:
   - `publishStandaloneLoadManifest` previously hardcoded `managedBy = "idea"` (clobbering `"external"` standalone installations) and set `toolingReleaseBuildId = current?.toolingReleaseBuildId ?: loadBaseBuildTime` when `current == null`. Because `IdeaHotUpdateCoordinator.init()` runs before the delayed `StandaloneBundleInstallService.installIfNeeded()`, creating an orphan manifest with `toolingReleaseBuildId == bundledReleaseBuildId` caused `shouldInstallRuntime()` to return `false`, permanently skipping initial bootstrap/launcher installation.
   - **Fix**: Replace `publishStandaloneLoadManifest` with `buildStandaloneLoadManifest`, which returns `null` (skipping publication) when `current == null` or `current.managedBy == "external"`, and otherwise preserves `current.managedBy` and `current.toolingReleaseBuildId`. In `activateReinstallCandidate`, clean up the matched obsolete candidate directory and return `false` without creating/overwriting `standalone_load_manifest.json` when `current == null` or `current.managedBy == "external"`. In `StandaloneBundleInstallService.shouldInstallRuntime`, also verify that the declared IDEA-managed bootstrap directory and launcher exist on disk so pre-existing orphan manifests self-heal.

2. **Partial manifest publication & IDEA manifest wipe (`M1-10`)**:
   - `publishUpdateManifests` previously overwrote `load_manifest.json` unconditionally before validating `data.releaseBuildId` in `publishStandaloneLoadManifest`, leaving `load_manifest.json` mutated on validation failure and wiping active IDEA hot updates when `jarFiles` was empty (standalone-only compatible update).
   - **Fix**: Validate `data.releaseBuildId` upfront in `prepareUpdate` whenever `standaloneJarFileInfos` is non-empty or `standaloneBundleFileInfo != null`. In `publishUpdateManifests`, skip publishing `load_manifest.json` when `jarFiles.isEmpty()`, build both manifests in memory before writing either file, and restore prior `load_manifest.json` bytes (or delete if previously absent) best-effort if writing `standalone_load_manifest.json` fails.

3. **Destructive candidate ordering & build ID validation (`M1-10`)**:
   - `publishBundleCandidate` deleted all prior candidate directories before verifying `stageFile` and moving it into place, and `activateReinstallCandidate` lacked `validateBuildId` (which also allowed `"."`).
   - **Fix**: Validate `buildId` (including rejecting `"."`) and verify `prepared.stageFile` MD5 before mutating `candidatesDir`, perform `replaceFile` before deleting older candidate directories, preserve pre-existing `candidateDir` contents on failure, and call `validateBuildId(activePluginBuildId)` at entry to `activateReinstallCandidate`.

## TDD Verification

### Red (before production fix)

Command:

```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew \
  :main:test --tests 'com.sickworm.intellij.jugg.server.JuggHotUpdateManagerTest' \
  :idea:test --tests 'com.sickworm.intellij.jugg.ide.logic.StandaloneBundleInstallServiceTest' \
  --continue --no-daemon
```

Observed failures (9/9 new regression tests failed as expected):
- `JuggHotUpdateManagerTest` (20 run, 7 failed):
  - `standalone-only compatible update preserves active idea load manifest`: `AssertionError: expected:<[active.jar]> but was:<null>`
  - `compatible update rejects invalid standalone releaseBuildId without mutating idea manifest`: `AssertionError: expected:<[active.jar]> but was:<[new.jar]>`
  - `external standalone manifest is not clobbered by compatible update or reinstall activation`: `ComparisonFailure: expected:<[external]> but was:<[idea]>`
  - `compatible update does not create standalone manifest before standalone is installed`: `AssertionError: expected:<null> but was:<StandaloneHotUpdateManifest(..., toolingReleaseBuildId=standalone-build-1, managedBy=idea, ...)>`
  - `reinstall candidate activation does not create standalone manifest before standalone is installed`: `AssertionError: Expected value to be false.`
  - `failed bundle candidate publish preserves existing candidate`: `AssertionError: Expected value to be true.`
  - `activateReinstallCandidate rejects invalid build id`: `AssertionError: Expected an exception of class java.lang.IllegalArgumentException to be thrown, but was completed successfully.`
- `StandaloneBundleInstallServiceTest` (8 run, 2 failed):
  - `hot update before first standalone install does not block initial tooling install`: `AssertionError: Expected value to be true.`
  - `hot update does not convert external standalone runtime to idea managed`: `AssertionError: Expected value to be false.`

### Green (after production fix)

Command:

```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew \
  :main:test --tests 'com.sickworm.intellij.jugg.server.JuggHotUpdateManagerTest' \
  :idea:test --tests 'com.sickworm.intellij.jugg.ide.logic.StandaloneBundleInstallServiceTest' \
  --tests 'com.sickworm.intellij.jugg.loader.JuggHotUpdateBootstrapTest' \
  :cmd_line:test --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRuntimeInstallerTest' \
  :main:compileKotlin :idea:compileKotlin :cmd_line:compileKotlin --no-daemon
```

Observed results:
- `JuggHotUpdateManagerTest`: 20/20 passed
- `StandaloneBundleInstallServiceTest`: 9/9 passed (including missing-tooling recovery check)
- `JuggHotUpdateBootstrapTest`: 2/2 passed
- `StandaloneRuntimeInstallerTest`: 6/6 passed
- `:main:compileKotlin`, `:idea:compileKotlin`, `:cmd_line:compileKotlin`: `BUILD SUCCESSFUL`

## Remaining Work

None.
