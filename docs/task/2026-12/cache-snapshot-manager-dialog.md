# Cache snapshots manager dialog

> **Purpose**: Add `Back up now…` and `Manage…` actions in the Jugg Control Panel `Cache snapshots` settings group, where `Back up now…` manually saves the current baseline (optionally as a protected named snapshot) and `Manage…` opens a modal dialog to inspect all saved compilation cache snapshots across repositories, asynchronously compute their actual disk sizes, open snapshot directories, save the current baseline, and delete unused snapshots safely.
>
> **Decision**: Expose typed metadata-only inventory loading and safe interruptible directory sizing on `CompileCacheSnapshotStore`, bridge them cleanly through `JuggManager` and `JuggControlPanelController` without changing existing constructor signatures, expose a compact `Back up now…` / `Manage…` action row in Settings, and implement `CacheSnapshotManagerDialog` with two-phase async loading (instant metadata list + background per-directory size traversal), `Save current…` (optional protected name), `Open folder`, and confirmed `Delete` backed by `dropSnapshot(id)`. Keep restore automatic rather than adding a manual restore UI button.
>
> **Impact**: `:main` (`CompileCacheSnapshotStore.kt`), `:idea` (`JuggManager.kt`, `JuggControlPanelController.kt`, `JuggControlPanel.kt`, new `CacheSnapshotManagerDialog.kt`), L1/L2 tests (`CompileCacheSnapshotStoreTest.kt`, `JuggControlPanelControllerTest.kt`), and Control Panel Wiki docs (`docs/wiki/guide/control-panel.md` + `docs/wiki/zh/guide/control-panel.md`). No CLI/MCP protocol changes and no `ide_entry` / ClassLoader boundary changes.

---

## 背景与目标

目前 Jugg 控制面板 Settings → `Cache snapshots` 分组仅展示 3 项配置，用户在 IDE 内无法直观查看：
- 当前全局保存了多少份编译缓存快照；
- 每份快照属于哪个仓库、哪个分支/变体；
- 每个快照以及整体实际占用了多少磁盘空间；
- 快速打开快照所在目录、手动保存当前基线快照或删除不需要的快照。

## 设计要点

1. **存储层收口（`:main`）**
   - 在 `CompileCacheSnapshotStore` 新增 `ManagedCacheSnapshot` 与 `ManagedCacheSnapshotInventory`。
   - `loadManagedInventory()`：只读 `index.json` 元数据，不做目录遍历，返回解析后的安全 `snapshotDir`、`pendingCleanupDirs`、当前项目标识与 `projectExists`；若 `index.json` 损坏则不抛未捕获异常，返回 `indexError`。
   - `measureDirectorySizeBytes(dir: File): Long?`：校验路径严格位于 `snapshotsRootDir` 下且无符号链接逃逸，使用 `Files.walkFileTree` 统计普通非符号链接文件字节数，并在遍历中响应线程中断以支持即时取消；目录不存在时返回 `null`。
   - 复用现有 `saveSnapshot(name: String?)` 与 `dropSnapshot(id: String)`，遵守 Global Lock / `in_use` 租约与原子索引更新约束。

2. **IDE 桥接与 UI（`:idea`）**
   - `JuggManager` 暴露薄代理：`loadCacheSnapshotInventory()`、`measureCacheSnapshotDirBytes(dir)`、`saveCacheSnapshot(name)`、`dropCacheSnapshot(id)`。
   - `JuggControlPanelController` 暴露对应 `open fun` 入口与 `manageCacheSnapshots()`，并记录 `USER_ACTION` 审计事件；不改构造函数签名。
   - `JuggControlPanel` 在 `Cache snapshots` 分组底部新增精简动作行（不重复左标题/副标题）：`Back up now…` 与 `Manage…`。
   - `CacheSnapshotManagerDialog`：
     - 两阶段异步加载：打开/刷新后立即在 `Dispatchers.IO` 读元数据渲染列表，随后逐项后台测算目录大小并通过 `SwingUtilities.invokeLater` 增量刷新单行与总占用空间；关闭弹窗通过 `Disposer` 取消协程作用域，`loadGeneration` 丢弃过期回调。
     - 顶部提供汇总（数量、仓库数、总大小/配额、pending cleanup）、关键字过滤、`Save current…`（可选填名称创建受保护命名快照，留空存默认槽位）、`Refresh`、`Open snapshots folder`。
     - 每行提供仓库名与完整路径、分支/commit/命名标签、模块与变体、更新时间、异步大小、`Open folder`（`RevealFileAction.openDirectory`）、`Delete`（`CommonConfirmDialog` 二次确认后异步调用 `dropSnapshot`）。

## 变更文件清单

- 修改：`main/src/main/java/com/sickworm/intellij/jugg/project/runtime/CompileCacheSnapshotStore.kt`
- 修改：`idea/src/main/java/com/sickworm/intellij/jugg/JuggManager.kt`
- 修改：`idea/src/main/java/com/sickworm/intellij/jugg/ide/ui/JuggControlPanelController.kt`
- 修改：`idea/src/main/java/com/sickworm/intellij/jugg/ide/ui/JuggControlPanel.kt`
- 新增：`idea/src/main/java/com/sickworm/intellij/jugg/ide/ui/CacheSnapshotManagerDialog.kt`
- 测试：`main/src/test/java/com/sickworm/intellij/jugg/project/runtime/CompileCacheSnapshotStoreTest.kt`
- 测试：`idea/src/test/java/com/sickworm/intellij/jugg/ide/ui/JuggControlPanelControllerTest.kt`
- 文档：`docs/wiki/guide/control-panel.md`、`docs/wiki/zh/guide/control-panel.md`

## 验证计划

- L1：`./gradlew :main:test --tests 'com.sickworm.intellij.jugg.project.runtime.CompileCacheSnapshotStoreTest'`
- L2：`./gradlew :idea:test --tests 'com.sickworm.intellij.jugg.ide.ui.JuggControlPanelControllerTest'`
- 编译：`./gradlew :idea:compileKotlin`
- 文档：校验 Wiki 与 AI docs 一致性
