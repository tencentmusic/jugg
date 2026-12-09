# CLI / MCP Run Configuration Management (`jugg run-config`)

> **Purpose**: Allow users and AI agents to list, inspect, select, create, update, and delete project-level Jugg Run Configurations—including remote compilation settings—via CLI and MCP across both IDEA and Standalone runtimes.
> **Decision**: Add a single project-scoped MCP tool `run-config` and matching CLI subcommand `jugg run-config <action>` aligned with `jugg settings` (`list` default, `get`, `fields`, `select`, `create`, `set`, `delete`). Use a Kotlin-owned `RunConfigFieldDefinition` table as the single source of truth for typed parsing, validation, and redaction; disallow plaintext `remoteSshPassword` on the CLI command line and provide `--ssh-key`, `--password-env`, `--password-stdin`, `--password-prompt`, and `--unset`.
> **Impact**: Touches `main` (`CliRunConfigurationStore`, `RunConfigEditor`, `RunConfigMcpToolAction`, `IMcpRuntime`, `McpToolActionRegistry`), `idea` (`IdeaRunConfigManager`, `IdeaMcpRuntime`, `JuggManager`, `IdeaCliRunConfigurationManager`), `cmd_line` (`StandaloneProjectRegistry`, `StandaloneProjectRuntime`, `StandaloneProjectInitializer`), `docs/skills/jugg-android-dev-loop/`, `docs/ai/`, and `docs/wiki/` (EN + ZH).

---

## 一、方案摘要

### 1. CLI / MCP 统一接口（1:1 对齐 `jugg settings`）

- **工具名**：项目级 MCP 工具 `run-config`，对应 CLI 子命令 `jugg run-config`。
- **默认动作**：无参数时为 `list`（`jugg run-config` 等价于 `jugg run-config list`）。
- **全局标志**：支持 `--project-dir`、`--runtime`、`--console`，禁止 `--serial`、`--if-compiling`；无需 `--confirm true`。
- **完整 7 动作**：
  - `list`：`jugg run-config [list]`
  - `get`：`jugg run-config get [--target <name|uuid>]`
  - `fields`：`jugg run-config fields`
  - `select`：`jugg run-config select <name|uuid>`
  - `create`：`jugg run-config create <name> [--from <name|uuid>] [--select] [--set k=v]... [--json '{...}'] [--file <path|->] [--save-as-default] [凭证选项]`
  - `set`：
    - 单字段：`jugg run-config set <key> <value> [--target <name|uuid>] [--save-as-default]`
    - 批量/快捷：`jugg run-config set [--target <name|uuid>] [--set k=v]... [--unset <key>]... [--json '{...}'] [--file <path|->] [--reset-remote] [--from-default-remote] [--save-as-default] [凭证选项]`
  - `delete`：`jugg run-config delete <name|uuid>`

### 2. CLI 选项与 `mcp_param` 映射

| CLI 选项（含 camelCase 别名） | 适用动作 | 值 | `mcp_param` |
|---|---|---|---|
| `--target` | `get`, `set` | `<name\|uuid>` | `target` |
| `--from` | `create` | `<name\|uuid>` | `from` |
| `--select` | `create` | flag | `select` |
| `--set` | `create`, `set` | `<key=value>`（可重复） | `config` |
| `--unset` | `set` | `<key>`（可重复） | `unset` |
| `--json` | `create`, `set` | `<json>` | `config` |
| `--file` | `create`, `set` | `<path\|->` | `config` |
| `--reset-remote`, `--resetRemote` | `set` | flag | `resetRemote` |
| `--from-default-remote`, `--fromDefaultRemote` | `set` | flag | `fromDefaultRemote` |
| `--save-as-default`, `--saveAsDefault` | `create`, `set` | flag | `saveAsDefault` |
| `--ssh-key`, `--sshKey` | `create`, `set` | `<path>` | `config.remoteSshPassword` |
| `--password-env`, `--passwordEnv` | `create`, `set` | `<ENV_VAR>` | `config.remoteSshPassword` |
| `--password-stdin`, `--passwordStdin` | `create`, `set` | flag | `config.remoteSshPassword` |
| `--password-prompt`, `--passwordPrompt` | `create`, `set` | flag | `config.remoteSshPassword` |

### 3. 核心规则与安全边界

