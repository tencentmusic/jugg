# Branch-Switch Compilation Cache Backup

**Purpose** — Prompt (or auto-back up) the active Jugg compilation baseline in Android Studio before a Git branch switch overwrites it during auto-recovery or Gradle fallback, while avoiding noisy prompts on same-branch `git pull` / `rebase` / commits.
**Decision** — Record the root Git branch (`gitBranch`) in `deploy_history.json` (`DeployHistoryData`, keeping `version = 2` for backward compatibility), evaluate switch backup lazily right before baseline overwrite (pre-auto-recovery and pre-`gradleCompile()`), export cross-branch baselines under their original branch and `fullCompileGitCommitHash` while keeping live Git concurrent-change guards, and unify branch-switch + compile-command-switch policy under the existing `cacheBackupOnCompileCommandChange` setting (`ask` / `auto` / `never`).
**Impact** — Interactive IDE users can preserve branch baselines across `git checkout` without manual `jugg cache save` before switching, enabling ping-pong automatic recovery on return. CLI/MCP (`isRpcMode`), Force Gradle, `git pull` on the same branch, and legacy v2 histories without `gitBranch` remain unaffected.

## 1. 设计背景与策略

- **为什么采用懒触发而非切分支瞬间监听**：
  - 不改动 `plugin.xml`，不引入 `Git4Idea` 依赖或 Git hook；统一覆盖 IDE UI、终端与 Agent 的 `git checkout` / `git switch`。
  - `CompileCacheCopier.exportFromLockedSource()` 只读取 APK、模块构建产物、`deployed/`、`build_files/`、`gradle_project_infos.json` 和 `deploy_history.json`，不读取工作区源码；只要在目标分支尚未覆写活动基线前导出，旧基线产物保持完整。
- **触发条件与防打扰边界**：
  - 仅在交互式 IDE Run（`!isRpcMode`）、上次全量未失败（`!isLastFullCompileFailed`）、非 Force Gradle（`!isForceGradleCompile`）、未请求清理 Gradle 缓存（`!isGradleCacheRefreshRequested`）时生效。
  - **分支切换判定**：读取 `deploy_history.json` 的 `gitBranch`（`baselineBranch`）与当前根仓库实时分支 `currentBranch`：
    - `baselineBranch == null`（老基线、无根 Git 或基线建在 detached HEAD）→ 不触发分支备份。
    - `baselineBranch == currentBranch`（同分支 `git pull` / `commit` / `rebase` 后降级）→ 不触发分支备份。
    - `baselineBranch != currentBranch`（包括切到另一具名分支或从具名分支切到 detached HEAD）→ 触发备份评估。
  - **两个覆盖前触发点（同一次 Run 至多触发一次）**：
    1. `attemptAutoRecoverBeforeFallback()` 在确认无目标快照提前返回**之前**即评估切换备份：有目标快照时传入 `protectedFromEvictionSnapshotId = candidate.id` 保护即将恢复的快照不被淘汰；无目标快照时同样先于 `TooManyChanges` / `Build file changes` 等降级确认框提示备份（与编译命令切换优先级一致），用户在备份框点 Cancel 时直接中止本次 Run；
    2. `doCompile()` 确认无法增量且即将进入 `gradleCompile()` 之前（兜底覆盖未经过 `attemptAutoRecoverBeforeFallback()` 的降级路径，例如 `No file changes -> Fallback` 或纯设备异常降级；若已在前置步骤评估过则因 `attemptedSwitchBackupThisCompile` 跳过、不重复弹窗）。
    - 编译命令变化与分支切换同时发生时合并为单次弹窗；不做增量污染标记。
- **单组三态策略**：
  - 保留现有全局设置 key `cacheBackupOnCompileCommandChange`（`ask` / `auto` / `never`，默认 `ask`）以维持配置、CLI 和 E2E 兼容，更新其 Control Panel 展示名称与描述。

## 2. 分支字段读写与跨分支导出归属

- **写入 `DeployHistoryData.gitBranch`（`deploy_history.json`，维持 `LATEST_VERSION = 2`）**：
  - 全量编译完成：`DeployHistoryDb.createDeployHistoryData()` 写入当前根仓库分支名（无根 Git 或 detached HEAD 为 `null`）。
  - 增量部署成功：`DeployHistoryDb.beforeIncrementalCompile()` 填入当前根仓库分支名，在 `updateHistoryAfterIncrementalCompile()` 成功落盘（失败或取消不改写）。
  - 缓存导入/恢复：`CompileCacheCopier.prepareTargetReadyDirectory()` 写入目标工作区的 `targetBranch`（确保跨 worktree `cache copy` 到新分支工作区后归属正确）。
