# MCP Tool Catalog

> Last verified: 2026-12-25
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Discovery and Common Contract

`McpToolActionRegistry.defaultActions()` registers 24 public actions; IDEA and Standalone currently expose all 24. **The connected Runtime's `tools/list` is authoritative** for availability and exact `inputSchema` (source definitions live in `McpToolSchemas.kt` and `*McpToolAction.kt`). Never infer availability from a class, `ToolNames` constant, or CLI command.

- `[Wire & globals]` POST JSON-RPC 2.0 to `/jugg-mcp` (`12320..12329`; `MCP-Protocol-Version` `2025-06-18`|`2025-11-25`). Global tools (`version`, `list-projects`, `settings`) omit `projectDir`; project tools require normalized absolute `projectDir`. Read `structuredContent.status`, not just `isError` (`08_mcp_design.md` §4).
- `[serial]` Targets one exact online device with no fallback to IDEA selection or `ANDROID_SERIAL` (`report-prepare` ignores it). Omitting `serial` uses multi-target policy for compile/deploy/restart and `MULTIPLE_DEVICE` for single-device UI/log tools; missing explicit serial on `devices` returns `NO_DEVICE`.
- `[data.targetDevices]` The 14 device-targeting tools (`deploy`, `clean-reinstall`, `gradle-build`, `instrument`, `get-compile-status`, `restart`, `status`, `layout-dump`, `view-locate`, `view-inspect`, `tap`, `activity-stack`, `wait-logs`, `exec`) return `[{serial, name, api}]` (`status` returns `[]` offline; `compile`, running jobs, and compile-before-deploy failures omit it; `devices` keeps `data.devices`).

## 2. Registered Actions (24 Public Tools)

In `McpToolActionRegistry.defaultActions()` order; query `tools/list` for full schemas.

| Tool | Host | Key non-obvious contract / pitfall |
|---|---|---|
| `list-projects` | Both | Global; initialized projects in this process + `hasBeenFullCompiled`; never registers projects. |
| `restart` | Both | `waitAppReadyAfterSuccess` defaults `false`. Without launch/HOME Activity, force-stops + warns (fails if wait enabled). |
| `compile` | Both | No deploy, yet reads deploy state for fallback. No-change returns `No pending file changes` with no artifact. |
| `deploy` | Both | Async; `alwaysRestartApp` defaults `true` (`false` = hot reload); `waitAppReadyAfterSuccess` defaults `false`. |
| `instrument` | Both | Async; `sourcePath` selects Test APK; needs persisted `enabledAndroidTest=true` baseline; `extras` values are strings. |
| `clean-reinstall` | Both | Async; clears app data, reinstalls APK, replays incremental outputs where applicable; wait defaults `false`. |
| `gradle-build` | Both | Async; full Gradle + install/start (Standalone fails if no online device); local info/adb stay on Host. |
| `get-compile-status` | Both | Polls `jobId` without re-executing; `waitTimeoutMs` `0..10000` (default nonblocking); unknown `jobId` -> `INVALID_PARAMS`. |
| `remote-command` | Both | Rejects local projects before confirm; returns `CONFIRMATION_REQUIRED` unless explicit user auth passes `confirm=true`. |
| `report-prepare` | Both | Builds redacted local diagnostics ZIP (best-effort device logs; ignores `serial`); never uploads. |
| `report-upload` | Both | Re-verifies 8-hex `reportId`, dir boundary, manifest, 64-hex `sha256` before upload; success returns only `reportId`. |
| `devices` | Both | Lists online devices even if Host selected-device lookup fails (selected markers may be absent). |
| `layout-dump` | Both | Sparse public JSON (`mode=interaction` default, or `ui`), inline only if ≤ 16 KiB; no `uiautomator`. |
| `view-locate` | Both | ANDs exact selectors (`className` full/simple); top-level bounds **only** on unique match; `figmaNode` ignored. |
| `view-inspect` | Both | 1–20 read-only expressions on unique node (rejects multiple); overall `OK` can carry per-item errors. |
| `activity-stack` | Both | Single-device top Activity stack, dump path, and source command. |
| `tap` | Both | Priority: coordinate > percent > element. Absolute coords **require explicit `unit=dp\|px`**; swipe forbids element mode. |
| `status` | Both | Nonblocking read-only snapshot if lock busy (no Git refresh); `files` caps at 20 unless `fullInfo=true`. |
| `settings` | Both | Global (`list/get/set/reset`); guarded edits return `CONFIRMATION_REQUIRED` (`requiredArgument: {confirm: true}`); secrets redacted. |
| `run-config` | Both | Shared IDEA/Standalone CRUD; credentials redacted; mutations rejected while compiling. |
| `cache` | Both | Cross-worktree `copy` + bounded snapshots (`save/restore/list/drop`); exclusive args, project lock, quotas, redaction. |
| `version` | Both | Global; `pluginVersion` (max across projects; `projects` map only on mismatch), `runtimeType`, `runtimeVersion`, capabilities. |
| `wait-logs` | Both | Java-regex `marker`, exact `tags`, `timeoutMs` `1000..300000` (default `30000`); deploy/restart baseline; ≤ 100 lines + `allLogsPath`. |
| `exec` | Both | Immediate (`code`) + JVMTI `SetBreakpoint` probes (`at` [+ `vars`/`code`], `poll`, `list`, `clear`; exclusive; ARM only; `maxHits` 20, `1..200`). Compiles over non-test classpath (`-Xfriend-paths`), runs via `ViewHierarchyServer` (`exec_dex`/`probe_*`, v`1.3`, `FLAG_DEBUGGABLE` + UID gate, lazy `jugg_probe_init`); `Class#method` matches all non-synthetic/non-bridge overloads; `CLASS_PREPARE` activates pending; idempotent `poll`; no mutating retry; inline ≤ 16 KiB else `mcp_fetch/exec/`. |

