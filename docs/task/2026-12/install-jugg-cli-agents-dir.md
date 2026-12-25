# Install Jugg CLI 增加 `~/.agents` 目录支持

> **Purpose**: Support installing and auto-updating the `jugg-android-dev-loop` skill into the cross-client universal `~/.agents/skills/` directory via both the IDE `Install Jugg CLI` dialog and `jugg install-skills` CLI.
> **Decision**: Add a dedicated skill-only `InstallClient.AGENTS` (`cliName = "agents"`, alias `.agents`) channel backed by `AgentsAgentInstaller`, label it `.agents (skills only)` in the IDE dialog, skip hook installation and Python checks when no selected client has hook targets, and restrict default/auto selection so `~/.agents` is auto-selected only when Jugg's skill is already installed there or when `~/.agents` exists with no dedicated client detected.
> **Impact**: Touches `:main` (`InstallClient`, `AgentsAgentInstaller`, `InstallAgents`, `JuggSkillsSetupService`), `:idea` (`InstallJuggSkillsDialog`), `:cmd_line` (tests), `docs/skills` (`cmd_install_skills.py`, `help_registry.py`, `agent_setup.md`, version bump), and `docs/wiki` (EN + ZH).

## 1. 背景与目标

- 越来越多的通用/长尾 AI 编程助手（如 OpenCode、GitHub Copilot、Windsurf、Cline / Roo 等）采用 Agent Skills 开放标准的 `~/.agents/skills/` 目录。
- 在现有 5 个专属客户端（Claude Code、Codex、Gemini / Anti-gravity、CodeBuddy、Cursor）基础上，增加 `~/.agents` 目录支持，同时避免与专属客户端产生默认双装冲突。

## 2. 方案设计

1. **新增独立 Skill-only 通道**
   - `InstallClient.AGENTS("agents")` + `AgentsAgentInstaller`（`resolvePrimarySkillRoot = ~/.agents/skills`，`resolveHookTargets = emptyList()`）。
   - CLI 参数解析支持 `agents` 及别名 `.agents`（规范名统一输出为 `agents`）。
   - `JuggCliAutoUpdater` 自动覆盖 `~/.agents/skills/jugg-android-dev-loop` 的版本升级。
2. **保守的默认勾选 / `auto` 选择策略**
   - `JuggSkillsSetupService.isClientDetected` 仍反映磁盘探测状态（用于 `--list` 展示）。
   - 新增 `JuggSkillsSetupService.shouldAutoSelectClient` / `selectAutoClients`，供 `AgentSelectionMode.AUTO` 与 `InstallJuggSkillsDialog.shouldDefaultCheck` 共用：
     - 专属客户端（Claude / Codex / Gemini / CodeBuddy / Cursor）：检测到即自动选中。
     - `AGENTS`：仅当 `~/.agents/skills/jugg-android-dev-loop` 已存在，或 `~/.agents` 存在且未检测到任何专属客户端时自动选中；避免机器同时存在专属客户端与 `~/.agents` 时被默认安装两份同名 Skill。
3. **无 Hook 目标客户端收口**
   - `JuggSkillsSetupService.execute`：
     - `dryRun`：仅当 `installHooks && inspection.hookFiles.isNotEmpty()` 时 `hookStatus = "planned"`，否则 `"skipped"`。
     - 实际执行：仅对 `hookFiles.isNotEmpty()` 的选中客户端执行 hook 安装与 Python 校验；全员无 hook 目标时跳过 hook 安装与 Python 校验，且 skill-only 客户端 `hookStatus` 统一返回 `"skipped"`，不附带无关全局 hook 错误。
   - `InstallJuggSkillsDialog`：
     - 新增复选框 `.agents (skills only)`（右侧显示 `~/.agents/skills/jugg-android-dev-loop`）。
     - `shouldInstallHooks` / `shouldInstallCli` 仅在 `hookClients()` 至少包含一个有 hook target 的客户端时才触发 hook 安装与自动为 hooks 安装 CLI；仅选 `.agents` 时不强制校验 Python，摘要展示 `- agents | skill: OK | hook: Skip`。
4. **CLI、Skill 版本与文档同步**
   - 更新 `cmd_install_skills.py`、`help_registry.py`、`agent_setup.md`。
   - 按 `08_cli_tools_list.md` 同步递增 `CLI_VERSION`（`1.0.53 -> 1.0.54`）及 `SKILL.md` 的 `version`（`1.0.67 -> 1.0.68`）和 `date`（`2026-12-25`）。
   - 同步更新 `docs/wiki` 英文主文档及 `docs/wiki/zh/` 中文镜像。

## 3. 验证计划

- L1/L2 单测（先红后绿）：
  - `InstallAgentsTest`
  - `JuggSkillsSetupServiceTest`
  - `InstallJuggSkillsDialogTest`
  - `JuggSkillInstallerTest`
  - `JuggCliAutoUpdaterTest`
  - `StandaloneInstallSkillsCommandTest`
  - `docs/skills/jugg-android-dev-loop/tests/test_cmd.py`
- 静态与文档校验：
  - `./gradlew :idea:compileKotlin`
  - `python3 tools/check_python_compat.py --target jugg_cli`
  - `python3 tools/check_ai_docs.py`
  - Wiki 校验脚本
