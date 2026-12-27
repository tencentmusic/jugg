# Engineering: Project Model and Gradle Information

> Last verified: 2026-12-19
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Scope and Entry Points

Explains how Gradle, IDE, and included-build snapshots combine into the effective module model for compilation and deployment: model ownership, serialization compatibility, dependency truth, and refresh boundaries.

Entry points:
- Model & serialization: `main/.../project/info/{JuggProjectInfo.kt,ProjectInfoSerializer.kt,JuggProjectInfoMerger.kt,ProjectModelSource.kt,ProjectInfoRelocator.kt}`.
- Gradle init-script reader & diff: `main/.../gradle/script/{GradleProjectInfoReaderManager.kt,GradleProjectInfoReader.kt,GradleVariantCollector.kt,ProjectInfoSerializerInGradle.kt,GradleDependencyDiffer.kt}`.
- Context & fetch owners: `main/.../compiler/context/{CompileContextManager.kt,BaseCompileContext.kt}`, `main/.../project/dependency/GradleProjectInfoLocalFetchManager.kt`, `idea/.../compiler/context/IdeaProjectModelSource.kt`.

## 2. Snapshot State and In-Memory Merge

| Artifact | Meaning |
|---|---|
| `build/jugg/database/project_infos.db/project_infos.json` | Raw IDEA model snapshot |
| `build/jugg/database/project_infos.db/gradle_project_infos.json` | Primary Gradle model written by injected reader |
| `build/jugg/database/project_infos.db/include_build_*_gradle_project_infos.json` & `gradle_include_builds.txt` | Included-build snapshots and current list of valid copies |
| `build/jugg/database/project_infos.db/is_dirty` | Project-info refresh trigger |
| `build/jugg/classpath/` | Full-build classpath, APK, library baseline, and `native_strip/` tools |

```text
IDE Sync or full Gradle build
  -> local fetch / compile client injects readProjectInfo.gradle.kts via -I
  -> GradleProjectInfoReaderManager.readAndSave() -> GradleProjectInfoReader.getProjectInfo()
  -> write primary snapshot and collect included-build snapshots
  -> IdeaProjectModelSource or GradleProjectModelSource selects input snapshots
  -> JuggProjectInfoMerger reconciles modules, dependencies, and root agpR8Classpath
  -> CompileContextManager.updateCompileContext() applies custom classpath in memory
  -> IDEA: JuggManager.rebindCompileContext() reconnects monitor, compiler, and deploy state
```

- `[In-memory merged truth]` Merged `JuggProjectInfo` lives **only in Compile Context memory** and is never written back over input JSON files. IDEA merges IDE structure + Gradle facts; standalone merges primary + included Gradle snapshots without fabricating an IDE model; custom classpath applies in memory. One JSON file or timestamp never proves the effective Run context.
- `[jugg.projectDir / composite builds]` `jugg.projectDir` identifies the IDEA root when distinct from Gradle's root; included builds write at their own roots before the primary reader copies them. Only composite roots inject extra read tasks. On included-build read failure, keep its prior valid copy at the same index (omit only if none exists); identity comes from snapshot origin, not directory location outside root.
- `[JuggProjectInfoMerger]` Gradle task/variant facts win while IDE source/module structure stays. Missing non-cyclic Gradle module edges are restored without removing IDE edges. A same-name Application from another Gradle build replaces an IDE module only if it belongs to the primary snapshot and has a real `R.jar`. Root `agpR8Classpath` prefers the snapshot owning the final Application module (Gradle-only takes first available).
- `[BuildTarget & ownership switch]` `APP` filters Gradle-only synthetic androidTest modules; `ANDROID_TEST` includes them (`.androidTest` suffix alone ≠ identity—see `06_android_test.md`). After IDEA/standalone ownership changes, the next project-locked chain reloads snapshots, Compile Context, history, and file state.

## 3. Gradle Facts That Change Compilation

