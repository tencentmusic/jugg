# E2E Testing Architecture and Isolation

> Last verified: 2026-12-19
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Scope and Testing Division

Real-process E2E isolation, sharding, and protocols (policy: `06_testing.md`; CLI: `08_cli_tools_list.md`).

- **CLI Isolated E2E (`tools/e2e/suites/`)**: `jugg.py --config <json>` (`JUGG_CONFIG`) -> isolated `JuggDaemon` -> real Gradle/ADB/device. Default shardable L3 owner for Standalone-shared behavior.
- **IDE Lightweight E2E (`tools/e2e/ide/`)**: Isolated Studio + `IdeE2eServer` (`POST /invoke`) + `/jugg-mcp`. IDE-only L3 paths (Run/Debug toolbar, debugger attach, Control Panel UI/dialogs, Gradle Sync, AndroidTest gutter/SM Runner, `deploy_compat/*`).

Entry points (`98_code_map.md`): `jugg.py`, `jugglib.py` (`CliConfig`, `load_config`), `JuggGlobalPathManager`, `JuggProcessLease`, `McpLocalServer`, `JuggDaemon`, `StandaloneRuntimeInstaller`, `StandaloneBootstrap`, `run_e2e.py`, `IdeE2eServer`, `CommonConfirmDialog`.

## 2. CLI Isolated E2E (`--config` / `JUGG_CONFIG`)

`--config <path>` overrides `JUGG_CONFIG`; relative paths resolve from config parent dir; unknown keys fail fast. `CliConfig` overrides ambient `JUGG_*` env vars per child via `_standalone_subprocess_env()` without mutating `os.environ`:

- `juggRootDir` (`~/.juggdir`/`~/.jugg`): `global_root`, `<root>/locks/standalone.launch.lock`, logs, child `JUGG_ROOT_DIR`.
- `portRange` (`int` | `"a-b"` | `[a,b]`, default `12320..12329`): CLI discovery scope + daemon `JUGG_MCP_PORT_RANGE=a-b`.
- `cacheDir` (`<root>/cache`) / `processLeaseDir` (`<root>/instances`): port cache (`<cacheDir>/port`), zero-project log, `JUGG_PROCESS_LEASE_DIR` (daemon + `--stop-all`).
- `launcher` (`<root>/standalone/bin/jugg-standalone(.bat)`) / `runtime` (`"idea"` | `"standalone"` | auto): executable override + default `--runtime`.
- **Lifecycle**: `load_config()` -> `discover_runtime_endpoints()` probes `portRange` only -> absent daemon takes `standalone.launch.lock` -> spawns `launcher` (`JUGG_ROOT_DIR`, `JUGG_MCP_PORT_RANGE`, `JUGG_PROCESS_LEASE_DIR`) -> `JuggDaemon` acquires lease & binds `McpLocalServer` -> `jugg stop` calls root-scoped `--stop-all`.
- **Fast vs bundle**: *Fast*: `:cmd_line:installDist`, `launcher` = `cmd_line/build/install/cmd_line/bin/jugg-standalone(.bat)` (direct `JuggDaemonKt`, no zip/manifest verify). *Bundle*: `:cmd_line:standaloneBundle` + `StandaloneRuntimeInstaller` into isolated `juggRootDir`, omit `launcher` (verifies bundle, `StandaloneBootstrap`, stop).
- **Scaling & watching**: Per-worker workspace/worktree (never share `build/jugg/`), disjoint `juggRootDir`+`portRange`+`--serial`, class `gradle-build` baseline, mandatory `jugg stop`. Uses `WatchServiceFileChangeMonitor` (200 ms) + `GitFileChangesDetector` (`.git`); non-git copies lack Git fallback across restarts.

### Standalone Runner (`tools/e2e/run_e2e.py`)