Unregistered classes (`layout-verify`, `figma-layout-verify`, `screenshot`, `record-*`, emulator, start-app/activity) are absent from `defaultActions()` and non-public. `stop` and `install-skills` are local CLI commands.

## 3. Non-Obvious Cross-Tool Contracts

- `[CompileJobManager]` `compile`, `deploy`, `gradle-build`, `clean-reinstall`, and `instrument` use a 25s default soft wait (`params._meta.softTimeoutMs` clamps `0..25000`, ignored by older Runtimes). `get-compile-status` wakes early on finish or `indicator.text` change. States: `running`, `success`, `failed`, `canceled`, `unknown`.
- `[Structured fields vs detail]` Terminal responses expose `executionType`, `isCompileSuccess`, `isDeploySuccess`, `targetDevices`, and `runResult` (when `isSuccess=true`). **Never drop structured fields when omitting `detail` on success**: success keeps `message`/`logPath` + structured fields without `detail`; only failure/cancel with diagnostics attaches `detail`/`detailLength`/`detailTruncated` (full Gradle keeps head+tail; inspect `compile_latest.log`).
- `[TapMcpToolAction]` Absolute `x`/`y` require explicit `unit=dp|px` (`unit` without `x`/`y` fails; one unit covers both swipe endpoints). `dp` multiplies by override-preferred density, rounds to `px`, and fails if density is unavailable; outputs are `px`. Percentages clamp to screen. Android taps prefer `View.performClick()`; Compose element taps send a `MotionEvent` at root center (not Semantics). Checks foreground Activity stability first.
- `[McpAppReadyGuard]` UI tools pre-check readiness up to 10s, then retry `INTERNAL_ERROR` / missing code up to 3 times (2s apart). `DEVICE_NOT_INTERACTIVE` and `APP_NOT_FOREGROUND` stop immediately without auto-retry.
- `[LayoutDumpHelper]` Sparse `layout-dump` pruning, 16 KiB inline rule, `_vid_`/`_vir_id_`, `jugg_details`, `ComposeSemantics`, `UI_HIERARCHY_INCOMPLETE` vs 5,000-node/60-level `truncated`, and 12s/10s deadlines live in `08_mcp_layout_verify_design.md`.
- `[SettingsMcpToolAction]` `list` returns `{key, value, description}`; `set`/`reset` return `previousValue`/`value`/`changed` + optional deferred project effects; invalid inputs return `INVALID_PARAMS` with safe field paths (`05_utilities.md`).

## 4. Error Codes and First Evidence

| Error code | First discriminating evidence |
|---|---|
| `INVALID_JSON_RPC` / `METHOD_NOT_SUPPORTED` | Top-level JSON-RPC/HTTP error: JSON syntax, single object, POST method, `MCP-Protocol-Version`. |
| `TOOL_NOT_FOUND` | Connected Runtime's `tools/list` and Host capability allowlist. |
| `INVALID_PARAMS` | Live `inputSchema` (`projectDir`, exclusive args, `unit`, bounds, unknown `jobId`, missing `enabledAndroidTest`). |
| `PROJECT_NOT_INITIALIZED` | IDEA `list-projects`; on Standalone check path and lazy-init error detail. |
| `NO_DEVICE` / `MULTIPLE_DEVICE` | Run `devices`; pass exact online `serial`. |
| `DEVICE_NOT_INTERACTIVE` / `APP_NOT_FOREGROUND` | Wake/unlock device or foreground app before retrying UI tools. |
| `UI_HIERARCHY_INCOMPLETE` | Partial Dragonfly capture in current window (distinct from `truncated` and `ELEMENT_NOT_FOUND`). |
| `FEATURE_NOT_SUPPORTED` | Host capability and project/runtime prerequisites. |
| `INTERNAL_ERROR` | Preserve `structuredContent` + `compile_latest.log`/plugin log; separate socket vs compile failure. |

Artifacts live under `build/jugg/mcp_fetch/<toolName>/` (IDEA purges after 30 days).

## 5. Related Documents

- `08_mcp_design.md` (protocol, 3 error shapes, sync checklist), `08_cli_tools_list.md` (CLI & hooks), `08_mcp_layout_verify_design.md` / `08_mcp_ui_verify_checklist.md` (UI verify), `03_deploy_core.md`, `06_android_test.md`.
