# E2E Testing Architecture and Isolation

> Last verified: 2026-12-08
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Purpose and Testing Division

This document defines the architecture, isolation contracts, and operating workflows for real-process end-to-end (E2E) testing in Jugg: CLI-driven isolated standalone E2E and IDE-hosted lightweight E2E (`IdeE2eServer`). Verification policy, test-value gating, and JVM L0–L3 rules remain in `06_testing.md`; public CLI subcommands remain in `08_cli_tools_list.md`.

| Layer | Runner / Entry | Primary Scope | When to Use |
|---|---|---|---|
| **CLI Isolated E2E** | `jugg.py --config <json>` (or `JUGG_CONFIG`) → isolated standalone `JuggDaemon` → real Gradle / ADB / device (`tools/e2e/suites/`) | Scalable black-box L3 suites (1 to 1,000+ cases): full & incremental compile, resource/manifest/DataBinding/KMP Compose/Hilt/split APKs/obfuscation/constref/APT/KSP, Git history recovery, instrumentation, deploy/restart/clean-reinstall, UI/log verification (`layout-dump`, `tap`, `wait-logs`), settings, crash/recovery | Default L3 owner for any behavior shared with Standalone Runtime; zero IDE startup overhead and safe parallel sharding |
| **IDE Lightweight E2E** | Isolated Android Studio + `IdeE2eServer` (`POST /invoke`) + isolated MCP `/jugg-mcp` (`tools/e2e/ide/`) | IDE-only L3 boundaries: Run/Debug toolbar execution (`JuggRunConfiguration` / `JuggDebugProgramRunner`), Java debugger attach, Control Panel UI/actions/dialogs, Gradle Sync listener, AndroidTest gutter/SM Test Runner UI (plus any IDEA-only MCP tools), AS version adapters (`deploy_compat/*`) | Only for paths that cannot execute without an IntelliJ/Android Studio host |

## 2. Core Source Index

| Class / File | Path | Responsibility |
|---|---|---|
| `jugg.py` | `docs/skills/jugg-android-dev-loop/scripts/jugg.py` | Parses global `--config` / `JUGG_CONFIG`, loads `CliConfig`, applies `config.runtime` fallback |
| `jugglib.py` (`CliConfig`, `load_config`) | `docs/skills/jugg-android-dev-loop/scripts/py/jugglib.py` | Strict config validation, derived cache/lease paths, custom port-range discovery, isolated subprocess env injection |
| `jugg_paths.py` | `docs/skills/jugg-android-dev-loop/scripts/py/jugg_paths.py` | In-process `global_root` override and `JUGG_ROOT_DIR` resolution shared by CLI and hooks |
| `cmd_stop.py` | `docs/skills/jugg-android-dev-loop/scripts/py/cmd/cmd_stop.py` | Invokes configured launcher `--stop-all` with isolated subprocess env |
| `JuggGlobalPathManager` | `main/.../project/runtime/JuggGlobalPathManager.kt` | Resolves JVM `rootDir` and `processLeaseDir` with property/env precedence |
| `JuggProcessLease` | `main/.../project/runtime/JuggProcessLease.kt` | Per-process `.lock` leases and cross-platform `stopStandaloneProcesses()` discovery |
| `McpLocalServer` | `main/.../ai/mcp/McpLocalServer.kt` | Loopback MCP HTTP server (`/jugg-mcp`); binds first free port in configured `jugg.mcp.port.range` / `JUGG_MCP_PORT_RANGE` |
| `JuggDaemon` | `cmd_line/.../cmdline/standalone/JuggDaemon.kt` | Direct standalone daemon entry (`:cmd_line:installDist`); supports `--project-dir`, `--stop-all`, and configurable idle shutdown (`JUGG_DAEMON_IDLE_TIMEOUT_MS` / `JUGG_DAEMON_IDLE_RECHECK_MS`) |
| `StandaloneRuntimeInstaller`, `StandaloneBootstrap` | `cmd_line/.../cmdline/standalone/StandaloneRuntimeInstaller.kt`, `cmd_line/standalone_bootstrap/.../StandaloneBootstrap.java` | Generates production launcher honoring `JUGG_ROOT_DIR`, installs content-addressed bundle, handles `--stop-all` / `--verify` |
| `run_e2e.py`, `tools/e2e/harness/` | `tools/e2e/run_e2e.py`, `tools/e2e/harness/{context,worker,workspace,jugg_client,device,mock_server}.py` | Python 3.7+ stdlib standalone E2E runner, device-pool-aware lane sharding, JUnit XML merging, isolated workers, ADB/AVD orchestration, and local mock report server |
| `IdeE2eServer` | `idea/.../ide/e2e/IdeE2eServer.kt` | Opt-in loopback HTTP server (`POST /invoke`) registered/unregistered by `JuggManager` |
| `CommonConfirmDialog` | `idea/.../ide/ui/CommonConfirmDialog.kt` | Consumes one-shot `IdeE2eServer.consumeDialogResult()` to short-circuit confirmation modals |

