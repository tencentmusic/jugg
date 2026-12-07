# Standalone CLI 完整 E2E 测试套件实施方案

> **Abstract**
> - **Purpose**: Build an automated, isolated, scalable real-process E2E test suite under `tools/e2e/` covering Jugg's Standalone CLI capabilities (all 21 MCP tools / 19 CLI subcommands) without interfering with a developer's daily Android Studio or `~/.jugg` daemon.
> - **Decision**: Implement a structured Python standard-library `unittest` test suite under `tools/e2e/` driven by `run_e2e.py`, using `jugg.py --config` isolation, `git worktree` / git-backed project copies, baseline bucketing, declarative incremental Case Specs, device/AVD orchestration, and independent Gradle forwarding tasks (`:cmd_line:e2eTier1`, `:cmd_line:e2eTier2`, `:cmd_line:e2eAll`) rather than coupling E2E into default JVM unit tests.
> - **Impact**: Delivers 4 phased milestones (Harness + Tier 1 no-device suite, Tier 2 single-emulator core suite with demo runtime probe, Tier 3 extended fixtures/multi-device/hooks/faults/remote suite, and Phase 4 parallel sharding + CI workflow + documentation sync), each verified, code-reviewed, and committed cleanly.

---

## 1. 目标与边界

- **入口位置**：`tools/e2e/`，基于 Python 3.7+ 标准库 `unittest`（零第三方 pip 依赖，兼容后续无缝切入 `pytest`）。
- **隔离契约**：遵循 `docs/ai/06_e2e_testing.md`，每个 worker 拥有独立 `juggRootDir`、`portRange`、`processLeaseDir`、`cacheDir` 及独立工程副本，测试退出时一律通过 `jugg --config <cfg> stop` 清理隔离 daemon。
- **不覆盖范围**（归属其他测试层）：
  - IDE 独有路径（Run/Debug 按钮、Java Debugger attach、Control Panel UI、Sync listener、AndroidTest SM Test Runner UI、AS 兼容层、`customApkInstallScript`）归 `IdeE2eServer` 轻量 IDE E2E。
  - 两阶段 CI 命令（`CmdLine buildGradleBase/buildIncrementalApk`）沿用 `cmd_line/src/test/python/` 与 `CmdLineTest`。

---

## 2. 四期实施排期

### Phase 1：Harness 底座 + Tier 1 无设备快测闭环
- `tools/e2e/run_e2e.py`（支持 `--tier`、`--suite`、`--filter`、`--mode dist|bundle`、`--rebuild`、`--workers`、`--junit-xml`）。
- `tools/e2e/harness/`：`context.py`、`worker.py`、`workspace.py`、`jugg_client.py`、`run_config.py`、`artifacts.py`、`case_spec.py`，及 `tools/e2e/tests/test_harness.py`（Harness 单测与隔离 smoke）。
- `tools/e2e/suites/tier1_no_device/`：安装与 Bundle 校验、生命周期与路由（多工程/嵌套工程/子目录/并发启动/`stop`）、全局 `settings` 全矩阵、文件变更（WatchService + Git 补偿）与 `compile`/无设备 `gradle-build`、CLI 输出契约与 `--if-compiling`/Ctrl-C/锁并发。
- 验收门禁：`python3 tools/e2e/run_e2e.py --tier 1` 全绿，零孤儿 daemon，零污染 `~/.jugg`。

### Phase 2：设备编排 + Demo 运行时探针 + Tier 2 单模拟器主链路
- `tools/e2e/harness/device.py`（ADB、AVD 自动启动/等待就绪/解锁、PID/logcat/UI 断言）与 `harness/mock_server.py`（本地 `http.server` 承接 `report` 上传与 `serverUrl`）。
- `android_demo_project` 轻量运行时探针页面/标记：集中输出 Java/Kotlin、资源/assets、constref、DataBinding、Compose 资源及内存/持久化双计数器。
- `tools/e2e/suites/tier2_device_core/`：Baseline 复用下的全类型增量 `deploy`、`compile` vs `deploy`、卸载自动重装、语法错误恢复、删除边界、资源/Manifest/DataBinding/Compose/KSP/APT、`--always-restart-app`、`restart`、`clean-reinstall`、降级自动重装、Quick deploy、部署失败 fallback、全套 UI/log 命令、`instrument`（app + library backfill）、Release/Minify、自定义签名脚本（及断言自定义安装脚本在 standalone 报错）、`report`。
- 验收门禁：`python3 tools/e2e/run_e2e.py --tier 2` 全绿，所有部署用例均具备设备侧真值断言。

### Phase 3：扩展矩阵（特殊夹具 / 双设备 / 多版本 / Hooks / 远程 / 故障注入）
- 按 Gradle property 开关补齐 Native C++/SO 夹具、Product Flavor 夹具及含空格/中文特殊路径夹具。
- `tools/e2e/suites/tier3_extended/`：双模拟器（`--serial` 隔离、无 serial 多目标、`MULTIPLE_DEVICE`）、多 Kotlin/AGP 版本回归、Agent Hooks 隔离 E2E（补充 hooks 对 `JUGG_CONFIG` / 隔离 env 支持）、`remote-command` 与远程构建（条件跳过）、P2 故障注入与可配置 daemon 空闲超时退出（`JUGG_DAEMON_IDLE_TIMEOUT_MS`）。
- 验收门禁：Tier 3 各子套件可独立或全量运行，条件缺失项准确 `SKIP`。

### Phase 4：并行分片、Gradle 入口、CI 接入与文档收口
- 多 worker 并行调度优化与设备池分发，独立 Gradle 转发任务（`:cmd_line:e2eTier1`、`:cmd_line:e2eTier2`、`:cmd_line:e2eAll`，不挂入默认 `:cmd_line:test`）。
- 新增 `.github/workflows/e2e-standalone.yml`（PR 跑 Tier 1、手动/夜间跑 Tier 2，自动上传 JUnit XML 和失败现场）。
- 同步更新 `docs/ai/06_e2e_testing.md`、`tools/README.md`，并标注旧 `tools/mcp_e2e.sh` / `tools/mcp_viewhierarchy_e2e.sh` 迁移说明。
- 验收门禁：完整复跑验证绿灯，CI workflow 语法与文档路径一致。
