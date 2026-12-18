# Figma Layout Verification Internals

> Last verified: 2026-12-19
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Scope and Owners

`FigmaLayoutVerifyMcpToolAction` is **absent from `McpToolActionRegistry.defaultActions()`** and is not exposed via `tools/list` by IDEA or Standalone. This page documents internal Kotlin maintenance invariants only—not a public MCP tool. App-side `jvmti_agent/.../viewhierarchy/LayoutVerifier.java` belongs to the older ViewHierarchy direction and does **not** run this Figma algorithm.

| Stage | Owner (`main/src/main/java/com/sickworm/intellij/jugg/ai/mcp/`) |
|---|---|
| Action & internal Android dump | `actions/FigmaLayoutVerifyMcpToolAction.kt`, `actions/LayoutDumpHelper.kt` |
| Orchestration & report counts | `layout/FigmaLayoutVerifier.kt` |
| Figma JSON parsing & DFS flatten | `layout/parser/FigmaJsonParser.kt` |
| Spacing/alignment extraction | `layout/extractor/RelationExtractor.kt` |
| IoU matching & relation checks | `layout/matcher/ElementMatcher.kt`, `layout/verifier/RelationVerifier.kt` |

```text
FigmaLayoutVerifyMcpToolAction.execute()
  -> LayoutDumpHelper.dumpInternal() (unpruned Android hierarchy in dp)
  -> FigmaJsonParser.validate() on top-level object + canvas size read
  -> FigmaLayoutVerifier.verify(): flattenNodes() -> RelationExtractor -> ElementMatcher.match() -> RelationVerifier
```

## 2. Core Algorithm Thresholds and Invariants

- `[FigmaLayoutVerifyMcpToolAction.execute]` Android `dumpInternal()` bounds and `deviceInfo.screenWidth/screenHeight` are in `dp`; Figma coordinates are `px` until spacing conversion. `dpr` defaults to `1.0` without validating `dpr > 0`.
- `[FigmaJsonParser.validate vs parse]` `parse()` accepts direct nodes, `nodes` wrappers, and `document` wrappers, **but** the action's earlier top-level `validate()` and canvas-size read require a direct node with top-level `id` and 4-element `layout`/`bounds`. Wrappers therefore fail through the action. Invalid top-level shape -> `INVALID_FIGMA_FORMAT`; later parsing/size failures -> `INTERNAL_ERROR`.
- `[layout vs bounds canvas]` `layout` `[x, y, width, height]` converts to `[x, y, x+width, y+height]`; `bounds` `[left, top, right, bottom]` stays unchanged. Canvas width/height reads top-level `layout[2..3]` or `bounds[2..3]`, so nonzero-offset root `bounds` distort canvas size (zero dimensions invalidate normalization).
- `[RelationExtractor.extractSpacingRelations]` Separately flattens the tree in preorder DFS (containers + leaves) and inspects **only consecutive flattened nodes** (including parent–child neighbors; non-adjacent visual neighbors are ignored). Horizontal requires `|top1 - top2| < (20 * dpr).toInt()` and `left2 >= right1`; vertical uses analogous `left` and `top2 >= bottom1`. Expected gap = `edgeDiff / dpr` truncated to int `dp`.
- `[RelationExtractor.extractAlignmentRelations]` Buckets by `(top / tolerance) * tolerance` (y) and `(left / tolerance) * tolerance` (x) with `tolerance = (5 * dpr).toInt()` (groups of ≥ 2). Verification compares **centers**, not bucketed top/left edges, so differently sized same-edge nodes can fail. Small `dpr` truncating `tolerance` to `0` causes division-by-zero.
- `[ElementMatcher.match]` Normalizes Figma and Android rects to integer coordinates on a **1000×1000** canvas per side's screen dimensions. Picks highest Android candidate with **IoU strictly > 0.7** (stores ≤ 3 unused alternatives). Ignores text/class/ID/contentDesc and performs **no 1-to-1 assignment** (distinct Figma endpoints can match the same Android node or overlapping container).
- `[RelationVerifier]` Spacing (dp) passes when `abs(actual - expected) <= 2` **or** `abs(actual - expected) / expected <= 0.05`. **Zero/negative quirk**: `expected == 0` substitutes `0` for percentage diff (and negative `expected` from direct callers yields negative %), so a `0`-gap relation can pass even when `> 2 dp`. Alignment (dp) passes when `max(center) - min(center) <= 2`.
- `[Evaluated counts & status=OK]` Unmatched spacing endpoints drop the relation; alignment runs only if ≥ 2 endpoints match (description keeps original group count). `total`/`passed`/`failed` count **evaluated** relations only. The action returns MCP `status=OK` even when `report.failed > 0` or `total == 0`; always read `data.total`, `data.failed`, and `results[].match`. Color, typography, and corner radius are outside scope.

## 3. Diagnostic Start Points

| Observation | Discriminating evidence |
|---|---|
| `TOOL_NOT_FOUND` | `defaultActions()` and connected Runtime's `tools/list` (action is unregistered). |
| Wrapper JSON fails despite parser support | Top-level `FigmaJsonParser.validate()` and canvas-size read before `verify()`. |
| Zero or small `total` | Preorder DFS adjacency, alignment buckets, unmatched-endpoint drops. |
| Wrong Android match or false pass | Nonzero-offset root `bounds`, 1000×1000 normalization, `IoU > 0.7`, reused Android node. |
| Counterintuitive spacing pass | `dpr`, truncated int `dp`, and `expected <= 0` percentage-branch quirk. |
| Same-edge nodes fail alignment | Top/left bucketing vs center-coordinate verification. |

## 4. Related Documents

- `08_mcp_design.md`, `08_mcp_tools_list.md` — public registration and response boundaries.
- `08_mcp_layout_verify_design.md`, `08_mcp_ui_verify_checklist.md` — public UI verification workflow.
