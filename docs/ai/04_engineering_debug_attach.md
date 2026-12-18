# Engineering: Jugg Debug Attach

> Last verified: 2026-12-19
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Scope and Entry Points

Ordinary `JuggRunConfiguration` runs under the Debug executor reuse Jugg's compile/deploy flow, then hand off to Android Studio's native Java debugger. androidTest Debug does not enter this path. See `04_engineering_ide.md` for Run lifecycle and `03_deploy_complete.md` for deploy results.

Entry points:
- Runner & task setup: `idea/src/ide_entry/.../ide/JuggDebugProgramRunner.kt`, `idea/src/main/.../JuggManager.kt`.
- Attach & Studio bridge: `idea/src/main/.../ide/logic/JuggDebugSessionManager.kt`, `deploy_compat/interface/.../deploy/run/IAsDeployerCompat.kt`, `deploy_compat/v_*/.../deploy/run/`.

## 2. Cross-System Lifecycle

```text
Debug executor + JuggRunConfiguration
  -> JuggDebugProgramRunner.doExecute(): save documents and refresh open files/VFS
  -> Jugg compile/deploy in Run Content; successful deploy launches app via am start -D -S
  -> JuggDebugSessionManager.attachAfterSuccessfulRun(): require 1 device, resolve package
  -> IAsDeployerCompat.attachJavaDebugger(): dispatch through selected Studio adapter
  -> AndroidDebugClientReadyWaiter.waitForWaitingDebuggerClient(): observe WAITING
  -> AndroidStudioDebuggerAttachStarter.attachExistingProcess(): AndroidConnectDebugger.closeOldSessionAndRun()
  -> Android Studio creates or activates XDebugSession
```

## 3. Core Constraints and Success Boundaries

- `[JuggDebugProgramRunner]` Custom Debug runner bypasses ordinary Run file sync, so preflight saves documents and refreshes open files/VFS; without it, Debug reports `No file changes` on unsaved edits. Jugg output stays in Run Content while native Java debugging owns Debug Content; `JuggRunningTask` detaches Jugg's Run process on completion to avoid two active sessions.
- `[JuggManager.runTask / JuggDeployOrchestrator]` Sets both `isAlwaysRestartApp` and `isDebugRun` only for ordinary Jugg Debug, routing post-deploy restart through `restartAppForDebug()` → `AdbCmdHelper` `am start -D -S`. Forced restart is required even for empty incremental runs or foreground apps (reusing a process never enters `WAITING`); empty-change Debug stays incremental without Gradle fallback.
- `[JuggDebugSessionManager.attachAfterSuccessfulRun]` Aborts on compile/deploy failure or cancellation and reports device/package/attach errors in Run output plus a balloon. Requires exactly one device (multiple devices fail pre-attach). Retries only `App process not found` (≤ 20 attempts × 250 ms); all other errors are final. Older adapters without this path report unsupported.
- `[AndroidStudioDebuggerAttachStarter]` Observing ddmlib `ClientData.DebuggerStatus.WAITING` is only a precondition, not VM connection. Reflectively calls `AndroidConnectDebugger.closeOldSessionAndRun(project, AndroidJavaDebugger(), client, null)` (nullable config keeps internal debugger types out of Jugg's Run Config contract) so Android Studio owns `XDebugSession`, Debug window, and breakpoints.
- `[JavaDebuggerSessionStarter ban]` Never substitute historical `startAndroidJavaDebuggerSession` (returns `DebuggerSession` without proving VM connection or activating `XDebugSession`), and never add sleeps around it. Jugg's `Debugger attached` log only means the request returned; user-visible success requires `Connected to the target VM`, active Debug window, and breakpoint suspension.

## 4. Diagnosis and Verification

| Observation | Check next |
|---|---|
| No `Waiting for <package> to enter debugger WAITING state` | Compile/deploy result, cancellation, Debug executor marker, `JuggManager` callback. |
| Waiting log but no debuggable client | Package/activity, `am start -D -S`, device process, `AndroidDebugClientReadyWaiter`. |
| Client debuggable but no Debug window | Studio version adapter and reflective `AndroidStudioDebuggerAttachStarter` call. |
| `Connecting to the target VM` never reaches `Connected` | Native Android Studio attach result; confirm lower-level starter was not used. |
| Run output exists, breakpoints do not suspend | Active `XDebugSession` and VM connection before investigating Run Content. |
| Immediate failure with multiple devices | `JuggDebugSessionManager` single-device guard. |

Targeted wiring tests cover runner preflight and attach error propagation; real `android_demo_project` Debug Flow is required for VM connection, Debug window activation, and breakpoint suspension (`06_testing.md`, `09_plugin_runtime_debug.md`).
