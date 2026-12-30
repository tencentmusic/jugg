# MCP Design and Runtime Boundaries

> Last verified: 2026-12-19
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Scope

Owns MCP HTTP/JSON-RPC protocol boundaries, routing, validation, the three error response shapes, Host capability pruning, and the cross-doc change checklist. See `08_mcp_tools_list.md` for per-tool contracts (`tools/list.inputSchema` for exact args), `08_cli_tools_list.md` for CLI mapping, and `04_engineering_compat.md` for Standalone daemon lifecycle and locks.

## 2. Source Owners

| Boundary | Owner |
|---|---|
| HTTP & JSON-RPC envelope | `main/.../ai/mcp/McpLocalServer.kt`, `McpJsonRpcModels.kt` |
| Dispatch & result shaping | `main/.../ai/mcp/` (`McpBaseInvoker.kt`, `McpToolInvoker.kt`, `McpResultMapper.kt`) |
| Schema gate & capability filter | `main/.../ai/mcp/` (`McpRequestValidator.kt`, `McpToolRegistry.kt`, `actions/McpToolActionRegistry.kt`) |
| Host routing | `idea/.../ai/mcp/IdeaMcpRuntime.kt`, `cmd_line/.../cmdline/standalone/StandaloneProjectRegistry.kt` |
| Host runtime & async jobs | `main/.../ai/mcp/IMcpRuntime.kt`, `actions/CompileJobManager.kt` |
| Device & ViewHierarchy | `main/.../ai/mcp/` (`DeviceSelectionResolver.kt`, `actions/McpAppReadyGuard.kt`, `viewhierarchy/ViewHierarchyClient.kt`) |

## 3. Request Routing and Protocol

```text
HTTP POST /jugg-mcp (first free port in 12320..12329)
  -> McpLocalServer: external-activity callback (before parse) + JSON-RPC 2.0 envelope check
  -> PlatformApi host routing (IdeaMcpRuntime or StandaloneProjectRegistry)
  -> McpBaseInvoker (common methods + noProjectDirTools) OR host project lookup
  -> McpRequestValidator: capability gate, ProjectDirNormalizer, schema validation
  -> McpToolInvoker: action.execute(arguments, runtime)
  -> McpResultMapper: structuredContent + JSON-RPC response
```

- `[McpLocalServer]` Serves `/jugg-mcp` on the first free port in `12320..12329` (IDEA and Standalone can use different ports). Accepts single POST JSON-RPC 2.0 objects only (no batches). Absent `MCP-Protocol-Version` is allowed; supplied values must be `2025-06-18` or `2025-11-25` (`initialize` advertises `2025-06-18`).
- `[Common methods & 202]` `McpBaseInvoker` serves `ping`, `initialized`, and empty prompts/resources. Notifications and envelopes without `method` return HTTP 202 with an empty body.
- `[StandaloneDaemonActivity]` External-activity callback runs *before* request parsing; Standalone uses it to extend its idle timer even on invalid requests.
- `[McpToolRegistry]` Constrains **both** `tools/list` and action dispatch by the active Host's capability allowlist. `tools/list` (omitting `outputSchema`) is the authoritative runtime contract; existence in `McpToolActionRegistry.defaultActions()` or `ToolNames` never makes a tool callable.
- `[noProjectDirTools / main->idea]` Global tools (`list-projects`, `version`, `settings`) are dispatched by outer Host routing / `McpBaseInvoker` via `PlatformApi` so `main/` never reverse-depends on `idea/` (e.g., `list-projects` queries `PlatformApi.getInitializedProjectDirs()` instead of importing `JuggInitializer`). None registers a Standalone project; `GlobalMcpToolAction.executeGlobal` receives validated args and process `McpToolRegistry`.
- `[SettingsMcpToolAction]` Returns `CONFIRMATION_REQUIRED` (IDE title, full message, button labels) unless guarded edits pass explicit boolean `confirm=true`; never opens a remote dialog.

## 4. Validation and Three Error Response Shapes

- `[McpRequestValidator]` Checks capability availability, applies top-level defaults, rejects unknown args when `additionalProperties=false`, and validates required/types/bounds/enums/patterns/nested schemas. Normalizes `projectDir` via `ProjectDirNormalizer` (native + Windows MSYS/Cygwin/WSL drive paths) before schema and Host lookup. Cross-field and runtime readiness checks stay inside actions.
- `[IdeaMcpRuntime]` Routes project tools only to initialized `JuggInitializer` managers; unknown projects return `PROJECT_NOT_INITIALIZED` with initialized-project list.
- `[StandaloneProjectRegistry]` Validates tool, schema, and directory *before* lazy-registering the canonical path. Concurrent first-time init shares one `CompletableFuture`; failure returns `PROJECT_NOT_INITIALIZED` and permits retry. Invalid/global requests never create state.

| Failure origin | Wire response shape | Client decision |
|---|---|---|
| Protocol / HTTP / JSON-RPC envelope (`INVALID_JSON_RPC`, `METHOD_NOT_SUPPORTED`, parse/server error) | Top-level JSON-RPC `error` (or HTTP error) | Treat as transport/protocol failure. |
| Pre-action tool lookup, schema validation, or project routing failure | Tool result: `isError=true`, `structuredContent.status=ERROR`, `errorCode` | Fix arguments, tool name, or Host/project routing. |
| Action executes and reports a business failure | Tool result: `isError=false`, `structuredContent.status=ERROR` (retains `message`, `data`, `artifacts`, `errorCode`) | Read `structuredContent.status`; never infer success from `isError=false`. |

