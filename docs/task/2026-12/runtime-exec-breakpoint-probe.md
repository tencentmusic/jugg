# Phase 2: On-Demand Breakpoint Probe (`exec --at` / `--poll` / `--list` / `--clear`)

> Purpose: Extend Jugg's on-demand runtime `exec` tool with non-blocking JVMTI `SetBreakpoint` probes (`Class#method[(desc)]` and `File.kt:line`) supporting zero-compile variable snapshots and custom Kotlin/Java snippet execution at hit time, plus lazy single-attach JVMTI lifecycle and `CLASS_PREPARE` auto-mounting.
> Decision: Unified under the existing `exec` MCP tool / `jugg exec` CLI using a single JVMTI `SetBreakpoint` engine (`arm64-v8a` / `armeabi-v7a`, no Slicer hook, no `--once`/`--wait-ms`, default `--max-hits 20`, idempotent `--poll`, all-overload matching without hidden caps, explicit overload signature metadata).
> Impact: Updates `jvmti_agent/` (C++11 + Java runtime, bumps `agentVersion` to `1.0.98`, ViewHierarchy protocol `1.3`), `main/` MCP/client/agent-manager, `docs/skills/jugg-android-dev-loop/` CLI/Skill (`CLI_VERSION` `1.0.56`, `SKILL.md` `1.0.70`), and `docs/ai/` maintainer docs.

## 1. Approved Scope & Product Contract

### 1.1 Unified `exec` / `jugg exec` Modes (Mutually Exclusive)

1. **Immediate execution (Phase 1, preserved)**:
   - `jugg exec --code '...' | --file <path> | -`
   - Optional: `--lang kotlin|java`, `--import ...`, `--thread main|background`, `--allow-write`, `--depth 1..5`, `--timeout-ms 100..10000`.
2. **Breakpoint zero-compile snapshot**:
   - `jugg exec --at "Class#method | Class#method(desc) | File.kt:line" [--vars "a,b"] [--max-hits 20] [--depth 2]`
   - Captures `this` (for non-static methods) and in-scope local variables/parameters via JVMTI `GetLocalVariableTable` + typed `GetLocal*`, serialized with `ProbeValueSerializer`.
3. **Breakpoint custom code**:
   - `jugg exec --at "Class#method | Class#method(desc) | File.kt:line" --code '...' [--lang ...] [--import ...] [--allow-write] [--max-hits 20] [--depth 2]`
   - Compiles snippet once on Host via `RuntimeProbeCompiler`, preloads `JuggProbeEntry` once via `InMemoryDexClassLoader` at install time, executes synchronously on the triggering thread at each hit with `ProbeContext` exposing `ctx.self`, `ctx.locals`, `ctx.local(name)`, `ctx.hitLocation` (in addition to `ctx.app`, `ctx.topActivity`, `ctx.viewModels()`, `ctx.rootViews()`, `ctx.field`, `ctx.setField`, `ctx.call`).
4. **Non-blocking probe management**:
   - `jugg exec --poll <probeId>`: idempotent read returning probe metadata + captured `hits[]` (kept until `--clear`; overflow > 16 KiB written to `build/jugg/mcp_fetch/exec/`).
   - `jugg exec --list`: returns all registered probes (`probeId`, `status`, `at`, `mode`, `resolvedLocations`, `hitCount`, `maxHits`, `createdAtMs`, `lastHitAtMs`).
   - `jugg exec --clear [probeId]`: clears specific probe or `"all"`, removes JVMTI breakpoints via refcounting, releases cached `JuggProbeEntry`/`InMemoryDexClassLoader`, and disables `JVMTI_EVENT_BREAKPOINT` / `JVMTI_EVENT_CLASS_PREPARE` when no active/pending probes remain.

### 1.2 Locked Constraints

