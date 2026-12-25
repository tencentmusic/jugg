---
name: jugg-android-dev-loop
version: 1.0.71
date: 2026-12-25
description: >-
  Use when editing source files (Java/Kotlin/XML/layout/AndroidManifest/Gradle)
  in an Android project, building/deploying/verifying an Android app, or
  investigating Android compilation failures or runtime problems.
  If this skill is listed among your available skills, the user is likely using
  Jugg incremental compilation instead of traditional Gradle builds.
  Consider Jugg's compilation/deployment paths and limitations when diagnosing
  build errors or runtime problems,
  even if the user does not explicitly mention Jugg.
  Don't trigger on non-Android projects such as IntelliJ plugins or plain Java/Kotlin projects.
---

# Jugg Android Dev Loop

**What is Jugg?** Jugg is an Android tools that bypasses full Gradle builds via incremental compilation and deployment, reducing build frequency while preserving Gradle artifacts.

This skill use Jugg CLI to drive development loop for Android: modify → build → deploy → verify → iterate.

---

## Definition - Auto-Run Entry

An **auto-run entry** is a user-designated method (e.g. `com.myapp.Test.run`) that runs automatically after app launch. Agent writes verification code into it and inspects logs/UI to confirm behavior. It is the primary verification mechanism in the Jugg dev loop.

> **⚠️ Entry location is NOT auto-discoverable.** The user must declare the fully-qualified method name in the prompt (in any language). If not declared and not visible in context, **stop and ask** — do not guess or search the codebase. To author the entry body, see `references/guide_write_auto_run_entry_code.md`.

---

## Phase 0 — Context Interview

Collect mandatory variables before any action. For install-only requests, skip Jugg project status collection.

| Variable | Source | Fallback |
|----------|--------|----------|
| `projectDir` | CLI auto-resolved from `$PWD`, or explicit `--project-dir <path>` when provided | Ask user only if neither current directory nor provided path identifies the target project |
| `serial` | Optional global `--serial <adbSerial>` for device-related commands | Use when multiple devices are online or the requested device differs from IDEA selection |
| `hasAutoRunEntry` | `true` only when the user has **explicitly declared** the entry's fully-qualified method (e.g. `com.myapp.Test.run`) in the prompt or current context. See **§ Auto-Run Entry**. | Default `false`. Never infer from code search. |
| `enabledAndroidTest` | Project status context. Reuse existing credible context first, e.g. a hook block's `Jugg status` plain key-value output. If absent, run `python3 {SKILL_DIR}/scripts/jugg.py --console=json status` and read `data.enabledAndroidTest`. | Default unknown. Do not assume. |

The CLI resolves the Runtime that owns `projectDir` across IDEA and standalone MCP ports. Automatic selection prefers an IDEA Runtime that owns the project; only when no matching IDEA Runtime exists does it select an owning standalone Runtime or reuse a running standalone daemon. Use `--runtime idea|standalone` to override automatic selection. A command keeps its selected Runtime for its full lifetime, including compile status polling, and does not migrate when ownership changes. If no Runtime owns the project, the CLI automatically registers it in the reused standalone daemon on the first valid request; only the absence of any standalone daemon starts a new process, with launch attempts serialized globally. Standalone build commands create the current build profile on demand before compiling. Global `--serial` overrides IDEA selection or standalone `ANDROID_SERIAL` for one device-related request. Without it, compile/status/device listing do not require one device, deploy/test commands target all selected devices, restart restarts all selected devices, and single-device operations return `MULTIPLE_DEVICE`. Reports accept but ignore `--serial` and collect all target-device logs. Standalone supports all 24 public MCP tools and 23 CLI commands, including build, deploy, clean reinstall, `cache`, `instrument`, `run-config`, `remote-command`, `exec` runtime/breakpoint probes, UI interaction and inspection, Activity stack, and log waiting. Check the connected Runtime's capabilities through `jugg version`. Only Debug attach requires IDEA. The local `stop` command stops all standalone projects without connecting to or starting a Runtime.

---

## Phase 1 — Scenario Route & Load

Route based on context, then load primary reference:

```
if user asks to install jugg CLI (e.g. "install jugg cli", "add jugg cli to PATH"):
  → references/guide_install_cli.md
elif user asks to inspect live app state, method params, or branch hits on a running app without editing code:
  → references/cli_manual.md (§ exec)
elif user asks to run androidTest / instrumented unit tests, or the task is anchored in src/androidTest:
  → references/flow_android_test.md
elif hasAutoRunEntry == true:
  → references/flow_with_auto_run.md
else:
  → references/flow_compile_deploy.md
```

