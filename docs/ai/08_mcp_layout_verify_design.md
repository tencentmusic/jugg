# MCP UI Layout Verification Design

> Last verified: 2026-12-25
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Public Tool Boundary and Evidence Chain

Verify connected Runtime capabilities via `tools/list` (`McpToolRegistry` gates both listing and dispatch). Both IDEA and Standalone currently expose all 24 registered actions, including UI observation/interaction tools and on-demand `exec`. **Internal `layout-verify`, `figma-layout-verify`, and `screenshot` remain absent from `McpToolActionRegistry.defaultActions()` and are not callable public MCP tools.**

Evidence chain (requires `projectDir` and one exact device; multiple implicit targets return `MULTIPLE_DEVICE`):

```text
activity-stack -> layout-dump -> view-locate / view-inspect -> tap -> fresh observation -> wait-logs
```

| Question | Public evidence tool |
|---|---|
| Intended Activity / window? | `activity-stack`, then `layout-dump --mode ui` JSON |
| Node existence and dp bounds? | `view-locate` (live selector + dp bounds) |
| Runtime property values? | `view-inspect` (1–20 read-only getter/field expressions) |
| Did interaction change state? | `tap`, followed by fresh `activity-stack` / `layout-dump` / `view-locate` |
| Marker / crash / timeout? | `wait-logs` |

Design expectations come from Figma or another recorded source; internal `figma-layout-verify` algorithm details live in `08_mcp_figma_layout_verify_internals.md`.

## 2. ViewHierarchy and Dragonfly Boundaries

