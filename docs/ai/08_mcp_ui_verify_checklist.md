# MCP UI Verification Checklist

> Last verified: 2026-12-19
> Consistency rule: If documentation conflicts with code, code takes precedence.

Use with `08_mcp_layout_verify_design.md` and the connected Runtime's `tools/list`. Record concrete evidence per assertion; mark unavailable or unobservable checks explicitly.

## 1. Establish Scope

- [ ] Verify the connected Runtime's `tools/list` exposes `activity-stack`, `layout-dump`, `view-locate`, `view-inspect`, `tap`, and `wait-logs`. Never call unregistered `layout-verify`, `figma-layout-verify`, or `screenshot`.
- [ ] Pass normalized `projectDir` and exact online `serial` when multiple devices exist. Confirm target Activity via `activity-stack` before measuring.
- [ ] Record each expected value's source (design node + DPR, code formula, product copy, or user input) along with exact page, window, and UI state.

## 2. Collect Actual Evidence

- [ ] Use `layout-dump --mode ui` for structural/geometry verification; default `interaction` mode discovers candidates but its pruning cannot prove absence or original parent/child ancestry.
- [ ] Use `view-locate` for existence and `dp` bounds (prefer stable `resourceId`; combine exact `text`, `contentDesc`, or full/simple `className`).
- [ ] Check `matchCount`, `returnedCount`, `truncated`, and `matches[]`. Require a unique match before using top-level bounds or element-mode `tap`. Narrow ambiguous selectors; never infer absence from `truncated`.
- [ ] Record `warnings` and `UI_HIERARCHY_INCOMPLETE` separately from budget `truncated`; preserve useful partial evidence instead of marking omitted nodes absent.
- [ ] Use `view-inspect` for runtime properties (never `view-locate` or visual guesses). Check every `data.values[]` entry for per-item `error` even when overall status is `OK`. Treat hidden/GONE nodes as inspectable but unsafe click targets.
- [ ] On selector failure, inspect actual attributes and visibility in a fresh `layout-dump --mode ui` (or `rootLayout`) before marking unverified; record socket, app-ready, or single-device failures as evidence limits (no `uiautomator` fallback).

## 3. Calculate, Interact, and Report

- [ ] Express bounds, size, spacing, and alignment in `dp` with explicit formulas (`gap = right.left - left.right`; `center = (left + right) / 2`). Convert design `px` by stated DPR and raw runtime `px` by `view-inspect.data.density`. Keep alpha in `#AARRGGBB` colors.
- [ ] State tolerance in the report (Agent convention: ≤ 2 dp absolute or ≤ 5% relative); never pass a nonexistent `tolerance` argument to public tools.
- [ ] Before `tap`, verify mode (coordinate with explicit `unit=dp|px`, percent, or unique element). Collect fresh `activity-stack`/`layout-dump`/`view-locate` evidence afterward; add `wait-logs` only when marker/crash/timeout is part of the claim.
- [ ] Report every assertion as **Expected / Actual / Diff / Evidence tool / Verdict**. Keep `FAIL` and `UNVERIFIED` visible. For `FAIL`, give a concrete inspection/fix pointer (cite best-effort `source.file`/`source.line` only if returned; else name layout or getter) and recheck after fixing.
