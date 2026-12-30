# Engineering: IDE Plugin Layer

> Last verified: 2026-12-24
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Scope and Entry Points

Covers the IDEA plugin lifecycle, hot-update ClassLoader boundary, Sync/VFS hooks, Run Configuration reconciliation, and Run/UI invariants. Shared compile, deploy, project-model, Debug attach, utility, and test contracts belong in `02_compile_core.md`, `03_deploy_complete.md`, `04_engineering_project.md`, `04_engineering_debug_attach.md`, `05_utilities.md`, and `06_testing.md`.

Entry points:
- Stable IDE shell & hot loader: `idea/src/ide_entry/.../loader/{JuggInitializer.kt,JuggLoader.kt}`, `idea/src/ide_entry/.../ui/JuggControlPanelHost.kt`.
- Core manager & Run/Sync owners: `idea/src/main/.../JuggManager.kt`, `idea/src/main/.../ide/logic/JuggRunningTask.kt`, `idea/src/main/.../project/runtime/IdeaCliRunConfigurationManager.kt`.
- VFS & environment: `idea/src/main/.../project/change/IdeaFileChangeMonitor.kt`, `idea/src/main/.../compiler/context/IdeaCompileEnvironmentSource.kt`.

## 2. Lifecycle, Hot-Update Boundary, and Recovery

```text
project open -> JuggInitializer / JuggLoader -> JuggManagerCreator.create() -> JuggManager.init()
  -> settings & host init -> Run Configuration adopt/import/create
  -> recoverDeployContextFromDisk() -> file monitor & background work
```

- `[JuggLoader ClassLoader isolation]` Stable IDE extensions and bridge DTOs stay in the plugin ClassLoader while `JuggManagerCreator` and business logic load from hot-update JARs (embedded fallback on load error). Verified manifests apply only to subsequent project opens/reopens, never an active manager; standard plugin updates require IDE restart. `JuggControlPanelHost` holds only a `JComponent` fetched via `JuggInitializer`, keeping impl types out of the stable layer.
- `[JuggManager.recoverDeployContextFromDisk]` Needs a recoverable deployment baseline; otherwise incremental compile waits for a full Gradle build. After an IDEA/standalone owner switch, Jugg reloads model + history, invalidates deploy cache, refreshes Git changes, and clears stale compiler/APK state on failure. `rebindCompileContext()` reconnects deploy files, compiler, monitor/handlers, and custom compilers atomically.
- `[Rootless Git / repo multi-repo recovery]` Deployment recovery accepts either a root Git baseline or a nonempty set of module-repo baselines. Projects without root Git record available module repos best-effort during full builds (skipping non-Git modules). Recovery and MCP `hasBeenFullCompiled` share this exact criterion; an invalid repo or missing commit clears deployment history.
- `[ConstRefEngine lazy init]` Initializes SQLite and impact-analysis resources lazily; failure degrades ConstRef without blocking `JuggManager` creation or compilation.

## 3. Sync, Host Environment, and File Changes

- `[GradleSyncState single subscription]` `JuggProjectManagerListener` registers one reflective 3-arg `GradleSyncState.subscribe` listener per project (bound to disposal). Newer Studio forwards it to root-aware topics—subscribing to both duplicates Sync events. `SUCCEEDED` refreshes project info, resets `hasRun`, and reconciles Run Configurations; `SKIPPED` reconciles without marking Sync succeeded; `STARTED`/`FAILED` update dependency-sync state.
- `[IdeaCompileEnvironmentSource / IdeaPlatformApi]` Loads IntelliJ's GUI shell env (`PATH`, process-env fallback) and resolves `JAVA_HOME` (Gradle JVM preferred over project/module Java SDK; Android SDK is never a Java SDK) and `ANDROID_HOME`. The same host env runs local project-info dry runs before remote builds (`LocalGradleCompileClient.buildCompileEnv()`).
- `[IdeaFileChangeMonitor / FileChangeManager]` Converts VFS events into serialized per-Runtime batches; `DeployStateManager` blocks compile while persisting a batch. Background `source_files.db` writes must enter the Project Runtime Lock so displaced Runtimes cannot mutate state. Directory events prune against project + external module roots and exclude *local* build dirs by module path, never remote build paths.
- `[Async VFS write flush (IntelliJ 2026.2+)]` `AsyncableLocalFileSystemImpl` fires `afterVfsChange()` before async disk writes land. For non-empty filtered monitor batches, `FileChangeManager` calls `IFileChangeMonitor.flushPendingWrites()` off-EDT before `addChangedFile()` (`IdeaFileChangeMonitor` & `JuggDebugProgramRunner` preflight reflectively call `ManagingFS.flushPendingUpdatesOrNotify()` / `flushPendingUpdates()`) so `DeployFileStateTracker` never drops edits on stale disk snapshots.

