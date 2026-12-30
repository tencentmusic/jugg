# CLI & MCP Support for Export Incremental APK (Issue #143)

- **Purpose**: Expose IDEA's "Export incremental APK" capability through a shared core exporter (`IncrementalApkExporter`), a public MCP tool (`export-apk`), and a `jugg export-apk` CLI subcommand so users can export compiled incremental APKs in both Standalone (IDE-free) and IDEA runtimes.
- **Decision**: Introduce a single concrete `IncrementalApkExporter` in `main/` using direct constructor injection of existing `main/` services (matching `JuggCompilerHelper` / `FileChangeManager`, without an extra `*Host` bridge interface) and a `sealed class ExportApkOutcome`, shared by IDEA UI (`ExportIncrementalApkHelper`), IDEA MCP (`IdeaMcpRuntime`), and Standalone MCP (`StandaloneProjectRuntime`). Enforce strict parity with IDEA (reject uncompiled files and prompt `jugg compile`), honor `customApkSignScript` when `enableCustomApkSignScript=true` across both IDEA and CLI, default `--output-dir` to `<projectDir>/build/jugg/export_apk`, and clean up `.tmp_jugg_inc_*.apk` on failure.
- **Impact**: Public MCP tools increase from 23 to 24 (both IDEA and Standalone); `jugg` CLI gains `export-apk [--output-dir <path>]`; IDEA GUI export shares the exact same validation, deduplication, and signing logic; CLI & Skill versions (`CLI_VERSION` and `SKILL.md`) and AI/Wiki docs are synchronized.

## 1. 背景与需求