Test owners: `docs/skills/jugg-android-dev-loop/tests/test_cli_config.py`, `tools/e2e/tests/test_harness.py`, `JuggGlobalPathManagerTest`, `JuggProcessLeaseTest`, `McpLocalServerTest`, `JuggDaemonStopAllTest`, `StandaloneBootstrapTest`, `StandaloneRuntimeInstallerTest`, `IdeE2eServerTest`.

## 3. CLI Isolated E2E (`--config` / `JUGG_CONFIG`)

### 3.1 Isolation Contract and JSON Schema

Pass `--config <path>` (takes precedence over `JUGG_CONFIG` env var) to `jugg.py`. Relative paths inside the JSON resolve against the config file's parent directory; unknown keys are rejected.

| Key | Type | Default / Derived Value | Effect |
|---|---|---|---|
| `juggRootDir` | string path | `~/.juggdir` / `~/.jugg` | Sets CLI `global_root`, launch lock `<juggRootDir>/locks/standalone.launch.lock`, logs, and passes `JUGG_ROOT_DIR` to child processes |
| `portRange` | `int`, `"start-end"`, or `[start, end]` | `12320..12329` | Scopes CLI port scanning and passes `JUGG_MCP_PORT_RANGE=start-end` to standalone daemon |
| `cacheDir` | string path | `<juggRootDir>/cache` when `juggRootDir` is set | Isolates CLI port cache (`<cacheDir>/port`) and no-project startup log |
| `launcher` | string path | `<juggRootDir>/standalone/bin/jugg-standalone(.bat)` | Overrides standalone executable for launch and `jugg stop` |
| `runtime` | `"idea"` \| `"standalone"` | auto | Default `--runtime` when CLI flag `--runtime` is omitted |
| `processLeaseDir` | string path | `<juggRootDir>/instances` when `juggRootDir` is set | Passes `JUGG_PROCESS_LEASE_DIR` to standalone daemon and `--stop-all` |

Loaded `CliConfig` fields override ambient environment variables (`JUGG_ROOT_DIR`, `JUGG_MCP_PORT_RANGE`, `JUGG_CACHE_DIR`, `JUGG_PORT_CACHE`, `JUGG_STANDALONE_LAUNCHER`, `JUGG_STANDALONE_LAUNCH_LOCK`). Subprocess overrides are injected per child via `_standalone_subprocess_env()` without mutating parent `os.environ`.

```text
jugg.py --config worker.json <subcommand>
  -> jugglib.load_config() validates allowlist & derives cacheDir / processLeaseDir
  -> discover_runtime_endpoints() probes ONLY configured portRange
  -> if no daemon: acquire <juggRootDir>/locks/standalone.launch.lock
     -> spawn launcher with JUGG_ROOT_DIR, JUGG_MCP_PORT_RANGE, JUGG_PROCESS_LEASE_DIR
     -> JuggDaemon acquires lease in processLeaseDir & binds McpLocalServer in portRange
  -> teardown: jugg --config worker.json stop -> launcher --stop-all (stops only this root)
```

### 3.2 Fast Path vs Installed Bundle Path

