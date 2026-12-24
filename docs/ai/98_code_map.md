# Code Path Quick Reference (Code Map)

> Last verified: 2026-12-19
> Scope: production code directories (excluding `build/` and `src/test/`)
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Core Layer (`main/src/main/java/com/sickworm/intellij/jugg`)

| Domain | Entry classes | Directory | Key boundary / note |
|---|---|---|---|
| Compilation control | `JuggCompilerHelper`, `JuggCompiler`, `BaseCompiler`, `CompileTask` | `compiler/` | Shared by IDEA & Standalone; incremental vs Gradle decision |
| External builds | `ExternalBuildCompiler`, `ExternalBuildTaskRunner` | `compiler/external` | Flutter/C++/CMake Gradle tasks -> feeds incremental deploy |
| Source & DEX | `SourceCompiler`, `JavaCompiler`, `KotlinCompiler`, `KotlinCompilerInvoker`, `K2JVMCompilerIsolate`, `DexCompiler`, `HiltAndroidEntryPointTransformer` | `compiler/source`, `compiler/source/kotlin` | `ClassPreparation` before D8; `KotlinCompilerProcessDiagnostics` for hangs |
| APT / KSP | `JuggAptCompiler`, `IJuggAptProcessor`, `AnnotationProcessorRunner`, `KspProcessorRunner` | `compiler/source/apt`, `compiler/source/kotlin` | Shared lazy facts + official project processor execution |
| Resources & Compose | `ResourceOverlayCompiler`, `ResourceCompiler`, `ArscCompiler`, `AssetOverlayCompiler`, `ComposeResourceCompiler`, `Aapt2DaemonInvoker` | `compiler/overlay`, `compiler/compose`, `aapt2/` | Compose resources never enter AAPT2; `ClasspathResource` is explicit |
| DataBinding | `DataBindingArgsManager`, `DataBindingGenBaseClassesCompiler`, `DataBindingGenMapperCompiler`, `DataBindingSetterStoreCache` | `compiler/databinding` | One APT/KAPT pass updates merged setter-store cache |
| Manifest | `AndroidManifestCompiler`, `AndroidManifestMerger`, `ManifestDiffer` | `compiler/manifest` | Diff-based merge only; obfuscation lives in `compiler/obfuscation` |
| Obfuscation | `DexMinifyCompiler`, `ClassObfuscator`, `R8MappingReader`, `R8UsageReader` | `compiler/obfuscation` | `ClassMinifyCompiler` has NO production caller; trace `SourceCompiler` -> `DexMinifyCompiler` |
| Custom compilers | `CustomCompilerManager`, `ICompilerCreator`, `CompileUiHandler` | `compiler/custom`, `compiler/` | Closes old `URLClassLoader` on config change; shared UI protocol |
| Const-ref analysis | `ConstRefEngine`, `ConstRefAnalyzer`, `ConstRefChangeTracker`, `ConstRefImpactResolver` | `compiler/constref` | Best-effort DB + session cache; never blocks compile on failure |
| Deploy core & data | `JuggDeployer`, `DeployFileManager`, `DeployFileStateTracker`, `DeployDataPlanner`, `CompileEffectAnalyzer`, `DeployHistoryManager` | `deploy/core` | `DeployFileManager` is facade; state/planner/effect are decoupled |
| Effect analysis | `DeployDataGenerator`, `DeployDataDatabase`, `IncrementalDeployDataDatabase`, `ClassNodeComparator`, `InlineMethodDetector` | `deploy/data` | Two-layer DB + reference index + inline propagation |
| Deploy orchestration | `JuggDeployOrchestrator`, `JuggDeployerHelper`, `JuggDeployTask`, `DeployStateRecover`, `DeployRetryHandler`, `DirectAppSandboxDeployTransport`, `RootlessCompatDeployStaging`, `ArtifactRestartPolicy` | `deploy/`, `deploy/run`, `deploy/direct`, `deploy/hotreload`, `deploy/flutter` | Single-device lifecycle shared; `FlutterJitCacheInvalidator` clears JIT timestamp |
| Native SO deploy | `NativeLibraryDelta`, `NativeSandboxWriter`, `NativeSandboxWriteRequest` | `deploy/nativesandbox` | Baseline index + HDiffPatch/full transfer + atomic publication |
| Deploy cache & state | `JuggDeploymentCacheStore`, `JuggDeploymentService`, `DeployStateManager`, `IHostDeployStateResolver` | `deploy/cache`, `deploy/run`, `deploy/` | `deploy_cache.db` + memoryCache refreshed under project lock |
| AndroidTest model | `AndroidTestRunSpec`, `TestLauncher`, `LibraryTestApkBackfillHelper`, `InstrumentationOutputParser`, `InstrumentationSmRunnerBridge`, `AndroidTestLogAttributor` | `deploy/instrument`, `deploy/run/instrument` | Shared across IDEA & Standalone |
| Project model | `JuggProjectInfo`, `ModuleInfo`, `IProjectModelSource`, `GradleProjectModelSource`, `ProjectInfoSerializer`, `ProjectInfoRelocator`, `JuggProjectInfoMerger`, `FrameworkJarDetector`, `GeneratedSourcePaths` | `project/info`, `project/` | Final merged `JuggProjectInfo` is memory-only; `ProjectInfoRelocator` shared by CI & cache copy |
| File changes | `FileChangeManager`, `FileChangesHandler`, `IFileChangeMonitor`, `WatchServiceFileChangeMonitor`, `GitFileChangesDetector` | `project/change` | Standalone uses `WatchService`; IDEA adapter in `idea/` |
| Runtime infra & cache | `JuggPathManager`, `JuggGlobalPathManager`, `JuggResourceManager`, `JuggSettings`, `JuggSettingsProjectEffects`, `CliRunConfiguration`, `WorktreeRunConfigurationMigrator`, `ActiveBaselineInspector`, `CompileCacheCopier`, `CompileCacheSnapshotStore` | `ide/bean`, `project/runtime` | `JuggSettings` stays in `ide/bean`; `ActiveBaselineInspector` + `CompileCacheCopier` own baseline inspection, copy & snapshots |
| Tasks & locks | `TaskRunnerManager`, `RuntimeTaskCoordinator`, `ExecutionLockManager`, `RuntimeOwnerStore` | `project/runtime` | Strict order: logical owner -> project lease -> `global.lock` (sync leaf only) |
| Dependencies | `DependencyChangeManagerByGradle`, `DependencyChangeManagerBySync`, `GradleProjectInfoLocalFetchManager` | `project/dependency` | Uses `CompileUiHandler`, never `PlatformApi` dialog |
| Gradle reader & client | `GradleProjectInfoReader`, `GradleVariantCollector`, `GradleApplicationInjector`, `LocalGradleCompileClient`, `RemoteGradleCompileClient`, `RemoteCommandExecutor`, `GradleWrapperRepairer`, `WindowsRsyncRuntime` | `gradle/script`, `gradle/compile` | `gradle/script` embedded into `readProjectInfo.gradle.kts` (Kotlin DSL 1.x / Gradle 5.4.1 compat) |
| MCP protocol & tools | `McpLocalServer`, `McpRequestValidator`, `McpToolInvoker`, `McpToolRegistry`, `McpToolActionRegistry`, `McpToolSchemas`, `CompileJobManager`, `LayoutDumpHelper`, `WaitLogsMcpToolAction`, `ViewHierarchyClient` | `ai/mcp/`, `ai/mcp/actions`, `ai/mcp/util`, `ai/mcp/viewhierarchy` | `McpToolRegistry` gates by Host capability; ViewHierarchy has NO `uiautomator` fallback |
| AI skill installer | `JuggSkillInstaller`, `JuggHookInstaller`, `JuggCliAutoUpdater`, `IAgentInstaller` | `ai/skills`, `ai/skills/agents` | Installs `jugg-android-dev-loop` CLI/hooks/rules from `docs/skills/*.zip` |
| Hot update & backend | `JuggHotUpdateManager`, `RuntimeInfo`, `JuggServer`, `JuggServerChooser`, `IssueReportBundleBuilder`, `IssueReportUploader`, `ApkFileModifier`, `CustomApkSignScriptRunner`, `GitManager`, `JuggLogger`, `PlatformApi` | `server/`, `diagnostics/`, `apk/`, `git/`, `logger/`, `platform/` | IDEA & Standalone use separate manifests; `PlatformApi` pinned in Host ClassLoader |