- **单一事实源解析**：Kotlin 侧 `RunConfigFieldDefinition` 定义全部 24 个可编辑字段（key、类型、分组、默认值、敏感标记、描述）。MCP `config` 为 `object`，Kotlin 侧执行严格 key 白名单校验，并同时接受原生 JSON 类型与严格字符串字面量（`"true"`/`"false"`、整数字符串）。
- **密码安全**：CLI 拦截 `set remoteSshPassword <非空值>`、`--set remoteSshPassword=<非空值>`、`--json` 非空 `remoteSshPassword`，引导使用安全凭证选项或 `--unset remoteSshPassword`；仅本地 `--file` 允许包含密码（兼容 IDE `Copy config` JSON）。4 个凭证选项互斥；`--password-prompt` 在非 TTY 下直接报错不阻塞。返回值与报错信息统一脱敏 `remoteSshPassword`、`environmentVariables` 为 `"<redacted>"` 并拒绝写回 `"<redacted>"`。
- **互斥与校验**：写/切/删操作在 `withProjectStateLocked` 内执行，`isCompiling == true` 时拒绝操作。启用态（`isRemoteCompile == true`）复用 `JuggGradleCompileOptions.checkConfig()` 完整校验；首次从本地切远程且未配置 IFT/路径且未显式传 `syncMode` 时默认 `"rsync_simple"`。未启用时允许暂存部分远程参数。
- **新增与删除保护**：`create` 拒绝空名或重名；未传 `--from` 时继承全局 `defaultCompileSettings` 远程模板，且 `compileCommand` / `outputApkName` 必填。`delete` 禁止删除最后 1 份配置；删除当前配置时自动切换到剩余首个配置并返回新 current 信息。
- **双 Runtime 同步**：IDEA 在 EDT 操作 `RunManager` 并同步写入/删除 `CliRunConfigurationStore`（暂不做磁盘到 IDEA 的反向同步）；Standalone 操作 `CliRunConfigurationStore`，无配置时复用 `services.initializeProject()` 自动生成，并在首次自动初始化时套用 `JuggSettings.defaultCompileSettings` 远程模板。

---

## 二、批准变更清单（Review Scope）

| 模块 | 文件路径 | 类型 | 职责 |
|---|---|---|---|
| `main` | `main/src/main/java/com/sickworm/intellij/jugg/project/runtime/CliRunConfiguration.kt` | 修改 | 为 `CliRunConfigurationStore` 增加 `delete(id: String): Boolean` |
| `main` | `main/src/main/java/com/sickworm/intellij/jugg/project/runtime/RunConfigEditor.kt` | 新增 | `RunConfigFieldDefinition`、`IRunConfigManager`、快照/摘要/Patch 合并、`unset`/`resetRemote`/`fromDefaultRemote`/`saveAsDefault`、校验与脱敏 |
| `main` | `main/src/main/java/com/sickworm/intellij/jugg/ai/mcp/actions/RunConfigMcpToolAction.kt` | 新增 | `run-config` MCP 工具 7 个动作分发与参数校验 |
| `main` | `main/src/main/java/com/sickworm/intellij/jugg/ai/mcp/IMcpRuntime.kt`, `McpToolActionRegistry.kt`, `McpLocalServer.kt` | 修改 | `IMcpRuntime` 暴露 `runConfigManager`；注册 `ToolNames.RUN_CONFIG`；`McpLocalServer` debug 日志对 `run-config` 敏感字段脱敏 |
| `idea` | `idea/src/main/java/com/sickworm/intellij/jugg/project/runtime/IdeaRunConfigManager.kt` | 新增 | IDEA 侧 `IRunConfigManager`：EDT 读写/创建/切换/删除 `RunManager` 配置并同步 `CliRunConfigurationStore` |
| `idea` | `idea/src/main/java/com/sickworm/intellij/jugg/ai/mcp/IdeaMcpRuntime.kt`, `JuggManager.kt`, `IdeaCliRunConfigurationManager.kt` | 修改 | 装配 `IdeaRunConfigManager` 并开放同步复用方法 |
| `cmd_line` | `cmd_line/src/main/java/com/sickworm/intellij/jugg/cmdline/standalone/StandaloneProjectRegistry.kt`, `StandaloneProjectRuntime.kt`, `StandaloneProjectInitializer.kt` | 修改 | 开放 `RUN_CONFIG` capability；实现 Standalone 侧 `IRunConfigManager`；首次初始化套用 `defaultCompileSettings` |
| `docs/skills` | `docs/skills/jugg-android-dev-loop/scripts/py/cmd/cmd_run_config.py` | 新增 | `run-config` CLI 解析、安全凭证输入、JSON 导入与输出格式化（Python 3.7+） |
| `docs/skills` | `docs/skills/jugg-android-dev-loop/scripts/jugg.py`, `py/help_registry.py`, `py/cmd/cmd_version.py`, `SKILL.md`, `references/cli_manual.md` | 修改 | 注册子命令、帮助与 `mcp_param`、Agent 密码安全指引、递增 `CLI_VERSION` 与 skill `version`/`date` |
| `docs/ai` & `docs/wiki` | `docs/ai/08_mcp_tools_list.md`, `docs/ai/08_cli_tools_list.md`, `docs/ai/98_code_map.md`, `docs/wiki/reference/{cli-commands,mcp-tools}.md` 及 `docs/wiki/zh/` 镜像 | 修改 | 同步文档与中英文 Wiki |

## 三、明确排除项

- 交互式后端申请远程机器（`RemoteCompileApplierDialog`）与在线连通性测试。
- IDEA 关闭期间 Standalone 修改磁盘配置后的反向同步。