## 4. Run Configuration Reconciliation

- `[ideaAdopted & pruneOrphanConfigurations]` Startup imports non-default IDEA configs by UUID and adds Android-model suggestions (no ProjectInfo fallback pre-Sync). When IDEA has no usable config yet, `IdeaCliRunConfigurationManager` first adopts un-adopted `build/jugg/config/` profiles (`ideaAdopted == false`) so `pruneOrphanConfigurations()` cannot delete them, or runs `WorktreeRunConfigurationMigrator.migrateIfEligible(ideaAdopted = false)`.
- `[First-Sync adoption race]` `ideaAdopted = true` is written only after materializing into `RunManager`, bypassing `defaultCompileSettings` remote overrides, preserving migrated selection across the first Sync, and emitting a one-time `Jugg Notification` balloon via `JuggManager.tryCreateRunConfigurations()`. Startup/Sync prunes orphaned `idea`/`gradle-project-info` profiles only once IDEA persists ≥ 1 usable config, always preserving `cli` profiles.
- `[RunManager delete listener]` `JuggManager.observeRunConfigurationSelection()` subscribes `RunManagerListener.TOPIC` so `runConfigurationRemoved` calls `IdeaCliRunConfigurationManager.onRunConfigurationRemoved()`: deletes the shared UUID profile only if no remaining IDEA config references it, and repairs the `current` pointer via `resolveFallbackCurrentId()` when `store.loadCurrent() == null`.
- `[Suggestion identity & variant normalization]` Usable only when a nonempty variant maps to one unambiguous `./gradlew :modulePath:assembleVariant` task (preserving dotted names, included-build identity, and empty root `modulePath`). Normalize uppercase-leading AS `variantName` (`CuxCommonDebug`) in `toSuggestedTarget()`/`selectActiveVariant()`.
- `[Fallback & dedup isolation]` `ensureFallbackConfiguration()` returns `false` via `runCatching` when no `Application` module exists and isolates `store` save/select/delete per item. Dedup normalizes single-task commands only; occupied stable IDs are never overwritten.
- `[defaultCompileSettings & active-variant guard]` Successful full builds save a cross-project remote template applied only to *newly generated* IDEA configs (Sync never rewrites existing command/APK/remote fields). Active-variant switches change Jugg selection only when current and suggested commands share exact generated identities for the same full module path, suggestion is unique, and target is uncustomized; unconfirmed configs stay runnable without shared writeback.

## 5. Run, Control Panel, and IDE Actions

