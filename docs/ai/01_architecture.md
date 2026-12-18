# Jugg Architecture: Runtime Boundaries

> Last verified: 2026-12-19
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Scope

Defines cross-module dependency rules, ClassLoader isolation, lock ownership, and cross-layer handoffs for initialization, Run, and MCP requests. For the directory layout and class catalog, see `00_overview.md` and `98_code_map.md`.

## 2. Cross-Layer Flows

### 2.1 Initialization and project refresh

```text
JuggLoader / JuggInitializer (idea/src/ide_entry)
  -> JuggManager assembles IDEA Host adapters and shared main/ collaborators
  -> JuggGradleSyncListener reports Sync to JuggManager.onSyncEvent()
  -> IdeaProjectModelSource feeds Host project model to CompileContextManager
  -> effective Compile Context and FileChangesHandler scan scope update together
```

`JuggManager` owns IDEA lifecycle, configuration refresh, history restoration, and disposal; project model state and file-change tracking live in `main`.

### 2.2 Run to deploy

```text
IDE JuggRunningTask.run() (or StandaloneConfigurationRunner)
  -> JuggCompilerHelper.compile(): choose incremental path or full Gradle fallback
  -> JuggCompiler (incremental) or Gradle compile client
  -> DeployFileManager stages successful outputs and tracks undeployed state
  -> JuggDeployerHelper.deploy() / JuggDeployTask / JuggDeployer select install or update
  -> deploy state, cache, and history commit only after device result succeeds
```

`DeployStateManager` computes deployment feasibility via `IHostDeployStateResolver` (`IdeaHostDeployStateResolver` in IDEA). `JuggRunningTask` records user-visible events into `JuggControlPanelModel`, owned by `JuggControlPanelController` / `JuggManager`.

### 2.3 MCP request

```text
McpLocalServer / McpBaseInvoker
  -> PlatformApi host routing (global tools vs host project lookup)
  -> McpRequestValidator validates tool availability, projectDir, and schema
  -> McpToolInvoker dispatches McpToolActionRegistry action with IMcpRuntime
  -> McpResultMapper emits structuredContent and JSON-RPC status
```

`tools/list`, validation, and dispatch share the same `McpToolRegistry` capability gate (`08_mcp_design.md`). `McpToolInvoker` logs one request and one terminal response event without parsing raw logs.

## 3. Dependency Direction and Isolation Rules

- `[main/ -> idea/]` **Forbidden**: `main/` owns shared project, compile, deploy, event, and MCP logic and must never reverse-depend on `idea/`. Host capabilities (devices, prompts, project models, initialized-project lookup like `list-projects`) enter via interfaces (`IMcpRuntime`, `IPlatformApi`, `IHostDeployStateResolver`, `CompileUiHandler`) or outer Host dispatch.
- `[platform_compat/base_api]` Non-IDE compile/runtime stub for `main/` and CLI only; it must **never** contain `com.android.*` classes. Android runtime/Studio APIs belong to the active Host or `deploy_compat/`.
- `[deploy_compat/]` Isolates Android Studio API variations behind Jugg-owned `deploy.api` types (`IDevice`, `Apk`, DEX/logger contracts). `main/` sees only `deploy.api`; IDEA adapters and `standalone_deployer` translate real platform objects at module edges.
- `[JuggLoader / ide_entry]` Hot-update ClassLoader boundary: `com.sickworm.intellij.jugg.ide` stays pinned in the stable plugin entry. Host ClassLoader pins `PlatformApi`, `IPlatformApi`, `IdeaPlatformApi`, and direct Jugg types in `IPlatformApi` JVM descriptors so MCP HTTP and hot-update code share one bridge.
- `[Hot-update UI & bootstrap APIs]` Bootstrap cross-classloader APIs expose only JDK platform types. `IJuggManagerCaller.getJuggControlPanel(page)` crosses with `JComponent` only, keeping `JuggControlPanelModel`, events, and UI DTOs in `main` / hot-update runtime without Project or Swing dependencies in `main`.
- `[CompileContextManager / FileChangesHandler]` Project metadata refreshes must update both the effective Compile Context and file-change monitor scan scope together; otherwise newly added input roots stay invisible to later Runs.
- `[JuggCompilerHelper]` Incremental compilation is a side path around Gradle; ordinary incremental source errors fail the current Run without automatically invoking Gradle.
- `[TaskRunnerManager / RuntimeTaskCoordinator]` Cross-process project leases exclude distinct Runtimes, while `RuntimeTaskCoordinator` serializes logical owners inside one Runtime. Route blocking project work through `TaskRunnerManager`.

## 4. First Investigation Hops

| Question | Start with |
|---|---|
| Why did this Run fall back to Gradle? | `02_compile_core.md` -> `JuggCompilerHelper.preprocessIncrementalCompile()` |
| Why did a device install/update fail? | `03_deploy_core.md` -> `JuggDeployerHelper.deploy()` |
| Why did IDE Sync change compile inputs? | `04_engineering_project.md` -> `CompileContextManager` |
| Why was an MCP request rejected/misrouted? | `08_mcp_design.md` -> `McpRequestValidator` |
| Why did hot-update loading or AS compat break? | `04_engineering_compat.md` -> `JuggLoader` |

## 5. Related Documents

- Compilation & deployment: `02_compile_core.md`, `03_deploy_core.md`, `03_deploy_complete.md`
- IDE lifecycle & compatibility: `04_engineering_ide.md`, `04_engineering_compat.md`
- MCP protocol & tools: `08_mcp_design.md`, `08_mcp_tools_list.md`