来自 [GitHub Issue #143](https://github.com/tencentmusic/jugg/issues/143)：不开启 IDE 仅使用 CLI 时无法导出增量完整包，希望 CLI 支持与 IDEA 降级确认弹窗中 **Export incremental APK** 等价的功能。

## 2. 方案与架构

### 2.1 共享核心层（`main/`）

- `FileChangeManager.refreshChangedFiles()`：统一监控队列 flush（`IFileChangeMonitor.flushPendingChanges()`）、待处理队列等待与 Git 变更对账，Standalone 与导出流程共用。
- `IncrementalApkExporter`：唯一校验与导出 owner，直接构造注入 `main/` 已有组件（`JuggPathManager`、`DeployFileManager`、`IDeployHistoryManager`、`CompileContextManager`、`IJuggConfigurationRunner`、`FileChangeManager`、`Logger`），无需额外 `*Host` 接口；返回 `sealed class ExportApkOutcome`（`Success` / `Failure`）：
  - `validateFast(): ExportApkOutcome.Failure?`：纯内存前置检查（不阻塞 EDT，仅检查 `isCompiling` 与 `getUncompiledFiles()`，不读磁盘或 JGit，`null` 即通过）。
  - `exportLocked(outputDir: File, customApkSignScript: String = "")`：由外层调用方持有项目写锁并完成跨 Runtime owner 恢复后调用；内部刷新变更文件、权威校验基线与 `apkInfos` 文件存在性、校验无未编译文件、校验/创建 `outputDir`（拒绝同名普通文件）、收集 `deployFileManager.getExportableOutputs()`（过滤被 staging 覆盖的 deployed 项但保留历史 merged dex），调用 `IncrementalDeployHelper.exportIncrementalApk(outputDir, deployItems, customApkSignScript)`；统一捕获异常转换为 `EXPORT_FAILED`，确保 IDEA UI 与 MCP 行为一致。
- `IncrementalDeployHelper.exportIncrementalApk`：增加 `customApkSignScript: String = ""` 参数，使用 `Files.move(..., REPLACE_EXISTING)` 原子发布，并在 `finally` 中清理失败残留的 `.tmp_jugg_inc_*.apk`。
- `JuggPathManager.exportApkDir`：新增默认输出目录 `<projectDir>/build/jugg/export_apk`。

### 2.2 MCP & CLI 层

- `ExportIncrementalApkMcpToolAction`（toolName = `export-apk`）：
  - 入参：`projectDir`（必填）、`outputDir`（可选，默认 `JuggPathManager(File(projectDir)).exportApkDir`），`additionalProperties = false`。
  - 错误码映射：`NO_BASELINE` / `BASE_APK_MISSING` -> `NO_DEPLOY_BASELINE`；`INVALID_OUTPUT_DIR` -> `INVALID_PARAMS`；`COMPILING` / `UNCOMPILED_FILES` / `EXPORT_FAILED` -> `INTERNAL_ERROR`。
  - 成功返回：`outputDir`、`apkFiles`、`exportedCount`、`incrementalItemCount`。
- 注册至 `McpToolActionRegistry.defaultActions()` 与 `StandaloneProjectRegistry.standaloneCapabilities`。
- `jugg` CLI：`cmd_export_apk.py`，支持 `jugg export-apk [--output-dir <path>]`（兼容 `--outputDir`），展开相对路径/`~`，拒绝全局 `--serial` 与 `--if-compiling`，HTTP 超时 300s，支持 `plain`/`rich`/`json`。

### 2.3 IDEA UI 复用

- `ExportIncrementalApkHelper` 瘦身为纯 UI 适配器：EDT 上先调 `exporter.validateFast()`，通过后再打开 `DirectorySelector`，后台任务调用 `exporter.export(outputDir)`，按结果弹错误窗或打开目录。

## 3. 变更文件清单

- **新增**：
  - `main/src/main/java/com/sickworm/intellij/jugg/compiler/IncrementalApkExporter.kt`
  - `main/src/main/java/com/sickworm/intellij/jugg/ai/mcp/actions/ExportIncrementalApkMcpToolAction.kt`
  - `docs/skills/jugg-android-dev-loop/scripts/py/cmd/cmd_export_apk.py`
  - `main/src/test/java/com/sickworm/intellij/jugg/compiler/IncrementalApkExporterTest.kt`
  - `main/src/test/java/com/sickworm/intellij/jugg/ai/mcp/actions/ExportIncrementalApkMcpToolActionTest.kt`
  - `docs/skills/jugg-android-dev-loop/tests/test_cmd_export_apk.py`
- **修改**：
  - `main`: `JuggPathManager.kt`, `DeployFileStateTracker.kt`, `DeployFileManager.kt`, `IncrementalDeployHelper.kt`, `IMcpRuntime.kt`, `McpToolActionRegistry.kt`, `IncrementalDeployHelperTest.kt`
  - `idea`: `JuggManager.kt`, `IdeaMcpRuntime.kt`, `ForceGradleCompileExecutor.kt`, `ExportIncrementalApkHelper.kt`
  - `cmd_line`: `StandaloneProjectServices.kt`, `StandaloneProjectRuntime.kt`, `StandaloneProjectRegistry.kt`, `StandaloneRuntimeTest.kt`
  - `docs/skills/jugg-android-dev-loop`: `scripts/jugg.py`, `scripts/py/help_registry.py`, `scripts/py/cmd/cmd_version.py`, `SKILL.md`, `references/cli_manual.md`, `references/flow_compile_deploy.md`, `references/error_patterns.md`
  - `docs/ai`: `08_mcp_tools_list.md`, `08_cli_tools_list.md`, `08_mcp_design.md`, `03_deploy_system_app.md`
  - `docs/wiki` (EN & ZH): `guide/export-incremental-apk.md`, `guide/cli.md`, `reference/cli-commands.md`, `reference/mcp-tools.md`

## 4. 验证计划

1. L1：`IncrementalDeployHelperTest`、`IncrementalApkExporterTest`、`ExportIncrementalApkMcpToolActionTest`、`McpRequestValidatorTest`、`McpInvokerToolSuccessTest`
2. L2：`StandaloneRuntimeTest`（capabilities + Standalone 无 IDE 真实导出）
3. CLI Python：`unittest`（`test_cmd_export_apk.py`、`test_jugglib.py`）+ `python3 tools/check_python_compat.py --target jugg_cli`
4. 编译与文档：`./gradlew :idea:compileKotlin :cmd_line:compileKotlin`、`python3 tools/check_ai_docs.py`、Wiki 校验脚本
5. 实现完成后委派 Astra 进行只读架构与简洁性评审。