- **Fast iteration path (recommended for most E2E suites)**: run `./gradlew :cmd_line:installDist` and point `launcher` to `cmd_line/build/install/cmd_line/bin/jugg-standalone` (`.bat` on Windows). This script invokes `JuggDaemonKt` directly, handles `--stop-all` via `JuggProcessLease.stopStandaloneProcesses()`, and skips bundle zipping and manifest verification.
- **Installed bundle path**: run `:cmd_line:standaloneBundle` and install into an isolated `juggRootDir` via `StandaloneRuntimeInstaller`, then omit `launcher` (or point to `<juggRootDir>/standalone/bin/jugg-standalone`). Use this path when verifying bundle layout, `StandaloneBootstrap` manifest loading/verification, or installer daemon-stop behavior.

### 3.3 Scaling to 1,000+ Cases

- **Project workspace isolation**: clone, copy, or create a `git worktree` per worker/suite so `<projectDir>/build/jugg/` (`compile_context.db`, `deploy_cache.db`, `runtime.lock`) is never shared concurrently.
- **Baseline reuse**: establish one `gradle-build` baseline per fixture/variant and group compatible incremental cases (edit → `compile`/`deploy` → assert → restore source) on that baseline instead of running full Gradle per test.
- **Worker sharding**: assign each parallel worker a disjoint `juggRootDir` and disjoint `portRange` (e.g., `13320-13329`, `13330-13339`) in its own `--config` file. For device-bound tests, assign one emulator/device per worker via `--serial <adbSerial>` (or per-worker `ANDROID_SERIAL`).
- **Change detection in temporary directories**: Standalone uses `WatchServiceFileChangeMonitor` (200 ms debounce) plus `GitFileChangesDetector` when `.git` is present. Plain copied directories without `.git` have no Git fallback across daemon restarts—ensure the daemon is running and initialized before mutating files, or initialize a local git repo / worktree for deterministic reconciliation.
- **Teardown**: always execute `jugg --config <worker.json> stop` after each worker finishes so isolated daemons exit cleanly without affecting the user's daily IDE or `~/.jugg` daemon.

### 3.4 Standalone CLI E2E Suite (`tools/e2e/`)

`tools/e2e/run_e2e.py` is the Python 3.7+ stdlib runner for standalone E2E suites (`tools/e2e/suites/`) and harness self-tests (`tools/e2e/tests/`).

| Tier (`--tier`) | Directory | Scope |
|---|---|---|
| `harness` | `tools/e2e/tests/` | Unit tests for port allocation, run config, workspace restore, device parsers, mock server, lane sharding, and real-process isolation smoke |
| `1` | `tools/e2e/suites/tier1_no_device/` | Bundle install/verify, daemon lifecycle and routing, settings matrix, file-change detection, compile/CLI contracts (no emulator required) |
| `2` | `tools/e2e/suites/tier2_device_core/` | Single-device baseline and incremental deploy (including DataBinding and snapshot verification), Git history recovery across restarts/force-stops (`test_git_recovery_flow.py`), UI/log commands, instrumentation (`test_instrument.py`), release/minify, custom signing script, and `report` |
| `3` | `tools/e2e/suites/tier3_extended/` | Special fixtures (Unicode path, product flavors, native SO), KMP Compose runtime (`test_kmp_compose_runtime.py`), Hilt and split-APK classloader fixtures (`test_hilt_and_split_fixtures.py`), multi-device serial routing, Kotlin/AGP version matrix, agent hooks, remote compile, fault injection and idle timeout |
| `all` | `tier1` + `tier2` + `tier3` | Full standalone E2E suite scheduled in sequential lane stages |

