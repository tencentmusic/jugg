# Flow: Compile and Deploy

This flow handles compile/deploy as the decisive result. It may include a light-weight on-device check when explicitly requested.

---

## Command Selection Decision Tree

Choose one decisive command:

```text
Unsupported annotation changes or confirmed unsupported instrumentation affecting recompiled files?
  -> gradle-build directly (see policy_incremental_compile_limits.md)
Need runtime/device/UI/log confirmation, app launch, or deploy-side behavior?
  -> deploy
Need only source buildability or generic "verify/check"?
  -> compile
compile/deploy failed after source fixes and 3 retries, or status/policy requires baseline recovery?
  -> gradle-build
```

- `compile`: default for source edits without device-side verification.
- `deploy`: compile + device deploy/start when runtime state matters.
- `gradle-build`: full Gradle build fallback followed by installation/startup in both IDEA and standalone.

Standalone build commands create the current build profile on demand before compiling; no separate initialization command is required.

---

## Pre-flight: Check Incremental Compile Eligibility

Check the current changes against [incremental compile limits](policy_incremental_compile_limits.md) before the first build. Apply its direct-fallback rule before selecting `compile` / `deploy`; no failed incremental attempt or retry is required. Explain the affected annotation/processor or instrumented files to the user.

### Cross-Worktree & Branch-Switch Cache Reuse (Before First Build)

Evaluate baseline reuse **before** running the first `compile` or `deploy` (applies to both this flow and `flow_with_auto_run.md`):

1. **Check target B first.** Skip cross-worktree copy if the user explicitly requested a full/clean build, if B's changes require full Gradle under `policy_incremental_compile_limits.md`, or if B already has a usable baseline (`status.data.hasBeenFullCompiled == true`). When the user forbids Gradle, only reuse an existing compatible cache and never trigger a Gradle build in A.
2. **Locate source checkout A.** Prefer an explicit user-specified source path. Otherwise, when B has no baseline, auto-discover the main checkout of the same repository in either layout:
   - **Linked Git worktree:** use `git rev-parse --show-toplevel`, `git worktree list --porcelain` (take the first `worktree ` entry verbatim, preserving spaces), and normalized common dir, then map B's relative Gradle root path onto A.
   - **Google `repo --reference` checkout:** when B's `.git` resolves inside `<ws>/.repo/projects/<rel>.git`, read `<ws>/.repo/manifests.git/config` (`git config --file ... repo.reference`) or `<gitDir>/objects/info/alternates` (strip from `/.repo/project-objects/` or `/.repo/projects/`) to obtain the referenced workspace `<refWs>`, then map `<rel>` plus any relative Gradle root path onto `<refWs>` (verifying `A` exists, matches the same repository, is non-bare, and `A != B`).
   Never guess on bare repos, ambiguous layouts, or `A == B`. Always use `jugg cache copy --from "$A"`; Standalone `cache copy` initializes the target run configuration before checking compatibility; never manually copy `build/` directories.
3. **Verify A is compatible and worth reusing.** Check target module, variant, build target, and build-affecting configuration. Do not prepare A if B changed build scripts/dependencies or deleted inputs that A cannot cover. If A is busy, wait for A's current build to finish rather than interrupting it.
4. **Copy directly when A already has a valid cache.** `status.data.hasBeenFullCompiled` checks only the completion marker and Git history; `jugg cache copy` validates actual artifacts. Do not rebuild A solely because `needFallback == true` (which may come from device state or pending file count).
5. **Prepare A once when both A and B lack a baseline (and Gradle is allowed).** If B is a new linked worktree or `repo --reference` checkout and A also needs a compatible baseline refresh (e.g. A lacks a baseline or `cache copy` reports incomplete source baseline), run a single compile-only `jugg --project-dir "$A" --console=json compile` (never `gradle-build`, which installs/launches the app). Verify terminal `status == "OK"`, `isCompileSuccess == true`, and available baseline, then copy A → B so subsequent worktrees C/D can reuse A too. If A's precheck auto-recovered a snapshot instead of running full Gradle, reuse that result and report accurately.
6. **Return to B for the user's actual request.** Run the user's `compile`, `deploy`, or verification in B (all device operations happen in B). If A fails due to an A-only issue or copy reports `incompatible`, fall back to B's normal allowed flow without looping between A and B. Report separately: whether A ran Gradle, the `cache copy` outcome, B's actual compile mode, and verification results.

