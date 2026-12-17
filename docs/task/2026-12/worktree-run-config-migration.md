# 新增 Git Worktree 首次运行配置自动迁移方案

**Purpose** — Automatically migrate existing repository Jugg Run Configurations (including `enableAndroidTest`, custom Gradle commands, APK patterns, scripts, environment variables, and remote compile settings) when initializing or running a newly created linked Git worktree for the first time.
**Decision** — Add a shared `WorktreeRunConfigurationMigrator` in `main` powered by `GitManager` linked-worktree discovery, integrate it into both IDEA (`IdeaCliRunConfigurationManager` / `JuggManager`) and Standalone (`StandaloneProjectInitializer` / `StandaloneConfigurationRunner`), guard one-time idempotency with `.gradle/jugg/run_configuration_init.json` (excluded from rsync), and emit a one-time notification after migration. Keep existing remote path / `relativeTo` validation unchanged and defer global cross-clean history snapshots.
**Impact** — Newly created linked worktrees inherit the repository's full Jugg Run Configuration set instead of falling back to defaults (`enableAndroidTest = false`) or only global remote templates, while unrelated new projects keep existing behavior. IDEA also seamlessly adopts configurations previously migrated by Standalone CLI without pruning them as orphans.

---

## 1. 背景与目标

当前 Jugg 的 Run Configuration（含 `enableAndroidTest` / `buildTarget`、自定义 `compileCommand`、`outputApkName`、自定义安装/签名脚本、环境变量与远端编译配置）按工程目录独立保存在 IDEA（`.idea/workspace.xml`）及 `<projectDir>/build/jugg/config/run_configurations/*.json` 中；全局 `JuggSettings.defaultCompileSettings` 仅保存远端编译参数。

因此当同一 Git 仓库新增 linked worktree 时，新工作区首次打开或运行会丢失原仓库的 `enableAndroidTest` 等工程级运行配置，体验割裂。本次改造目标：

1. 新增 linked worktree 首次初始化/运行时，自动检测同仓库、同 Gradle 子工程的已有工作区运行配置并一次性完整迁移。
2. 迁移完成后各 worktree 独立编辑和运行，不持续同步；无关新工程及独立 clone 保持原有行为。
3. IDEA 与 Standalone CLI 共用一套迁移决策，支持“CLI 先迁移、IDEA 后打开”无缝接管。
4. 正常迁移后提供一次性低打扰通知，让用户明确知道配置来源与选中结果。

---

## 2. 核心设计

### 2.1 同源仓库与工作区发现
- 在 `GitManager` 新增只读能力：
  - `isLinkedWorktree: Boolean`：校验 `.git` 为文件且指向 `commonGitDir/worktrees/<name>`，同时存在 `commondir` 和 `gitdir` 文件，避免把 submodule 误判为 worktree。
  - `listSiblingWorktrees(): List<GitWorktreeEntry>`：枚举主工作区（仅非 bare 标准仓库）及 `commonGitDir/worktrees/*/gitdir` 指向的其他有效工作区，排除自身和失效路径并按 canonical 路径去重。
- 工程相对路径映射：对当前 `projectDir` 先通过 `GitManager.createGitManagerAndTrySearchParent(projectDir)` 找到工作区根，计算 `relativeGradleProjectPath = projectDir.relativeTo(gitRoot)`，将同一相对路径映射到每个兄弟工作区，支持多工程仓库子目录。

### 2.2 来源排序策略
对每个存在有效 `CliRunConfiguration` JSON 的候选工作区，按单个完整工作区排序（不跨工作区拼装字段）：
1. 存在最近成功 Gradle 全量构建记录（`build/jugg/database/compile_context.db/full_build_info.json` 的 `createdAt` 越大越优先）；
2. 主工作区优先于其他 linked worktree；
3. 存在有效 `current_run_configuration.json` 指针优先；
4. 规范路径字典序兜底。

### 2.3 首次判断与幂等标记
- 状态文件路径：`JuggPathManager.runConfigurationInitFile` = `<projectDir>/.gradle/jugg/run_configuration_init.json`。
- 仅记录轻量元数据：`schemaVersion`、`status`（`migrated` / `initialized`）、`ideaAdopted`、`sourceProjectDir`、`sourceProjectName`、`migratedAt`、`migratedConfigIds`、`selectedConfigId`，**不记录任何密码、命令、脚本或环境变量值**。
- 在 `JuggPathManager.RSYNC_PUSH_CONFIG_DIR_ARGUMENTS` 与 `SshCommand.getRsyncArgumentTokens()` 中显式排除 `.gradle/jugg/run_configuration_init.json`，防止本地初始化状态被同步至远端。
- 首次判断规则：
  - 若已有本地 `build/jugg/config/run_configurations/*.json` 文件（含无法解析的损坏文件），不视为空白工作区，不跨工作区迁移；
  - 若标记文件已记录 `migrated` 或 `initialized`，不再自动重迁（抗 `./gradlew clean`，且尊重用户后续删改）。