| Scenario | Primary Reference | Supplementary (on-demand) |
|----------|-------------------|---------------------------|
| install jugg CLI | `references/guide_install_cli.md` | — |
| runtime state / method & line breakpoint debugging | `references/cli_manual.md` (§ `exec`) | `references/flow_compile_deploy.md` |
| androidTest / instrumented unit tests | `references/flow_android_test.md` | `references/error_patterns.md`, `references/cli_manual.md` |
| cache management (`copy`/`save`/`restore`/`list`/`drop`) | `references/cli_manual.md` | `references/flow_compile_deploy.md`, `references/error_patterns.md` |
| compile/deploy | `references/flow_compile_deploy.md` | `references/error_patterns.md`, `references/policy_incremental_compile_limits.md`, `references/special_build_environments.md` |
| verify with auto-run entry | `references/flow_with_auto_run.md` | `references/guide_write_auto_run_entry_code.md`, `references/error_patterns.md` |

Before any build command, check `references/policy_incremental_compile_limits.md` and—when working in a newly created linked Git worktree or Google `repo --reference` checkout without a baseline—follow the cross-worktree cache reuse steps in `references/flow_compile_deploy.md`. Load `references/special_build_environments.md` only when changes involve Flutter/C++(NDK), minified/release variants, non-debuggable APKs, system apps, or custom install/sign scripts; load other supplementary references on demand.

---

## Mandatory Rules

| # | Rule |
|---|------|
| 1 | Route by scenario first; do not mix flows |
| 2 | Complete **all** source file edits first, then trigger compile/deploy **once**. Never compile after each individual file edit. |
| 3 | Any source modification must pass compilation before task is done |
| 4 | Unsupported annotation changes or confirmed unsupported instrumentation affecting files to be compiled require **direct `gradle-build`**, before incremental attempts or retries; tell the user which change triggered it. |

---

## CLI Quick Reference

### Entry

```
python3 {SKILL_DIR}/scripts/jugg.py [--project-dir <path>] [--serial <adbSerial>] [--runtime idea|standalone] [--if-compiling wait|interrupt] <subcommand> [options]
python3 {SKILL_DIR}/scripts/jugg.py help <subcommand>
```

### Build & Deploy Commands

All build commands **block** until completion. Run compile-class commands (`compile`, `deploy`, `gradle-build`, and `instrument`) as a single foreground CLI call, wait for that process to exit, then parse its output once. These commands may trigger Gradle internally; do not start them in the background or poll `status`, processes, logs, files, or Git state to infer progress. Process exit is the only completion signal.
Completion means the compile/deploy job reached a terminal state; CLI does not add an extra app-ready wait.

**Block the agent loop as well as the CLI.** A terminal tool may return a running session before the foreground command exits. Keep waiting for that same session inside one long-running tool invocation until the process exits; do not return control to the agent after short waits. In Codex, use one `functions.exec` call with an outer `yield_time_ms` long enough for the expected build, and await `exec_command` plus any required `write_stdin` session waits inside that call. Do not set a short outer yield (such as 1–30 seconds), repeatedly call wait tools from the agent loop, send progress messages, or inspect status/logs while the command is running. If the tool forces an early yield, use its longest supported blocking wait on the same session until exit. Parse the final output once.

| Command | Purpose | When to Use |
|---------|---------|-------------|
| `compile` | Compile modified sources, skip deploy | Default after ordinary source edits, including generic "verify/check modification" |
| `deploy` | Compile + deploy to device (`--always-restart-app false` allows hot reload) | Need to launch/run app to inspect runtime/UI state, or perform device-side verification |
| `gradle-build` | Full Gradle compile fallback | Direct fallback required by policy, or `deploy`/`compile` retries exhausted |
| `clean-reinstall` | Clear app data (compat with apply changes) + launch device | **Only** for clearing app data (never run `adb shell pm clear` or manual reinstall — they wipe Jugg incremental deploy state) |
| `cache` | Copy cache from another worktree (`copy --from`), or `save`/`restore`/`list`/`drop` snapshots | Reuse a compatible baseline across worktrees or preserve a branch baseline before switching |
| `instrument` | Run androidTest | Verify android test result |

- Check both `isCompileSuccess` and `isDeploySuccess` on `deploy` completion; a top-level `status=OK` alone or a 0-compiled-files message does not prove no deploy action occurred.
- On version-code downgrade, CLI/MCP automatically uninstalls and reinstalls (clearing app data); if preserving app data matters, tell the user to run from IDEA and choose **Allow downgrade**.

```
python3 {SKILL_DIR}/scripts/jugg.py compile
python3 {SKILL_DIR}/scripts/jugg.py deploy [--always-restart-app false]
python3 {SKILL_DIR}/scripts/jugg.py gradle-build
python3 {SKILL_DIR}/scripts/jugg.py clean-reinstall
python3 {SKILL_DIR}/scripts/jugg.py cache [copy --from <dir>|save [--name <label>]|restore [--name <label>|--id <id>]|list [--all]|drop <id>]
```

