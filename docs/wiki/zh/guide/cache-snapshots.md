---
title: 分支与 worktree 缓存快照
description: 说明在 Android Studio 中如何在切换 Git 分支、构建变体和新建 Git worktree 时备份、自动恢复和管理 Jugg 编译缓存快照。
status: active
tags:
  - guide
  - cache
  - worktree
  - branch
---

# 分支与 worktree 缓存快照

切换 Git 分支、切换编译命令或构建变体，或者打开新建的 Git worktree，通常会令 Jugg 当前的活动编译基线失效并触发完整 Gradle 构建。在 Android Studio 中，你可以通过 Jugg 运行面板备份和管理有配额上限的编译缓存快照，在切分支或切编译命令覆写当前基线前选择手动或自动备份，并在降级到 Gradle 前自动恢复匹配的快照——包括在同仓库可信兄弟 worktree 中保存的快照。

## 切换分支或编译命令前备份缓存

切换 Git 分支或修改编译命令（例如切换构建变体、flavor 或环境参数）后点击 **Jugg Run** 时，新目标通常无法直接复用 `build/jugg/` 中当前的活动基线。在降级确认弹窗、自动快照恢复或完整 Gradle 构建覆写当前基线之前，Jugg 可以先把活动基线保存为快照。

你可以在 `Jugg Running Panel > Settings > Cache snapshots > Back up cache when switching branch or compile command` 中控制这一行为：

| 模式 | Android Studio 中的行为 |
|---|---|
| `Ask`（默认） | 弹出 `Back up Jugg cache before switching` 确认框，展示分支变化（`branchA → branchB`）以及/或 `Previous` 与 `New` 编译命令的高亮差异。 |
| `Auto` | 切换前直接弹出模态进度条自动保存当前活动基线。 |
| `Never` | 跳过切换备份，直接进入恢复或降级判断。 |

在 `Ask` 模式下，弹窗提供以下操作：

| 操作 | 结果 |
|---|---|
| `Back up` | 显示模态进度条，将当前活动基线保存到原分支（或编译命令槽位）后继续运行。 |
| `Don't back up` | 本次跳过备份并继续运行。 |
| `Cancel` | 取消本轮运行，不改动当前活动基线。 |
| `Manage snapshots…` | 当本次保存会淘汰旧快照或配额已满时显示（当活动快照占满配额时，`Back up` 会替换为 `Manage snapshots…` 与 `Skip backup`）。点击后直接打开缓存快照管理弹窗，可在不取消当前运行的前提下删除旧快照或调大上限；关闭弹窗后会重新评估本次备份提示。 |
| `Remember my choice (can be changed in Settings)` | 将 `Back up` 持久化为 `Auto`，或将 `Don't back up` 持久化为 `Never`。 |

切换备份的行为边界：

- 跨分支备份会自动归属到原活动基线所在分支，而不是刚刚切到的目标分支。
- 同分支 `git pull` 或新增提交不会触发切换备份弹窗。
- `Ask` 模式下，如果同一份全量构建基线已经备份过（即使期间做过普通源码或资源增量部署），Jugg 会跳过重复弹窗。
- `Auto` 模式下，若保存时自动淘汰了最老的快照，Jugg 会弹出 `Jugg cache backed up` 通知并提供 `Manage snapshots` 和 `Settings` 入口；若配额已满且没有可淘汰的空闲快照，Jugg 会跳过本次备份并发出 `Jugg cache backup skipped` 警告通知及相同入口。
- 显式 Force Gradle 运行（`(Jugg) Fallback to Gradle compile` 或勾选 `Clean Gradle cache on fallback`）会跳过切换备份。CLI 与 MCP 运行不会执行隐式切换备份。

## Jugg Run 时自动恢复快照

每当正常的 Jugg Run 或 Debug 即将提示或降级到 Gradle 时，Jugg 会先静默检查是否存在与当前 `HEAD` 提交（含游离 `HEAD`）或分支、构建目标、编译命令及设置版本兼容的已保存快照。

