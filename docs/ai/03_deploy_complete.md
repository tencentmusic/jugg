# Deployment System: Run to Device

> Last verified: 2026-12-19
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Scope

Tracks a user-triggered Run from compilation through per-device deployment, multi-device result aggregation, fallback, and final diagnostics/UI state. Install, Apply Changes, Direct transport, retry, and recovery internals live in `03_deploy_core.md`.

Entry points (full paths in `98_code_map.md`):
- Run owner & targets: `JuggRunningTask`, `IDeployTargetManager` / IDEA `DeployTargetManager`.
- Compile/deploy boundary: `JuggCompilerHelper`, `JuggDeployerHelper`, `JuggDeployOrchestrator`, `DeployOptions` / `DeployTaskResult`.

## 2. Run State Handoffs and Call Chain

| State | Producer -> consumer | Consequence |
|---|---|---|
| `CompileTaskResult.isSuccess` | `JuggCompilerHelper` -> `JuggRunningTask` | Failure stops before any device deployment. |
| `CompileTaskResult.isGradleCompile` | Compile -> `DeployOptions.isInstall` | Gradle result installs; incremental applies changes. Successful Gradle compile also rebuilds incremental context after skipped/failed deploy. |
| `CompileUiHandler.isSkipDeploy` | UI/MCP -> Run | Compile succeeds without deploying; sets `RunResult.isDeploySuccess=false` and resets `hasRun` so next Run does not assume zero changes. |
| `DeployTaskResult` | Per-device helper -> Run | Carries success, actual `DeployType`, failure reason, and Run-level Gradle fallback eligibility (`isCanFallback`). |
| `RunResult` | Run -> UI / dependency manager / status | Gradle compile success stages compile state; incremental run requires deploy success. Cancellation and `hasRun` resolve at task end. |
| `DeployHistoryManager.isLastFullCompileFailed` | Run -> next compile/deploy check | After non-canceled Gradle Run, records compile outcome independently of install. Failed full compile blocks incremental; successful full compile clears this gate even if install later fails. |

```text
JuggRunningTask.run() -> runLocked() under project write lock
  -> refresh config/owner; start logs, progress, compile event -> JuggCompilerHelper.compile()
  -> compile failed: exit before device deployment
  -> isSkipDeploy: keep compile result, reset hasRun, exit
  -> IDeployTargetManager.getTargetDevices(requestSerial) ONCE
  -> no targets: report deploy failure; rebuild incremental context after Gradle compile
  -> per target: deployDevice() builds DeployOptions(isInstall = isGradleCompile) -> JuggDeployerHelper.deploy()
  -> aggregate results & select highest-priority DeployType
  -> all results permit fallback + auto-fallback enabled: force Gradle and rerun entire Run flow
  -> finally: publish UI, dependency/build state, hasRun, target serials, and optional failure diagnostics
```

- **Target snapshot (`IDeployTargetManager`)**: Without an explicit serial, IDEA uses its currently selected already-running devices; an explicit serial matches online connected devices without mutating Host selection. Lookup is side-effect-free (never boots a stopped AVD) and runs once per Run so later selection edits do not alter the active target set.
- **Script handoff (`DeployOptions`)**: Carries current Run Configuration custom install/sign scripts per target. Remote compilation changes artifact origin, not the local IDEA Host executing the install script; androidTest APKs use the default installer (`03_deploy_system_app.md`).

## 3. Multi-Device Aggregation, Fallback, and Checkpoint Hazards