**Device-pool-aware lane sharding & discovery**: pass `--list` to inspect planned stages/lanes and matched test IDs with zero rebuild, daemon, or device side effects. When `--workers N` (`N > 1`) is passed, `run_e2e.py` keeps each test class intact in one worker (preserving class-scoped Gradle baselines) and schedules three sequential lanes, merging all worker results into one JUnit XML report:
- `no_device` (`tools.e2e.tests.*`, `tier1_no_device.*`, `tier3_extended.test_fault_injection_and_idle`, `tier3_extended.test_hooks_and_remote`, `tier3_extended.test_kotlin_agp_versions`): shards freely up to `min(workers, classCount)`.
- `single_device` (`tier2_device_core.*`, `tier3_extended.test_special_fixtures`, `tier3_extended.test_kmp_compose_runtime`, `tier3_extended.test_hilt_and_split_fixtures`): caps concurrency at `min(workers, max(1, len(serials)), classCount)` and assigns each parallel worker a single disjoint `--serial` so two workers never collide on one emulator.
- `exclusive_multi_device` (`tier3_extended.test_multi_device`): always runs alone in a final sequential stage receiving all configured `--serial` values.

**Daemon idle timeout hooks & optional demo fixtures**:
- `JuggDaemon` honors `jugg.daemon.idle.timeout.ms` / `JUGG_DAEMON_IDLE_TIMEOUT_MS` and `jugg.daemon.idle.recheck.ms` / `JUGG_DAEMON_IDLE_RECHECK_MS` (positive integer milliseconds; JVM property takes precedence over env var) so idle auto-shutdown can be exercised in seconds without changing the 4-hour default.
- `android_demo_project/app/build.gradle` gates Tier 3 fixtures behind opt-in Gradle properties: `-PjuggFlavorFixture` (`free`/`pro` flavors under `tier` dimension) and `-PjuggNativeFixture` (CMake native SO under `src/nativeFixture/cpp/`, auto-selecting the highest installed NDK/CMake or honoring `-PjuggNdkVersion` / `-PjuggCmakeVersion`).

**Gradle forwarding tasks & CI**:
- `cmd_line/build.gradle` registers independent `verification` tasks `:cmd_line:e2eHarness`, `:cmd_line:e2eTier1`, `:cmd_line:e2eTier2`, `:cmd_line:e2eTier3`, and `:cmd_line:e2eAll` (intentionally decoupled from `:cmd_line:test` and `check`). `e2eHarness`/`e2eTier2`/`e2eTier3` depend on `:cmd_line:installDist`; `e2eTier1`/`e2eAll` (and any task with `-Pe2eMode=bundle`) also depend on `:cmd_line:standaloneBundle`.
- Supported forwarding properties: `-Pe2ePython`, `-Pe2eWorkers`, `-Pe2eSerial`, `-Pe2eFilter`, `-Pe2eSuite`, `-Pe2eMode`, `-Pe2eJunitXml` (defaults to `cmd_line/build/test-results/e2e/<taskName>.xml`), and `-Pe2eVerbose`.
- `.github/workflows/e2e-standalone.yml` runs `harness` + Tier 1 on relevant PRs, Tier 1 + emulator-backed Tier 2 on nightly schedule, and arbitrary tiers via `workflow_dispatch`, uploading JUnit XML always and failure artifacts on failure.

## 4. IDE Lightweight E2E (`IdeE2eServer`)

### 4.1 Activation and Co-Isolation

`IdeE2eServer` is strictly opt-in: it activates only when `-Djugg.ide.e2e.port=<1..65535>` (takes precedence) or `JUGG_IDE_E2E_PORT` is set. It binds `127.0.0.1:<port>` only, starts lazily on the first `JuggManager` registration, and stops automatically when the last project disposes.

To isolate a test Android Studio instance completely from the developer's daily IDE, pass dedicated IDE `idea.config.path` / `idea.system.path` / `idea.plugins.path` together with these JVM options:

```text
-Djugg.ide.e2e.port=19320
-Djugg.root.dir=/tmp/jugg-ide-e2e/root
-Djugg.process.lease.dir=/tmp/jugg-ide-e2e/root/instances
-Djugg.mcp.port.range=14320-14329
```

### 4.2 `POST /invoke` Contract

Single endpoint: `POST http://127.0.0.1:<port>/invoke`. Requests must carry a loopback `Host` header (`localhost`, `127.0.0.1`, or `[::1]`, with optional port), must **not** include an `Origin` header (any `Origin` is rejected with HTTP 403), and must send `Content-Type: application/json` (otherwise HTTP 415).

