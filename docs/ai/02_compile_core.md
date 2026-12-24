# Compilation System: Control Flow

> Last verified: 2026-12-19
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Scope & Entry Points

Owns incremental-vs-Gradle Run decisions, stage/staging handoffs, effect propagation, Git reconciliation, and external Flutter/native orchestration. Stage internals: `02_compile_source.md`, `02_compile_resource.md`, `02_compile_databinding.md`, `02_compile_custom_ui.md`.

Entry points:
- `JuggCompilerHelper.compile()`, `preprocessIncrementalCompile()`, `checkFallback()`, `gradleCompile()` (`compiler/JuggCompilerHelper.kt`)
- `IncrementalCompilerHelper.compile()`, `JuggCompiler.doCompile()`, `BaseCompiler.splitApkAndCompile()` (`compiler/`)
- `GitFileChangesDetector.refreshFileChangesIfHeadChanged()` (`project/change/`); `ExternalBuildCompiler`, `ExternalBuildTaskRunner` (`compiler/external/`); `GradleWrapperRepairer` (`gradle/compile/`)

## 2. State Contracts & Stage Handoff

| State / Model | Cross-Boundary Contract |
|---|---|
| `CompileTask` | Stage-local I/O dirs; `parentTask` shares cancellation, progress, and Gradle command. |
| `CompileResult` | `details` propagates per-input status (failed stages mark unexecuted inputs via `quickFailedOthers()`); `outputs` enter `DeployFileManager.addStagingFiles()`—deploy reads staging, not temp dirs, and outputs alone do not certify the Run. |
| `CompileOutput` | `apkPath` anchors one APK; `targetApkPaths` fans out multi-APK class/dex. Resource/manifest stay APK-scoped. |
| `CompileLoopStatus` | Tracks first round, repair retry, prior-round files, and satisfied effect triggers to propagate new causes without cycling. |
| `DeployFileStateTracker` | First-round success moves originals pending -> compiled; derived rounds never redefine originals. Cancellation in a recursive round rolls back first-round originals and clears staging. |

Stage handoff (`JuggCompiler.doCompile()`): Compose resources -> External builds -> Asset overlay -> Resource overlay -> `R.java`/module+external `R.dex` -> `SourceCompiler` -> staging -> `getRecompileFiles()` recursive round on new trigger -> single resolver retry on failure.

## 3. Cross-File Constraints and Pitfalls

### 3.1 Fallback, Snapshots, and Wrapper Repair

- `JuggCompilerHelper.compile()`: logs `LastCompileTimestampRegistry` (MCP `lastCompileTime`), waits for init + pending file events, then runs `preprocessIncrementalCompile()`. Canceled precheck exits early; `null` runs incremental (ordinary source errors fail the Run; only `isCanFallback` falls back immediately); non-null runs `gradleCompile()`.
- `JuggCompilerHelper.preprocessIncrementalCompile()`: sync HEAD refresh -> async Git scan -> Force Gradle / bad external inputs / target or command switch -> baseline & project info -> device / prior failed full build -> `rollbackUnchangedFiles()` -> single snapshot auto-recovery -> excessive-change prompt -> build-file/dep prompt -> deploy-state check.
- `JuggCompilerHelper` prompts & no-change Runs: excessive-change confirmation defaults on (`isConfirmFallbackWhenTooManyChanges=false` forces Gradle); **Continue** applies to this Run only (later dep checks still force Gradle). Prior failed full builds force Gradle. No-change Runs can direct-deploy (first device run, project switch, Debug, androidTest); count reports already-compiled undeployed files (0 only if none exist).
- `JuggCompilerHelper.checkFallback()`: side-effect-free prediction (baseline, project info, device/deploy state, excessive changes) without Run options/dialogs, so it never reports Force Gradle, target/command switches, or dep prompts. MCP/CLI `isSkipDeploy` skips deploy only, never `updateDeployState()` or fallback checks.
- `CompileCacheSnapshotStore` auto-recovery: `preprocessIncrementalCompile()` evaluates pure local eligibility via `evaluateIncrementalEligibility()`, then runs a single `reconcileBaselineIfNeeded()` pass (Phase A switch backup -> Phase B silent ordered `prepareAutoRecoveryPlan()` -> Phase C modal `executeAutoRecoveryPlan()`, canceling/joining async Git scan pre-reload and validating via `isPrecheckSatisfiedAfterAutoRecovery()`, rolling back on failure).
  Skipped for `isForceGradleCompile`, `isGradleCacheRefreshRequested`, `checkFallback()`, and device-only failures.
