# AI Guide (Task Routing)

> Last verified: 2026-12-19
> Consistency rule: If documentation conflicts with code, code takes precedence.

> **CLI vs CI isolation rule**: For `jugg` CLI tasks, follow `jugg` client -> MCP -> Standalone/IDEA Runtime (`08_cli_tools_list.md`). IDE-free CI (`CmdLine`, `BuildGradleBaseCommand`, `BuildIncrementalApkCommand`, `CiProjectInfo`) is outside CLI scope; do not read CI to infer CLI requirements or generalize CI-only bugs into shared `main/` readers unless the user explicitly includes CI.

## Task / Symptom -> Topic Document

| Task or symptom | Read first | Focus |
|---|---|---|
| Overall module boundaries / dependency direction | `01_architecture.md`, `98_code_map.md` | Cross-module layering, `main` vs `idea`, ClassLoader boundary |
| Compilation orchestration / fallback / external Flutter-C++ | `02_compile_core.md` | Incremental vs Gradle decision, stages, multi-APK, external builds |
| Java / Kotlin / KMP / KSP / D8 / Hilt / ROM classpath | `02_compile_source.md` | Source-to-DEX chain, isolated Kotlin hangs, `FrameworkJarDetector` |
| New APT / KAPT / KSP / ARouter / ButterKnife adapter | `02_compile_annotations.md`, `02_compile_custom_ui.md` | Detection cost, input closure, processor lifecycle, verification |
| Resource compilation / Compose resources / R classes / AAPT2 | `02_compile_resource.md` | Resource overlay, R generation, Compose exclusion from AAPT2 |
| Native AAPT2 inclink C++ algorithm / resource-table diagnosis | `02_compile_aapt2_inclink.md`, `02_compile_resource.md` | `IncLink.cpp`, retained state, changed-file outputs |
| AAPT2 host CMake build / Linux-Windows compat / smoke | `02_compile_aapt2_build.md`, `06_testing.md` | Pinned AOSP deps, `build_host.py`, host compatibility gates |
| Incremental DataBinding / ViewBinding | `02_compile_databinding.md` | Setter-store cache, GenBaseClasses/GenMapper APT flow |
| Incremental Manifest merge | `02_compile_manifest.md` | Manifest diffing (`02_compile_manifest_obfuscation.md` is legacy redirect) |
| Release DEX remapping / `_jugg_fix` / R8 annotation crash | `02_compile_obfuscation.md` | `DexMinifyCompiler`, `usage.txt`, injected minified R8 rules |
| Custom compiler SPI / compilation interaction protocol | `02_compile_custom_ui.md` | `ICompilerCreator`, `CompileUiHandler` |
| Deployment / Apply Changes / Direct Overlay / Native SO hot update | `03_deploy_core.md` | Install/swap/direct routes, recovery, retry, HDiffPatch SO |
| End-to-end Run-to-deploy flow | `03_deploy_complete.md` | Cross-stage compile-to-deploy handoff |
| Constant-change recompilation (const ref) | `03_deploy_const_ref.md` | `ConstRefEngine`, best-effort DB, shared repo cache |
| Class-change effect analysis / `EffectedType` / subclass recompile | `03_deploy_data_generator.md` | `DeployDataGenerator`, two-layer DB, inline detection |
| System app / `/system` / custom install or APK signing script | `03_deploy_system_app.md`, `03_deploy_core.md` | Default installer boundary, custom install/sign scripts |
| JVMTI runtime agent / native lookup (`agentVersion` bump required on input changes) | `03_runtime_jvmti.md` | Startup agent, overlay loader, ViewHierarchy server, ARM-only ABI |
| Gradle project model / `readProjectInfo.gradle.kts` / dependency sync | `04_engineering_project.md` | `JuggProjectInfo`, DSL 1.x / Groovy 4 compat, `ModuleInfo` sync |
| IDE lifecycle / Run Configuration / Control Panel / remote CMD | `04_engineering_ide.md` | `JuggManager`, `JuggRunningTask`, worktree RunConfig migration |
| Jugg Debug attach / unavailable breakpoints | `04_engineering_debug_attach.md`, `04_engineering_compat.md` | `JuggDebugSessionManager`, XDebugger attach |
| New Android Studio release / Stub API / Standalone host & locks / IDE-free CI | `04_engineering_compat.md` | `deploy_compat`, `verify_stub_api.sh`, `StandaloneProjectRegistry`, CI commands |
| Shared paths / settings / locks / cache copy & snapshots / signing / server / Git | `05_utilities.md` | `JuggPathManager`, `ExecutionLockManager`, `CompileCacheCopier`, `JuggHotUpdateManager` |
| Testing policy / TDD / test-value gate / L0–L3 / verification commands | `06_testing.md` | Sole testing authority; read before adding or changing tests |
| Real-process E2E / CLI `--config` isolation / `IdeE2eServer` | `06_e2e_testing.md`, `06_testing.md` | `tools/e2e/run_e2e.py`, sharding, opt-in IDE HTTP harness |
| App or library `androidTest` / instrumentation run & backfill | `06_android_test.md`, `06_testing.md` | `TestLauncher`, `LibraryTestApkBackfillHelper`, SM runner bridge |
| MCP protocol / routing / validation / response shapes / change checklist | `08_mcp_design.md` | `McpLocalServer`, `McpToolRegistry`, sync rules |
| Registered MCP actions (23 tools) / Host limits / error contracts | `08_mcp_tools_list.md` | Exact schemas come from current runtime's `tools/list` |
| `jugg` CLI subcommands / parameters / skill & hook version bump | `08_cli_tools_list.md` | `jugg.py`, `JuggCliAutoUpdater`, parent/child routing |
| MCP UI layout verify / blind test / Figma matcher internals | `08_mcp_layout_verify_design.md`, `08_mcp_ui_verify_checklist.md`, `08_mcp_figma_layout_verify_internals.md` | Evidence chain, dp conversion, no `uiautomator` fallback, IoU matcher |
| Plugin runtime investigation (IDE hangs / fallback / DB / Kotlin IR lowering) | `09_plugin_runtime_debug.md` | Evidence boundaries, counter-evidence gate, symptom first-hops |
| Wiki architecture / VitePress build / Pages publish | `10_wiki_architecture.md` | Bilingual mirrors, dev-only gating, release-asset links |
| Wiki user-page authoring / English-to-Chinese mirror | `10_wiki_authoring.md` | `validate_wiki.py`, English source -> `docs/wiki/zh/` mirror |
| Knowledge-base maintenance / cross-branch doc integration | `97_maintenance_manual.md`, `tools/check_ai_docs.py` | Placement gates, token budgets, `check_english_first_diff.py` |