```
python3 {SKILL_DIR}/scripts/jugg.py instrument --source-path library1/src/androidTest/kotlin/com/example/FooTest.kt
python3 {SKILL_DIR}/scripts/jugg.py instrument --source-path library1/src/androidTest/kotlin/com/example/FooTest.kt --class com.example.FooTest
python3 {SKILL_DIR}/scripts/jugg.py instrument --source-path library1/src/androidTest/kotlin/com/example/FooTest.kt --class com.example.FooTest --method testSomething
python3 {SKILL_DIR}/scripts/jugg.py instrument --source-path library1/src/androidTest/kotlin/com/example/FooTest.kt --extras 'size=large;clearPackageData=true'
```

### Runtime Basic Commands

```
python3 {SKILL_DIR}/scripts/jugg.py restart              # restart app
python3 {SKILL_DIR}/scripts/jugg.py stop                 # stop all standalone Runtimes under the same Jugg root; use only when explicitly requested
python3 {SKILL_DIR}/scripts/jugg.py status               # refresh changed files and show status summary
python3 {SKILL_DIR}/scripts/jugg.py status --refresh-changes false  # skip changed-file refresh
python3 {SKILL_DIR}/scripts/jugg.py status --full-info true  # return full status information and all file paths
python3 {SKILL_DIR}/scripts/jugg.py version              # show CLI, plugin/runtime version, and host capabilities
python3 {SKILL_DIR}/scripts/jugg.py settings [list|get|set|reset]  # inspect or update global ~/.jugg/settings.json
python3 {SKILL_DIR}/scripts/jugg.py run-config [list|get|fields|select|create|set|delete]  # manage project run configs & remote compile (never ask for plaintext SSH passwords in chat)
python3 {SKILL_DIR}/scripts/jugg.py activity-stack       # show current Activity stack
python3 {SKILL_DIR}/scripts/jugg.py exec --code 'ctx.topActivity?.javaClass?.name'  # immediate in-process Kotlin/Java probe (no restart, no auto-retry)
python3 {SKILL_DIR}/scripts/jugg.py exec --at 'Class#method|File.kt:line' [--vars 'a,b'] [--code '...']  # non-blocking JVMTI breakpoint probe; follow with --poll <id> and --clear <id>
python3 {SKILL_DIR}/scripts/jugg.py devices              # list connected devices
python3 {SKILL_DIR}/scripts/jugg.py report               # prepare and show the exact diagnostics archive, then upload only after explicit confirmation
python3 {SKILL_DIR}/scripts/jugg.py wait-logs --marker '\[JUGG_AR\] DONE'  # --marker: Java Pattern regex matched against log message; block until marker/crash/timeout
```

```
python3 {SKILL_DIR}/scripts/jugg.py wait-logs --marker '<regex>' [--tags t1,t2] [--timeout-ms ms]
# stopReason: marker → parse logs; crash → FAIL; timeout → INCONCLUSIVE → see references/cli_manual.md §wait-logs for flags
```

**Prefer `exec` over temporary debug logs + rebuilds** when investigating runtime bugs on a running Jugg-deployed app:
- **Live heap state** (Activity, Fragment, ViewModel, singletons, overlay views) → `exec --code '...'` (add `--allow-write` only when intentionally mutating state).
- **Method args / branch hits / local vars** → `exec --at 'Class#method'` or `'File.kt:line'` (`--vars` for zero-compile snapshot, or `--code` for custom logic / unwrapping `StateFlow` / deep private fields) → trigger UI/action → `exec --poll <probeId>` → **`exec --clear <probeId>`** when done (see `references/cli_manual.md` § `exec`).

### UI Commands (low-frequency)

For UI interaction/inspection (tap, view-locate, view-inspect, layout-dump) → read the relevant command sections in `references/cli_manual.md`.

Interaction dumps remove invisible/gone subtrees and `padding`/`textColor`, prune nonsemantic wrappers, and fold offscreen descendants into inline `jugg_details` placeholders. Public virtual IDs use `_vid_`; `className` remains. Placeholders are not controls; use `--mode ui --root-layout <id>` for full details. Real children arrays put opening/closing brackets on separate lines.

The interaction summary compares shown and captured node counts. Use `--mode ui` directly when checking whether a control was captured or inspecting its original hierarchy.

For coordinate gestures from a layout dump, pass its `units.bounds` as `tap --unit dp|px`. Prefer a unique selector from the current layout.

Use `layout-dump`'s inline `data.layout` when present; do not reread the same artifact. For large file-only results, locate a known selector or request a subtree before loading the entire tree.

## Build Fallback Chain

Apply direct-fallback policy before the first build; otherwise, on compile/deploy failure:

1. Read error detail.
2. Modify source and retry the selected command (`compile` or `deploy`) up to 3 times.
3. If still failing → `gradle-build`.
4. When `gradle-build` is remote compile and still failing, use `remote-command --command <cmd> --reason <reason>` to inspect the remote project directory without exposing SSH credentials. **Never execute `remote-command` automatically**: first show the exact command and reason and ask the user for explicit authorization, and only re-run with `--confirm true` after the user explicitly approves.
5. Still unclear → stop, ask user.