- Single engine: JVMTI `SetBreakpoint` (`Class#method` at `GetMethodLocation` `start_location`, `File.kt:line` at lowest `start_location` per matching method). No Slicer hook / `earlyReturn`.
- ABI: `arm64-v8a` / `armeabi-v7a` only; reject non-ARM targets (`x86`/`x86_64`) explicitly with `FEATURE_NOT_SUPPORTED`.
- `JVMTI_EVENT_CLASS_PREPARE`: enabled before `GetLoadedClasses()` while probes watch class preparation (`pending` method probes; live `pending`/`active` line probes so late-loaded lambdas/inner classes in the same file mount incrementally); deferred resolution/mount failures transition probes to terminal `"failed"` with `error`.
- No `--once`, no `--wait-ms`; `--max-hits` defaults to `20` (clamped `1..200`); `--vars` is mutually exclusive with `--code` and allowed only with `--at`; `--thread` is rejected when `--at` is set.
- Overload matching (revised & approved):
  - `Class#method` (no JVM descriptor) matches **all** matching declared overloads (skipping `ACC_SYNTHETIC` / `ACC_BRIDGE` unless `$default` is explicitly named), with **no hidden cap**, identically for loaded classes and `CLASS_PREPARE`-deferred classes.
  - `Class#method(desc)` matches only that exact overload.
  - `resolvedLocations`, `hits[]` (`className`, `method`, `signature`, `file`, `line`), and `ProbeContext.hitLocation` always carry the full JVM method signature so every overload is unambiguously identifiable.
- Out of scope: non-Jugg app attach, Slicer method hook/mock, x86/x86_64 native agent, breakpoint migration across Hot Reload `RedefineClasses`.

## 2. Architecture & Design

### 2.1 Lazy JVMTI Attach & ClassLoader Isolation

- **App-side bridge (`JvmtiProbeBridge`)**: placed under `com.sickworm.intellij.jugg.viewhierarchy.probe` so `buildAgentBundle.gradle` excludes it from `jugg-instruments.jar` and packages it strictly into `jugg-runtime.jar` (App ClassLoader).
- **C++ init (`Agent_OnAttach` -> `"jugg_probe_init"`)**:
  - Idempotent per process (`g_probe_initialized`).
  - Requests only 4 capabilities: `can_generate_breakpoint_events`, `can_get_line_numbers`, `can_get_source_file_name`, `can_access_local_variables`.
  - Resolves `JvmtiProbeBridge` via shared `GetApplicationClassLoader(jni)` -> `ClassLoader.loadClass(...)` -> `NewGlobalRef` -> `RegisterNatives` -> `markNativeReady()`.
  - Retains its dedicated `jvmtiEnv*` on success (disposes on failure or duplicate attach), completely isolated from startup and `jugg_hot_reload` temporary `jvmtiEnv`s.
- **Host lazy attach**:
  - On `exec --at`, Host first calls `probe_status` via `ViewHierarchyClient` and pins all subsequent attach-readiness polls and `probe_install` to `jugg_vh_<pid>`.
  - If server lacks `probe_status`, return `FEATURE_NOT_SUPPORTED` advising `gradle-build` / `clean-reinstall`.
  - If ABI is not strictly `arm64-v8a` or `armeabi-v7a`, return `FEATURE_NOT_SUPPORTED`.
  - If `!jvmtiReady`, reuse existing versioned `.so` or atomically stage (`cp` tmp + `chmod 0700` + `mv -f`) into `code_cache/jugg_probe/{AGENT_VERSION}-jugg_jvmti_agent[_alt].so` (never touching `code_cache/startup_agents/`), execute `am attach-agent <pid> <agentPath>=jugg_probe_init`, and poll `probe_status(pinnedPid)` within a strict 2s monotonic budget until `jvmtiReady == true`.
  - `probeId` embeds PID and a per-instance random token (`p_<pid>_<6hex>_<seq>`) so `poll`/`clear` target the owning process directly and fail cleanly after process restart.

### 2.2 Breakpoint Safety & Concurrency

- Strict lock hierarchy (`g_bp_op_mutex` -> `g_probe_mutex`): physical JVMTI `SetBreakpoint`/`ClearBreakpoint`/`SetEventNotificationMode` reconcile under `g_bp_op_mutex` outside `g_probe_mutex`; Java callbacks run outside both locks.
- `thread_local bool t_in_probe_callback` guard prevents re-entrancy when serializer or custom `--code` invokes the instrumented method on the same thread.
- `OnBreakpoint` uses half-open ART LVT ranges `[start, start + length)`, `PushLocalFrame`/`PopLocalFrame`, defensive `ExceptionClear()`, and propagates `droppedLocalCount` when locals exceed capture cap.
- `ProbeValueSerializer` deep-copies mutable `JSONObject`/`JSONArray` containers and snapshots mutable `Number` subclasses at hit time; `BreakpointProbeManager` enforces a 64 KiB per-hit budget and 2 MiB total retained buffer budget, and takes atomic `poll` snapshots.
- Mode 3 catches all probe snippet `Throwable`s, records `error`/`errorType`/`stackTrace` in the hit entry, and updates `processMutated` whenever `allowWrite == true` or `ctx.isMutated()`.
- All `probe_*` socket actions enforce `isDebuggableBuild()` + `isAllowedPeerUid(peerUid)` and execute on the socket worker thread (never blocking the main thread).

