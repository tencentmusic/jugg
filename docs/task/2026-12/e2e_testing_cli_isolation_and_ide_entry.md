# E2E 测试架构：CLI 隔离配置与 IDE 轻量调用入口

> **Abstract**
> - **Purpose**: Enable isolated, parallelizable real-process E2E testing for Jugg across both CLI/Standalone suites (scaling from 1 to 1,000+ cases) and IDE-only paths without interfering with a developer's daily Android Studio or `~/.jugg` daemon.
> - **Decision**: Split E2E into two complementary layers—(1) CLI isolated E2E via `--config` / `JUGG_CONFIG` paired with JVM root, lease, and MCP port-range overrides (`JuggGlobalPathManager`, `McpLocalServer`, `JuggDaemon --stop-all`), and (2) an opt-in loopback IDE entry (`IdeE2eServer` `POST /invoke` gated by `-Djugg.ide.e2e.port` / `JUGG_IDE_E2E_PORT`) with one-shot `CommonConfirmDialog` short-circuiting.
> - **Impact**: Standalone and CLI E2E workers can run completely isolated in parallel on disjoint roots, lease dirs, port ranges, and devices; IDE-only flows (Run/Debug, debugger attach, Control Panel, Sync, AS compat) can be automated with minimal plugin surface and zero default runtime overhead; maintainer knowledge is codified in `docs/ai/06_e2e_testing.md`.

---

## 1. 背景与分层定位

既有 JVM L3 `MockJugg` 测试（如 `TopLevelFlowTest`）擅长做快速编排回归，但无法覆盖真实进程边界（独立守护进程、真实 MCP 通信、CLI 发现与启停、多 worker 并发、真实 IDE Run/Debug 与 UI 交互）。同时，若直接用默认全局目录（`~/.jugg`、`~/.jugg-instances`）与默认 MCP 端口段（`12320..12329`）跑真实 E2E，会与开发机上正在运行的 Android Studio 和日常 daemon 冲突。

因此将真实进程 E2E 明确拆为两层，与现有 JVM L3 形成互补：

| 层级 | 入口 | 覆盖范围 | 设计取舍 |
|---|---|---|---|
| **CLI 隔离 E2E** | `jugg.py --config <json>`（或 `JUGG_CONFIG`）→ 隔离 `JuggDaemon` → 真实 Gradle / ADB / 设备 | 1 至 1,000+ 黑盒用例：全量与增量编译、资源/Manifest/DataBinding/Compose/混淆/constref/APT/KSP、部署/重启/重装、UI/日志验证、设置、异常恢复 | 默认主力层：无 IDE 启动开销，可按 worker 横向分片并行 |
| **IDE 轻量 E2E** | 隔离测试版 Android Studio + `IdeE2eServer`（`POST /invoke`）+ 隔离 `/jugg-mcp` | 仅 IDE 独有路径：Run/Debug 按钮触发、Java Debugger 挂载、Control Panel 状态与操作、Gradle Sync 监听、AndroidTest gutter / SM Test Runner UI（及仅限 IDEA 的 MCP 工具）、AS 版本适配层 | 最小侵入：默认完全关闭，仅在显式配置端口时开启 loopback 服务 |
| **JVM L3 Flow** | `idea/src/test/.../manager/*FlowTest` | PR 级进程内编译→部署核心链路回归 | 保持现有 `06_testing.md` 规范，不重复造轮子 |

## 2. 核心设计方案

### 2.1 JVM 侧路径、租约与端口隔离

1. **全局根目录与进程租约（`JuggGlobalPathManager`）**
   - `resolveRootDir()` 优先级：`-Djugg.root.dir` > `JUGG_ROOT_DIR` 环境变量 > `~/.juggdir` > `~/.jugg`（不可写时回退 `${java.io.tmpdir}/jugg-<user>`）。
   - `resolveProcessLeaseDir()` 优先级：`-Djugg.process.lease.dir` > `JUGG_PROCESS_LEASE_DIR` > 若显式设置了 `JUGG_ROOT_DIR` 则派生 `<resolvedRootDir>/instances`，否则保持 `~/.jugg-instances`。
   - **关键约束**：生产环境的 `jugg-standalone` 启动脚本始终传递 `-Djugg.root.dir=<installedRoot>` 且不设 `JUGG_ROOT_DIR`，因此必须保持「仅传 `-Djugg.root.dir` 时仍共享 `~/.jugg-instances`」，确保 IDEA 与 standalone 之间以及 `~/.juggdir` 目录迁移后仍可互相发现租约与正确执行 `stop`。隔离测试的 IDE 进程若通过 `-Djugg.root.dir` 指定测试根目录，需同时显式传入 `-Djugg.process.lease.dir`。