```bash
git worktree list --porcelain
# For Google repo --reference checkouts (.git -> ../.repo/projects/<rel>.git):
# git config --file "$REPO_WS/.repo/manifests.git/config" --get repo.reference
# cat "$GIT_TOPLEVEL/.git/objects/info/alternates"
python3 {SKILL_DIR}/scripts/jugg.py --project-dir "$B" --console=json status --refresh-changes false
python3 {SKILL_DIR}/scripts/jugg.py --project-dir "$A" --console=json status --refresh-changes false
# Only when A also needs a compatible full build and Gradle is allowed:
python3 {SKILL_DIR}/scripts/jugg.py --project-dir "$A" --console=json compile
python3 {SKILL_DIR}/scripts/jugg.py --project-dir "$B" --console=json cache copy --from "$A"
python3 {SKILL_DIR}/scripts/jugg.py --project-dir "$B" --console=json compile
```

- If `copy` or `save` returns `sourceInvalid`, check the reason. A stopped source runtime may have left compile-only outputs without a complete input record. Never deploy the source project just to make it exportable. For a new worktree, continue in B under the user's Gradle policy. If the user asked to preserve a branch, report the failed save before switching away. For sensitive Gradle arguments, avoid printing the command or values.
- On `quotaExceeded`, show the limits and eligible snapshot IDs via `cache list --all`. Get explicit user direction before deleting snapshots or increasing limits.
- **Same-directory branch switches:** Only run `jugg cache save` (or `jugg cache save --name <label>`) before switching away when the user explicitly asks to preserve the current branch cache or gave a save policy. Do not implicitly save on normal builds, switches, or exits, and never drop existing snapshots without user authorization. When switching back later, normal `compile`/`deploy` automatically tries one compatible snapshot before a baseline-related Gradle fallback; do not pre-run `cache list`/`cache restore` on every build.

Only when the user asks for "no Gradle fallback":
- Stop immediately and inform the user if `policy_incremental_compile_limits.md` requires a full Gradle build.
- Otherwise, check project baseline eligibility (never trigger a Gradle build in A during cross-worktree reuse):

```bash
python3 {SKILL_DIR}/scripts/jugg.py --console=json status | python3 -c "
import sys, json
data = json.load(sys.stdin).get('data', {})
print('NEEDS_GRADLE_BUILD' if data.get('needFallback', False) else 'OK')
"
```