- **跨分支导出分离两套值**：
  - **快照归属元数据**（槽位计算、`manifest.json`、`index.json`）：跨分支时使用 `branchName = baselineBranch` 与 `headCommit = deployHistoryData.fullCompileGitCommitHash`（避免把旧分支缓存错存到新分支槽位，或因 `headCommit == newBranchHead` 导致在新分支误命中）。同分支切编译命令或主动 `jugg cache save` 仍用实时 `currentBranch` + `currentHead`。
  - **导出期并发守卫**：拷贝前后对比实时 `observedBranch` / `observedHead` 与 `preCopyWatchlist`，防止导出期间再次切分支或并发跑外部构建。
  - **空产物、同槽位保护与 `ask` 全量基线级去重**：`inspectActiveBaselineForSwitchBackup()` 与 `exportFromLockedSource()` 共用非空模块构建产物检查并在拷贝后复核实际产物数量，防止弹窗期间外部 `gradle clean` 导出残缺基线；`assessSwitchBackup()` 与 `saveSnapshotInternal()` 均拒绝覆盖 `existingInSlot.id == protectedFromEvictionSnapshotId` 的即将恢复候选；同分支切换 `BuildTarget`（即使命令不同）不触发备份。`ask` 模式额外按 `baselineStateKey`（`compileCommand` + `buildTarget` + `fullBuildCreatedAt` + `fullCompileGitCommitHash` + `build_files/` 校验和 + `settingsRevisions`，老快照可从 `manifest.json` 回退推导）去重，普通源码/资源增量编译不再反复弹窗打扰；`auto` 模式与显式 `jugg cache save` 仍按完整 `quickStateKey` / `contentFingerprint` 更新增量产物。

## 3. 评审通过的变更范围

| 模块 | 文件 | 改动职责 |
|---|---|---|
| `main` | `main/src/main/java/com/sickworm/intellij/jugg/deploy/DeployHistoryDb.kt` | `DeployHistoryData` 新增 `gitBranch: String? = null`（保持 `LATEST_VERSION = 2`）；全量与增量历史写入当前根仓库分支名。 |
| `main` | `main/src/main/java/com/sickworm/intellij/jugg/project/runtime/CompileCacheCopier.kt` | 导入目标写 `targetBranch`；支持按跨分支归属导出并分离并发守卫；校验模块构建产物非空。 |
| `main` | `main/src/main/java/com/sickworm/intellij/jugg/project/runtime/CompileCacheSnapshotStore.kt` | `assessSwitchBackup()` / `saveSnapshotForSwitch()` 统一支持分支切换与编译命令切换（含双切换），保持 `quickStateKey` 去重与防淘汰。 |
| `main` | `main/src/main/java/com/sickworm/intellij/jugg/compiler/CompileUiHandler.kt` | 扩展 `CacheSwitchBackupPromptInfo` 增加带默认值的分支上下文与切换标志。 |
| `main` | `main/src/main/java/com/sickworm/intellij/jugg/compiler/JuggCompilerHelper.kt` | 泛化为单次 Run 最多触发一次的 `maybeBackupBeforeBaselineSwitch()`，接入命令切换、自动恢复覆盖前与 `gradleCompile()` 前。 |
| `main` | `main/src/main/java/com/sickworm/intellij/jugg/ide/bean/JuggSettings.kt`、`JuggSettingDefinition.kt` | 保留 key `cacheBackupOnCompileCommandChange` 不变，更新注释及 UI 展示文案。 |
| `idea` | `idea/src/main/java/com/sickworm/intellij/jugg/compiler/JuggCompileUiHandler.kt` | 按仅切分支 / 仅切命令 / 两者皆变生成弹窗 HTML，保持编译命令切换既有的动作标题与日志契约。 |

## 4. 验证与文档计划

- **L1（`main/src/test`）**：
  - `DeployHistoryManagerTest`：`DeployHistoryData.gitBranch` 全量/增量写入、失败不改写、老 v2 JSON（无 `gitBranch`）反序列化兼容。
  - `CompileCacheSnapshotStoreTest`：切分支降级触发备份并落入原分支槽位（`headCommit` 为原基线 commit）、同分支 `git pull` 降级不提示、`A ↔ B` 乒乓自动恢复前备份 + 防淘汰 + `quickStateKey` 去重、切到 detached HEAD 备份、detached 基线跳过、双切换仅弹一次、外部 `clean` 跳过、`isRpcMode` 跳过、导入写入 `targetBranch`。
- **L2（`idea/src/test`）**：
  - `JuggCompileUiHandlerTest`：三种切换类型弹窗文案、配额提示与“记住选择”写回。
  - `JuggControlPanelControllerTest` & `tools/e2e/ide/test_ide_cache_recovery.py`：同步设置项展示名称（如有变更）。
  - 运行定向 `--tests` 与 `./gradlew :idea:compileKotlin`。
- **文档同步**：
  - `docs/ai/02_compile_core.md`、`docs/ai/05_utilities.md`（执行 `python3 tools/check_ai_docs.py`）。
  - `docs/wiki/concepts/gradle-fallback-baseline.md`、`docs/wiki/reference/cli-commands.md` 及 `docs/wiki/zh/` 镜像（执行 `python3 tools/validate_wiki.py`）。
- **独立 Review**：完成后委托 Astra 进行只读架构与回归风险审查，并处理有效意见后提交。