2. **MCP 端口范围（`McpLocalServer`）**
   - `resolvePortRange()` 优先级：`-Djugg.mcp.port.range` > `JUGG_MCP_PORT_RANGE` > 默认 `12320..12329`。
   - 支持单端口 `<port>` 或区间 `<start>-<end>`（`1..65535` 且 `start <= end`）；格式非法时直接抛出 `IllegalArgumentException`（fail-fast，不静默回退到默认端口段以防误连开发机 IDE）。

### 2.2 Standalone 快速迭代路径与安装版路径

- **快速路径（`:cmd_line:installDist`）**：`cmd_line/build/install/cmd_line/bin/jugg-standalone(.bat)` 直接拉起 `JuggDaemonKt`。`JuggDaemon.kt` 新增原生 `--stop-all` 处理（调用 `JuggProcessLease.stopStandaloneProcesses()`），省去打包与安装 Bundle 的等待，适合高频 E2E 迭代。
- **安装版路径（`StandaloneRuntimeInstaller` + `StandaloneBootstrap`）**：安装生成的 `jugg-standalone(.bat/.cmd)` 在运行期优先读取 `JUGG_ROOT_DIR` 并以 `-Djugg.root.dir` 透传给 `StandaloneBootstrap`，未设置时回退到安装根目录；`StandaloneBootstrap` 通过 `JuggGlobalPathManager.processLeaseDir` 执行同根隔离停服。用于验证打包、安装器及 `StandaloneBootstrap` 自身行为。

### 2.3 CLI 隔离配置（`--config` / `JUGG_CONFIG`）

- 在 `docs/skills/jugg-android-dev-loop/scripts/jugg.py` 中增加全局参数 `--config <path>`（支持 `--config=<path>`），优先级高于环境变量 `JUGG_CONFIG`。
- `jugglib.py`（`CliConfig` / `load_config`）严格校验 6 个白名单字段（未知字段直接报错），相对路径相对配置文件目录解析：
  - `juggRootDir`：覆盖 `jugg_paths.global_root()`、启动锁 `<juggRootDir>/locks/standalone.launch.lock` 及日志目录，并向子进程注入 `JUGG_ROOT_DIR`。
  - `portRange`：接受整数、`"start-end"` 字符串或 `[start, end]` 二元数组，限制 CLI 端口探测范围并向子进程注入 `JUGG_MCP_PORT_RANGE`。
  - `cacheDir`：省略且设置 `juggRootDir` 时自动派生为 `<juggRootDir>/cache`，隔离端口缓存与无项目启动日志。
  - `launcher`：指定 standalone 启动器路径，用于拉起 daemon 及 `jugg stop`。
  - `runtime`：默认 `"idea"` 或 `"standalone"`（命令行显式 `--runtime` 仍优先）。
  - `processLeaseDir`：省略且设置 `juggRootDir` 时自动派生为 `<juggRootDir>/instances`，向子进程注入 `JUGG_PROCESS_LEASE_DIR`。
- 已加载的 `CliConfig` 优先级高于宿主环境中的 `JUGG_*` 变量，且通过 `_standalone_subprocess_env()` 仅注入给子进程（启动 daemon 与 `cmd_stop.py`），不污染父进程 `os.environ`。

### 2.4 IDE 轻量 E2E 入口（`IdeE2eServer`）

- **开启门禁与生命周期**：仅在设置 `-Djugg.ide.e2e.port`（优先）或 `JUGG_IDE_E2E_PORT`（有效端口 `1..65535`）时启动，仅监听 `127.0.0.1`。由 `JuggManager` 初始化时调用 `IdeE2eServer.register(project, this, controlPanelController)` 延迟启动，在最后一个打开项目 `dispose()` 调用 `unregister(project)` 时自动停服并清理状态。
- **统一协议 `POST /invoke`**：
  - 请求体：`projectDir`（单项目打开时可省略）、`target`（`panel` / `manager` / `action` / `run` / 任意 `<FQCN>`）、`method`（支持点号链式属性/方法遍历，如 `model.snapshot`）、`args`（JSON 数组，自动转换基础类型、`File`、`Enum`、`List`/`Set`、`JsonElement`、`Any`）、`edt`（默认 `true`，切到 EDT 执行）、`dialogResult`（可选 `ConfirmResult` 枚举名）。
  - 响应体：成功 `200 {"ok": true, "result": ...}`；非法入参 `400`；非 POST `405`；调用异常 `500 {"ok": false, "error": "...", "stack": "..."}`。