## 3. Approved Change List

### `jvmti_agent/` & root `build.gradle`
- Modify `build.gradle`: bump `agentVersion` `1.0.97` -> `1.0.98`.
- Modify `jvmti_agent/CMakeLists.txt`: add `src/main/cpp/probe_manager.cc`.
- Add `jvmti_agent/src/main/cpp/probe_manager.h`, `jvmti_agent/src/main/cpp/probe_manager.cc`.
- Modify `jvmti_agent/src/main/cpp/native-lib.cpp`: add `jugg_probe_init` branch.
- Modify `jvmti_agent/src/main/cpp/class_redefiner.h`, `class_redefiner.cc`: expose `GetApplicationClassLoader`.
- Add `jvmti_agent/src/main/java/com/sickworm/intellij/jugg/viewhierarchy/probe/JvmtiProbeBridge.java`.
- Add `jvmti_agent/src/main/java/com/sickworm/intellij/jugg/viewhierarchy/probe/BreakpointProbeManager.java`.
- Modify `jvmti_agent/src/main/java/com/sickworm/intellij/jugg/viewhierarchy/probe/ProbeContext.java`.
- Modify `jvmti_agent/src/main/java/com/sickworm/intellij/jugg/viewhierarchy/ViewHierarchyServer.java` (protocol `1.3`).

### `main/`
- Add `main/src/main/java/com/sickworm/intellij/jugg/ai/mcp/probe/ProbeTargetParser.kt`.
- Modify `main/src/main/java/com/sickworm/intellij/jugg/deploy/JuggJvmtiAgentManager.kt`.
- Modify `main/src/main/java/com/sickworm/intellij/jugg/ai/mcp/viewhierarchy/ViewHierarchyProtocol.kt`, `ViewHierarchyClient.kt` (protocol `1.3`).
- Modify `main/src/main/java/com/sickworm/intellij/jugg/ai/mcp/actions/ExecMcpToolAction.kt`.

### CLI, Skill & Maintainer Docs
- Modify `docs/skills/jugg-android-dev-loop/scripts/py/cmd/cmd_exec.py`.
- Modify `docs/skills/jugg-android-dev-loop/scripts/py/help_registry.py`, `cmd_version.py` (`1.0.56`).
- Modify `docs/skills/jugg-android-dev-loop/SKILL.md` (`1.0.70`), `references/{cli_manual,flow_compile_deploy,flow_with_auto_run}.md`.
- Modify `docs/ai/{03_runtime_jvmti,08_mcp_tools_list,08_cli_tools_list,08_mcp_layout_verify_design}.md`.

### Tests & Verification
- `jvmti_agent`: add `BreakpointProbeManagerTest.java`; update `ProbeContextTest.java`, `ViewHierarchyServerTest.java`.
- `main`: add `ProbeTargetParserTest.kt`; update `ExecMcpToolActionTest.kt`, `ViewHierarchyClientTest.kt`, `JuggJvmtiAgentManagerTest.kt`.
- Python CLI: update `docs/skills/jugg-android-dev-loop/tests/test_cmd.py`.
- Commands:
  - `./gradlew :jvmti_agent:buildAgentBundle :jvmti_agent:testDebugUnitTest --tests 'com.sickworm.intellij.jugg.viewhierarchy.*' --no-daemon`
  - Targeted `:main:test` for `ProbeTargetParserTest`, `ExecMcpToolActionTest`, `ViewHierarchyClientTest`, `JuggJvmtiAgentManagerTest`, `RuntimeProbeCompilerTest`, `DragonflyRuntimeAbiTest`
  - `./gradlew :idea:compileKotlin --no-daemon`
  - `python3 tools/check_python_compat.py --target jugg_cli`
  - `python3 -m unittest discover -s docs/skills/jugg-android-dev-loop/tests`
  - `python3 tools/check_ai_docs.py`
- Verification boundary: Real-device ART JVMTI `SetBreakpoint` / `GetLocalVariableTable` / `CLASS_PREPARE` behavior requires L3 ARM device smoke validation beyond JVM unit tests and native bundle compilation.