- `[Variants / minSdk / minifyEnabled / signingConfigName]` Prefer legacy AGP variants; fall back to `androidComponents.onVariants` names + effective `minSdk` + DSL-resolved `signingConfigName` (`buildType` > `productFlavors` > `defaultConfig`). Select variant by longest exact task suffix before Debug/Release fallback; `minSdkVersion` reads merged flavor (defaultConfig fallback). Unreadable `variants[].minifyEnabled` stays `null` (treated as false)—stale `mapping.txt` never proves minify is enabled.
- `[buildDirRelativePath]` Gradle `project.layout.buildDirectory` (relative to IDEA root) wins during merge; empty old snapshots default to `${moduleRootDir}/build`. Classpath, Manifest, mapping, APK/test APK, and remote-sync paths derive from it. File monitor reconstructs the *local* build dir (never trusting remote `buildPathInfo.buildDir`) and filters `build/`, keeping generated roots for Kotlin while excluding build-generated events.
- `[ModuleBuildPathInfo outputs & remote sync]` Picks newest existing Java output and newest Built-in Kotlin / KMP Android / legacy Kotlin output. Remote fetch requires `dataBindingArtifactDir`, `customClasspathFiles`, and `customSyncFiles` in `allBuildPaths`; `CopyGeneratedSourceHelper` copies `syncToLocalPathList` (`customSyncFiles + generatedSourcePath`) distinguishing `buildDir` vs `moduleRootDir`.
- `[Two R.jar candidate groups]` Gradle `R.jar` has two disjoint groups: **aggregate APK R** and **module compile R**—pick newest *within* each group, **never compare timestamps across groups** or mix both in `allClassPath`. `BaseCompileContext` picks one provider per module identity; synthetic androidTest uses its own aggregate R (`02_compile_source.md`).
- `[APK owner runtime dependencies]` Application/DynamicFeature APK owners read resolved runtime project graph (`empty` ≠ `null`; only `null` falls back to compile deps) and runtime external libraries with Android resource/Manifest/symbol metadata. Skip runtime library collection only for modules outside a known nonempty task graph with no Android variants; other APK-owner failures still surface.
- `[Library runtimeLibraryDependencies]` Library and JavaLibrary modules collect runtime JARs best-effort (skipping Android artifact views) specifically for compile-only `FrameworkJarDetector`; missing configurations or resolution failures yield an empty list with a diagnostic.
- `[Dependency diff & composite root]` Compile project deps read `resolutionResult.allComponents` (`ProjectComponentIdentifier`, skipped in `resolvedArtifacts`); for composite root `":"`, fall back to `identifier.projectName` (not Gradle-9-removed `build.name`). Diffs include runtime libs only after latest full baseline recorded a nonempty set (`diffResultWithFull` drives recompile/rollback). `LibraryDependency.rPackageName` is best-effort AGP `android-symbol-with-package-name` metadata on `res` (AAR fallback).
- `[Groovy 4 JsonBuilder Boolean is* bug]` Gradle 9's Groovy 4 omits boxed `Boolean is*()` getters (`isUseCompose`, `isUseViewBinding`, `isUseDataBinding`) in `JsonBuilder`. `ModuleInfo` exposes matching `getUse*()` JavaBean getters emitting `useCompose`/`useViewBinding`/`useDataBinding` on Groovy 3 & 4, and `ProjectInfoSerializer` aliases them back to `is*` before Gson read. Checking merger alone cannot prove the field arrived.
- `[Kotlin compilerOptions & common roots]` Module name priority: task `moduleName` → typed `compilerOptions` → legacy `kotlinOptions`. Read typed Kotlin 2.x `compilerOptions` + ordered `-opt-in=` from `optIn` before `kotlinOptions`; keep subplugin options from one compilation (parent fallback only if empty). Task-authoritative `kotlinCommonSourceDirs` and K2 fragments must never be replaced by flat IDEA `sourceDirs`.
- `[Compose & KspInfo]` Compose reads `originalResourcesDir`/`fileSuffix` (keeping unsupported tasks explicit so resource edits fail visibly). `KspInfo` carries selected-task KSP version, engine, provider classpath, options, and common roots; KSP2 requires the actual task Analysis API runtime and fails rather than inventing embedded alternatives.
- `[ExternalBuildInfo]` Stores Flutter/C++ task identity, `{directory, filterRules}` input roots (nonempty rules; old string arrays fail explicitly at JSON read), config inputs, exclusions, and single-`File` archive/dir outputs (legacy `outputDir`/`nativeLibsArchive`/`nativeLibsDir` recover deterministically). `prerequisites` reads `juggExternalBuildPrerequisites` into trigger globs, task paths, and generated-source dirs (old snapshots default empty).
- `[juggCollectExternalBuildInfo]` After an external task succeeds, `juggCollectExternalBuildInfo` (wiring `dependsOn` at root eval, including CoD) emits a targeted update in the *same Gradle invocation*; validate key/outputs, merge into latest snapshot, and refresh Compile Context + monitor together (failure fails that input). Keep stripped native output invocation-local.
- `[classpath/native_strip/]` Full-build `build/jugg/classpath/native_strip/` caches strip config + executable per-ABI binaries—CI baselines must copy it intact with executable bits so C++ stripping does not rely on the build host's NDK path.