- `[McpToolInvoker / McpResultMapper]` `McpToolInvoker` intentionally returns `isError=false` for executed business errors so clients retain `data` and `artifacts` (`McpBaseInvoker` may return `isError=true` on global failures). Always route responses through `McpResultMapper`.

## 5. Host Capabilities and Project State

Both IDEA and Standalone expose all 24 registered public actions (`08_mcp_tools_list.md`; only Debug attach requires IDEA). Still check live `tools/list` or `version`.

- `[IMcpRuntime]` Supplies nonempty `projectDir`, `compileLatestLogPath` (preserving IDEA vs Standalone log directories), device/compile/deploy services, and project-state locks. Shared actions must never recover an IDE `Project.basePath`.
- `[DeviceSelectionResolver]` Explicit `serial` targets one exact online device with no silent fallback. Missing `serial` uses multi-target policy for compile/deploy/restart and `MULTIPLE_DEVICE` for single-device UI/log tools. Project `IDeployTargetManager` creates its ADB adapter in the same domain. `report-prepare` ignores `serial`.
- `[clean-reinstall]` Standalone clears app data on selected devices before full install, incremental reinstall recovery (then replays incremental outputs), or embedded rewritten-APK install (no-op on first install).
- `[GetStatusMcpToolAction]` Checks active compilation first, then tries the project-state lock nonblockingly. Acquired lock may refresh Git/deploy state after owner recovery; busy call returns an immediate read-only snapshot without mutation.

## 6. Long-Running Jobs, Output, and Diagnostics

- `[CompileJobManager]` Owns async jobs (`compile`, `deploy`, `gradle-build`, `clean-reinstall`, `instrument`). Exceeding soft wait returns `data.status=running`, `jobId`, `isFinal=false`; `get-compile-status(projectDir, jobId, waitTimeoutMs)` polls without re-executing (bounded wait ≤ 10s).
- `[Terminal message]` `compile` lists compiled filenames; `deploy` lists this round's committed filenames as `Deployed files (total: N)` (including prior compiled outputs first deployed now), or `N=0` + session-only last changed deploy time and ≤ 20 filenames. Direct and polled messages agree.
- `[Structured fields vs detail]` **Success keeps `message`, `logPath`, and structured fields (`runResult`, `isCompileSuccess`, `isDeploySuccess`, `targetDevices`) without `detail` or a detail-log artifact**; only failure/cancel with diagnostics attaches `detail`/`detailLength`/optional `detailTruncated`.
- `[Artifacts & timestamps]` Artifacts live under `build/jugg/mcp_fetch/<toolName>/` (IDEA/standalone `ExpiredArtifactCleaner` purges after 30 days). `wait-logs` starts from per-project/device deploy or restart timestamp (fallback: project-level), recorded before publishing terminal deploy success.
- `[Control Panel redaction]` IDE Control Panel logs `MCP request`/`MCP response` omitting `projectDir` recursively, redacting sensitive keys, capped at 4096 chars; display-only and does not redact diagnostic exports.

## 7. ViewHierarchy Boundary

- `[ViewHierarchyClient]` `layout-dump`, `view-locate`, `view-inspect`, and element-mode `tap` use the in-app LocalSocket (main PID -> other PIDs -> legacy `jugg_vh`). **No `uiautomator` fallback.** Version mismatch warns; breaking changes require server bump + client/doc sync.
- `[ViewHierarchyServerLoader & ElementFinder]` `init()` sets `sInitialized=true` only after `start()` succeeds so failures retry; `ElementFinder.find` filters invisible/zero-size nodes for `tap` while `findInspectable` keeps them for `view-inspect`; fallback window roots stay top-first (`roots.get(0)`).
- `[LayoutDumpHelper]` Public `layout-dump` emits sparse `interaction`/`ui` JSON (inline ≤ 16 KiB); internal consumers use unpruned JSON. `_vid_` <-> `_vir_id_` shortening stays at Host boundary. `LayoutVerifyMcpToolAction` and `FigmaLayoutVerifyMcpToolAction` are absent from `defaultActions()` and non-public.

## 8. Change Checklist (Cross-Document Sync)

When changing any public MCP tool or CLI behavior:
1. Update action class, `McpToolActionRegistry.defaultActions()`, `noProjectDirTools` (if global), and Host allowlists (`IdeaMcpRuntime`, `StandaloneProjectRegistry`).
2. Compare live `tools/list` with `08_mcp_tools_list.md`, CLI (`jugg.py`, `help_registry.py`, `cmd_*.py`), and `08_cli_tools_list.md`.
3. Sync `docs/skills/jugg-android-dev-loop/`: `SKILL.md` + `references/flow_compile_deploy.md` / `flow_with_auto_run.md` (command/app-state), `references/cli_manual.md` (args), `references/error_patterns.md` (errors).
4. Bump **both** `CLI_VERSION` (`cmd_version.py`) and `SKILL.md` frontmatter `version` + `date` for `JuggCliAutoUpdater` (`08_cli_tools_list.md` §4).
5. Verify protocol errors, pre-action tool errors, and executed business failures independently.

## 9. Related Documents

- `08_mcp_tools_list.md`, `08_cli_tools_list.md` — public tool and CLI contracts.
- `04_engineering_compat.md` — Standalone registration, locks, idle lifecycle.
- `08_mcp_layout_verify_design.md`, `08_mcp_figma_layout_verify_internals.md` — UI verification internals.
- `09_plugin_runtime_debug.md` — log interpretation.
