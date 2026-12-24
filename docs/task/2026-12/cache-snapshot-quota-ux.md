# 缓存快照配额淘汰交互闭环（P0）

**Purpose** — Close the UX gaps when saving a new Jugg compilation cache snapshot hits the per-project count limit (default 5) or global size limit (default 10 GiB) across IDE switch backup (`ask` / `auto`), manual backup/save dialogs, the snapshot manager, and CLI output, and unify all snapshots (named or default) under uniform LRU eviction.

**Decision** — Share one read-only quota projection (`evaluateQuotaProjection` / `assessManualSave`) between switch and manual saves; apply uniform LRU eviction across all snapshots (protecting only active `in_use` leases and incoming recovery targets) and raise default `maxCacheSnapshotsPerProject` from 3 to 5; show only the core distinguishing label (branch on branch switch, command on command switch, `branch · command` otherwise, without nested parentheses) and drop redundant trailing Settings prose in switch dialogs; short-circuit `quotaBlocked` in `auto` mode with a warning notification and notify after automatic LRU evictions; add a modal `Manage snapshots…` loop (`RETRY_AFTER_MANAGE`, `allowSaveCurrent = false` under Project Runtime Lock) with inline quota spinners.

**Impact** — Eliminates silent LRU eviction surprises in `auto` mode, prevents wasted export I/O when quotas are full, gives interactive paths live eviction previews and one-click management, and surfaces human-readable evicted labels in IDE notifications, snapshot status messages, and `jugg cache save` output.

## 改动摘要

1. **核心配额预检与可读淘汰摘要（`main`）**
   - [CompileCacheCopier.kt](../../../main/src/main/java/com/sickworm/intellij/jugg/project/runtime/CompileCacheCopier.kt)：新增只读 `inspectActiveBaselineForManualSave()`，不要求分支/命令切换，也不持有或修改项目锁。
   - [CompileCacheSnapshotStore.kt](../../../main/src/main/java/com/sickworm/intellij/jugg/project/runtime/CompileCacheSnapshotStore.kt)：抽取共享 `evaluateQuotaProjection()` 并新增 `assessManualSave(name)`；精简 `formatSnapshotLabel()`（剥离 `./gradlew` 前缀并兼容 `detached@<sha>`）；保存成功结果补充 `evictedSnapshotLabels`、`evictedSnapshots`、`snapshotLabel` 并将淘汰摘要写入返回 `message`。
   - [CompileUiHandler.kt](../../../main/src/main/java/com/sickworm/intellij/jugg/compiler/CompileUiHandler.kt) & [JuggCompilerHelper.kt](../../../main/src/main/java/com/sickworm/intellij/jugg/compiler/JuggCompilerHelper.kt)：新增 `RETRY_AFTER_MANAGE`、`notifyCacheBackupEvicted`、`notifyCacheBackupQuotaBlocked`。`auto` 模式遇 `quotaBlocked` 直接短路跳过导出并发 Warning 通知，发生 LRU 淘汰后发 Info 通知；`ask` 模式在用户关闭管理弹窗后重新评估配额并刷新即将恢复的候选快照。
2. **IDE 弹窗、通知与快照管理器（`idea`）**
   - [JuggCommonNotification.kt](../../../idea/src/main/java/com/sickworm/intellij/jugg/ide/ui/JuggCommonNotification.kt)：新增 `showWithActions()` 支持带可点击动作的 Info/Warning 通知。
   - [JuggCompileUiHandler.kt](../../../idea/src/main/java/com/sickworm/intellij/jugg/compiler/JuggCompileUiHandler.kt)：`ask` 模式在触发淘汰时提供 `Manage snapshots…` 链接并修正复数/溢出文案；`quotaBlocked` 时主按钮替换为 `Manage snapshots…`（次按钮 `Skip backup`）避免无效导出；实现 `auto` 淘汰与受阻通知及 Control Panel 事件记录。
   - [CacheSnapshotManagerDialog.kt](../../../idea/src/main/java/com/sickworm/intellij/jugg/ide/ui/CacheSnapshotManagerDialog.kt)：Summary 补全 `This project: X/Y`（全保护时标出 `all protected`），新增顶部内联限额微调器（`Max per project` / `Max total (GiB)`），满额时在 LRU 队尾未命名快照行标出 `[Next to evict]`，并支持 `allowSaveCurrent = false` 避免在 Run 持锁期间重入手动保存。
   - [SaveCacheSnapshotDialog.kt](../../../idea/src/main/java/com/sickworm/intellij/jugg/ide/ui/SaveCacheSnapshotDialog.kt) & [JuggControlPanelController.kt](../../../idea/src/main/java/com/sickworm/intellij/jugg/ide/ui/JuggControlPanelController.kt)：替换 `Back up now…` 与 `Save current…` 的纯输入框，实时预览槽位覆写、LRU 淘汰或配额阻塞状态。
3. **CLI 文本输出（`cmd_cache.py`）**
   - [cmd_cache.py](../../../docs/skills/jugg-android-dev-loop/scripts/py/cmd/cmd_cache.py)：`jugg cache save` 优先展示 `evictedSnapshots` 中的 `id (label)`，向后兼容旧版 `evictedSnapshotIds`。

## 验证记录

- L1 (`main`): `./gradlew :main:test --tests 'com.sickworm.intellij.jugg.project.runtime.CompileCacheSnapshotStoreTest' --tests 'com.sickworm.intellij.jugg.ai.mcp.actions.CacheMcpToolActionTest'` 通过。
- L2 (`idea`): `./gradlew :idea:test --tests 'com.sickworm.intellij.jugg.compiler.JuggCompileUiHandlerTest' --tests 'com.sickworm.intellij.jugg.ide.ui.JuggControlPanelControllerTest'` 通过（30/30）。
- 编译验证：`./gradlew :cmd_line:compileKotlin :idea:compileKotlin` 通过。
- Python CLI：`python3 -m unittest docs/skills/jugg-android-dev-loop/tests/test_cmd.py -k Cache` 通过（7/7）。