```text
切分支、切 variant 或打开兄弟 worktree 后点击 Jugg Run
  -> 可选：先备份切换前的活动基线（仅 IDE）
  -> 静默在本仓库的快照池（主工作区 + linked worktree）及可信 repo --reference 工作区中查找匹配快照
  -> 找到兼容快照：弹出模态进度条（"Restoring Jugg cache..."）
  -> 恢复到 build/jugg/，不改动 Gradle build/ 目录
  -> 重新校验增量就绪状态
       -> 就绪：继续增量编译和部署
       -> 未就绪：干净回滚并保留原本的 Gradle 降级决策
```

显式 Force Gradle、`jugg status` 和纯设备异常不会触发自动快照恢复。

## 在 Jugg 运行面板中备份与管理快照

打开 Android Studio 右侧的 `Jugg Running Panel` 工具窗口（或通过 `Tools > Open Jugg control panel` 打开），切换到 `Settings` 页并找到 `Cache snapshots` 分组。

### 配置备份策略与配额

- **`Back up cache when switching branch or compile command`**：选择 `Ask`、`Auto` 或 `Never`。
- **`Maximum cache snapshots per project`**：单工程最大快照数，默认 `5`（由主 Git 检出目录及其 linked Git worktree 共享；独立的 Google `repo --reference` 工作区单独计算）。
- **`Maximum cache snapshot size (GiB)`**：所有工程快照文件逻辑总大小上限，默认 `10` GiB。

这些设置全局保存在 `~/.jugg/settings.json` 中，与 Jugg CLI 共用。

### 手动备份当前基线

1. 在 `Cache snapshots` 下点击 `Back up now…`（或在缓存快照管理弹窗中点击 `Save current…`）。
2. 在 `Back up cache snapshot` / `Save cache snapshot` 弹窗中，可输入自定义名称，或留空以保存到当前分支（或 `detached/<commit>`）与编译命令对应的默认槽位。
3. 查看输入框下方的实时配额预览：
   - 更新已有槽位或未超限时，`Save` 按钮可用。
   - 若因数量或总大小限制将淘汰最老的快照，弹窗会列出将被移除的快照，将按钮改为 `Save and replace`，并提供 `Manage snapshots…` 入口。
   - 若当前基线不可导出或活动快照已占满配额，`Save` 会置灰并说明原因。
4. 点击 `Save` 或 `Save and replace`。Jugg 在后台完成导出并弹出结果通知。

### 查看、调额或删除快照

点击 `Cache snapshots` 下的 `Manage…` 打开 `Cache snapshots` 管理弹窗：

- **顶部汇总**：显示 `This project: X/Y`、所有仓库快照总数，以及后台异步计算的实际磁盘占用与全局 GiB 上限对比，并提供 `Open snapshots folder` 入口。
- **内联配额调节**：无需离开弹窗即可直接调整 `Max per project` 和 `Max total (GiB)`，修改会立即写入全局设置。
- **过滤与刷新**：支持按仓库、分支、变体或自定义名称筛选快照，点击 `Save current…` 备份当前工程，或点击 `Refresh` 重新加载列表并重算占用空间。（从切换备份确认框中打开管理弹窗时，`Save current…` 会被禁用。）
- **单条快照详情与操作**：每行展示仓库名、快照标题（名称、分支或 `detached@<commit>`）、模块、变体、构建目标、最近使用时间、来源检出目录路径和状态标签：
  - `[Current]`：属于当前打开的工程（包括在同一仓库的主检出目录或任意 linked Git worktree 中保存的快照）。
  - `[Next to evict]`：当前工程共享快照池达到单工程数量上限时，下一次保存最先被淘汰的最老快照。
  - `[Repo missing]`：最初保存该快照的检出目录或 worktree 目录在磁盘上已不存在（临时 linked worktree 删除后，其快照仍可恢复并继续受该仓库共享配额管理）。
- 将鼠标悬停在快照行上可查看完整仓库路径、分支、编译命令和不可变快照 ID。点击 `Open folder` 可在系统文件管理器中打开快照目录；点击 `Delete` 并在确认后安全删除未在使用的快照。

## 在新建的 Git worktree 中复用配置与缓存

Jugg 支持共享同一仓库的 linked Git worktree 以及 Google `repo --reference` 工作区。

### 自动迁移 Run Configuration

