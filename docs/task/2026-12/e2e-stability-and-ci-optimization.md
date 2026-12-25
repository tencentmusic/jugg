# Standalone E2E 稳定性修复与 CI 提速优化

> **Purpose**: Fix the intermittent `test_02_ui_layout_dump_locate_inspect_and_tap` failure observed in CI run `51689117636`, close observability gaps on device failures, and systematically reduce standalone E2E flakiness and CI runtime.
> **Decision**: Harden `TapMcpToolAction` shell-input error detection and reduce redundant stability sleep; add device failure diagnostics (`mCurrentFocus` + `logcat`), local Gradle build cache in E2E workspaces, and runner-level `--shard-index/--shard-count` sharding; poll UI state after coordinate `tap`, move deviceless report tests to Tier 1, split `TestCacheReuse` into balanced classes, switch CI emulator to `aosp_atd` with a 2-shard matrix, and broaden PR path triggers.
> **Impact**: Touches `TapMcpToolAction`, `tools/e2e/harness/*`, `tools/e2e/run_e2e.py`, Tier 1/2 E2E suites, `.github/workflows/e2e-standalone.yml`, and `docs/ai/06_e2e_testing.md`.

## 1. 背景与本次失败根因（Run `51689117636`）

- 失败用例：`TestDeployModesAndUi.test_02_ui_layout_dump_locate_inspect_and_tap`（`AssertionError: 'Clicked: Unique MCP Target' != 'Clicked: Resource Tap Target'`）。
- 通过下载 CI 产物中的 `compile_latest.log` 与 `device-tier-2.xml` 已确认：
  - `btn_mcp_resource_target` dp 边界 `[16, 423, 395, 471]`、`density=2.625`，测试发送的像素坐标 `(539, 1173)` 正中按钮中心；`waitTopActivityOnResumeStable` 连续两次确认 `McpTestActivity` 为 `topResumedActivity`。
  - 步骤 6（element mode）走 App 进程内 `ViewTapper.tap` → 主线程同步 `view.performClick()`；步骤 7（coordinate mode）走 `adb shell input tap 539 1173`（耗时 36ms 返回 `OK`），220ms 后测试做**单次无轮询** `view_inspect`，仍读到旧值；同期 ADB 延迟跳升且 1.6s 后模拟器报 `bad color buffer handle 1532`。
- 根因由三处叠加漏洞构成：
  1. `test_02` 对异步 OS 触摸（`View.onTouchEvent(ACTION_UP)` → `post(mPerformClick)`）做单次同步断言，无轮询与重试；
  2. `TapMcpToolAction` 执行 `adb shell input ...` 后完全丢弃输出与错误信号，ddmlib `executeShellCommand` 不抛非零退出码异常，导致错误被静默包装为 `OK`；
  3. CI 使用 `google_apis` 镜像且 `wake_and_unlock()` 发送多余的 `KEYCODE_MENU`（82），同时 `ArtifactCollector` 未采集设备侧 `mCurrentFocus` / `logcat`，导致无法区分弹窗遮挡与异步丢事件。

## 2. 系统性优化方案

### 2.1 `TapMcpToolAction` 生产加固
- 统一经 `execInputCommand` 执行 `input tap` / `input swipe`，记录非空输出并对包含错误信号（`Error`、`Exception`、`SecurityException`、`Killed`、`Failed`、`not found`、`permission`、`Unknown`、`usage:` 等）的输出返回 `INTERNAL_ERROR`（由 `McpAppReadyGuard.executeWithRuntimeObserveRetry` 自动重试）。
- 将 `TOP_ACTIVITY_STABLE_INTERVAL_MS` 从 `1000ms` 降至 `250ms`（保持 2 次连续 `onResume` 采样契约不变，降低每次 `tap` 延迟）。

### 2.2 E2E Harness 可观测性、缓存与分片
- `device.py`：`wake_and_unlock()` 移除 `input keyevent 82`；新增 `capture_diagnostics()` 采集窗口焦点（`mCurrentFocus` / `mFocusedApp`）、顶层 Activity 摘要与最近 `logcat`。
- `artifacts.py` + `case_spec.py`：失败时自动采集绑定设备的 `device_diagnostics.txt`；修复 standalone 下 `build/jugg/log/standlone_cli/compile_latest.log` 路径兜底。
- `workspace.py`：`from_demo_project()` 默认在临时 workspace 的 `gradle.properties` 开启 `org.gradle.caching=true`，跨临时目录复用 Gradle 本地构建缓存。
- `run_e2e.py`：新增 `--shard-index K --shard-count N` 跨机静态分片能力（按类分桶、动态发现不漏新测试），并在汇总日志打印包含 `setUpClass` 的实际墙钟耗时 `wall=...s`。

### 2.3 测试稳定性与分桶均衡
- `test_deploy_modes_and_ui.py`：坐标 `tap` 后增加有界轮询 + 失败前重试一次并记录诊断上下文；`test_03` 启动 `wait-logs` 后校验子进程存活。
- `test_release_sign_and_report.py` → `tier1_no_device/test_report_and_mock_server.py`：将全程无设备交互的 `TestReportAndMockServerE2e` 迁移到 Tier 1。
- `tier1_no_device/test_cache_reuse.py`：将 741s 单体类 `TestCacheReuse` 拆分为均衡的两个子类（`TestCacheReuseWorktreeAndMultiFlavor` 与 `TestCacheReuseBranchSnapshots`），释放 2-worker 并行能力。

### 2.4 CI 工作流优化（`.github/workflows/e2e-standalone.yml`）
- 模拟器镜像从 `google_apis` 切换为无 GMS 的官方无头测试镜像 `aosp_atd`。
- 定时任务（`schedule`）的 Tier 2 模拟器任务拆分为 2-shard matrix 并行（`--shard-index ${{ matrix.shard }} --shard-count 2`），单 job 墙钟大幅缩短并减少长跑 SwiftShader 退化；`workflow_dispatch` 保持单 shard 兼容自定义过滤。
- `pull_request.paths` 补充 `main/src/main/java/com/sickworm/intellij/jugg/project/runtime/**`、`main/src/main/java/com/sickworm/intellij/jugg/compiler/**`、`main/src/main/java/com/sickworm/intellij/jugg/deploy/**`，提前在 PR 拦截缓存与编译回归。

## 3. 验证计划
- L1 单测：`./gradlew :main:test --tests 'com.sickworm.intellij.jugg.ai.mcp.actions.TapMcpToolActionTest'`（先红后绿）。
- Harness 自测：`python3 tools/e2e/run_e2e.py --tier harness --verbose`（覆盖设备诊断采集、Gradle build cache 注入、静态 `--shard-index/--shard-count` 分片、Tier 1/2 发现列表校验）。
- 静态发现校验：`python3 tools/e2e/run_e2e.py --tier 1 --workers 2 --list` 与 `--tier 2 --shard-count 2 --shard-index 0/1 --list`。
- 文档校验：`python3 tools/check_ai_docs.py`。