Python 3.7+ stdlib (`--list` dry discovery). Tiers: `harness` (`tools/e2e/tests/`), `1` (`tier1_no_device/`: compile/CLI, settings, lifecycle, bundle, file changes, cache reuse, `report`), `2` (`tier2_device_core/`: deploy, DataBinding, Git recovery, instrumentation, minify, custom sign), `3` (`tier3_extended/`: Unicode/flavors/SO, KMP Compose, Hilt/splits, multi-device, Kotlin/AGP, hooks/remote, fault/idle), `all`.

- **Lane & static sharding (`--workers N`, `--shard-index K --shard-count M`)**: Keeps classes intact (baseline reuse). Static shards (`select_shard_cases`) split classes across CI runners via LPT packing (empty shards exit 0). Within a runner, `--workers N` runs 3 sequential lanes and merges JUnit XML: `no_device` (`min(workers, classCount)`), `single_device` (`min(workers, max(1, len(serials)), classCount)`, disjoint `--serial`), `exclusive_multi_device` (`test_multi_device` alone last with all `--serial`).
- **Workspace cache & failure diagnostics**: `ProjectWorkspace.from_demo_project` enables local `org.gradle.caching=true` before initial commit; `ArtifactCollector` captures `device_diagnostics.txt` (`mCurrentFocus`, top activity, `logcat`) on device failures.
- **Hooks & Gradle/CI**: Idle shutdown: `jugg.daemon.idle.{timeout,recheck}.ms` / `JUGG_DAEMON_IDLE_{TIMEOUT,RECHECK}_MS` (prop > env; overrides 4h). Tier 3 flags: `-PjuggFlavorFixture` (`free`/`pro`), `-PjuggNativeFixture` (`-PjuggNdkVersion`/`-PjuggCmakeVersion`).
  - `cmd_line/build.gradle`: `:cmd_line:e2e{Harness,Tier1,Tier2,Tier3,All}` (decoupled from `test`/`check`; `e2eTier1`/`e2eAll`/`-Pe2eMode=bundle` depend on `:cmd_line:standaloneBundle`), `-Pe2e{Python,Workers,Serial,Filter,Suite,Mode,JunitXml,Verbose}`. CI (`e2e-standalone.yml`): PR (`harness`+T1), nightly (T1 + 2-shard `aosp_atd` T2 matrix), `workflow_dispatch`.

## 3. IDE Lightweight E2E (`IdeE2eServer`)

- **Activation & isolation**: Opt-in via `-Djugg.ide.e2e.port=<1..65535>` (precedence) or `JUGG_IDE_E2E_PORT`; binds `127.0.0.1:<port>` lazily on first `JuggManager.register`, stops on last dispose. Isolate Studio via `idea.{config,system,plugins}.path` + 4 VM opts (`-Djugg.ide.e2e.port`, `-Djugg.root.dir`, `-Djugg.process.lease.dir`, `-Djugg.mcp.port.range`) + `jugg --config` (`"runtime":"idea"`, matching `portRange`/`juggRootDir`).
- **`POST http://127.0.0.1:<port>/invoke`**:
  - Guards/status: loopback `Host` (`localhost`/`127.0.0.1`/`[::1]`); any `Origin`->403; JSON `Content-Type` (415); non-POST->405; bad JSON->400; error->500 `{"ok":false,"error","stack"}`; ok->200 `{"ok":true,"result"}` (`Unit`->`null`, `File`->`path`, Swing/Project/Class->`toString()`).
  - Body: `projectDir` (`ProjectDirNormalizer`; optional only if 1 project open); `target` (`panel`->`JuggControlPanelController`, `manager`->`JuggManager`, `action`->`ActionManager.getAction(method)` w/ `SimpleDataContext`, `run`->`ProgramRunnerUtil.executeConfiguration` w/ `"run"|"debug"` & optional `args[0]`, `<FQCN>`->`INSTANCE`/static/`Companion`).
  - Exec: dot-chain `method` + coerced `args`; `edt` (default `true`, `invokeAndWait`; `false` for blocking); `dialogResult` (`ConfirmResult`).

## 4. Hidden Constraints and Pitfalls