## 4. Read, Compatibility, and Recovery Boundaries

- `[buildReadProjectInfoScript.gradle & Kotlin DSL 1.x]` Embeds `gradle/script/*` + `willCollectFiles` (`KspInfo.kt`, `JuggProjectInfo.kt`, etc.) into `readProjectInfo.gradle.kts`, hoisting companions (except `keepCompanionClasses`), rewriting `(?<!ModuleInfo\.)Type\.`, and inlining `VERSION`. Must pass Gradle 5.4.1 / Kotlin 1.4 (`maxByOrNullForKt14`, no trailing commas, no non-Unit method refs) and `allWarningsAsErrors=true` (`06_testing.md` §7.4).
- `[Init-script doLast{} factories]` Classes instantiated inside `doLast{}` in `readProjectInfo.gradle.kts` require factory rewrites in `buildReadProjectInfoScript.gradle`; direct construction passes `help` yet throws `NoSuchMethodError` on Gradle 7 / Kotlin 1.5.
- `[AGP 9 onVariants & runtime injection]` Register `androidComponents.onVariants` inside `pluginManager.withPlugin` (before `projectsEvaluated`) via 2-arg JVM `onVariants(VariantSelector, Action)` (`invokeOnVariantsCompat`). `GradleApplicationInjector` injects `jugg-runtime.jar` into each variant's concrete `runtimeConfiguration` so Gradle cache / AGP 8.9+ never omits `BootstrapApplication`. Store init script/runtime in `{projectDir}/.gradle/jugg/`, never `build/jugg/` (wiped by `clean assemble`).
- `[Gradle 9 project lock & failure isolation]` Under `terminalTask.doLast`, Gradle 9 rejects cross-subproject config resolution without an exclusive lock. `GradleProjectInfoReader.withProjectMutableState` acquires each subproject's lock via public-interface `getOwner().fromMutableState` (older Gradle falls back) and isolates auxiliary dep/`pluginClasspath` failures with `Jugg: WARNING:` diagnostics so core compile deps and Android metadata survive.
- `[Gson deserialization & dual-view merge]` Gson bypasses Kotlin defaults via reflection, leaving new non-null `List`/`Map` fields `null` on old snapshots (`hashCode()` NPE)—coalesce in `JuggProjectInfoSerialize.deserialize()`. When `loadProjectInfo(MERGE)` sets `isFixMissingOrDelete`, `CompileContextManager.triggerMerge()` must refresh `BaseCompileContext.modules`. `ModulePathMergePolicy` must partition shared `moduleRootDir` by `ModuleSourceKind` so `debugAndroidTest` never overwrites `debug`.
- `[Post-build IDE refresh]` After a full build without reliable Studio Sync, `JuggManager` refreshes IDE structure once while keeping Gradle library deps (IDE JSON timestamp must not override build deps).
- `[Missing-snapshot & remote init gates]` Existing JSON alone does not enable incremental compile: `GradleProjectInfoLocalFetchManager.isRebuildingMissingProjectInfo` blocks incremental Runs until rebuild finishes (fallback to Gradle on failure; ordinary background reads hold no global gate). On remote command change, run one parallel local dry run and await only at remote incremental init; retain old context/history if classpath fetch fails.
- `[Dependency-change confirmation & APK cleanup]` `DependencyChangeManagerByGradle` / `BySync` apply `CompileUiHandler` choices (ignore applies once; failure/refusal keeps Gradle fallback). Clients prune absent fetched APKs only after required lookup + downloads pass (`isCleanupFetchedApks` locally, post-fetch remotely)—leftover files in `classpath/apk/` never prove latest-build ownership.
- `[ModuleInfo multi-end sync checklist]` Any `ModuleInfo` field addition must check: (1) `ProjectInfoSerializerInGradle` (Groovy), (2) `ProjectInfoSerializer` (Gson), (3) `JuggProjectInfoMerger`, (4) `CompileContextManager`/`BaseCompileContext`, and (5) classpath backup/`ProjectInfoRelocator`. Reconstructing a modules-only root drops root fields like `agpR8Classpath`.
- `[Serialization compat]` `compile_context.db/module_builds.json` v2 reads v1 by restoring absent `buildDirRelativePath`; missing `complete_flag` still requires a full build; never bump versions when old data reads deterministically.
- `[Remote rsync / SSH transport]` Remote `$HOME` resolution, transfer-root globs, Windows Cygwin selection, auth, and bounded retries live in `05_utilities.md`.