- **DeployType precedence**: Run reports the highest-priority result across devices: `INSTALL > EMBEDDED > COMPAT_HOT_FIX > HOT_FIX > HOT_RELOAD`, joining multi-device failure reasons.
- **Mixed-result fallback trap**: Core deployment sets per-device `isCanFallback`, while Run evaluates `deployTaskResultList.all { it.isCanFallback }` including successful results (which normally carry `isCanFallback=false`). Therefore, **partial success + partial failure never triggers automatic Gradle fallback**. When every device permits fallback, Run forces Gradle and reruns the **entire** target list rather than only failed devices.
- **Partial-failure checkpoint skew**: `JuggDeployerHelper` advances global history and file state when the **last** target succeeds, before Run aggregates all target results. An earlier device's failure can thus coexist with an advanced global checkpoint; inspect per-device cache/overlay IDs and last-target status on follow-up mismatches.
- **Post-Gradle context preservation**: After full Gradle compilation, `initIncrementalCompileTask()` runs not only on deploy success but also on non-deploy exits (skip-deploy, no target, failed deploy without fallback) to preserve the new baseline. Failed Gradle install, skip-deploy, and cancellation reset `hasRun`; `runLocked()` writes final `hasRun` and target serials in `finally`.
- **`HOT_RELOAD` vs actual restart**: Payload `HOT_RELOAD` does not guarantee Activity survival (nonempty non-restart payloads select `APPLY_CHANGES_AND_RESTART_ACTIVITY`). If transport or policy restarts the process, that device's actual result promotes to `HOT_FIX`. Debug runs always request a restart before attach, even on empty changes.
- **`AdbCmdHelper.isAppForeground()` false-positive trap**: checks only `dumpsys activity recents` (`Recent #0`), which stays the target package after `am force-stop` or process death—called in `JuggDeployOrchestrator`, `DeployRetryHandler`, and `JuggDeployerHelper`, never treat it as proof of a live foreground process.
- **Telemetry vs truth**: `juggServer.report(action="compile"/"deploy")` and Control Panel events report aggregated Run state; successful telemetry does not prove compile/deploy success. `notifyLaunched()` uses each device's individual result.

## 4. Final-Failure Diagnostics Upload Scope

- `JuggRunningTask` triggers backend-enabled failure upload **at most once** after the final Run outcome.
- Exclusion-regex input combines compile reason / Gradle `errorLog`, failed-device final reasons, or top-level exception type/message.
- **Exclusions**: Internal retries, multi-device subtasks, and intermediate Gradle-fallback failures never upload separately; eventual success, cancellation, explicit `isSkipDeploy`, and no-device-without-deployment never upload.
- Async upload success or failure never changes `RunResult`. Current backend target, redaction, and bundle rules live in `05_utilities.md` (superseding older fixed-public-target notes).

## 5. Investigation Boundaries

| Observation | What it establishes | Next discriminating evidence |
|---|---|---|
| Compile succeeded, no device deploy started | Run took skip-deploy or no-target branch; not proof of compiler defect. | Check `CompileUiHandler.isSkipDeploy`, request serial, and `getTargetDevices()`. |
| Mixed device success/failure, no Gradle fallback | At least one device had `isCanFallback=false` under `all` aggregation. | Compare each `DeployTaskResult.isCanFallback` (including successes) and auto-fallback setting. |
| Deploy failure triggered full Gradle rerun | Every device permitted fallback and auto-fallback was enabled. | Compare per-device reasons against `DeployRetryHandler` (do not assume identical cause). |
| `HOT_RELOAD` followed by Activity `onCreate()` | Process-preserving deploy may still recreate Activity. | Check `isNeedRestartActivity`, selected transport, and `HOT_FIX` promotion. |
| Incremental state looks stale after Gradle build | Baseline rebuild or `hasRun` reset may be missing at a Run exit. | Inspect `initIncrementalCompileTask()` exit branches and `runLocked()` `finally` block. |

## 6. Related Documents

- Core device deployment & recovery: `03_deploy_core.md`
- Effect analysis: `03_deploy_data_generator.md`
- IDE lifecycle: `04_engineering_ide.md`
- AndroidTest run flow: `06_android_test.md`
- Diagnostics bundle/redaction: `05_utilities.md`
- Verification strategy: `06_testing.md`