首次在 Android Studio 中打开并初始化新建的 linked Git worktree 或 Google `repo --reference` 工作区时，Jugg 会自动检测同仓库兄弟工作区已有的 Jugg Run Configuration（包含 Android Test、自定义 Gradle 命令、APK 路径、自定义安装/签名脚本以及远端编译配置）并执行一次性迁移。

迁移完成后，Android Studio 会弹出 `Imported Jugg run configurations` 通知并提供 `Edit configurations` 入口。后续修改在各 worktree 间独立保存，执行 Gradle `clean` 也不会重复触发迁移。

### 在新 worktree 中复用编译基线

有两种方式可以让新 worktree 跳过首次完整 Gradle 构建：

1. **在 Android Studio 中复用（通过已保存快照）**：
   - 在已有可用基线的旧工作区中，打开 `Jugg Running Panel > Settings > Cache snapshots` 并点击 `Back up now…`（若该分支或提交已有保存快照则可跳过）。
   - 在 Android Studio 中打开位于匹配提交或分支的新 worktree，确认已选中迁移过来的 Jugg Run Configuration，直接点击 **Run**。
   - Jugg 会自动发现兄弟 worktree 保存的兼容快照，将其恢复到新 worktree 的 `build/jugg/` 中，并继续增量编译。
2. **直接从其他 worktree 的活动缓存复制（通过 CLI）**：
   - Android Studio 目前尚未提供“直接从其他工作区活动缓存复制”或“按名称手动恢复指定快照”的独立界面按钮。
   - 如需直接从本地其他检出目录的活动基线复制（不改动目标工程的 Gradle `build/` 目录），或按名称手动恢复某份快照，可在新 worktree 终端中执行 CLI 命令：

```bash
# 从同机其他本地检出目录或 worktree 复制已有基线
jugg cache copy --from /path/to/main-worktree

# 手动恢复已保存快照（省略 --name 时按当前分支/运行配置匹配）
jugg cache restore [--name <name>]
```

如果源检出目录的活动缓存正忙或存在不兼容的未提交新增文件，`jugg cache copy --from` 会自动回退复用源目录已保存的兼容快照。见 [CLI 指南](./cli.md#场景-f-跨-git-worktree-与跨分支复用编译基线-jugg-cache) 和 [CLI 命令](../reference/cli-commands.md#编译缓存复用与快照)。

在 linked Git worktree 中保存的快照与主检出目录同属一个仓库快照池：`jugg cache list` 和 IDE 管理弹窗会一并展示主检出目录与所有 linked worktree 的快照，命名槽位（`--name`）与 `maxCacheSnapshotsPerProject` 配额上限在该仓库的各 worktree 间共享，且即使删除临时 worktree 后快照依然可见并可恢复（`jugg cache list --all` 与 IDE 管理弹窗仍展示快照的来源 worktree 路径，目录移除后分别标记 `[missing]` 或 `Repo missing`）。独立的 Google `repo --reference` 工作区则保持各自独立的单工程快照池，同时仍支持跨工作区只读恢复。

## 配额、淘汰与导出边界

- **统一 LRU 淘汰**：所有已保存快照（包括自定义命名快照和默认分支槽位快照）在超出单工程数量上限或全局大小上限时，统一按最近最少使用（LRU）顺序淘汰。调低上限时不会立刻删除已有快照，而是在下一次保存时生效。
- **活动快照保护**：正在被运行中任务使用、或即将作为自动恢复目标的快照，在使用期间不会被淘汰或删除。
- **未部署的增量编译**：`Back up now…` 与 `jugg cache copy` 都会保留当前增量编译产物。若源运行进程在部署前退出导致 Jugg 无法确认完整的已编译文件列表，导出会被拒绝；请先完成原计划部署或重建源基线后再试。
- **凭据安全**：Gradle 命令中包含疑似凭据时会阻止快照导出；跨 worktree 缓存复制与恢复绝不会复制 SSH、安装脚本或签名凭据。

## 相关页面

- [Jugg 运行面板](./control-panel.md)
- [运行配置与构建变体](./run-configuration.md)
- [降级 Gradle 编译](./downgrade-gradle.md)
- [CLI](./cli.md)
- [Gradle 回退与基线重建](../concepts/gradle-fallback-baseline.md)
- [CLI 命令](../reference/cli-commands.md)
- [配置](../reference/configuration.md)
