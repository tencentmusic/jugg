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
- 多 worker 并行调度优化与设备池分发，独立 Gradle 转发任务（`:cmd_line:e2eHarness`、`:cmd_line:e2eTier1`、`:cmd_line:e2eTier2`、`:cmd_line:e2eTier3`、`:cmd_line:e2eAll`，不挂入默认 `:cmd_line:test`）。
- 新增 `.github/workflows/e2e-standalone.yml`（PR 跑 Harness + Tier 1、夜间跑 Tier 1 + 模拟器 Tier 2、`workflow_dispatch` 按需跑指定 Tier/Mode/Workers/Suite/Filter，自动上传 JUnit XML 和失败现场）。
- 同步更新 `docs/ai/06_e2e_testing.md`、`tools/README.md`，并标注旧 `tools/mcp_e2e.sh` / `tools/mcp_viewhierarchy_e2e.sh` 迁移说明。
- 验收门禁：完整复跑验证绿灯，CI workflow 语法与文档路径一致。

---

## 3. 最终落地总结

四期已全部实施完成，形成零第三方依赖（Python 3.7+ 标准库）的独立 CLI 实进程 E2E 测试套件：

### 3.1 目录结构与核心能力
- **主入口**：`tools/e2e/run_e2e.py`（支持 `--tier`、`--suite`、`--filter`、`--list`、`--mode dist|bundle`、`--rebuild`、`--workers`、`--serial`、`--junit-xml`、`--artifacts-dir`、`--keep-artifacts`、`--verbose`）。
- **Harness 底座**（`tools/e2e/harness/`）：`context.py`（进程安全端口池分配与上下文）、`worker.py`（`--config` 隔离 worker 与进程租约检查）、`workspace.py`（git worktree/副本与保留基线缓存的源码还原）、`jugg_client.py`、`run_config.py`、`artifacts.py`、`case_spec.py`、`device.py`（ADB/AVD 编排与设备真值断言）、`mock_server.py`（本地 multipart `report` 接收服务）。
- **测试分层**（Phase 4 终态共 104 个用例：Harness 29 + E2E 75）：
  - `tools/e2e/tests/test_harness.py`：Harness 单测、设备池并行调度 / `--list` / worker 故障兜底单测与隔离实进程 smoke（29 用例）。
  - `tools/e2e/suites/tier1_no_device/`：Bundle 安装校验、生命周期与路由、Settings 全矩阵、文件变更检测、编译与 CLI 契约（27 用例，无设备依赖）。
  - `tools/e2e/suites/tier2_device_core/`：单模拟器基线复用下的全类型增量部署、部署模式与 UI/Log 命令、`instrument`（app + library backfill）、Release/Minify、自定义签名脚本与 `report`（25 用例）。
  - `tools/e2e/suites/tier3_extended/`：特殊夹具（空格/Unicode 路径、`-PjuggFlavorFixture`、`-PjuggNativeFixture`）、双模拟器串口隔离与多目标部署、Kotlin/AGP 多版本回归、Agent Hooks 隔离、远程编译、故障注入与 `JUGG_DAEMON_IDLE_TIMEOUT_MS` / `JUGG_DAEMON_IDLE_RECHECK_MS` 空闲退出（23 用例）。

### 3.2 设备池感知并行分片规则
`run_e2e.py` 在 `--workers N`（`N > 1`）时按测试类粒度（保留类级 Gradle 基线）分 3 个顺序阶段执行，并将各阶段所有 worker 的结果合并为单一 JUnit XML：
1. **`no_device` 泳道**（`tools.e2e.tests.*`、`tier1_no_device.*`、`tier3_extended.test_fault_injection_and_idle`、`tier3_extended.test_hooks_and_remote`、`tier3_extended.test_kotlin_agp_versions`）：自由并行，并发度上限 `min(workers, class_count)`。
2. **`single_device` 泳道**（`tier2_device_core.*`、`tier3_extended.test_special_fixtures`）：仅跨不同 `--serial` 并行，并发度上限 `min(workers, max(1, len(serials)), class_count)`，每个 worker 分配互斥的单个 `--serial`，避免多个 worker 争抢同一模拟器。
3. **`exclusive_multi_device` 泳道**（`tier3_extended.test_multi_device`）：始终在最后独占单 worker 顺序执行，接收完整 `--serial` 列表。

### 3.3 常用 CLI 与 Gradle 调用示例

```bash
# 1. 直接通过 Python 运行
python3 tools/e2e/run_e2e.py --tier harness --verbose
python3 tools/e2e/run_e2e.py --tier 1 --workers 2 --junit-xml /tmp/jugg-tier1.xml --verbose
python3 tools/e2e/run_e2e.py --tier 2 --serial emulator-5554 --verbose
python3 tools/e2e/run_e2e.py --tier 2 --workers 2 --serial emulator-5554,emulator-5556
python3 tools/e2e/run_e2e.py --tier 3 --suite test_fault_injection_and_idle --verbose
python3 tools/e2e/run_e2e.py --tier all --workers 2 --serial emulator-5554,emulator-5556 --rebuild

# 2. 通过独立 Gradle 转发任务运行（位于 verification 组，不挂入 :cmd_line:test / check）
./gradlew :cmd_line:e2eHarness
./gradlew :cmd_line:e2eTier1 -Pe2eWorkers=2 -Pe2eVerbose
./gradlew :cmd_line:e2eTier2 -Pe2eSerial=emulator-5554
./gradlew :cmd_line:e2eTier3 -Pe2eSuite=test_hooks_and_remote,test_fault_injection_and_idle -Pe2eWorkers=2
./gradlew :cmd_line:e2eAll -Pe2eWorkers=2 -Pe2eSerial=emulator-5554,emulator-5556 -Pe2eMode=dist
```

默认 JUnit XML 输出到 `cmd_line/build/test-results/e2e/<taskName>.xml`，可通过 `-Pe2eJunitXml` 覆盖。

### 3.4 CI 接入（`.github/workflows/e2e-standalone.yml`）
- **PR 触发**（改动涉及 `.github/workflows/e2e-standalone.yml`、`tools/e2e/**`、`cmd_line/**`、`docs/skills/jugg-android-dev-loop/**`、`docs/skills/hooks/**`、`main/.../ai/mcp/**`）：自动构建并运行 `harness` + `tier 1`（`--workers 2`，无需模拟器）。
- **夜间定时触发**（`0 20 * * *`）：运行 `tier 1`（`--workers 2`）+ Linux KVM Android 模拟器上的 `tier 2`。
- **手动触发**（`workflow_dispatch`）：支持按需指定 `tier`（`1`/`2`/`3`/`all`/`harness`）、`mode`（`dist`/`bundle`）、`workers`、`suite`、`filter`。
- 始终上传 JUnit XML 报告 artifact（`if: always()`），失败时自动上传诊断现场目录（`if: failure()`）。