Request JSON:
```json
{
  "projectDir": "/abs/path/to/project",
  "target": "panel | manager | action | run | <FQCN>",
  "method": "model.snapshot",
  "args": [],
  "edt": true,
  "dialogResult": "POSITIVE"
}
```

- `projectDir`: optional only when exactly one project is registered; normalized via `ProjectDirNormalizer`.
- `target`:
  - `panel` → project's `JuggControlPanelController`
  - `manager` → project's `JuggManager`
  - `action` → `ActionManager.getInstance().getAction(method)` executed with `SimpleDataContext.getProjectContext(project)`
  - `run` → `ProgramRunnerUtil.executeConfiguration(settings, executor)` where `method` is `"run"` or `"debug"`, optional `args[0]` matches configuration name (default: `selectedConfiguration`), returns selected configuration name
  - `<FQCN>` → `Class.forName(target)` (resolves Kotlin `object` `INSTANCE`, static methods/fields, or `Companion`)
- `method`: for `panel`, `manager`, and `<FQCN>`, supports dot-chain traversal (e.g., `model.snapshot`). Intermediate segments resolve 0-arg methods, `getX`/`isX` getters, or public fields; the terminal segment converts `args` (`String`, `Boolean`, `Int`, `Long`, `Double`, `Float`, `File`, `Enum` by name, `List`/`Set`/`Collection`, `JsonElement`, `Any`, `null`).
- `edt`: defaults to `true` (executes via `ApplicationManager.getApplication().invokeAndWait` when off-EDT). Set `false` for blocking calls that must not stall the EDT.
- `dialogResult`: optional `ConfirmResult` enum name (`POSITIVE`, `NEGATIVE`, `CANCEL`, `INVALID`, `LEFT`, `LINK_ACTION`, case-insensitive).
- Response: HTTP 200 `{"ok": true, "result": ...}` (`Unit` → `null`; Swing `Component`/`Project`/`Class` → `toString()`; `File` → `path`), HTTP 400 for invalid JSON or field types, HTTP 403 for non-loopback `Host` or any `Origin` header, HTTP 405 for non-POST, HTTP 415 for non-JSON `Content-Type`, HTTP 500 `{"ok": false, "error": "...", "stack": "..."}` for execution exceptions.

### 4.3 Recommended IDE E2E Workflow

1. Build plugin ZIP with `./gradlew :idea:buildPlugin` and unpack into the isolated test Android Studio's plugins directory.
2. Start or restart test Android Studio with the four `-Djugg.*` VM options above and open the target project.
3. Drive IDE-only triggers via `POST /invoke` (e.g., `target="run", method="debug"`, `target="action"`, `target="panel", method="model.snapshot"`).
4. Pair with `jugg --config <ide-e2e.json>` (configured with `"runtime": "idea"` and matching `portRange` / `juggRootDir`) or direct `/jugg-mcp` calls to verify `status`, `devices`, `layout-dump`, `view-inspect`, and `wait-logs`.

## 5. Hidden Constraints and Pitfalls