- Output `OK` → proceed to Steps below.
- Output `NEEDS_GRADLE_BUILD` → if a saved same-branch snapshot may cover the missing baseline, you may run `jugg cache restore` once (never invokes Gradle) and re-check `status`; otherwise **stop and inform the user** (see [Gradle-Build Fallback](#gradle-build-fallback)).

---

## Compile Mode

### Steps

1. **Modify** — Edit source files.
2. **Compile** — Run `compile`, or go directly to Gradle-Build Fallback Mode when pre-flight requires it.
   - On `status: OK` → Step 3.
   - `message: compile executed successfully. No pending file changes.` is also a successful terminal result. It means no new compile output was generated and deploy was skipped.
   - On `status: ERROR`:
     a. Read `message` from JSON output to identify the error.
     b. Load `error_patterns.md`, apply Error Reviewer to diagnose and fix.
     c. Re-run `compile`. Retry budget: max 3 attempts.
     d. If compile still fails after retries with unexpected/unresolvable errors → **fall back to `gradle-build`** (see [Gradle-Build Fallback](#gradle-build-fallback) below).
3. **Done** — Report the decisive command's actual compile/deploy results (`deploy=skip` for `compile`, actual deploy result for `gradle-build`). Verification = `⏭ SKIP (compile-only)`.

---

## Deploy Mode

### Steps

1. **Modify** — Edit source files.
2. **Deploy** — Run `deploy`, or go directly to Gradle-Build Fallback Mode when pre-flight requires it. Blocks until completion.
   - On `status: OK` + `isFinal: true` → Step 3.
   - `message` containing `No pending file changes` is also a successful terminal result. It means all Jugg-detected changes are already deployed.
   - On `status: ERROR`:
     a. Read `message` from JSON output to identify the error.
     b. Load `error_patterns.md`, apply Error Reviewer to diagnose and fix.
     c. Re-run `deploy`. Retry budget: max 3 attempts.
     d. If compile still fails after retries with unexpected/unresolvable errors → **fall back to `gradle-build`** (see [Gradle-Build Fallback](#gradle-build-fallback) below).
3. **Done** — Output report. Verification steps default to `skip`. If optional light-weight check ran, use `light-check` status (see [Light-Weight On-Device Check](#light-weight-on-device-check)).

---

## Gradle-Build Fallback Mode

`gradle-build` performs a full Gradle build + install/start. Use it immediately for known incremental limitations, or after failed incremental fixes exhaust retries.

**Trigger conditions** (any one)**:**
- `compile` retries exhausted (3×) and still failing with unexpected errors that cannot be attributed to source changes.
- The decision rule in `policy_incremental_compile_limits.md` requires a full baseline (unsupported generation/instrumentation, missing artifacts, cross-process resources, or removal of old content). These confirmed limitations do not require failed incremental retries.

**For failure-driven fallback, self-check** (direct policy fallback skips these retry checks):
- Is there a confirmed policy limitation, or is the unresolved failure in the compile phase rather than deploy transport?
- Did you retry with different fixes, not just re-run? 
- Is there a concrete reason incremental can't work? 

If unsure on any → stop and ask user first.

**Steps**:
1. Run `gradle-build`. In standalone mode it deploys to all online devices unless `--serial` selects one device.
2. On error → inspect `${projectDir}/build/jugg/log/compile_latest.log` for root cause.
3. If still unclear → stop and ask user.

---

## Light-Weight On-Device Check

**Trigger condition: only when the user explicitly requests runtime/device/UI verification** (e.g. "verify on device", "check current UI", "验证运行效果"). Generic "verify/check the modification" stays in Compile-Only Mode. Without an explicit runtime/device request, skip this section entirely — the verdict is based on compile success only.

When triggered, agent uses the read-only / low-interaction tools below for a single pass of confirmation. **Never** a PASS gate — the verdict is still based on compile + deploy success.

| Scenario | Tool (details → `cli_manual.md`) |
|----------|-----------------------------------|
| Confirm current page matches the changed one | `activity-stack` |
| Check a control's position / existence | `view-locate` |
| Read a control's property (`text` / `visibility` / `width` / `textSize` …) | `view-inspect` |
| Inspect live memory state or capture method/line breakpoint hits without adding temporary logs/restarting | `exec` (`--code` for live heap; `--at` → trigger → `--poll` → `--clear` for method/line hits) |
| Need a full UI tree when previous tools miss the target | `layout-dump` |
| Need one simple hop to reach the target page | `tap` (Element → Coordinate → Percent) |

#### Guardrails

- **Per-tool retry budget: at most 2 attempts.** If the second attempt still misses (element not found, wrong Activity, etc.), stop — do not chain into another tool as a fallback loop.
- **Single-hop navigation only.** If reaching the target page requires more than 1–2 `tap`s, skip the light check instead of scripting multi-step flows. Multi-step or log-dependent verification belongs in `flow_with_auto_run.md`; suggest the user declare an auto-run entry instead.
- **Not a PASS gate.** A successful light check upgrades the report detail, but a missed / inconclusive one does **not** turn the verdict into FAIL — it degrades to `⏭ SKIP`-equivalent semantics.

### Checkpoint Rules

- Each step must complete before advancing.
- On compile/deploy failure → fix source → restart from Step 1.
- Retry budget: max 3 per category.

---

## Report Template

Output exactly two lines at task completion. Use the Chinese template when replying in Chinese; otherwise use the English template. Keep `command` as the final decisive Jugg command, not every retry.

English template:

```
# Jugg Compile Result
scenario=`{{compile_only|compile_deploy}}`, command=`{{jugg compile|jugg deploy|jugg gradle-build}}`
Result: `{{pass|fail|inconclusive}}`. compile=`{{true|false|unknown}}`, deploy=`{{true|false|skip|unknown}}`, verify=`{{skip|light-check|inconclusive}}`. {{short reason}}
```

Chinese output template:

```
# Jugg 编译结果
场景=`{{仅编译|编译部署}}`，命令=`{{jugg compile|jugg deploy|jugg gradle-build}}`
结果：`{{通过|失败|不确定}}`。编译结果=`{{成功|失败|未知}}`，部署结果=`{{成功|失败|跳过|未知}}`，验证结果=`{{跳过|轻量检查|不确定}}`。{{简短原因}}
```