- `CompileCacheSnapshotStore.assessSwitchBackup()`: runs at most once per interactive IDE Run (`!isRpcMode && !isLastFullCompileFailed && !isForceGradleCompile && !isGradleCacheRefreshRequested`) before overwriting an active baseline on compile-command or root Git branch change (`DeployHistoryData.gitBranch != null && != currentBranch`, skipping same-branch `git pull` and detached baselines).
  Evaluated in Phase A of `reconcileBaselineIfNeeded()` (before `TooManyChanges`/build-file prompts while protecting the top incoming candidate, or pre-`gradleCompile()` with `allowRecovery=false` when incremental compile falls back), under `runWithCacheProgress()` (`Task.Modal`).
  Cross-branch exports attribute snapshots to the baseline's original branch and `fullCompileGitCommitHash` while guarding concurrent live HEAD/branch changes. Never runs for same-branch `BuildTarget` switches or CLI/MCP (`isRpcMode`); quotas/`quickStateKey`/eviction live in `05_utilities.md`.
- `JuggCompilerHelper.gradleCompile()`: Force Gradle and no-change dialogs can request one-run clean (`clean` inserted before tasks unless `clean`/`:clean` exists) + `--no-build-cache --rerun-tasks`. Command mismatch logs `last=` and `current=`.
- `GradleWrapperRepairer`: before full builds in either Host, repairs missing local `gradlew`/`gradlew.bat`/JAR/exec bit only when invoking project-local wrapper with properties present (normalizes `gradlew` LF for Windows-to-remote except result-only fetches); leaves custom executables untouched.
- `ConfigurationCacheCompatHelper`: disables current/legacy Gradle configuration cache via user-over-project `gradle.properties` (`GRADLE_USER_HOME`: CLI/compileEnv/`~/.gradle`); honor explicit CLI flags and keep remote builds (`isRemote`) project-only so host user settings never pollute remote hosts.
- `CompileUiHandler` limits: source-module and weighted-file limits are global settings delegating to the handler (`null` -> `FALLBACK`; CI overrides locally to `CONTINUE` without mutating thresholds); per-compile `CONTINUE` suppresses repeat prompts in propagation rounds.

### 3.2 Stage Order, Propagation, Git, and Lifecycle

- `CompileOrder`: defines custom-compiler ranges (`atFirst`, before/after asset/res/source/minify/dex, `atLast`), not the built-in scheduler. Pre-D8 `ClassPreparation` and Hilt rewrite run inside `DexCompiler` with no custom-compiler slot.
- `ContinueCompileEffectFilter`: excludes prior-round sources except Kotlin top-level facade callers from `.kotlin_module`, suppresses satisfied session keys, and keeps recursive callers out of const-ref as user edits; excessive propagated files can trigger fallback.
- `GitFileChangesDetector.refreshFileChangesIfHeadChanged()`: shared by Run-time and debounced HEAD checks (`detect HEAD -> discover/remove missing -> rollback identical pending -> advance gitHeads`). IDE HEAD events never advance `gitHeads` early; discovery alone never advances it, and failure keeps old HEAD and forces Gradle.
- `DeployFileManager.removeChangedFile()` / `DeployHistoryDb.filterUnchangedFiles()`: `rollbackUnchangedFiles()` drops only uncompiled records (never edits source or compiled staging). Deploy CRC beats full-build Git content (manual inputs exempt); otherwise nearest owning Git repo baseline applies. When `!isAvailable` (no recognized Git repo), `filterUnchangedFiles()` returns empty before checking CRCs, so identical-content `BuildFile` overwrites trigger Gradle fallback.
- `IncrementalCompilerHelper.compile()`: always pass failed `CompileResult` into `CompileTaskResult.incrementalFailed(..., compileResult = compileResult)` so root diagnostics (e.g., Kotlin `INTERNAL_ERROR`) are not reduced to generic `"Compile failed"`.
- `DeployHistoryDb.getGitChangedFiles()`: may call `deleteHistory()` only when `isOnInit=true` (e.g., `MissingObjectException` after rebase/gc); runtime refreshes (`isOnInit=false`) must return `null` without wiping history to avoid racing APK updates into full Gradle.
- `GitChangesCompileChecker` / `GitChangesRetryResolver`: async Git scan checks paths since last full build without validating APKs/history; failures never invalidate history or Compile Context. Post-compile uses only completed results (rerunning only for newly pending files, never awaited/carried over). `GitChangesRetryResolver` refreshes Git once on unresolved refs (separate from Kotlin retries).
- `JavaCompilerInvoker` diagnostic wire contract: always prefix javac errors with locale-independent `diagnostic.code` (e.g., `compiler.err.cant.resolve`) so `GitChangesRetryResolver` detects unresolved symbols on non-English JDKs.
- `JuggCompilerHelper` disposal: owns `JuggCompiler` as a `Disposer` tree root; rebinding Compile Context or closing must dispose child daemons/loaders, not merely root `dispose()`.