- **`-Djugg.root.dir` alone does NOT isolate `processLeaseDir`**: Production standalone launchers always pass `-Djugg.root.dir=<installedRoot>` and must share `~/.jugg-instances` with IDEA across `~/.juggdir` migrations. `JuggGlobalPathManager.resolveProcessLeaseDir()` therefore isolates leases to `<rootDir>/instances` automatically only when `JUGG_ROOT_DIR` env var is set, or explicitly via `-Djugg.process.lease.dir` / `JUGG_PROCESS_LEASE_DIR`. Always pass `-Djugg.process.lease.dir` when isolating an IDE process with `-Djugg.root.dir`.
- **`dialogResult` short-circuit boundary**: `IdeE2eServer` stores the per-request `dialogResult` override in a `ThreadLocal<ConfirmResult?>` scoped to the invocation thread (set inside `runOnEdtIfRequested`, consumed once by `CommonConfirmDialog.showAndGetOrCancel()`, and removed in `finally`). For confirmation dialogs raised asynchronously from a background Run task (after `target="run"` returns), tests can instead enqueue one-shot choices via `IdeE2eServer.queueDialogResult(result, checkBoxSelected)` (cleared with `clearQueuedDialogResults()` and inspected via `lastInterceptedDialog()`), active only when `IdeE2eServer` is enabled. Neither path covers raw IntelliJ `Messages.*` dialogs or custom `DialogWrapper` subclasses (`RemoteCommandDialog`, `AskAiDialog`, `FileChangeManagerDialog`). When short-circuited, `checkBoxSelected` triggers `doNotAskAction` when true and invokes `checkBoxSelectionAction(result == POSITIVE && checkBoxSelected)`.
- **Port range fails fast on bad format**: `McpLocalServer.parsePortRange()` throws `IllegalArgumentException` for malformed `jugg.mcp.port.range` / `JUGG_MCP_PORT_RANGE` values instead of falling back to `12320..12329` (`JuggInitializer` catches and warns so IDEA project startup is not broken).
- **Launcher `JUGG_ROOT_DIR` and `-Djugg.install.dir` forwarding**: Installed `jugg-standalone` wrappers forward `JUGG_ROOT_DIR` as `-Djugg.root.dir` and always pass `-Djugg.install.dir=<installedRoot>` so `StandaloneBootstrap` can fall back to the installed `hot_update/` manifest and JARs when running against a fresh isolated `JUGG_ROOT_DIR`. If an outdated pre-override wrapper is reused in `launcher`, the daemon silently binds back to its hardcoded install root.
- **macOS isolated Android Studio launch**: Modern Studio bundles (`envVarBaseName: "STUDIO"`) read `STUDIO_PROPERTIES` and `STUDIO_VM_OPTIONS` rather than `IDEA_PROPERTIES`; set `-Didea.{config,system,plugins,log}.path` directly in `studio.vmoptions` as well. On Apple Silicon, prefix the launcher with `arch -arm64` if spawned from a Rosetta/`x86_64` runner so bundled `arm64` JBR loads, and do **not** detach with `setsid` / `start_new_session=True` (detaching from the Aqua WindowServer session stalls startup before JVM init).

## 6. Investigation Entry Points

| Symptom | First Entry Point |
|---|---|
| Isolated CLI still hits developer's IDE or port `12320` | `jugglib.py::load_config` and `_port_range_bounds()`; verify `--config` / `JUGG_CONFIG` was passed and `runtime` is `"standalone"` |
| `jugg --config ... stop` fails to stop isolated daemon or affects another root | `JuggGlobalPathManager.resolveProcessLeaseDir()`, `JuggProcessLease.stopStandaloneProcesses()`, and `StandaloneBootstrap.stopAllDaemons()` |
| Standalone daemon fails to start in isolated worker | `<juggRootDir>/log/<project>_<hash>/standlone_cli/standalone_startup.0.log` (or `<cacheDir>/standalone_startup.0.log` for zero-project launch) and `McpLocalServer.start()` |
| `IdeE2eServer` connection refused | Check `-Djugg.ide.e2e.port` / `JUGG_IDE_E2E_PORT` (1..65535), verify a project is open (`JuggManager` calls `IdeE2eServer.register`), and inspect IDE logs for bind errors |
| `/invoke` blocks indefinitely on a modal dialog | Verify the modal uses `CommonConfirmDialog` and is opened synchronously during `/invoke`; otherwise use `edt=false` or non-dialog entry point |

## 7. Related Documents

- [06_testing.md](06_testing.md): Authoritative testing policy, test-value gate, and JVM L0–L3 owners.
- [08_cli_tools_list.md](08_cli_tools_list.md): Public `jugg` CLI subcommands, global options, and runtime discovery.
- [08_mcp_tools_list.md](08_mcp_tools_list.md): Registered MCP actions and live `tools/list` contract.
- [04_engineering_compat.md](04_engineering_compat.md): Standalone host lifecycle, locks, and Android Studio version adapters.
- [04_engineering_ide.md](04_engineering_ide.md): `JuggManager`, `JuggRunningTask`, and Control Panel lifecycle.