- **弹窗短路边界**：`dialogResult` 写入进程级单槽 `AtomicReference`，由 `CommonConfirmDialog.showAndGetOrCancel()` 消费一次并在 `finally` 中无条件清空。仅覆盖走 `CommonConfirmDialog` 的同步确认弹窗，不拦截 `Messages.*`、自定义 `DialogWrapper`（如 `RemoteCommandDialog`、`AskAiDialog`、`FileChangeManagerDialog`）或 `/invoke` 返回后才在后台线程弹出的异步弹窗；短路时不会触发 checkbox 回调。
- **推荐工作流**：`./gradlew :idea:buildPlugin` → 安装到独立配置目录的测试版 AS（配 `-Djugg.ide.e2e.port` + `-Djugg.root.dir` + `-Djugg.process.lease.dir` + `-Djugg.mcp.port.range`）→ 重启并打开工程 → 用 `POST /invoke` 触发 IDE 专属操作，配合同端口段的 `jugg --config` 或 `/jugg-mcp` 验证状态与运行结果。

## 3. 规模化（1,000+ 用例）执行约束

- **项目目录隔离**：按 worker/测试组使用独立拷贝或 `git worktree`，避免多个测试竞争同一工程的 `build/jugg/`（编译上下文、部署缓存与 `runtime.lock`）。
- **Baseline 复用**：每个测试夹具/变体执行一次 `gradle-build` 建立 baseline 后，复用该 baseline 连续跑增量修改→编译/部署→断言→还原用例，避免逐例全量 Gradle。
- **Worker 分片**：每个并行 worker 分配互不重叠的 `juggRootDir` 与 `portRange`；涉及真机/模拟器时，每台设备独占归属一个 worker，通过 `--serial`（或 worker 级 `ANDROID_SERIAL`）定向执行。
- **临时目录文件变更感知**：Standalone 依赖 `WatchServiceFileChangeMonitor`（200ms 去抖）以及（当存在 `.git` 时）`GitFileChangesDetector`。无 `.git` 的纯拷贝目录在 daemon 重启后没有 Git 对账兜底，需保证在 daemon 初始化完成后修改文件，或使用 `git worktree` / 本地 `git init`。
- **收尾清理**：每个 worker 结束时必须调用 `jugg --config <cfg> stop`，仅停止当前隔离根目录下的 daemon。

## 4. 变更文件与验证归属

### 4.1 代码与测试文件

- JVM 隔离：`main/.../project/runtime/JuggGlobalPathManager.kt`、`main/.../ai/mcp/McpLocalServer.kt`
  - 回归归属：`JuggGlobalPathManagerTest`、`McpLocalServerTest`
- Standalone 隔离与停服：`cmd_line/.../cmdline/standalone/JuggDaemon.kt`、`StandaloneRuntimeInstaller.kt`、`StandaloneBootstrap.java`
  - 回归归属：`StandaloneRuntimeTest`、`StandaloneRuntimeInstallerTest`
- CLI 隔离配置：`docs/skills/jugg-android-dev-loop/scripts/jugg.py`、`py/jugglib.py`、`py/jugg_paths.py`、`py/cmd/cmd_stop.py`
  - 回归归属：`docs/skills/jugg-android-dev-loop/tests/test_cli_config.py`、`test_jugg_paths.py`
- IDE 轻量 E2E：`idea/.../ide/e2e/IdeE2eServer.kt`、`idea/.../JuggManager.kt`、`idea/.../ide/ui/CommonConfirmDialog.kt`
  - 回归归属：`idea/src/test/java/com/sickworm/intellij/jugg/ide/e2e/IdeE2eServerTest.kt`

### 4.2 维护者文档同步

- 新增专题：`docs/ai/06_e2e_testing.md`
- 索引与映射同步：`docs/ai/99_index.md`、`docs/ai/98_code_map.md`、`docs/ai/06_testing.md`、`docs/ai/08_cli_tools_list.md`
