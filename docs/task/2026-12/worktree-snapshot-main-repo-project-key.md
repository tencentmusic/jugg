# Git Worktree 缓存快照 projectKey 穿透主仓库方案

**Purpose** — Unify compilation cache snapshot `projectKey` identity across a main Git repository and its linked Git worktrees under the main repository's project name and key.
**Decision** — Resolve linked Git worktrees to the main working tree's corresponding project path when computing `projectKey` (with relative subproject mapping and bare-repo fallback), share per-project snapshot quotas and named slots across the same repository family, keep `SnapshotIndexEntry.projectDir` as the actual saving worktree directory, and preserve read-only compatibility for legacy per-worktree keys.
**Impact** — Snapshots saved in a linked worktree use `<mainProjectName>_<hash>`, appear directly in `jugg cache list` and IDE current-project views from the main repository and sibling worktrees, remain restorable and LRU-managed even after temporary worktrees are removed, while `--all` and IDE metadata still reflect the originating worktree path and existence status.

## 1. 背景与问题

此前 `CompileCacheSnapshotStore.computeProjectKey()` 直接使用当前工作区目录 `canonicalProjectDir` 生成 `<dirName>_<sha256(commonGitDir + canonicalProjectDir)>`：

1. **可见性割裂**：在 linked worktree（如 `D:\Develop\Code\WorkTree\habao-android\gulper`）执行 `jugg cache save` 后，`projectKey` 为 `gulper_<hash>`；回到主仓库（`D:\Develop\Code\habao-android`）执行 `jugg cache list`（`all = false`）时，仅过滤主仓库自身的 `habao-android_<hash>`，导致看不到同仓库 Worktree 保存的快照。
2. **临时 Worktree 删除后变孤儿快照**：`resolveReadableProjectKeys()` 依赖实时遍历 `.git/worktrees/*` 且要求兄弟目录仍存在于磁盘。一旦临时 Worktree 被移除（`git worktree remove`），其 `projectKey` 无法再被主仓库推导，导致无法通过 `cache restore` 恢复，也无法再参与单项目 LRU 配额淘汰。

## 2. 确认的需求与设计边界

1. **`projectKey` 穿透主仓库（含子工程与裸仓库兜底）**
   - 当工程位于 linked Git worktree（`GitManager.isLinkedWorktree == true`）时：
     - 先计算当前 Gradle 工程目录相对于当前 Worktree Git 根的相对子路径 `relProjectPath`（兼容 Monorepo 子目录工程）。
     - 通过 `commonGitDir` 解析主工作区 Git 根 `mainWorktreeRoot`（支持标准 `.git` 与 Google `.repo/projects/<rel>.git` 布局），映射到 `anchorProjectDir = mainWorktreeRoot (+ relProjectPath)`，使用主仓库对应工程名与路径生成 `<mainProjectName>_<hash>`，与主仓库自身计算的 `projectKey` 完全恒等。
     - 若 `commonGitDir` 为无主工作区的裸仓库（`core.bare = true`），退化为以子工程名或 `commonGitDir`（去 `.git` 后缀）作为名称前缀，并以 `commonGitDir + "\n" + relProjectPath` 计算哈希，使同一裸仓库下的所有 Worktree 仍共享同一 `projectKey`。
   - 独立的 Google `repo --reference` 检出拥有各自的 `.repo`，不属于 `isLinkedWorktree`，保持独立 `projectKey`（仍仅跨 `readableProjectKeys` 只读借用）。

2. **保留真实来源 `projectDir`**
   - `SnapshotIndexEntry.projectDir` 仍记录实际执行 `save` 的工作区路径（如 `...\WorkTree\habao-android\gulper`），便于在 `jugg cache list --all` 和 IDE 管理弹窗中区分来源 Worktree，并在该 Worktree 删除后准确标记 `[missing]` / `Repo missing`。

3. **共享配额池与槽位**
   - 主仓库与同 `commonGitDir` 的所有 Worktree 共享同一 `maxCacheSnapshotsPerProject`（默认 5 个）LRU 配额池与命名槽（`--name` 全局覆盖更新同一槽位；默认槽按分支/目标/命令区分）。
   - 临时 Worktree 删除后，其已保存快照由于挂在主仓库 `projectKey` 下，在主仓库与其他 Worktree 中仍可被 `cache list` 查看、`cache restore` 恢复以及按 LRU 正常淘汰。

4. **旧版 Worktree `projectKey` 只读兼容与平滑迁移**
   - 对同 `commonGitDir` 下仍存活的兄弟 Worktree，将其旧式目录直算 key 纳入 `projectFamilyKeys`：
     - `cache list`（`all = false`）、IDE `isCurrentProject`、`restore`、自动恢复及配额统计均能识别旧快照；
     - 当同槽位再次执行 `save` 时，新快照发布到穿透后的主仓库 `projectKey` 目录，并自动替换和回收旧式 Worktree key 下的旧快照目录。

## 3. 涉及文件与验证计划

- 代码变更：
  - `main/src/main/java/com/sickworm/intellij/jugg/git/GitManager.kt`：提取主工作区根路径解析方法 `resolveMainWorktreeRootDir()`。
  - `main/src/main/java/com/sickworm/intellij/jugg/project/runtime/CompileCacheSnapshotStore.kt`：实现 `resolveProjectKey` / `resolveProjectFamilyKeys`，更新保存、列表、恢复、配额核算与旧槽位迁移逻辑。
- 测试验证（L1 主拥有者 `CompileCacheSnapshotStoreTest`）：
  - 先编写失败单测验证 linked worktree 保存穿透、主仓库 `cache list` 互通、删除 Worktree 后仍可列出与恢复、共享配额/命名槽、Monorepo 子工程/裸仓库穿透及旧版 key 只读兼容与平滑迁移；
  - 执行 `./gradlew :main:test --tests 'com.sickworm.intellij.jugg.project.runtime.CompileCacheSnapshotStoreTest'` 与 `./gradlew :idea:compileKotlin`。
- 文档同步：
  - 更新 `docs/ai/05_utilities.md` 及相关 Wiki 页面（如涉及 per-worktree 配额/可见性描述），运行 `python3 tools/check_ai_docs.py` 与 `python3 tools/validate_wiki.py`。