## 2. IDE Layer (`idea/src/ide_entry` + `idea/src/main`)

| Entry point | File path (under `idea/src/.../com/sickworm/intellij/jugg/`) | Key boundary / note |
|---|---|---|
| Plugin loader & init | `ide_entry/.../loader/JuggLoader.kt`, `JuggInitializer.kt` | `com.sickworm.intellij.jugg.ide` stays stable; Bootstrap API exposes JDK types only |
| Project coordination | `main/.../JuggManager.kt`, `project/runtime/IdeaRunConfigManager.kt`, `IdeaCliRunConfigurationManager.kt` | Sync/Run/UI/MCP wiring; RunConfig CRUD & worktree migration |
| Run & Debug | `main/.../ide/logic/JuggRunningTask.kt`, `JuggDebugSessionManager.kt`, `ide_entry/.../ide/JuggRunConfiguration.kt`, `JuggDebugProgramRunner.kt` | Main compile-to-deploy flow; Debug executor takeover |
| AndroidTest UI | `ide_entry/.../ide/JuggAndroidTestRunConfiguration.kt`, `JuggAndroidTestLineMarkerContributor.kt` | Gutter actions + SM Test Runner tree |
| Control Panel | `ide_entry/.../ide/JuggControlPanelHost.kt`, `main/.../ide/ui/JuggControlPanelController.kt` | Stable Host passes only `JComponent` across ClassLoader boundary |
| IDEA Host adapters | `main/.../project/change/IdeaFileChangeMonitor.kt`, `compiler/JuggCompileUiHandler.kt`, `runtime/HostTaskExecutor.kt`, `deploy/run/IdeaDeployEnvironment.kt`, `deploy/IdeaHostDeployStateResolver.kt` | VFS, ProgressIndicator, ADB/AS compat, Sync (`JuggGradleSyncListener.kt`) |
| Embedded Bundle & remote CMD | `main/.../ide/logic/StandaloneBundleInstallService.kt`, `server/IdeaHotUpdateCoordinator.kt`, `ide/logic/RemoteCommandRunner.kt`, `diagnostics/AskAiInvestigation.kt` | Diff Bundle restore + hot-update coordination + AskAI 30-day snapshots |
| IDE E2E HTTP entry | `main/.../ide/e2e/IdeE2eServer.kt` | Opt-in loopback `POST /invoke` gated by `-Djugg.ide.e2e.port` / `JUGG_IDE_E2E_PORT` |