### 2.4 双端接入与接管顺序
- **Standalone CLI**（`StandaloneProjectInitializer.initialize()`）：
  1. 已有有效 `current` 时直接返回；
  2. 本地已有配置文件但 `current` 丢失时，仅修复 `current` 指针并记录 `initialized`，不跨工作区迁移；
  3. 无本地配置时，先调用 `WorktreeRunConfigurationMigrator.migrateIfEligible()`；若命中来源则原子写入配置、选中来源 `current`、记录 `migrated`（`ideaAdopted = false`）并直接返回成功（携带 `migrationSummary`，无需执行耗时的 `gradlew help --dry-run`）；
  4. 未命中来源则执行原有 `fetchProjectInfo()` + `CliRunConfigurationGenerator.generate().withRemoteTemplate(JuggSettings.defaultCompileSettings)`，成功后记录 `initialized`（`ideaAdopted = false`）。
  5. `StandaloneConfigurationRunner.runChain()` 在 `RunLogCollector` 监听启动后，将非空 `migrationSummary` 通过 `logger.info(...)` 输出一次。
- **IDEA**（`IdeaCliRunConfigurationManager` + `JuggManager`）：
  1. 在 `ensureConfiguration()` / `reconcileActiveBuildVariants()` / `ensureFallbackConfiguration()` 无可用 IDEA 配置时，先尝试：
     - 场景 A（全新 linked worktree）：执行 `WorktreeRunConfigurationMigrator.migrateIfEligible()`，将迁入的全部配置直接通过 `applyTo(options)` 实体化到 IDEA `RunManager`（**绕过 `setDefaultRemoteOption()` 覆盖**），选中来源 `current`，更新 `ideaAdopted = true`，返回迁移摘要供 `JuggManager` 弹出一次性 `Jugg Notification`（附 `Edit configurations` 动作按钮）。
     - 场景 B（CLI 已先迁移或初始化，IDEA 首次打开且 `ideaAdopted == false`）：将本地 `build/jugg/config/` 中已有配置实体化到 IDEA `RunManager` 并选中 `store.loadCurrent()`，标记 `ideaAdopted = true`，防止被后续 `pruneOrphanConfigurations()` 误删。
  2. 若普通初始化（非迁移）创建或导入了 IDEA 配置，记录 `initialized + ideaAdopted = true`。
  3. 后续 Sync / 删除 / 修改沿用现有逻辑，不会复活用户已删除的配置。

---

## 3. 评审通过的改动范围

| 模块 | 文件路径 | 改动说明 |
|---|---|---|
| `main` | `main/src/main/java/com/sickworm/intellij/jugg/project/runtime/WorktreeRunConfigurationMigrator.kt` | 新增：共享迁移决策、来源发现排序、初始化状态持久化与摘要生成 |
| `main` | `main/src/main/java/com/sickworm/intellij/jugg/git/GitManager.kt` | 修改：新增 `isLinkedWorktree` 与 `listSiblingWorktrees()` |
| `main` | `main/src/main/java/com/sickworm/intellij/jugg/project/runtime/JuggPathManager.kt` | 修改：新增 `runConfigurationInitFile` 并在 `RSYNC_PUSH_CONFIG_DIR_ARGUMENTS` 中排除 |
| `main` | `main/src/main/java/com/sickworm/intellij/jugg/gradle/compile/SshCommand.kt` | 修改：在 `getRsyncArgumentTokens()` 中排除 `run_configuration_init.json` |
| `idea` | `idea/src/main/java/com/sickworm/intellij/jugg/project/runtime/IdeaCliRunConfigurationManager.kt` | 修改：接入迁移与 CLI 已有配置接管，绕过 `defaultCompileSettings` 覆盖，写入 `ideaAdopted` 标记 |
| `idea` | `idea/src/main/java/com/sickworm/intellij/jugg/JuggManager.kt` | 修改：`tryCreateRunConfigurations()` 消费迁移结果并弹出一次性通知 |
| `cmd_line` | `cmd_line/src/main/java/com/sickworm/intellij/jugg/cmdline/standalone/StandaloneProjectInitializer.kt` | 修改：`initialize()` 接入迁移并携带 `migrationSummary` |
| `cmd_line` | `cmd_line/src/main/java/com/sickworm/intellij/jugg/cmdline/standalone/StandaloneConfigurationRunner.kt` | 修改：在日志监听启动后输出一次性迁移摘要 |

---

## 4. 明确边界与不做事项
- 远端同步路径与高级 `RSYNC`/`IFT` 的 `localToRemoteSyncPath` 校验保持现有行为，不做自动派生隔离目录。
- 不做 `~/.jugg/` 跨 `clean` 的仓库级历史快照兜底，不解析来源工作区的 `.idea/workspace.xml`。
- 不对独立 `git clone` 或无关新工程触发迁移。
- 不变更 MCP/CLI 协议字段，不新增 CLI 命令或全局设置项。

---

## 5. 验证与文档计划
- **L1（`main/src/test`）**：新增 `WorktreeRunConfigurationMigratorTest.kt`（真实临时 Git 仓库 + `git worktree add`，覆盖子目录工程、`FullBuildInfo` 排序、全量字段迁移、抗 `clean` 幂等、损坏 JSON 保护、非 worktree 不触发、rsync 排除规则）。
- **L2（`idea/src/test` & `cmd_line/src/test`）**：扩展 `IdeaCliRunConfigurationFlowTest.kt` 与 `StandaloneProjectInitializerTest.kt`（覆盖 IDEA 首次迁移不被 `defaultCompileSettings` 覆盖、CLI 先迁移后 IDEA 接管不被 prune、删除后不复活、Standalone 迁移免 Gradle dry-run）。
- **文档同步**：`docs/ai/04_engineering_ide.md`、`docs/ai/05_utilities.md`、`docs/ai/98_code_map.md`、`docs/wiki/reference/configuration.md`、`docs/wiki/zh/reference/configuration.md`。