- **`-Djugg.root.dir` alone does NOT isolate `processLeaseDir`**: Production launchers pass `-Djugg.root.dir=<installedRoot>` while sharing `~/.jugg-instances` with IDEA; `JuggGlobalPathManager.resolveProcessLeaseDir()` auto-isolates to `<rootDir>/instances` only on `JUGG_ROOT_DIR` env or explicit `-Djugg.process.lease.dir`/`JUGG_PROCESS_LEASE_DIR`.
- **`isStandaloneDaemonInfo()` root fallback**: Without `-Djugg.root.dir=`, fallback to `configuredRootDir` applies only to `StandaloneBootstrap`, never `JuggDaemonKt`, or host `jugg stop`/IDEA kills isolated `JUGG_ROOT_DIR` daemons.
- **`IdeE2eServer` `dialogResult` boundary**: Per-request `dialogResult` uses `ThreadLocal<ConfirmResult?>` in `runOnEdtIfRequested`, consumed once by `CommonConfirmDialog.showAndGetOrCancel()` and cleared in `finally`. Async background Run dialogs (post `target="run"`) use `IdeE2eServer.queueDialogResult(result, checkBoxSelected)` (`clearQueuedDialogResults()`, `lastInterceptedDialog()`).
  - Neither intercepts raw `Messages.*` or custom `DialogWrapper` (`RemoteCommandDialog`, `AskAiDialog`, `FileChangeManagerDialog`). With `checkBoxSelected=true`, short-circuit runs `doNotAskAction` and `checkBoxSelectionAction(result == POSITIVE && checkBoxSelected)`.
- **`McpLocalServer.parsePortRange()` fails fast**: Malformed `jugg.mcp.port.range`/`JUGG_MCP_PORT_RANGE` throws `IllegalArgumentException` instead of defaulting to `12320..12329` (`JuggInitializer` catches & warns).
- **Launcher `-Djugg.install.dir` forwarding**: Installed `jugg-standalone` forwards `JUGG_ROOT_DIR` as `-Djugg.root.dir` and passes `-Djugg.install.dir=<installedRoot>` for `StandaloneBootstrap` `hot_update/` fallback; outdated wrappers bind to hardcoded install root.
- **macOS isolated Studio launch**: Modern Studio (`envVarBaseName: "STUDIO"`) reads `STUDIO_PROPERTIES` and `STUDIO_VM_OPTIONS` (not `IDEA_PROPERTIES`); also set `-Didea.{config,system,plugins,log}.path` in `studio.vmoptions`. On Apple Silicon, prefix `arch -arm64` from Rosetta/`x86_64` for arm64 JBR; **never** detach with `setsid`/`start_new_session=True` (Aqua WindowServer stalls pre-JVM).

## 5. Investigation Entry Points

| Symptom | First entry point |
|---|---|
| CLI hits dev IDE / `12320` | `jugglib.py::load_config`, `_port_range_bounds()`; check `--config`/`JUGG_CONFIG`, `runtime="standalone"`. |
| `jugg stop` misses/cross-hits | `JuggGlobalPathManager.resolveProcessLeaseDir()`, `JuggProcessLease.stopStandaloneProcesses()`, `StandaloneBootstrap.stopAllDaemons()`. |
| Daemon fails to start | `<juggRootDir>/log/<project>_<hash>/standlone_cli/standalone_startup.0.log` (or `<cacheDir>/standalone_startup.0.log`), `McpLocalServer.start()`. |
| `IdeE2eServer` refused | `-Djugg.ide.e2e.port`/`JUGG_IDE_E2E_PORT` (1..65535), open project (`JuggManager.register`), IDE bind logs. |
| `/invoke` blocks on modal | Verify `CommonConfirmDialog` opened synchronously; else `queueDialogResult` or `edt=false`. |

## 6. Related

Policy: `06_testing.md` | CLI: `08_cli_tools_list.md` | MCP: `08_mcp_tools_list.md` | Compat: `04_engineering_compat.md` | IDE: `04_engineering_ide.md`