## 3. Compatibility, Standalone, Native & Tools

| Module | Directory | Key boundary / note |
|---|---|---|
| `deploy_compat` | `deploy_compat/interface/`, `deploy_compat/v_*/` | Version adapters convert AS types at boundary; install session binds executor for stateful/cache calls |
| `standalone_deployer` | `deploy_compat/standalone_deployer/` | Fixed Java 11 Quail 1 deployer closure; NEVER packages or loads full `sdk-tools.jar` |
| `platform_compat` | `platform_compat/base_api/` | Minimal IDEA/log4j stubs for `main`/CLI; MUST NOT contain `com.android.*` |
| Stub API tools | `tools/stub_api_generator/`, `deploy_compat/verify_stub_api.sh` | Generates compile-only Stubs and verifies identical bytecode opcodes (`MATCH`) |
| `cmd_line` (Standalone & CI) | `cmd_line/src/main/.../cmdline/standalone/`, `.../cmdline/ci/`, `cmd_line/standalone_bootstrap/` | `standalone/` = multi-project MCP daemon (all 23 tools); `ci/` + `CmdLine` = IDE-free CI (separate from CLI); sample in `cmd_line/src/demo/jugg_ci/build.py` |
| `jvmti_agent` | `jvmti_agent/src/main/{cpp,java}/` | Native agent (`native-lib.cpp`), `NativeLibraryPathInstaller`, `DragonflyHierarchySource` (sole ViewHierarchy node source); ARM-only ABI |
| `aapt2-inclink` | `aapt2-inclink/source/cmd/{IncLink,Link}.cpp`, `source/link/TableMerger.cpp`, `scripts/build_host.py`, `scripts/check_host_candidate.py` | Native incremental-link C++ source, Linux/Windows cross-build, and host dependency contract |
| Release notes | `tools/generate_release_notes.rb`, `tools/test_generate_release_notes.py` | Invoked by `.github/workflows/release.yml` to aggregate bilingual YAML release notes |

## 4. First-Hop Investigation Anchors

- Fallback decision: `JuggCompilerHelper.preprocessIncrementalCompile()`
- Deploy recovery: `JuggDeployerHelper.deploy()` -> `DeployStateRecover.recoverDeployState()`
- APK rewrite signing: `IncrementalDeployHelper.updateApk()` -> `ApkFileModifier.insertAndResign()` -> `CustomApkSignScriptRunner`
- MCP parameter contract: inspect the action's `inputSchema` (`McpToolSchemas.kt`) and `execute()` implementation