### 3.3 File Ownership, Deletion, and External Builds

- `FileChangesHandler`: filters module Gradle build dirs and `build/` (including Git/effect paths) and uses normalized ancestry (`src` excludes `src_test` unless declared). Pending files track `lastModified + length` (same keeps state; changed reopens pending). Asset/res events arriving during full Gradle stay queued by arrival time, not `lastModified` (copies keep old mtimes).
- Deletion/rename boundary: absent files are not normal compile inputs and emit no removal overlay for source, `res/`, assets, Manifest, or Compose (rename compiles new path only; zero-file success never proves deletion). Previously queued missing external-build inputs force full Gradle.
- `BaseCompiler.splitApkAndCompile()`: runs APK-scoped work per owning APK. `RDexForSubmoduleCompiler` relies on `ModuleApkBelongs` so feature R never leaks to unrelated APKs; androidTest grouping includes module root to separate identically named modules.
- `FileChangesHandler` classification order: classify Android inputs (`BuildFile`, `Manifest`, `ComposeResource`, `Source`, `NativeLib`) strictly **before** `checkExternalBuildSource()`, or broad C++/Flutter roots steal Kotlin/res edits.
- `FileChangesHandler` external roots: `ChangedFile.module` is only an anchor—precheck and `ExternalBuildCompiler` resolve **all** matching modules. Exclusions and `.dart_tool`/`.cxx`/`.externalNativeBuild` win first; keep `(dir, rule)` pairs distinct (`Dart`, `FlutterAsset`, `CppSource`, `CppHeader`, `NativeDirectory`—non-hidden non-symlink files) so Flutter never masks native roots.
- Flutter root discovery: `pubspec.yaml` + `l10n.yaml` (`arb-dir`) supply Flutter roots without disk or `package_config.json` fallback.
- `ExternalBuildTaskRunner`: runs deduplicated variant tasks in one Gradle call (CRC suppresses deploy, not compile), then merges/persists `juggCollectExternalBuildInfo` into `ICompileContext` and `FileChangesHandler` (incomplete/unpersistable patch fails whole input). Remote builds, non-derivable commands, missing metadata, or removed queued inputs fall back pre-compile; task/unsafe-artifact errors fail the Run.
- `ExternalBuildInfo.prerequisites`: changed paths must match a trigger glob before inserting codegen; snapshot declared Java/Kotlin roots by mtime/length pre-run so only changed files enter `SourceCompiler` (generated C++ stays Ninja input; deleted trigger forces full Gradle; native-only adds no codegen edges; Gradle wiring in `04_engineering_project.md`).
- External Flutter/C++ artifacts: Flutter SOs come strictly from task archive (`lib/<abi>/*.so`) or output dir (`<abi>/*.so`); `AssetOverlayCompiler` keeps `relativeModule` to separate Flutter overlay assets from baseline. C++ deploys only stripped SOs via cached `build/jugg/classpath/native_strip` (one live read if missing/ambiguous, else full Gradle—never unstripped merge output).
- Native library size & diff: external collection accepts files > `Int.MAX_VALUE`. `ExternalBuildCompiler.isChangedNativeLib()` checks `context.deployedFiles` CRC before baseline APK (APK-first suppresses reverting a hot-updated `.so` to baseline; omitting deployed snapshots re-pushes unchanged sibling `.so`s; >= 256 MiB file-backed transport in `03_deploy_core.md`).

## 4. Diagnostic Boundaries

| Observation | Proves | Does NOT prove | Next check |
|---|---|---|---|
| `checkFallback()` reports a reason | Side-effect-free precheck state | Actual Run decision (Force Gradle, switch, dep prompt) | `preprocessIncrementalCompile()`, Run target/command |
| `found effected source files, continue compile` | Effect pass scheduled recursive round | New user edit occurred | `getRecompileFiles()`, `ContinueCompileEffectFilter` keys |
| Git check logs `compile again` | Completed async Git scan found newly pending files | Stale cached `ChangedFile` caused rerun | Current `DeployFileManager` snapshots |
| Incremental compile failed | Run failed unless `isCanFallback` | Auto Gradle fallback runs | `CompileResult.details`, resolver, `isCanFallback` |
| External task succeeded with no `.so`/asset | Task/output contract succeeded | Old device content removed | Contracted output path, artifacts, baseline |

## 5. Related Documents

- Stages: `02_compile_resource.md`, `02_compile_source.md`, `02_compile_databinding.md`, `02_compile_custom_ui.md`
- Project, snapshots, deploy & logs: `04_engineering_project.md`, `05_utilities.md`, `03_deploy_data_generator.md`, `03_deploy_core.md`, `09_plugin_runtime_debug.md`, `06_testing.md`