- `[JuggRunningTask write transaction]` Scheduled in background via `JuggConfigurationRunner`; Run entry never waits for Project Runtime Lock on EDT. One task ID joins compile, per-device deploy, fallback, cancel, and terminal events. `lastCompileResult` preserves compile success when deploy throws (reset before recursive fallback). androidTest carries run spec, executor, and run profile together for Test Results and rerun-failed.
- `[First-Run window & Quail 4 green-dot decoupling]` `JuggRunningTask.showGreenDotOnRunToolWindow()` splits three stages: `prepareRunToolWindowOnTaskStart(statusManager.isFirstTimeRun(), ...)` calls `ensureRunWindowCreated()` first; on EDT, `checkAndMarkFirstRun(project)` calls `showRunWindow()` once per project lifecycle (cleared on `dispose()`, incl. RPC/MCP; Sync/retry does not reopen); finally `< QUAIL_4_VERSION` (`261.26222.65`) applies `getLiveIndicator` without gating creation/activation.
- `[Control Panel, EDT & Rabbit 2+ ListBuilder]` Panel Host mounts the real Panel in `onManagerReady()` (cleared on dispose) and renders structured events (never tailing `compile_latest.log`). `refreshDevices` queries ADB on `Dispatchers.IO` (never EDT `Future.get()`). `tryCreateRunConfigurations` calls `ToolWindow.setAvailable(true)` on EDT after first Sync. `BuildDiffRequestPanel.getToolOrderFromSettings` calls `toMutableList()` before sorting (Rabbit 2+ immutable `ListBuilder`).
- `[JuggLoader.hostBridgeRoots]` Pins host bridges and transitive Kotlin signature closures to the parent ClassLoader; keep cross-loader `$default` helpers binary-compatible to avoid hot-update `LinkageError`/`NoSuchMethodError`.
- `[ASK AI boundaries]` Diagnostic collection runs with `isProjectWrite = false` under `DeployFileManager` monitor; compile-failure `Ask AI` links appear on uncanceled non-RPC compile failures and collect/save snapshots only on explicit user click (capturing failure timestamps and task output in memory, `05_utilities.md`).
- `[ChangedFile.isManuallySelected]` Bypasses snapshot dedup and survives automatic events until commit. Deselecting an already-compiled file discards mixed staging, requeues retained compiled inputs, and recreates `JuggCompiler` to release AAPT2 retained tables (without undoing device state).
- `[ProjectDefaultSettingsApplier]` Compares per-project `jugg.defaultSettingsVersion` (records version only after setters pass; changed/backward version reapplies). Settings stay globally stored—projects do not own isolated values. Effect-bearing revisions (`backupClasspathRevision`/`deviceCompatRevision`/`nativeSandboxRevision`) apply under the project write lock before recovery (`05_utilities.md`).
- `[IDE CLI/MCP selection & actions]` IDE CLI/MCP prefers selected Jugg config → latest full-build command+target → command alone → first config (warn). `Exec remote CMD` strictly requires a selected remote Jugg config. `Clear app data` compiles pending edits, clears data, and reinstalls; `Clear Jugg build` deletes `build/jugg` and reopens projects.
- `[Install Jugg CLI & manual reports]` `Install Jugg CLI` requires Python 3.7+; startup auto-refresh compares bundled skill `version:` vs installed `SKILL.md` (not `CLI_VERSION`, `08_cli_tools_list.md`). Manual reports with an available backend skip confirmation and never fail over publicly (`05_utilities.md`).

## 6. Investigation Guide

| Symptom | Inspect first |
|---|---|
| Manager missing or stale after update | `JuggInitializer.instanceSet`, `JuggLoader` load list/fallback, project reopen. |
| Config absent or wrong variant | Sync event, `ideaAdopted` / `pruneOrphanConfigurations`, selection guards, shared pointer. |
| IDE misses file changes | VFS batch, root pruning, `DeployStateManager` barrier, Runtime owner recovery. |
| Local Gradle works in shell, fails in IDE | `IdeaPlatformApi` shell env, `JAVA_HOME`, `ANDROID_HOME`, `PATH`. |
| Panel and Run disagree | Structured task ID/terminal event; check `compile_latest.log` separately. |
| Debug output exists, breakpoints fail | `04_engineering_debug_attach.md` (Run Content vs Java Debug `XDebugSession`). |

For plugin-runtime logs and root-cause procedure, see `09_plugin_runtime_debug.md`.