- `[ViewHierarchyClient]` `layout-dump`, `view-locate`, `view-inspect`, element-mode `tap`, and `exec` (`exec_dex` + `probe_{status,install,poll,list,clear}`, protocol `1.3`) query in-app LocalSocket `ViewHierarchyServer` (main PID -> other PIDs -> legacy `jugg_vh`; **no `uiautomator` fallback**; 12s read timeout for 10s main-thread deadline).
- `[exec / probe_*]` Require `FLAG_DEBUGGABLE` and peer UID in `{myUid, 2000, 0}`; `probe_*` runs on socket worker thread (never blocks main thread), uses lazy ARM (`arm64-v8a`/`armeabi-v7a`) JVMTI `jugg_probe_init` pinned to resolved PID with process-scoped `probeId` (`p_<pid>_<6hex>_<seq>`), preloads Mode 3 `JuggProbeEntry` once (`<= 1 MiB`), enforces 64 KiB/hit & 2 MiB total hit budgets, supports terminal `failed` deferred status, and shares `processMutated` with `exec_dex`.
- `[DragonflyHierarchySource]` Sole node source for View and supported Compose nodes (relocated with private Kotlin/coroutines into Jugg's namespace; works in pure Java apps). If window enumeration fails/empties, reflected `ActivityThread`/`WindowManagerGlobal` roots provide a best-effort window list. Snapshot caps traversal at **60 levels and 5,000 nodes**; raw extraction failure invalidates `truncated`.
- `[ComposeSemantics]` Joins host merged semantics to Dragonfly nodes by layout semantics ID before dump/selector snapshots (read-only; never invokes Compose actions). Adds clickability, first nonempty merged description, disabled state, and fallback text (`EditableText` > space-joined `Text`). Failed/ambiguous joins keep Dragonfly nodes usable.
- `[Compose init & relocation]` First Compose enable yields one frame asynchronously via callback without blocking the main thread (expired requests cancel). A descriptor containing private `internal.dragonfly.runtime.kotlin.jvm.functions.Function3` indicates a relocation error, **not** a missing host Compose method.
- `[Virtual IDs]` Public `_vid_<hash>` maps back to runtime `_vir_id_<hash>` at the Host selector boundary (both accepted). Virtual IDs depend on traversal order and stay valid only while window/child order and structure remain unchanged.

## 3. Sparse `layout-dump` Artifact Contract

- `[mode=interaction|ui]` `interaction` (default) prunes for discovery; `ui` retains the collected tree (other values fail `INVALID_PARAMS`). Internal consumers use unpruned `LayoutDumpHelper.dumpInternal()` JSON. Mode never expands capture budget/windows and cannot reproduce pixels or prove absence/true ancestry from pruned output.
- `[Inline threshold]` `data.file` always holds complete JSON (`mode`/`units`/`windows`/`deviceInfo`/`truncated`, optional `warnings`/`rootLayout`). Files **≤ 16,384 UTF-8 bytes** (`contentBytes`) also inline into `structuredContent.data.layout` (no partial preview for larger files; text stays summary-only). Real tree nodes sit one per line without indentation; `jugg_details` stays inline.
- `[interaction pruning]` Drops invisible/gone subtrees even with `includeGone=true`, omits `padding`/`textColor`, and promotes children of nonroot containers lacking real ID/text/desc/clickable/message. Pruning never changes budget `truncated`; summary compares shown vs captured counts and points to `ui` mode for structural checks.
- `[Off-screen omission]` Outside a valid window, `interaction` keeps the first wholly off-screen root and replaces its descendants with a `jugg_details` pseudo-child (excluded from node/clickable counts). Never collapses partial, zero-area, unknown-geometry, diagnostic branches, or branches with intersecting descendants; disabled on invalid viewport or `rootLayout`.
- `[Defaults & units]` Both modes omit empty/default fields (`visible`, `alpha=1`, `clickable=false`, `enabled=true`, zero padding, empty children); missing `textColor` does not uniquely mean black. Bounds/padding are integer `dp` when density is valid, else raw `px` with explicit `units`.
- `[UI_HIERARCHY_INCOMPLETE]` Dragonfly extraction warnings/errors attach to node `message` + top-level `warnings`. A miss in an incomplete current window returns `UI_HIERARCHY_INCOMPLETE` (not `ELEMENT_NOT_FOUND`), distinct from budget `truncated`; partial valid JSON/matches remain usable.
- `[layout-dump-viewer.html]` Offline `tools/layout-dump-viewer.html` imports either JSON mode without double unit conversion; wireframes cannot prove occlusion, Z-order, clipping, or font/image rendering.

## 4. Selectors, Unit Conversion, and Blind-Test Red Lines

- `[view-locate]` ANDs nonempty exact `text`, `resourceId`, `contentDesc`, and full/simple `className` (`visibleOnly=true`, `maxResults=10` in `1..100`). Top-level bounds appear **only** on unique match; `truncated` never proves absence; `source.file`/`source.line` are best-effort hints.
- `[view-inspect]` Rejects multiple matches. Each `data.values[]` entry carries its own value/type/error even on overall `OK`. Hidden nodes are inspectable but unsafe click targets; Compose reflects Dragonfly getters (View-only getters can fail per expression).
- `[Units & tolerance]` Compute geometry from unique `dp` bounds (`gap = right.left - left.right`; `centerX = (left + right) / 2`). Convert design `px` by stated DPR and runtime `px` by `view-inspect.data.density`; retain `#AARRGGBB` alpha. Agent reports may use **≤ 2 dp or ≤ 5%** by convention; **no public tool accepts `tolerance`**. Mark unobservable claims unverified.
- `[tap]` Absolute coordinates require explicit `unit=dp|px` (`units.bounds` from dump, or `dp` for `view-locate`; one unit covers both swipe endpoints). Element mode requires unique match; Compose element taps dispatch `MotionEvent` at root center (not Semantics). Collect fresh evidence after `tap`.

## 5. Diagnosis

| Symptom | First boundary |
|---|---|
| `TOOL_NOT_FOUND` / missing UI tool | Live `tools/list`, `McpToolRegistry` capabilities, `defaultActions()`. |
| Zero or multiple matches | `layout-dump --mode ui`, exact selectors, visibility, `matches[]`, budget `truncated`. |
| Socket unavailable | `McpAppReadyGuard`, `ViewHierarchyFailureDiagnoser`, foreground app & instrumented server. |
| Wrong spacing / property verdict | `dp` vs `px`/DPR, `view-inspect.data.density`, unique match, per-expression error. |
| Figma verifier conflicts with public tools | Confirm unregistered; see `08_mcp_figma_layout_verify_internals.md` for internals only. |

See `08_mcp_ui_verify_checklist.md` for field verification steps.