## 5. Diagnostic Boundaries

| Observation | What it establishes | Next evidence |
|---|---|---|
| Module field absent from one JSON | That snapshot lacks it; not merged model truth | Gradle/IDE JSONs, `ProjectInfoSerializer`, merger output, Compile Context log |
| Minified output persists after disable | Stale `mapping.txt` ≠ current minify state | Selected `variants[].minifyEnabled`, module field, `ICompileContext.isMinified` |
| `R` class resolves, new field missing | Earlier same-name `R.jar` may shadow it | Classpath order, aggregate vs module R candidates and timestamps |
| Same-name app gets wrong module/`R.jar` | Composite identity ambiguity | Primary-snapshot membership, module paths, real `R.jar` candidates, conflict log |
| Outputs missing with custom build dir | Wrong root in output inference or relocation | `buildDirRelativePath`, actual Gradle build dir, backup/APK lookup |
| DataBinding/Compose looks disabled | Groovy 4 `is*` drop or support metadata lost | Groovy JSON fields, `use*`→`is*` alias, merger result, consumer input |
| Runtime-only lib change missing in diff | Empty/old full runtime baseline uses compile-only | Full-build `runtimeLibraryDependencies`, resolved runtime classpath, diff baselines |
| External edit skipped incrementally | Incomplete roots, rules, or targeted refresh | Pre-filter change log, `externalBuildInfos` rules/exclusions, collector key, monitor |

## 6. Related Documents

- Compilation & external execution: `02_compile_core.md`, `02_compile_source.md`, `02_compile_resource.md`
- Deployment & androidTest: `03_deploy_complete.md`, `06_android_test.md`
- IDE lifecycle & remote transport: `04_engineering_ide.md`, `05_utilities.md`
- Init-script verification & runtime debug: `06_testing.md` §7.4, `09_plugin_runtime_debug.md`
